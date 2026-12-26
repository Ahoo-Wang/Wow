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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How much in-place retry time one entry has spent against [bound] (#10337): its own attempts ([attempted]), its
 * backoffs including `Retry-After` ([waited]), and its own systemic attempts plus capped pause share when other
 * aggregates keep ending systemic pauses ([heldByPause], pause wait capped at [shareStep] per resume). Waiting for a
 * real total outage where nothing succeeds, a pause probe, or a throttle is never charged.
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
    private var pendingSystemicAttempt: Duration = Duration.ZERO

    /** Charges [took], the duration of an attempt that failed on this aggregate's own budget. */
    fun attempted(took: Duration) {
        if (bound.isFinite() && took.isPositive()) {
            used += took
        }
        seenSoloResumes = null
        pausedAt = null
        pendingSystemicAttempt = Duration.ZERO
    }

    /** Charges [backOff], a retry or backpressure wait (including `Retry-After`) the entry completed. */
    fun waited(backOff: Duration) {
        if (bound.isFinite() && backOff.isPositive()) {
            used += backOff
        }
    }

    /**
     * Records a systemic failure that ran for [took] with the partition's current [soloResumes] count.
     *
     * Charges nothing on the first systemic failure or when [soloResumes] has not moved since the last one (a real
     * outage where nothing else succeeded), refreshing the anchor and remembering at most one uncharged attempt
     * duration so a real total outage costs 0 while a slow solo-systemic attempt is still bounded once other
     * aggregates resume the partition. When [soloResumes] moved by `delta > 0`, charges the attempt's own duration
     * (plus the remembered uncharged attempt if any) in full and caps only the intervening pause wait at
     * `shareStep * delta`, returning true so the caller may park once [spent] holds.
     */
    fun heldByPause(soloResumes: Long, took: Duration = Duration.ZERO): Boolean {
        if (bound.isInfinite()) {
            return false
        }
        val attempt = took.coerceAtLeast(Duration.ZERO)
        val now = timeSource.markNow()
        val previous = seenSoloResumes
        val since = pausedAt
        seenSoloResumes = soloResumes
        pausedAt = now
        if (previous == null || since == null) {
            pendingSystemicAttempt = attempt
            return false
        }
        val delta = (soloResumes - previous).coerceAtLeast(0L)
        if (delta == 0L) {
            pendingSystemicAttempt = maxOf(pendingSystemicAttempt, attempt)
            return false
        }
        val elapsed = since.elapsedNow().coerceAtLeast(Duration.ZERO)
        val pauseTime = (elapsed - attempt).coerceAtLeast(Duration.ZERO)
        val cap = shareStep * delta.coerceAtMost(MAX_SOLO_DELTA).toInt()
        used += pendingSystemicAttempt + attempt + minOf(pauseTime, cap)
        pendingSystemicAttempt = Duration.ZERO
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

/**
 * Warns at subscription registration when [retry] allows more than one attempt but its first backoff already reaches
 * [RetryPolicy.maxInPlace], so an operator notices before a failing entry parks on its first failure (#10337).
 */
internal fun warnShortInPlaceBudget(subscription: Subscription, retry: RetryPolicy) {
    if (retry.maxAttempts > 1 && retry.maxInPlace.isFinite() && retry.initialBackoff >= retry.maxInPlace) {
        logger.warn {
            "Subscription ${subscription.name} has retry.initialBackoff (${retry.initialBackoff}) >= " +
                "retry.maxInPlace (${retry.maxInPlace}) with maxAttempts=${retry.maxAttempts}: a failing entry will " +
                "park after its first failure; raise wow.subscriptions.[${subscription.context}.${subscription.name}]" +
                ".retry.max-in-place-duration (or wow.subscription.retry.max-in-place-duration) or set it to 0."
        }
    }
}

private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
