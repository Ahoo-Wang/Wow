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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.VersionPages
import java.util.TreeMap

/**
 * The versions a worker saw last of the aggregates it saw most recently, on a source whose aggregates' entries come
 * at every version ([EntrySource.contiguous]: a state topic, whose transport sink publishes every commit). An entry
 * above the version after the last one seen of its aggregate is a gap: a record the source did not deliver, which
 * the worker parks the aggregate at ([VersionGapException]) rather than handle the entry past it.
 *
 * It counts every entry the worker admits, taken or passed over, so a record of an event a subscription does not take
 * is no gap for it. It remembers [REMEMBERED] aggregates in memory, the least recently seen forgotten first: an
 * aggregate it does not remember (first seen since the worker started, or forgotten) is not checked, and its entry's
 * version is where the next one is checked from.
 */
internal class VersionGaps {
    private val seen = recentlySeen<Int>()

    /**
     * Called under the worker's monitor, for each entry it admits in the source's order, an undecodable one aside:
     * records [version] of [ref], and returns the version missing before it, null when none is missing or none can be
     * told. A copy (at or below the last version seen) changes nothing; an entry its aggregate's park [held] back is
     * counted, the retry of the park checking what comes after it.
     */
    fun admit(ref: AggregateRef, version: Int, held: Boolean): Int? {
        val last = seen[ref]
        if (last != null && version <= last) {
            return null
        }
        seen[ref] = version
        return (last?.plus(1))?.takeIf { !held && version > it }
    }

    companion object {
        /**
         * Whether [parked] is parked at a version the source did not deliver: its reason is a [VersionGapException]'s,
         * which a reason names first by its class ([me.ahoo.wow.kernel.FailureReasons]), whatever an operator did to
         * the entry since. A retry that parks it again at a gap keeps it one; one that fails otherwise does not.
         */
        fun isGapPark(parked: ParkedAggregate): Boolean = parked.reason.startsWith(GAP_REASON)

        /**
         * Whether [parked] is parked at a version the log lost that was not owed, one of those an operator skipped: its
         * reason is a [LogHistoryGapException]'s that says so. A retry passes over that version once the log holds it
         * again, where any other version an aggregate is parked at is handled.
         */
        fun isSkippedHistoryPark(parked: ParkedAggregate): Boolean =
            parked.reason.startsWith(HISTORY_REASON) && LogHistoryGapException.NOT_OWED in parked.reason

        /** How a gap park's reason starts: the class name of [VersionGapException]. */
        private val GAP_REASON: String = VersionGapException::class.java.name

        /** How the reason of a park at a break in the log starts: the class name of [LogHistoryGapException]. */
        private val HISTORY_REASON: String = LogHistoryGapException::class.java.name
    }
}

/**
 * Where a retry's walk stopped: the failing [entry], null when the log ended before one it holds, its [failure] (a
 * [VersionGapException], a [LogHistoryGapException], or the handler's), and [position], the lowest source position
 * among the entries the walk did not handle.
 */
internal class RetryStopped(val entry: SourcedEntry?, val failure: Throwable, val position: Long?) {
    /** The version the aggregate is parked from again: the one a gap or a break in the log names, else [entry]'s. */
    val from: Int = when (failure) {
        is VersionGapException -> failure.missing
        is LogHistoryGapException -> failure.from
        else -> checkNotNull(entry) { "Only a break in the log stops a walk at no entry." }.stream.version
    }

    /** Whether it stopped at a version the source did not give, every entry before it handled: no handler failed. */
    val atGap: Boolean get() = failure is VersionGapException || failure is LogHistoryGapException

    /**
     * This stop, at an entry handled before the walk stopped at [gap]: in a topic, from [gap]'s position when that is
     * lower, since a later version may lie before this entry and is not handled yet.
     */
    fun notPast(gap: RetryStopped): RetryStopped =
        RetryStopped(entry, failure, listOfNotNull(position, gap.position).minOrNull())
}

