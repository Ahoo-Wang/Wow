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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.ParkedAggregate
import java.util.PriorityQueue

/**
 * The aggregates a [SubscriptionWorker] holds back in its partition, and the operator's action running on each:
 *
 * - **parked** from an ordinal ([EntrySource.ordinalOf]): its entries from there on are skipped until the parking is
 *   resolved;
 * - **retrying**: a retry handles the parked entries in the aggregate's lane, and its new entries queue behind it,
 *   each holding its window slot: the watermark stops at the first of them until the retry ends, so a slow retry stalls
 *   the partition once `maxInFlight` entries wait behind it, as a slow live entry does ([DEFAULT_HANDLER_TIMEOUT],
 *   #9782);
 * - **skipping**: a skip resolves the ledger entry; the entries the parking skips stay skipped meanwhile, and a retry
 *   asked for meanwhile starts nothing, so what the skip discards is never handled.
 *
 * A retry and a skip of one aggregate exclude each other: whichever claims it first runs, the other is refused. Once a
 * retry resolves the aggregate, a later copy of an entry it handled ([retried]) is skipped.
 *
 * A parked aggregate keeps the ledger entry the worker last knew for its parking (its start's read, its own park or a
 * retry's repark), so the worker can replay the parking once its ledger entry is gone ([heldBack]). One that held back
 * an entry is due at the next [heldBack], and again every [RECHECK] of them while it stays parked: a parking resolved
 * behind the worker after its last check is read again within that bound, though no further entry comes.
 *
 * Not thread-safe: the worker calls it under its monitor, and nothing in it suspends.
 */
