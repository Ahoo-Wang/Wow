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
import me.ahoo.wow.runtime.source.ForeignTopicRecordException
import me.ahoo.wow.runtime.source.TopicIncarnationException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.transport.SourceGapException
import me.ahoo.wow.spi.transport.TransportUnavailableException
import java.util.TreeSet
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * How [retryForever] logs each failed attempt. The default ([EachFailure]) logs every failure as before;
 * subscription reads pass a [ReadOutages.Reader] so an outage across many partitions logs once when it starts, once
 * at `ERROR` when `error-after-attempts` is spent, at `DEBUG` between, and once at `INFO` on recovery (#11255).
 */
internal interface RetryLog {
    /** Records that [action] failed with [failure] on [attempt] of [maxAttempts], retrying in [backoff]. */
    fun failed(action: () -> String, failure: Exception, attempt: Int, maxAttempts: Int, backoff: Duration)
}

/**
 * Groups failing partition reads of one [SubscriptionRuntime] run into outages so a store or broker outage across
 * dozens of partitions emits one `WARN` as it starts, one `ERROR` once any reader spends `error-after-attempts`
 * (naming the partitions failing then), `DEBUG` in between, and one `INFO` with duration and affected partitions once
 * the last failing reader recovers (or `DEBUG` without claiming recovery if the last failing reader leaves by stop or
 * hand-off).
 *
 * [StorageUnavailableException], [StorageTimeoutException], and [TransportUnavailableException] share one source-wide
 * outage key, so flipping between unavailability and timeout does not re-emit `WARN`/`ERROR` lines. Every other
 * failure is keyed by `(partition, failure class)` so one partition's own defect (a gap, epoch regression, or foreign
 * record) is never hidden behind another partition's outage.
 */
internal class ReadOutages(
    private val group: () -> String,
    private val nanos: () -> Long = System::nanoTime,
) {
    constructor(group: String, nanos: () -> Long = System::nanoTime) : this({ group }, nanos)

    @Volatile
    private var active = false

    private val outages = HashMap<OutageKey, Outage>()

    /** Opens a reader tracker for [partition]. Call [Reader.close] when the reader's coroutine ends. */
    fun reader(partition: Int): Reader = Reader(partition)

    /**
     * Ends outages whose failing readers have all been reading quietly without error for [ReadFailures.READS_ON].
     * Called from [CheckpointFlush]'s tick; a single volatile check while no outage is open.
     */
    fun settle(now: Long = nanos()) {
        if (!active) {
            return
        }
        val recovered = ArrayList<EndedOutage>()
        synchronized(this) {
            val iterator = outages.values.iterator()
            while (iterator.hasNext()) {
                val outage = iterator.next()
                outage.readers.removeIf { reader ->
                    if (reader.failures.clearIfOver(now)) {
                        reader.detach()
                        true
                    } else {
                        false
                    }
                }
                if (outage.readers.isEmpty()) {
                    iterator.remove()
                    recovered += outage.ended(now)
                }
            }
            active = outages.isNotEmpty()
        }
        recovered.forEach { logRecovered(it) }
    }

    /** Per-reader state attached to one partition's read loop or restart. */
    inner class Reader internal constructor(val partition: Int) : RetryLog {
        /** What `subscriptions` health and `wow.subscription.failing.partitions` read; unchanged semantics. */
        val failures = ReadFailures()

        @Volatile
        private var activeOutage: Outage? = null

        private var attempts = 0

        /** A read attempt begins now: starts the quiet-partition recovery clock if this reader is failing. */
        fun began(now: Long = nanos()) {
            if (activeOutage == null) {
                return
            }
            failures.began(now)
        }

        override fun failed(
            action: () -> String,
            failure: Exception,
            attempt: Int,
            maxAttempts: Int,
            backoff: Duration,
        ) {
            val now = nanos()
            val key = outageKey(partition, failure)
            val transition = synchronized(this@ReadOutages) {
                recordFailure(key, failure, maxAttempts, now)
            }
            transition.settledPrevious?.let { logRecovered(it) }
            transition.abandonedPrevious?.let { logEndedWithoutRecovery(it) }
            logFailure(action, failure, backoff, transition.outcome)
        }

        /** The read succeeded: clears failure state and logs recovery once the last failing reader of the outage does. */
        fun succeeded(now: Long = nanos()) {
            if (activeOutage == null) {
                return
            }
            val ended = synchronized(this@ReadOutages) { leaveOutage(now) }
            ended?.let { logRecovered(it) }
        }

        /** The reader stopped or handed off its partition: clears state without claiming recovery. */
        fun close(now: Long = nanos()) {
            if (activeOutage == null) {
                return
            }
            val ended = synchronized(this@ReadOutages) { leaveOutage(now) }
            ended?.let { logEndedWithoutRecovery(it) }
        }

        internal fun detach() {
            activeOutage = null
            attempts = 0
        }

        private fun recordFailure(
            key: OutageKey,
            failure: Exception,
            maxAttempts: Int,
            now: Long,
        ): FailureTransition {
            var settledPrevious: EndedOutage? = null
            var abandonedPrevious: EndedOutage? = null
            val previous = activeOutage
            if (previous != null) {
                if (failures.clearIfOver(now)) {
                    settledPrevious = removeFromOutage(previous, now)
                    detach()
                } else if (previous.key != key) {
                    abandonedPrevious = removeFromOutage(previous, now)
                    detach()
                }
            }
            failures.failed(failure, now)
            attempts++
            val outage = outages.getOrPut(key) { Outage(key, now) }
            val isFirst = outage.readers.isEmpty()
            outage.readers += this
            outage.partitions += partition
            activeOutage = outage
            active = true
            val outcome = when {
                !outage.escalated && attempts >= maxAttempts -> {
                    outage.escalated = true
                    FailureLog.Escalate(attempts, maxAttempts, outage.failingPartitions())
                }
                isFirst -> FailureLog.Started(attempts)
                else -> FailureLog.Repeat(attempts)
            }
            return FailureTransition(outcome, settledPrevious, abandonedPrevious)
        }

        private fun leaveOutage(now: Long): EndedOutage? {
            failures.succeeded()
            val previous = activeOutage ?: return null
            detach()
            return removeFromOutage(previous, now)
        }

        private fun removeFromOutage(outage: Outage, now: Long): EndedOutage? {
            outage.readers.remove(this)
            val ended = if (outage.readers.isEmpty()) {
                outages.remove(outage.key)
                outage.ended(now)
            } else {
                null
            }
            active = outages.isNotEmpty()
            return ended
        }
    }

    private fun logFailure(
        action: () -> String,
        failure: Exception,
        backoff: Duration,
        outcome: FailureLog,
    ) {
        val detail = operatorDetail(failure)?.let { " $it" }.orEmpty()
        when (outcome) {
            is FailureLog.Started -> logger.warn(failure.redacted()) {
                "Failed to ${action()} in group ${group()} (attempt ${outcome.attempts}); " +
                    "retrying in $backoff.$detail"
            }
            is FailureLog.Escalate -> logger.error(failure.redacted()) {
                "Failed to ${action()} in group ${group()} ${outcome.attempts} times, spending its " +
                    "${outcome.maxAttempts} attempts (failing partitions: ${outcome.failingPartitions}); " +
                    "still retrying, every $backoff.$detail"
            }
            is FailureLog.Repeat -> logger.debug(failure.redacted()) {
                "Failed to ${action()} in group ${group()} (attempt ${outcome.attempts}); retrying in $backoff."
            }
        }
    }

    private fun logRecovered(ended: EndedOutage) = logger.info {
        "Reads of group ${group()} recovered for partitions ${ended.partitions} after ${ended.duration}."
    }

    private fun logEndedWithoutRecovery(ended: EndedOutage) = logger.debug {
        "Read outage of group ${group()} ended without recovery for partitions ${ended.partitions} " +
            "after ${ended.duration}."
    }

    private sealed interface OutageKey {
        data object SourceUnavailable : OutageKey

        data class PartitionDefect(val partition: Int, val failure: String) : OutageKey
    }

    private class Outage(val key: OutageKey, val startedAt: Long) {
        val readers = LinkedHashSet<Reader>()
        val partitions = TreeSet<Int>()
        var escalated = false

        fun failingPartitions(): List<Int> = readers.mapTo(TreeSet()) { it.partition }.toList()

        fun ended(now: Long): EndedOutage =
            EndedOutage((now - startedAt).coerceAtLeast(0L).nanoseconds, partitions.toList())
    }

    private class EndedOutage(val duration: Duration, val partitions: List<Int>)

    private class FailureTransition(
        val outcome: FailureLog,
        val settledPrevious: EndedOutage?,
        val abandonedPrevious: EndedOutage?,
    )

    private sealed interface FailureLog {
        class Started(val attempts: Int) : FailureLog

        class Escalate(val attempts: Int, val maxAttempts: Int, val failingPartitions: List<Int>) : FailureLog

        class Repeat(val attempts: Int) : FailureLog
    }

    private companion object {
        fun outageKey(partition: Int, failure: Exception): OutageKey = when (failure) {
            is StorageUnavailableException,
            is StorageTimeoutException,
            is TransportUnavailableException,
            -> OutageKey.SourceUnavailable
            else -> OutageKey.PartitionDefect(partition, failure.javaClass.name)
        }

        /**
         * Wow-owned operator diagnostic text that carries only topic, partition, offset/sequence, epoch, group, or
         * subscription names (never domain payload or driver messages), preserved because `redacted()` strips messages
         * while `operate/kafka.md` tells operators to act on these lines.
         */
        fun operatorDetail(failure: Exception): String? = when (failure) {
            is SourceGapException,
            is LeaderEpochRegressionException,
            is ForeignTopicRecordException,
            is TopicIncarnationException,
            -> failure.message
            else -> null
        }
    }
}

private val logger = KotlinLogging.logger {}