/**
 * How a retry walks [parked]'s entries as a stream without materializing the aggregate's whole history:
 *
 * - On a non-contiguous source (the context's log, or a command or receipts topic), entries are handled as emitted,
 *   holding nothing beyond the backend's current page or broker poll batch, and stopping the flow on the first failure.
 *   The log ([EntrySource.holdsHistory]) gives every version once: the walk stops where one is missing or comes twice
 *   ([LogHistoryGapException]), and where the log ends before an entry it is known to hold ([endedBefore],
 *   [endedEarly]). So does an operator's retry, and one at a version an operator skipped: a skip says not to handle a
 *   version, never that the log may lose it. What was skipped only decides whether the version is still owed ([owes]).
 * - On a contiguous source (a state topic, [contiguous] true), in-order entries are handled as emitted with nothing
 *   buffered; entries ahead of the expected version are held in a reorder window of at most [windowSize]
 *   ([RETRY_WINDOW]) distinct versions of this aggregate (keeping the lowest-offset copy of any duplicate version), so
 *   a late record within the window runs before the later versions delivered ahead of it. Past the window, an
 *   automatic retry stops and parks at the missing version ([VersionGapException]), while an operator's retry
 *   ([acceptGaps]) logs and accepts the gap, drains the window and streams on. An undecodable record stops the scan as
 *   a barrier: the buffered entries before it drain first, then it is handled. One the retry [passes] over, an operator
 *   having skipped it, stops nothing: the scan goes on, its window as it was. Nothing tells which version it held, so
 *   one that is missing for good is a gap as any other.
 */