internal class ParkStates(
    parked: Map<AggregateRef, ParkedAggregate>,
    ordinalOf: (ParkedAggregate) -> Long,
    watermark: Long = 0L,
    /**
     * Told of each aggregate whose parking is resolved here, with that parking's failure time when this worker resolved
     * it in the ledger (null when unknown), under the worker's monitor ([ResolutionMarks]).
     */
    private val resolvedHere: (AggregateRef, Long?) -> Unit = { _, _ -> },
) {
    private val states = HashMap<AggregateRef, State>(parked.mapValues { State.Parked(ordinalOf(it.value), it.value) })

    /**
     * Per aggregate that held back an entry while parked, the [heldBack] call from which it is due: the next one after
     * it holds back an entry, then every [RECHECK] while it stays parked. Dropped once it is no longer parked.
     */
    private val held = HashMap<AggregateRef, Long>()

    /** How many times [heldBack] was called. */
    private var checks = 0L

    /** The worker's watermark: every entry at or below it is complete. */
    private var watermark: Long = watermark

    /** Per aggregate, the ordinal of the last entry a retry handled and the sequence past which no copy can arrive. */
    private val retriedThrough = HashMap<AggregateRef, Retried>()

    /** Entries of [retriedThrough] ordered by their sequence, dropped as [advanceWatermark] passes each (#8426). */
    private val retriedExpiries = PriorityQueue<Retried>(compareBy(Retried::sequence))

    /** Number of aggregates currently tracked in [retriedThrough]; internal for tests (#8426). */
    internal val retriedCount: Int get() = retriedThrough.size

    /** Whether [ref]'s entry at [ordinal] is held back: its aggregate is parked at or before it. Marked if it is. */
    fun holds(ref: AggregateRef, ordinal: Long): Boolean {
        if (states.isEmpty()) return false
        val from = states[ref]?.fromOrdinal ?: return false
        return (ordinal >= from).also { if (it) held[ref] = checks }
    }

    /**
     * Whether [ref]'s entry at [ordinal], already popped from its lane, is held back: its aggregate is parked or
     * skipping from [ordinal] or earlier ([holds]), or a retry of a parking at or before [ordinal] is queued ahead of
     * it in the lane (#8231).
     */
    fun holdsInLane(ref: AggregateRef, ordinal: Long): Boolean {
        if (states.isEmpty()) return false
        if (holds(ref, ordinal)) return true
        val from = (states[ref] as? State.Retrying)?.heldInLaneFrom ?: return false
        return ordinal >= from
    }

    /**
     * The aggregates still parked (no retry or skip of theirs running) that are due ([held]), each with the entry of
     * its parking and the state read; each is due again [RECHECK] calls later. One retried or skipped meanwhile keeps its
     * turn, and one no longer held back at all is dropped.
     */
    fun heldBack(): List<Held> {
        checks++
        val due = ArrayList<Held>()
        val marks = held.entries.iterator()
        while (marks.hasNext()) {
            val mark = marks.next()
            when (val state = states[mark.key]) {
                null -> marks.remove()
                is State.Parked -> if (mark.value < checks) {
                    due += Held(mark.key, state.entry, state)
                    mark.setValue(checks + RECHECK - 1)
                }
                else -> Unit
            }
        }
        return due
    }

    /** [ref], when it is parked here: the entry of its parking and the state it is in now, as [heldBack] gives them. */
    fun heldOf(ref: AggregateRef): Held? = (states[ref] as? State.Parked)?.let { Held(ref, it.entry, it) }

    /** [ref], held back while parked, is due at the next [heldBack] again: its check could not read the ledger. */
    fun dueAgain(ref: AggregateRef) {
        held.computeIfPresent(ref) { _, _ -> checks }
    }

    /** Marks [held]'s aggregate retrying, with the replay's [result], only while its state is still the one read. */
    fun replaying(held: Held, result: CompletableDeferred<RetryOutcome>): Boolean {
        val current = states[held.ref]
        if (current !== held.state) return false
        states[held.ref] = State.Retrying(result, current.fromOrdinal, held.entry.failedAt)
        return true
    }

    /** Clears [held]'s aggregate, only while its state is still the one read. */
    fun cleared(held: Held): Boolean = states.remove(held.ref, held.state).also { if (it) resolvedHere(held.ref, null) }

    /**
     * Whether [ref]'s entry at [ordinal], arriving, is a copy of what a retry already handled: a resolved retry, or an
     * active retry waiting for the checkpoint past it (#8967).
     */
    fun retriedCopy(ref: AggregateRef, ordinal: Long): Boolean {
        if (states.isEmpty() && retriedThrough.isEmpty()) return false
        return when (val state = states[ref]) {
            null -> retriedThrough[ref]?.let { ordinal <= it.ordinal } ?: false
            is State.Retrying -> {
                val from = state.handledFrom
                val through = state.handledThrough
                from != null && through != null && ordinal in from..through
            }
            else -> false
        }
    }

    /**
     * Records that [ref]'s active retry has handled entries in [fromOrdinal]..[throughOrdinal] (#8967): live admission
     * skips copies in that range immediately so the watermark can pass them while the retry waits for the checkpoint.
     */
    fun retriedInRun(ref: AggregateRef, fromOrdinal: Long, throughOrdinal: Long) {
        val state = states[ref] as? State.Retrying ?: return
        state.handledFrom = state.handledFrom?.let { minOf(it, fromOrdinal) } ?: fromOrdinal
        state.handledThrough = state.handledThrough?.let { maxOf(it, throughOrdinal) } ?: throughOrdinal
    }

    /**
     * Whether [ref]'s entry at [ordinal], in its lane, is a copy of what a retry handled. Entries arrive in a lane in
     * ordinal order, so once a later one does, every entry after it is newer than what the retry read.
     */
    fun retriedCopyInLane(ref: AggregateRef, ordinal: Long): Boolean {
        if (retriedThrough.isEmpty()) return false
        val retried = retriedThrough[ref] ?: return false
        if (ordinal <= retried.ordinal) {
            return true
        }
        retriedThrough.remove(ref)
        return false
    }

    /**
     * Parks [ref] from [ordinal] by [entry], or from the earlier ordinal it is parked from. A retry running settles
     * the aggregate's state when it ends, so it is left to it. A skip running resolves in the aggregate's lane after
     * the failure that parks it here: the parking is kept for its end, which resolves it too, or, when the skip names
     * another parking ([ParkedSkipRun]), leaves the aggregate parked by it.
     */
    fun park(ref: AggregateRef, ordinal: Long, entry: ParkedAggregate) {
        when (val state = states[ref]) {
            is State.Retrying -> if (state.heldInLaneFrom == null || ordinal < state.heldInLaneFrom) {
                states[ref] = State.Retrying(
                    state.result,
                    ordinal,
                    state.failedAt,
                    state.joinable,
                    state.handledFrom,
                    state.handledThrough,
                )
            }
            is State.Skipping -> if (state.parked == null || ordinal < state.parked.fromOrdinal) {
                states[ref] = State.Skipping(State.Parked(ordinal, entry))
            }
            is State.Parked -> if (ordinal < state.fromOrdinal) states[ref] = State.Parked(ordinal, entry)
            null -> states[ref] = State.Parked(ordinal, entry)
        }
    }

    /**
     * The result of the operator's action running on [ref] that a retry asked for now answers with: the retry running
     * (unless it is a replay that has already failed and is persisting a new parking while [hasLedgerEntry] is true,
     * #8119, or it retries a different parking than [failedAt], #8996 — returning [RetryOutcome.PARKED] when
     * [hasLedgerEntry] is true because the named parking still stands, and [RetryOutcome.STALE] when no ledger entry
     * stands), or [RetryOutcome.PARKED] while a skip runs, since the skip discards what is parked. Null when neither
     * runs.
     */
    fun running(
        ref: AggregateRef,
        hasLedgerEntry: Boolean = false,
        failedAt: Long? = null,
    ): Deferred<RetryOutcome>? = when (val state = states[ref]) {
        is State.Retrying -> when {
            !state.joinable && hasLedgerEntry -> null
            failedAt != null && state.failedAt != null && state.failedAt != failedAt ->
                if (hasLedgerEntry) PARKED else STALE
            else -> state.result
        }
        is State.Skipping -> PARKED
        else -> null
    }

    /** The active retry's result of [ref], or null when no retry of it is running. */
    fun retryingResult(ref: AggregateRef): Deferred<RetryOutcome>? = (states[ref] as? State.Retrying)?.result

    /**
     * Marks [ref]'s active replay as no longer joinable once its new parking is visible in the ledger (#8119):
     * a retry arriving after the ledger write starts its own run instead of awaiting the failed replay.
     */
    fun stopping(ref: AggregateRef) {
        (states[ref] as State.Retrying).joinable = false
    }

    /**
     * Marks [ref] retrying, with the retry's [result]: from now on its new entries queue behind the retry, while
     * [fromOrdinal] (or any earlier ordinal already held) still holds back a live item already popped from its lane.
     */
    fun retrying(
        ref: AggregateRef,
        result: CompletableDeferred<RetryOutcome>,
        fromOrdinal: Long? = null,
        failedAt: Long? = null,
    ) {
        val current = states[ref]?.fromOrdinal
        val heldFrom = when {
            current != null && fromOrdinal != null -> minOf(current, fromOrdinal)
            else -> current ?: fromOrdinal
        }
        states[ref] = State.Retrying(result, heldFrom, failedAt)
    }

    /** [ref]'s retry answering [result] failed or stopped: it is parked again, by [entry], from [ordinal]. */
    fun parkedAgain(
        ref: AggregateRef,
        result: CompletableDeferred<RetryOutcome>,
        ordinal: Long,
        entry: ParkedAggregate,
    ) {
        if ((states[ref] as? State.Retrying)?.result === result) {
            states[ref] = State.Parked(ordinal, entry)
        }
    }

    /**
     * [ref]'s retry handled its entries up to [last] through partition sequence [throughSequence]: later copies of
     * those are skipped until [advanceWatermark] reaches [throughSequence] or a newer entry arrives in its lane (#8426).
     */
    fun retried(ref: AggregateRef, last: Long, throughSequence: Long) {
        if (throughSequence <= watermark) {
            return
        }
        val entry = Retried(ref, last, throughSequence)
        retriedThrough[ref] = entry
        retriedExpiries.add(entry)
    }

    /**
     * Records the worker's new [watermark] and drops every [retriedThrough] entry at or below it: every entry at or
     * below the watermark is already complete, so no copy of those retried entries can arrive (#8426).
     */
    fun advanceWatermark(watermark: Long) {
        this.watermark = watermark
        while (retriedExpiries.isNotEmpty() && retriedExpiries.peek().sequence <= watermark) {
            val head = retriedExpiries.poll()
            if (retriedThrough[head.ref] === head) {
                retriedThrough.remove(head.ref)
            }
        }
    }

    /**
     * [ref] is no longer parked: the ledger has no entry of it, or its retry resolved it, the parking of [failedAt] when
     * known.
     */
    fun resolved(ref: AggregateRef, failedAt: Long? = null) {
        states.remove(ref)
        resolvedHere(ref, failedAt)
    }

    /**
     * Claims [ref] for a skip, in the same step as checking that no retry or other skip of it runs; false when one does.
     * [skipped] ends the skip.
     */
    fun skipping(ref: AggregateRef): Boolean = when (val state = states[ref]) {
        is State.Retrying, is State.Skipping -> false
        else -> {
            states[ref] = State.Skipping(state as State.Parked?)
            true
        }
    }

    /**
     * Ends the skip of [ref] ([skipping]): the aggregate is no longer parked when its ledger entry was [resolved], and
     * is parked as it was when the ledger write failed. Only one skip of it runs at a time, so the skip is this one.
     */
    fun skipped(ref: AggregateRef, resolved: Boolean, failedAt: Long? = null) {
        val parked = (states[ref] as? State.Skipping ?: return).parked
        if (resolved || parked == null) {
            states.remove(ref)
            resolvedHere(ref, failedAt)
        } else {
            states[ref] = parked
        }
    }

    private class Retried(val ref: AggregateRef, val ordinal: Long, val sequence: Long)

    private sealed interface State {
        /** The ordinal the aggregate's entries are skipped from, null when none is. */
        val fromOrdinal: Long?

        class Parked(override val fromOrdinal: Long, val entry: ParkedAggregate) : State

        /**
         * A retry queued or running: [fromOrdinal] is null so newly admitted entries queue behind the retry rather than
         * being skipped, while [heldInLaneFrom] preserves the parked ordinal so a live item already popped from the
         * lane before the retry was queued is still held back and cannot overtake it (#8231).
         */
        class Retrying(
            val result: CompletableDeferred<RetryOutcome>,
            val heldInLaneFrom: Long?,
            val failedAt: Long? = null,
            var joinable: Boolean = true,
            var handledFrom: Long? = null,
            var handledThrough: Long? = null,
        ) : State {
            override val fromOrdinal: Long? get() = null
        }

        /** A skip resolves the ledger entry: the entries [parked] skips stay skipped until it is resolved. */
        class Skipping(val parked: Parked?) : State {
            override val fromOrdinal: Long? get() = parked?.fromOrdinal
        }
    }

    /** A parked aggregate [heldBack] read: [ref], the [entry] of its parking, and the [state] it was in then. */
    class Held(val ref: AggregateRef, val entry: ParkedAggregate, internal val state: Any)

    internal companion object {
        /**
         * Every how many [heldBack] calls a parked aggregate that held back an entry is checked again: 30 scans, 5
         * minutes at the default scan interval. One ledger read per such aggregate per [RECHECK] scans.
         */
        const val RECHECK: Long = 30

        /**
         * A retry's answer while a skip runs or while a retry of an older parking runs alongside a newer standing
         * ledger entry: nothing is handled. Completed when made, and by nobody after.
         */
        private val PARKED: Deferred<RetryOutcome> = CompletableDeferred(RetryOutcome.PARKED)

        /**
         * A fenced retry's answer when no ledger entry stands while a retry of another parking runs. Completed when
         * made, and by nobody after.
         */
        private val STALE: Deferred<RetryOutcome> = CompletableDeferred(RetryOutcome.STALE)
    }
}
