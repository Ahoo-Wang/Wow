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
 * - **retrying**: a retry handles the parked entries in the aggregate's lane. While it runs from a standing ledger
 *   entry ([holding]), its new entries from the parked one on are skipped and held as a parked aggregate's are, so the
 *   watermark and the partition's other aggregates go on (#9782); the ledger entry, which the retry resolves only at
 *   its end, still parks them. The retry reads on past them before it ends ([readsOn]); its aggregate's entries
 *   arriving before it runs, or after its last read, queue behind it. A retry that fails or stops leaves them parked
 *   by the ledger entry, from which the next retry reads them again;
 * - **skipping**: a skip resolves the ledger entry; the entries the parking skips stay skipped meanwhile, and a retry
 *   asked for meanwhile starts nothing, so what the skip discards is never handled.
 *
 * A retry and a skip of one aggregate exclude each other: whichever claims it first runs, the other is refused. Once a
 * retry resolves the aggregate, a later copy of an entry it handled ([retried]) is skipped: any entry at or below the
 * last one, since a retry starts only once everything of the aggregate before it is handled (#10759).
 *
 * A parked aggregate keeps the ledger entry the worker last knew for its parking (its start's read, its own park or a
 * retry's repark), so the worker can put the parking back once its ledger entry is gone, and replay it ([putBack]). One
 * that held back an entry is due at the next [heldBack], and again every [RECHECK] of them while it stays parked: a
 * parking resolved behind the worker after its last check is read again within that bound, though no further entry
 * comes.
 *
 * Not thread-safe: the worker calls it under its monitor, and nothing in it suspends.
 */
internal class ParkStates(
    parked: Map<AggregateRef, ParkedAggregate>,
    ordinalOf: (ParkedAggregate) -> Long,
    watermark: Long = 0L,
    /**
     * Told of each aggregate whose parking is resolved here, with that parking as this worker resolved it in the ledger
     * (null when unknown), under the worker's monitor ([ResolutionMarks]).
     */
    private val resolvedHere: (AggregateRef, ParkedAggregate?) -> Unit = { _, _ -> },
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

    /**
     * Whether [ref]'s entry at [ordinal] is held back: its aggregate is parked at or before it, or retried from a ledger
     * entry at or before it. Marked if it is.
     */
    fun holds(ref: AggregateRef, ordinal: Long): Boolean {
        if (states.isEmpty()) return false
        val state = states[ref] ?: return false
        val from = state.fromOrdinal ?: return false
        if (ordinal < from) return false
        held[ref] = checks
        if (state is State.Retrying) state.heldThrough = maxOf(state.heldThrough ?: ordinal, ordinal)
        return true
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

    /** [ref]'s parking here, or the one the retry or the skip that runs on it was queued from; null when there is none. */
    fun parkingOf(ref: AggregateRef): Held? = states[ref]?.parked?.let { Held(ref, it.entry, it) }

    /**
     * What holds [ref]'s new entries back now: its parking here ([heldOf]), or the one a retry runs from ([holding]).
     * Null when neither does: it is not parked, a skip runs, or a retry waits for its turn or ends.
     */
    fun holderOf(ref: AggregateRef): Held? = heldOf(ref)
        ?: (states[ref] as? State.Retrying)?.let { state ->
            state.from.takeIf { state.holdFrom != null }?.let { Held(ref, it(), state) }
        }

    /** Whether [ref] is parked here, or a retry or a skip of it runs. */
    fun tracks(ref: AggregateRef): Boolean = ref in states

    /** [ref], held back while parked, is due at the next [heldBack] again: the ledger failed its check. */
    fun dueAgain(ref: AggregateRef) {
        held.computeIfPresent(ref) { _, _ -> checks }
    }

    /**
     * Whether [holder] still is what holds its aggregate back, so that its parking, gone from the ledger, may be put
     * back there. A retry that runs from it goes on from the parking [put] answers, once that is stored ([putBackOf]).
     */
    fun puttingBack(holder: Held, put: Deferred<ParkedAggregate?>): Boolean {
        if (holderOf(holder.ref)?.state !== holder.state) return false
        (holder.state as? State.Retrying)?.putBack = put
        return true
    }

    /** [holder]'s parking was put back, as [entry]: due at the next [heldBack], to be replayed, unless a retry runs. */
    fun putBack(holder: Held, entry: ParkedAggregate) {
        val state = states[holder.ref] as? State.Parked ?: return
        if (state !== holder.state) return
        states[holder.ref] = State.Parked(state.fromOrdinal, entry, putBack = true)
        held[holder.ref] = checks
    }

    /** What put the parking of [ref]'s retry answering [result] back last ([puttingBack]); null when nothing did. */
    fun putBackOf(ref: AggregateRef, result: CompletableDeferred<RetryOutcome>): Deferred<ParkedAggregate?>? =
        (states[ref] as? State.Retrying)?.takeIf { it.result === result }?.putBack

    /**
     * The ledger parks [parking]'s aggregate, as it answered a write asked since [parking] was read ([parkingOf]): a skip
     * that had gone unanswered by then took nothing, whatever runs on the parking by now.
     */
    fun stands(parking: Held) {
        val skip = (parking.state as State.Parked).skip ?: return
        val state = states[parking.ref] ?: return
        val parked = state.parked?.takeIf { it.skip === skip } ?: return
        val stands = State.Parked(parked.fromOrdinal, parked.entry, parked.putBack)
        when (state) {
            is State.Parked -> states[parking.ref] = stands
            is State.Retrying -> state.parked = stands
            is State.Skipping -> states[parking.ref] = State.Skipping(stands)
        }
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
            is State.Retrying -> if (state.heldInLaneFrom.let { it == null || ordinal < it }) {
                state.heldInLaneFrom = ordinal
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
     * (unless it is a replay that has already failed and is persisting where it is parked now while [hasLedgerEntry] is
     * true, #8119, or it retries a different parking than [failedAt], #8996 — returning [RetryOutcome.PARKED] when
     * [hasLedgerEntry] is true because the named parking still stands, and [RetryOutcome.STALE] when no ledger entry
     * stands), or [RetryOutcome.PARKED] while a skip runs, since the skip discards what is parked. Null when neither
     * runs.
     */
    fun running(
        ref: AggregateRef,
        hasLedgerEntry: Boolean = false,
        parkingId: String? = null,
    ): Deferred<RetryOutcome>? = when (val state = states[ref]) {
        is State.Retrying -> when {
            !state.joinable && hasLedgerEntry -> null
            parkingId != null && state.parkingId != null && state.parkingId != parkingId ->
                if (hasLedgerEntry) PARKED else STALE
            else -> state.result
        }
        is State.Skipping -> PARKED
        else -> null
    }

    /** The active retry's result of [ref], or null when no retry of it is running. */
    fun retryingResult(ref: AggregateRef): Deferred<RetryOutcome>? = (states[ref] as? State.Retrying)?.result

    /**
     * Marks [ref]'s active replay, which failed, as no longer joinable (#8119): a retry asked for from now on starts its
     * own run instead of awaiting the failed replay.
     */
    fun stopping(ref: AggregateRef) {
        (states[ref] as State.Retrying).joinable = false
    }

    /**
     * Marks [ref] retrying, with the retry's [result]: from now on its new entries queue behind the retry until it runs
     * ([holding]), while [fromOrdinal] (or any earlier ordinal already held) still holds back a live item already
     * popped from its lane.
     */
    fun retrying(
        ref: AggregateRef,
        result: CompletableDeferred<RetryOutcome>,
        fromOrdinal: Long? = null,
        parkingId: String? = null,
    ) {
        val before = states[ref]
        val current = before?.fromOrdinal
        val heldFrom = when {
            current != null && fromOrdinal != null -> minOf(current, fromOrdinal)
            else -> current ?: fromOrdinal
        }
        states[ref] = State.Retrying(result, heldFrom, before as? State.Parked, parkingId)
    }

    /**
     * [ref]'s retry answering [result] runs while a ledger entry parks the aggregate from [fromOrdinal] or earlier: its
     * new entries from [fromOrdinal] on are held, as a parked aggregate's are, until it reads on to them ([readsOn]).
     * [from] is the parking it runs from, as it stands when asked.
     */
    fun holding(
        ref: AggregateRef,
        result: CompletableDeferred<RetryOutcome>,
        fromOrdinal: Long,
        from: () -> ParkedAggregate,
    ) {
        val state = states[ref] as? State.Retrying ?: return
        if (state.result !== result) return
        state.holdFrom = fromOrdinal
        state.from = from
    }

    /**
     * Whether [ref]'s retry answering [result], having handled its aggregate's entries through the ordinal [handled],
     * reads on: it held an entry past them (#9782). Otherwise it holds no more of them, and the entries arriving until
     * it ends queue behind it.
     */
    fun readsOn(ref: AggregateRef, result: CompletableDeferred<RetryOutcome>, handled: Long?): Boolean {
        val state = states[ref] as? State.Retrying ?: return false
        if (state.result !== result) return false
        val held = state.heldThrough
        if (held != null && (handled == null || held > handled)) return true
        state.holdFrom = null
        return false
    }

    /**
     * [ref]'s retry answering [result] failed or stopped: it is parked again, by [entry], from [ordinal]. When the retry
     * ended before it changed anything of the parking it was queued from, that one goes on as it is by now
     * ([unchanged]): put back and not replayed yet, or a skip of it not answered yet (#10877).
     */
    fun parkedAgain(
        ref: AggregateRef,
        result: CompletableDeferred<RetryOutcome>,
        ordinal: Long,
        entry: ParkedAggregate,
        unchanged: Boolean = false,
    ) {
        val state = states[ref] as? State.Retrying ?: return
        if (state.result !== result) return
        val parked = state.parked?.takeIf { unchanged && it.entry.parkingId == entry.parkingId }
        states[ref] = State.Parked(ordinal, entry, parked?.putBack == true, parked?.skip)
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

    /** [ref] is no longer parked: the ledger has no entry of it, or its retry resolved it, [parking] when known. */
    fun resolved(ref: AggregateRef, parking: ParkedAggregate? = null) {
        states.remove(ref)
        resolvedHere(ref, parking)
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
     * is parked as it was when it was not. A ledger write that threw may have been applied all the same (#10877):
     * [unanswered] is then the sequence of the last entry taken, and whoever finds the ledger's entry gone ends the skip
     * as the one that took it off ([Held.skippedThrough]). Only one skip of it runs at a time, so the skip is this one.
     */
    fun skipped(ref: AggregateRef, resolved: Boolean, parking: ParkedAggregate? = null, unanswered: Long? = null) {
        val parked = (states[ref] as? State.Skipping ?: return).parked
        when {
            resolved || parked == null -> {
                states.remove(ref)
                resolvedHere(ref, parking)
            }
            unanswered == null && parked.skip == null -> states[ref] = parked
            else -> {
                val skip = unanswered?.let(::UnansweredSkip)
                states[ref] = State.Parked(parked.fromOrdinal, parked.entry, parked.putBack, skip)
            }
        }
    }

    private class Retried(val ref: AggregateRef, val ordinal: Long, val sequence: Long)

    /** One skip that went unanswered, [through] the sequence of the last entry taken by then ([skipped]). */
    private class UnansweredSkip(val through: Long)

    private sealed interface State {
        /** The ordinal the aggregate's entries are skipped from, null when none is. */
        val fromOrdinal: Long?

        /** The aggregate's parking here, which a retry or a skip was queued from; null when there was none. */
        val parked: Parked?

        /**
         * Parked by [entry]; [putBack] by this worker, which found the ledger's gone, and not replayed yet. [skip] once
         * one of it went unanswered, until the ledger answers that the parking stands ([ParkStates.stands]).
         */
        class Parked(
            override val fromOrdinal: Long,
            val entry: ParkedAggregate,
            val putBack: Boolean = false,
            val skip: UnansweredSkip? = null,
        ) : State {
            override val parked: Parked get() = this
        }

        /**
         * A retry queued or running. While it runs from a ledger entry ([from]), [holdFrom] is that entry's ordinal:
         * newly admitted entries from there on are skipped and held, the highest of them [heldThrough], until the retry
         * has read on to them (#9782); then it is null, so newly admitted entries queue behind the retry rather than
         * being skipped. [heldInLaneFrom] preserves the parked ordinal so a live item already popped from the lane
         * before the retry was queued is still held back and cannot overtake it (#8231). [putBack] when that ledger
         * entry went meanwhile and was parked again ([puttingBack]).
         */
        class Retrying(
            val result: CompletableDeferred<RetryOutcome>,
            var heldInLaneFrom: Long?,
            override var parked: Parked?,
            val parkingId: String? = null,
            var joinable: Boolean = true,
            var handledFrom: Long? = null,
            var handledThrough: Long? = null,
            var holdFrom: Long? = null,
            var from: (() -> ParkedAggregate)? = null,
            var putBack: Deferred<ParkedAggregate?>? = null,
        ) : State {
            /** The highest ordinal held from [holdFrom], null while none is. */
            var heldThrough: Long? = null

            override val fromOrdinal: Long? get() = holdFrom
        }

        /** A skip resolves the ledger entry: the entries [parked] skips stay skipped until it is resolved. */
        class Skipping(override val parked: Parked?) : State {
            override val fromOrdinal: Long? get() = parked?.fromOrdinal
        }
    }

    /** A parked aggregate [heldBack] read: [ref], the [entry] of its parking, and the [state] it was in then. */
    class Held(val ref: AggregateRef, val entry: ParkedAggregate, internal val state: Any) {
        /** Whether this worker put the parking back, and has not replayed it yet ([ParkStates.putBack]). */
        val putBack: Boolean get() = (state as? State.Parked)?.putBack == true

        /**
         * When a skip of the parking was asked and not answered, the sequence of the last entry taken by then: should
         * the ledger's entry be gone, that skip took it off, and discards what was taken through here (#10877).
         */
        val skippedThrough: Long? get() = (state as? State.Parked)?.skip?.through
    }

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