internal class RetryWalk(
    parked: ParkedAggregate,
    private val source: EntrySource,
    private val contiguous: Boolean,
    private val acceptGaps: Boolean,
    private val subscription: String,
    /** Whether the retry passes over an entry instead of handling it. */
    private val passes: (SourcedEntry) -> Boolean,
    /**
     * Whether a version the log's history breaks at is still to be handled once the log is whole again, asked with its
     * sequence, or, for one the log lost, the lowest it can have ([broken]).
     */
    private val owes: (Int, Long) -> Boolean,
    private val windowSize: Int = RETRY_WINDOW,
) {
    /** Whether a missing initial expected version before any entry is handled is a real gap (a gap park). */
    private val strictFirst: Boolean = contiguous && VersionGaps.isGapPark(parked)

    /** The version the walk starts at. No break in the log parks the aggregate below it: that was handled. */
    private val start: Int = parked.fromVersion

    /** The next version expected on a contiguous source, or in the log; past [Int.MAX_VALUE] once that one came. */
    private var expected: Long = start.toLong()

    /** [expected] as a version. */
    private val nextVersion: Int get() = versionOf(expected)

    /** The version after the last one the log gave in the read that runs, null before the first ([brokenAt]). */
    private var due: Long? = null

    /** Out-of-order versions ahead of [expected], keyed by version, keeping the earliest (lowest-offset) copy. */
    private val window = TreeMap<Int, SourcedEntry>()

    /** The highest ordinal handled by this walk so far, null before any entry is handled. */
    private var last: Long? = null

    /** The highest source sequence covered by this walk through [last], null before any entry is handled. */
    private var lastSequence: Long? = null

    /** The highest ordinal and source sequence covered by this walk, null before any entry is handled. */
    val retried: Retried?
        get() = last?.let { Retried(it, lastSequence!!) }

    internal class Retried(val ordinal: Long, val sequence: Long)

    /**
     * Streams [entries] through [handle], stopping on the first failure (or gap / undecodable barrier), returning
     * where it stopped or null when every entry was handled. External cancellation propagates untouched.
     */
    suspend fun run(entries: Flow<SourcedEntry>, handle: suspend (SourcedEntry) -> Throwable?): RetryStopped? =
        if (!contiguous) runDirect(entries, handle) else runContiguous(entries, handle)

    private suspend fun runDirect(
        entries: Flow<SourcedEntry>,
        handle: suspend (SourcedEntry) -> Throwable?,
    ): RetryStopped? {
        var stopped: RetryStopped? = null
        due = null
        entries.takeWhile { entry ->
            stopped = brokenAt(entry) ?: stepDirect(entry, handle)
            stopped == null
        }.collect()
        return stopped
    }

    /**
     * Where the log's history breaks at [entry]: a version before it is missing, or its own came already. Null when it
     * does not, or the source is not the log. The first read starts at the version the aggregate is parked from. A read
     * on starts at the last entry read, which comes again: its first entry is only held not to lie past what the walk
     * expects. Each later entry of a read follows the one before it.
     */
    private fun brokenAt(entry: SourcedEntry): RetryStopped? {
        if (!source.holdsHistory) return null
        val version = entry.stream.version.toLong()
        val next = due ?: if (last == null) expected else minOf(version, expected)
        if (version != next) return broken(next, entry)
        due = version + 1
        expected = maxOf(expected, version + 1)
        return null
    }

    /**
     * Where the log ended too early, asked once a read of it ended with nothing stopping the walk: before the version
     * the aggregate is parked from, before the entry its parking held back at the sequence [heldThrough] (0 for none),
     * or before the last version its parking covers, [coveredThrough] (0 for none). Null when it did not, or the source
     * is not the log. A log that ends inside what an operator skipped is not asked about: nothing it lost is owed.
     */
    fun endedBefore(heldThrough: Long, coveredThrough: Int = 0): RetryStopped? {
        if (!source.holdsHistory) return null
        val read = lastSequence
        return if (read == null || read < heldThrough || expected <= coveredThrough) endedEarly() else null
    }

    /** That the log ended before an entry it is known to hold: the walk stops at the next version it expects. */
    fun endedEarly(): RetryStopped = broken(expected, entry = null)

    /**
     * The log gave [entry], or ended (null), where the version [next] was due. A version that came twice is told by its
     * own sequence; one the log lost lies past the last entry read, as an aggregate's sequences rise with its versions.
     */
    private fun broken(next: Long, entry: SourcedEntry?): RetryStopped {
        val actual = entry?.stream?.version
        val from = versionOf(minOf(next, actual?.toLong() ?: next)).coerceAtLeast(start)
        val sequence = if (actual == from) entry.position.sequence else (lastSequence ?: 0L) + 1L
        return RetryStopped(
            entry,
            LogHistoryGapException(from, next, actual, owes(from, sequence)),
            entry?.let(source::sourcePosition),
        )
    }

    /** [next], a version that may lie past the last there is, as one: the last then. */
    private fun versionOf(next: Long): Int = next.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private suspend fun stepDirect(
        entry: SourcedEntry,
        handle: suspend (SourcedEntry) -> Throwable?,
    ): RetryStopped? {
        val ordinal = source.ordinalOf(entry)
        if (last != null && ordinal <= last!!) {
            return null
        }
        val failure = handle(entry)
        if (failure != null) {
            return RetryStopped(entry, failure, source.sourcePosition(entry))
        }
        recordHandled(ordinal, entry)
        return null
    }

    private suspend fun runContiguous(
        entries: Flow<SourcedEntry>,
        handle: suspend (SourcedEntry) -> Throwable?,
    ): RetryStopped? {
        var stopped: RetryStopped? = null
        var barrier: SourcedEntry? = null
        entries.takeWhile { entry ->
            when {
                !UndecodableMessage.isUndecodable(entry) -> stopped = stepContiguous(entry, handle)
                // Its version is a placeholder and its ordinal comes after every version's: neither moves the walk on.
                passes(entry) -> handle(entry)
                else -> barrier = entry
            }
            stopped == null && barrier == null
        }.collect()
        if (stopped != null) {
            return stopped
        }
        stopped = drainRemaining(barrier, handle)
        if (stopped != null) {
            return stopped
        }
        val undecodable = barrier ?: return null
        return handle(undecodable)?.let { RetryStopped(undecodable, it, source.sourcePosition(undecodable)) }
    }

    private suspend fun stepContiguous(
        entry: SourcedEntry,
        handle: suspend (SourcedEntry) -> Throwable?,
    ): RetryStopped? {
        val ordinal = source.ordinalOf(entry)
        if (last != null && ordinal <= last!!) {
            // A copy the topic holds twice, or a late version past an accepted gap.
            recordSequence(entry)
            return null
        }
        val version = entry.stream.version
        val target = nextVersion
        if (version == target) {
            return handleAndDrain(entry, handle)
        }
        if (version < target || window.containsKey(version)) {
            return null
        }
        if (window.size < windowSize) {
            window[version] = entry
            return null
        }
        return onWindowFull(entry, target, handle)
    }

    /**
     * Handles the arrival of [entry] when [window] already holds [windowSize] distinct versions ahead of [target]:
     * stops at a genuine gap on an automatic retry, accepts the gap on an operator's retry, or starts from the lowest
     * version present without a false gap when a normal handler-failure park's initial version never appeared.
     */
    private suspend fun onWindowFull(
        entry: SourcedEntry,
        target: Int,
        handle: suspend (SourcedEntry) -> Throwable?,
    ): RetryStopped? {
        if (missingIsGap() && !acceptGaps) {
            val first = if (entry.stream.version < window.firstKey()) entry else window.firstEntry().value
            return RetryStopped(first, VersionGapException(target), lowestPosition(entry))
        }
        window[entry.stream.version] = entry
        val first = window.pollFirstEntry().value
        if (missingIsGap()) {
            logAcceptedGap(target, first)
        }
        return handleAndDrain(first, handle)
    }

    private suspend fun drainRemaining(
        barrier: SourcedEntry?,
        handle: suspend (SourcedEntry) -> Throwable?,
    ): RetryStopped? {
        while (window.isNotEmpty()) {
            val first = window.firstEntry().value
            val target = nextVersion
            if (first.stream.version > target && missingIsGap()) {
                if (!acceptGaps) {
                    return RetryStopped(first, VersionGapException(target), lowestPosition(barrier))
                }
                logAcceptedGap(target, first)
            }
            window.remove(first.stream.version)
            handleEntry(first, handle, barrier)?.let { return it }
        }
        return null
    }

    private suspend fun handleAndDrain(
        entry: SourcedEntry,
        handle: suspend (SourcedEntry) -> Throwable?,
    ): RetryStopped? {
        handleEntry(entry, handle)?.let { return it }
        return drainContiguous(handle)
    }

    private suspend fun drainContiguous(handle: suspend (SourcedEntry) -> Throwable?): RetryStopped? {
        while (window.isNotEmpty() && window.firstKey() == nextVersion) {
            val next = window.pollFirstEntry().value
            handleEntry(next, handle)?.let { return it }
        }
        return null
    }

    private suspend fun handleEntry(
        entry: SourcedEntry,
        handle: suspend (SourcedEntry) -> Throwable?,
        extra: SourcedEntry? = null,
    ): RetryStopped? {
        val ordinal = source.ordinalOf(entry)
        if (last != null && ordinal <= last!!) {
            return null
        }
        val failure = handle(entry)
        if (failure != null) {
            return RetryStopped(entry, failure, lowestPosition(entry, extra))
        }
        recordHandled(ordinal, entry)
        expected = entry.stream.version + 1L
        return null
    }

    private fun recordHandled(ordinal: Long, entry: SourcedEntry) {
        last = ordinal
        recordSequence(entry)
    }

    private fun recordSequence(entry: SourcedEntry) {
        val sequence = entry.position.sequence
        lastSequence = lastSequence?.let { maxOf(it, sequence) } ?: sequence
    }

    /** Whether a missing [expected] version counts as a gap: always on a gap park, and after the first handled entry. */
    private fun missingIsGap(): Boolean = strictFirst || last != null

    /**
     * Lowest source position among the unhandled entries already read ([extra] and [window]); every unread record of
     * the partition has a higher offset than all records already read, so this is the global minimum to re-scan from.
     */
    private fun lowestPosition(vararg extra: SourcedEntry?): Long? {
        var min: Long? = null
        fun take(entry: SourcedEntry?) {
            val pos = entry?.let(source::sourcePosition) ?: return
            if (min == null || pos < min!!) {
                min = pos
            }
        }
        extra.forEach(::take)
        window.values.forEach(::take)
        return min
    }

    private fun logAcceptedGap(missing: Int, next: SourcedEntry) {
        logger.warn {
            "Subscription $subscription goes on past versions $missing to ${next.stream.version - 1} of " +
                "${next.stream.ref}, which the topic did not deliver: an operator's retry accepts the gap."
        }
    }
}

