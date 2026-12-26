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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A partition [subscription] cannot read, though its node runs it: each read of it has failed for [failingFor], the last
 * with a [failure] of that class, whose message may carry data and is in the log. It stands where it is until a read
 * succeeds ([ReadFailures]); a check that only the operator can end says how, its [remedy], which names no data.
 */
internal data class FailingPartition(
    val subscription: String,
    val partition: Int,
    val failingFor: Duration,
    val failure: String,
    val remedy: String? = null,
)

/**
 * Whether the reads one reader makes of its partition fail ([retryForever]), since when and with what: told by the
 * reader alone, read from any thread.
 *
 * A read succeeds once an entry it handed over was taken. One that waits for the next entry looks the same whether the
 * partition is quiet or its broker is gone, so it counts as succeeded too once it has gone on for [READS_ON]: longer
 * than a client waits for a broker that does not answer before it fails the read (Kafka's `default.api.timeout.ms`, a
 * minute), so a read that will fail so is never taken for one that succeeded.
 */
internal class ReadFailures {
    /** The reads failing since [since] ([System.nanoTime]), the last with [failure]; read again since [again], if so. */
    private class Failing(val since: Long, val failure: String, val again: Long? = null) {
        fun over(now: Long): Boolean = again != null && now - again >= READS_ON.inWholeNanoseconds
    }

    @Volatile
    private var failing: Failing? = null

    /** A read begins, [now]. */
    fun began(now: Long = System.nanoTime()) {
        failing?.let { failing = Failing(it.since, it.failure, now) }
    }

    /** The read failed with [cause], [now]. */
    fun failed(cause: Exception, now: Long = System.nanoTime()) {
        val since = failing?.takeUnless { it.over(now) }?.since ?: now
        failing = Failing(since, cause.javaClass.name)
    }

    /** The read gave what it was to give. */
    fun succeeded() {
        if (failing != null) {
            failing = null
        }
    }

    /** Clears and returns true when the failing read has gone on without error for [READS_ON] by [now]. */
    fun clearIfOver(now: Long = System.nanoTime()): Boolean {
        val current = failing ?: return false
        if (!current.over(now)) {
            return false
        }
        failing = null
        return true
    }

    /** What [subscription] cannot read of [partition] at [now]; null while its reads do not fail. */
    fun of(subscription: String, partition: Int, now: Long): FailingPartition? =
        failing?.takeUnless { it.over(now) }
            ?.let { FailingPartition(subscription, partition, (now - it.since).nanoseconds, it.failure) }

    companion object {
        /** How long a read goes on without an entry before it counts as one that succeeded. */
        val READS_ON: Duration = 2.minutes
    }
}
