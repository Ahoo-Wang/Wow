/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.runtime.subscription

import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How much in-place retry time one entry has spent against [bound] (#10337): its own attempts ([attempted]), its
 * backoffs including `Retry-After` ([waited]), and its share of systemic pauses that other aggregates keep ending
 * while only a few fail systemic ([heldByPause], capped at [shareStep] per solo resume). Waiting for a real outage, a
 * wide partial outage, a pause probe, or a throttle is never charged.
 *
 * When [bound] is infinite, nothing is charged and [spent] is always false.
 */
internal class InPlaceBudget(
    private val bound: Duration,
    private val shareStep: Duration,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private var used: Duration = Duration.ZERO
    private var seenSoloResumes: Long? = null
    private var pausedAt: TimeMark? = null

    /** Charges [took], the duration of an attempt that failed on this aggregate's own budget. */
    fun attempted(took: Duration) {
        if (bound.isFinite() && took.isPositive()) {
            used += took
        }
        seenSoloResumes = null
        pausedAt = null
    }

    /** Charges [backOff], a retry or backpressure wait (including `Retry-After`) the entry completed. */
    fun waited(backOff: Duration) {
        if (bound.isFinite() && backOff.isPositive()) {
            used += backOff
        }
    }

    /**
     * Records a systemic failure with the partition's current [soloResumes] count.
     *
     * Charges nothing on the first systemic failure or when [soloResumes] has not moved since the last one (a real
     * total outage, or a wide partial outage with at least `failingAggregates` failing systemic), refreshing the
     * anchor so time spent in a real outage is never charged later. When [soloResumes] moved by `delta > 0`, charges
     * the elapsed time capped at `shareStep * delta` and returns true so the caller may park once [spent] holds.
     */
    fun heldByPause(soloResumes: Long): Boolean {
        if (bound.isInfinite()) {
            return false
        }
        val now = timeSource.markNow()
        val previous = seenSoloResumes
        val since = pausedAt
        seenSoloResumes = soloResumes
        pausedAt = now
        if (previous == null || since == null) {
            return false
        }
        val delta = (soloResumes - previous).coerceAtLeast(0L)
        if (delta == 0L) {
            return false
        }
        val elapsed = since.elapsedNow().coerceAtLeast(Duration.ZERO)
        val cap = shareStep * delta.coerceAtMost(MAX_SOLO_DELTA).toInt()
        used += minOf(elapsed, cap)
        return true
    }

    /** Whether the entry's spent budget plus an upcoming wait [next] has reached [bound]. */
    fun spent(next: Duration = Duration.ZERO): Boolean {
        if (bound.isInfinite()) {
            return false
        }
        return used + next.coerceAtLeast(Duration.ZERO) >= bound
    }

    private companion object {
        /** Upper cap on a single delta multiplication to prevent `Int` overflow when scaling [shareStep]. */
        private const val MAX_SOLO_DELTA = 1_000L
    }
}
