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
import kotlin.time.Duration.Companion.minutes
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
 * (naming the partitions failing then, with a bounded follow-up `ERROR` if newly failing partitions expand the
 * escalated outage), `DEBUG` in between, and one `INFO` with duration and recovered partitions once the last failing
 * reader leaves (or `DEBUG` without claiming recovery if none recovered).
 *
 * [StorageUnavailableException], [StorageTimeoutException], and [TransportUnavailableException] share one source-wide
 * outage key, so flipping between unavailability and timeout does not re-emit `WARN`/`ERROR` lines. Every other
 * failure is keyed by `(partition, role, failure class)` so one partition's or catch-up subscription's own defect (a
 * gap, epoch regression, or foreign record) is never hidden behind another's outage.
 */
internal class ReadOutages(
    private val group: () -> String,
    private val nanos: () -> Long = System::nanoTime,
) {
    constructor(group: String, nanos: () -> Long = System::nanoTime) : this({ group }, nanos)

    @Volatile
    private var active = false

    private val outages = HashMap<OutageKey, Outage>()

    /** Opens a reader tracker for [partition] and [role]. Call [Reader.close] when the reader's coroutine ends. */
    fun reader(partition: Int, role: String = "tail"): Reader = Reader(partition, role)

    /**
     * Ends outages whose failing tail readers ([Reader.beganTail]) have been reading quietly without error for
     * [ReadFailures.READS_ON]. Called from [CheckpointFlush]'s tick; a single volatile check while no outage is open.
     */
    fun settle() {
        if (!active) {
            return
        }
        val now = nanos()
        val ended = ArrayList<EndedOutage>()
        synchronized(this) {
            val iterator = outages.values.iterator()
            while (iterator.hasNext()) {
                val outage = iterator.next()
                outage.readers.removeIf { reader ->
                    if (reader.settleIfOver(now)) {
                        outage.recordRecovered(reader.partition)
                        true
                    } else {
                        false
                    }
                }
                if (outage.readers.isEmpty()) {
                    iterator.remove()
                    ended += outage.ended(now)
                }
            }
            active = outages.isNotEmpty()
        }
        ended.forEach(::logEnded)
    }

    /** Per-reader state attached to one partition's read loop or restart. */
    inner class Reader internal constructor(val partition: Int, private val role: String) : RetryLog {
        /** What `subscriptions` health and `wow.subscription.failing.partitions` read; unchanged semantics. */
        val failures = ReadFailures()

        @Volatile
        private var activeOutage: Outage? = null

        /** Whether this reader is in a quiet `source.tail` read that [settle] may clear after [ReadFailures.READS_ON]. */
        private var settleable = false

        /** Consecutive failures since last success, close, or settled quiet tail read (preserved across key switches). */
        private var attempts = 0

        /** Outage keys already announced at `WARN` or `ERROR` by this reader since last recovery/close. */
        private val announcedKeys = HashSet<OutageKey>()

        /** Outage keys already escalated at `ERROR` by this reader since last recovery/close. */
        private val escalatedKeys = HashSet<OutageKey>()

        /** A non-tail attempt begins (e.g. permit wait or instant search): updates [failures] without enabling [settle]. */
        fun began() {
            if (activeOutage == null) {
                return
            }
            val now = nanos()
            synchronized(this@ReadOutages) {
                if (activeOutage != null) {
                    failures.began(now)
                }
            }
        }

        /** A `source.tail` attempt begins: updates [failures] and allows [settle] to recover a quiet partition. */
        fun beganTail() {
            if (activeOutage == null) {
                return
            }
            val now = nanos()
            synchronized(this@ReadOutages) {
                if (activeOutage != null) {
                    settleable = true
                    failures.began(now)
                }
            }
        }

        override fun failed(
            action: () -> String,
            failure: Exception,
            attempt: Int,
            maxAttempts: Int,
            backoff: Duration,
        ) {
            val now = nanos()
            val key = outageKey(partition, role, failure)
            val transition = synchronized(this@ReadOutages) {
                recordFailure(key, failure, maxAttempts, now)
            }
            transition.endedPrevious?.let(::logEnded)
            logFailure(action, failure, backoff, transition.outcome)
        }

        /** The read succeeded: clears failure state and logs recovery once the last failing reader leaves the outage. */
        fun succeeded() {
            if (activeOutage == null) {
                return
            }
            val now = nanos()
            val ended = synchronized(this@ReadOutages) { leaveOutage(recovered = true, now = now) }
            ended?.let(::logEnded)
        }

        /** The reader stopped or handed off its partition: clears state without marking this partition recovered. */
        fun close() {
            if (activeOutage == null) {
                return
            }
            val now = nanos()
            val ended = synchronized(this@ReadOutages) { leaveOutage(recovered = false, now = now) }
            ended?.let(::logEnded)
        }

        internal fun settleIfOver(now: Long): Boolean {
            if (!settleable || !failures.clearIfOver(now)) {
                return false
            }
            reset()
            return true
        }

        private fun reset() {
            activeOutage = null
            settleable = false
            attempts = 0
            announcedKeys.clear()
            escalatedKeys.clear()
        }

        private fun recordFailure(
            key: OutageKey,
            failure: Exception,
            maxAttempts: Int,
            now: Long,
        ): FailureTransition {
            var endedPrevious: EndedOutage? = null
            val previous = activeOutage
            if (previous != null) {
                if (settleable && failures.clearIfOver(now)) {
                    endedPrevious = removeFromOutage(previous, recovered = true, now = now)
                    reset()
                } else if (previous.key != key) {
                    endedPrevious = removeFromOutage(previous, recovered = false, now = now)
                    activeOutage = null
                }
            }
            settleable = false
            failures.failed(failure, now)
            attempts++
            val outage = outages.getOrPut(key) { Outage(key, now) }
            outage.recordFailing(partition)
            outage.readers += this
            activeOutage = outage
            active = true
            val outcome = when {
                attempts >= maxAttempts && key !in escalatedKeys && outage.shouldEscalate(now, partition) -> {
                    outage.announced = true
                    announcedKeys += key
                    escalatedKeys += key
                    val failing = outage.markEscalated(now)
                    FailureLog.Escalate(attempts, maxAttempts, failing)
                }
                !outage.announced && announcedKeys.add(key) -> {
                    outage.announced = true
                    FailureLog.Started(attempts)
                }
                else -> FailureLog.Repeat(attempts)
            }
            return FailureTransition(outcome, endedPrevious)
        }

        private fun leaveOutage(recovered: Boolean, now: Long): EndedOutage? {
            failures.succeeded()
            val previous = activeOutage ?: return null
            reset()
            return removeFromOutage(previous, recovered, now)
        }

        private fun removeFromOutage(outage: Outage, recovered: Boolean, now: Long): EndedOutage? {
            outage.readers.remove(this)
            if (recovered) {
                outage.recordRecovered(partition)
            } else {
                outage.recordAbandoned(partition)
            }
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
                "Failed to ${action()} in group ${group()} (attempt ${outcome.attempts}); " +
                    "retrying in $backoff.$detail"
            }
        }
    }

    private fun logEnded(ended: EndedOutage) {
        if (ended.recovered.isNotEmpty()) {
            val left = if (ended.abandoned.isEmpty()) {
                ""
            } else {
                " (partitions ${ended.abandoned} left without recovery)"
            }
            logger.info {
                "Reads of group ${group()} recovered for partitions ${ended.recovered} after ${ended.duration}$left."
            }
        } else {
            logger.debug {
                "Read outage of group ${group()} ended without recovery for partitions ${ended.abandoned} " +
                    "after ${ended.duration}."
            }
        }
    }

    private sealed interface OutageKey {
        data object SourceUnavailable : OutageKey

        data class PartitionDefect(val partition: Int, val role: String, val failure: String) : OutageKey
    }

    private class Outage(val key: OutageKey, val startedAt: Long) {
        val readers = LinkedHashSet<Reader>()
        var announced = false
        private val recovered = TreeSet<Int>()
        private val abandoned = TreeSet<Int>()
        private var escalatedPartitions: Set<Int> = emptySet()
        private var escalatedAt: Long = 0L

        fun recordFailing(partition: Int) {
            recovered -= partition
            abandoned -= partition
        }

        fun recordRecovered(partition: Int) {
            recovered += partition
            abandoned -= partition
            if (readers.none { it.partition == partition }) {
                escalatedPartitions = escalatedPartitions - partition
            }
        }

        fun recordAbandoned(partition: Int) {
            if (partition !in recovered) {
                abandoned += partition
            }
        }

        fun failingPartitions(): List<Int> = readers.mapTo(TreeSet()) { it.partition }.toList()

        fun shouldEscalate(now: Long, partition: Int): Boolean {
            if (escalatedPartitions.isEmpty()) {
                return true
            }
            if (partition in escalatedPartitions) {
                return false
            }
            val currentSize = readers.mapTo(HashSet()) { it.partition }.size
            return currentSize >= escalatedPartitions.size * 2 ||
                now - escalatedAt >= ESCALATION_REPEAT_INTERVAL.inWholeNanoseconds
        }

        fun markEscalated(now: Long): List<Int> {
            val failing = failingPartitions()
            escalatedPartitions = failing.toSet()
            escalatedAt = now
            return failing
        }

        fun ended(now: Long): EndedOutage = EndedOutage(
            duration = (now - startedAt).coerceAtLeast(0L).nanoseconds,
            recovered = recovered.toList(),
            abandoned = abandoned.toList(),
        )
    }

    private class EndedOutage(
        val duration: Duration,
        val recovered: List<Int>,
        val abandoned: List<Int>,
    )

    private class FailureTransition(
        val outcome: FailureLog,
        val endedPrevious: EndedOutage?,
    )

    private sealed interface FailureLog {
        class Started(val attempts: Int) : FailureLog

        class Escalate(val attempts: Int, val maxAttempts: Int, val failingPartitions: List<Int>) : FailureLog

        class Repeat(val attempts: Int) : FailureLog
    }

    companion object {
        /** Minimum interval before an escalated outage repeats `ERROR` for newly failing partitions without doubling. */
        val ESCALATION_REPEAT_INTERVAL: Duration = 5.minutes

        private fun outageKey(partition: Int, role: String, failure: Exception): OutageKey = when (failure) {
            is StorageUnavailableException,
            is StorageTimeoutException,
            is TransportUnavailableException,
            -> OutageKey.SourceUnavailable
            else -> OutageKey.PartitionDefect(partition, role, failure.javaClass.name)
        }

        /**
         * Wow-owned operator diagnostic text that carries only topic, partition, offset/sequence, epoch, group, or
         * subscription names (never domain payload or driver messages), preserved because `redacted()` strips messages
         * while `operate/kafka.md` tells operators to act on these lines.
         */
        private fun operatorDetail(failure: Exception): String? = when (failure) {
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