/**
 * The topic did not deliver [missing], an earlier version of the aggregate than the entry it met: the subscription
 * parks the aggregate at it. Waiting lets a late record resolve it in order at the next automatic retry; an
 * operator's retry accepts the gap and goes on from the next version present; a skip drops what was held behind it.
 */
internal class VersionGapException(val missing: Int) :
    IllegalStateException("An earlier version of the aggregate was not delivered by the topic: $CODE."),
    AggregateOwnFailure {
    companion object {
        /** What names the failure in its parked reason. */
        const val CODE: String = "wow.subscription.version-gap"
    }
}

/**
 * The log broke its own history as a retry read it: it gave the version [actual], or ended (null), where [expected] was
 * due. The aggregate is parked again at [from], and stays so until the log is whole again or an operator skips it.
 *
 * It is the walk's alone, apart from the kernel's [NonContiguousHistoryException]: a handler may fail with that one
 * about another aggregate, which parks its own at the entry it handled.
 *
 * Its message is made of versions alone, so its [reason] holds no value and does not go through `FailureReasons`, as
 * an [UnrecoverableException]'s does not. The reason also keeps whether [from] was still [owed] as the retry stopped,
 * which the parking has no field for ([VersionGaps.isSkippedHistoryPark]): what told it, the version the parking stood
 * at and those it covered, goes as the aggregate is parked again.
 */
internal class LogHistoryGapException(val from: Int, val expected: Long, val actual: Int?, val owed: Boolean) :
    IllegalStateException(
        "expected version $expected of the log, got ${actual ?: "none"}; version $from ${if (owed) OWED else NOT_OWED}",
    ),
    AggregateOwnFailure {
    /** What the parking records: the class name first, as every reason. */
    val reason: String get() = "${javaClass.name}: $message"

    companion object {
        /** Says that the retry handles the version once the log is whole. */
        const val OWED: String = "is still owed, and handled once the log is whole"

        /** Says that nothing but the version's loss parked the aggregate there. A stored reason is told by it. */
        const val NOT_OWED: String = "is not owed, and passed over where an operator skipped it"
    }
}

/** An access-ordered map of the [REMEMBERED] aggregates used most recently, the least recently used dropped first. */
internal fun <V> recentlySeen(): LinkedHashMap<AggregateRef, V> =
    object : LinkedHashMap<AggregateRef, V>(REMEMBERED, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AggregateRef, V>?): Boolean = size > REMEMBERED
    }

/** The worker's: an operator filters a subscription's lines by it. */
private val logger = KotlinLogging.logger(SubscriptionWorker::class.java.name)

/** How many aggregates a worker remembers the last version of: handled, of a source that repeats; seen, for gaps. */
internal const val REMEMBERED = 4_096

/** How many out-of-order versions of one aggregate a state-topic retry holds ahead of a missing version. */
internal const val RETRY_WINDOW: Int = VersionPages.SIZE
private const val LOAD_FACTOR = 0.75f
