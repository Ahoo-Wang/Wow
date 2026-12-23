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

package me.ahoo.wow.runtime.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.runtime.Stripes
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The shared states of one bounded context, shared by every state consumer of it: the
 * snapshot subscription, the subscriptions of annotated processors, and later the sinks. Each of them is a named
 * [readers] entry with the aggregate types it reads.
 *
 * - **Recording**: the executor [record]s the state after each commit of an aggregate type some reader reads, while
 *   the aggregate's lane still holds it; a reader that had to rebuild a state ([SharedStateReader]) [put]s it here too,
 *   so the other readers, and its own next entry of the aggregate, start from it.
 * - **Expecting**: the log hands a commit to this node's subscriptions as it commits,
 *   before the executor can record it. So the executor first [expect]s the state of the stream it is about to
 *   append, a pending view of the aggregate, and [record] then makes it a view; a reader handed the commit meanwhile
 *   gets the pending view ([get] by stream) only for that very append, the same command, request and commit time at
 *   the same version: the entry it holds proves that append committed. The lane [forget]s it whatever the outcome, so
 *   an append that did not commit (or whose outcome is unknown) leaves nothing behind. An aggregate has a pending
 *   view for each stream its lane is appending: one, or the streams of a batch.
 * - **Reading**: a view is used only for the exact version it was taken at ([get]), never taken away: every reader
 *   gets it. [floor] gives the latest one before a version, which a reader behind it evolves with the log's tail.
 * - **Eviction**: a reader [pass]es an aggregate's version once it is done with it. A view is evicted once every
 *   reader of its type passed a later version of its aggregate, so the latest view each reader handled stays as the
 *   base of its next entry; and in any case once it is older than [SharedStateOptions.ttl] or the views exceed
 *   [SharedStateOptions.capacity] or [SharedStateOptions.maxBytes], oldest first: a reader that runs elsewhere
 *   (another node owns the partition) or is parked never holds views for long. A view missing for any reason costs
 *   its reader a rebuild, never a wrong state. The bounds are kept by the writes, at each [put] on a view's stripe:
 *   a read takes the lock to look up and evicts nothing, so a view past its age is still read until the next put on
 *   its stripe evicts it. That is harmless: a view is the state at its version, whatever its age, and the age only
 *   bounds what a reader gone elsewhere leaves behind.
 * - **Rebuilding**: a reader's rebuild of a state from the snapshot store and the log runs one an aggregate at a time
 *   ([rebuild]): the readers that miss the same hot aggregate at once replay its log once, not once each, and then
 *   evolve the view the rebuild left. A rebuild that replays more than one page of the log ([VersionPages.SIZE]
 *   streams) runs under the [gate]; one of a page or less is one statement, as the executor's own load of a state on a
 *   cache miss, and runs at once. Each is told to the `observer` ([ObservedEvent.StateRebuilt]).
 */
@InternalWowApi
class SharedStates(
    private val codec: EventCodec,
    readers: Map<String, Set<AggregateType>>,
    private val options: SharedStateOptions = SharedStateOptions(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /**
     * How a rebuild that replays more than a page of the log runs: the node's gate, the query bulkhead of the log's
     * store, so the long replays of the subscriptions cannot take every connection the appends draw from;
     * [ReplayGate.OPEN] runs each at once.
     */
    val gate: ReplayGate = ReplayGate.OPEN,
    /** Told of each rebuild, whether the gate held it, and how it ended. */
    private val observer: Observer = Observer.NONE,
) {
    /** The readers, by name, with the aggregate types each reads. */
    val readers: Map<String, Set<AggregateType>> = readers.mapValues { it.value.toSet() }

    private val readersOf: Map<AggregateType, TypeReaders> = buildMap<AggregateType, MutableSet<String>> {
        this@SharedStates.readers.forEach { (reader, types) -> types.forEach { getOrPut(it) { linkedSetOf() } += reader } }
    }.mapValues { (_, names) -> TypeReaders(names) }

    /** The aggregate types whose views are recorded: those some reader reads. */
    val types: Set<AggregateType> get() = readersOf.keys

    private val monotonic: Boolean = timeSource === TimeSource.Monotonic
    private val ttlNanos: Long = options.ttl.inWholeNanoseconds

    /**
     * The bytes of the states held, two a character, across every stripe: [SharedStateOptions.maxBytes] bounds this
     * sum, not each stripe's share of it, so a stripe whose aggregates' states are large keeps as many views as the
     * whole allows ([SharedStateStripe.put]).
     */
    private val heldBytes = AtomicLong()

    /** The views evicted so far, by why ([Evictions]): a diagnostic, one add an eviction. */
    val evictions: Evictions = Evictions()

    /**
     * The views, striped by aggregate as [me.ahoo.wow.runtime.LruStateCache] is: each stripe holds its
     * share of [SharedStateOptions.capacity] under its own lock, so the executor's [record] and the consumers' [get] and
     * [pass] of different aggregates rarely take the same lock; age and capacity are then bounded per stripe, and the
     * bytes across them (`heldBytes`). A commit takes its aggregate's stripe several times (the executor's expectation
     * and record, each reader's read and pass), so the views are spread finer than the state cache's: shares of
     * `STRIPE_SHARE` views, up to `STRIPES` stripes, 64 stripes at the default capacity.
     */
    private val stripes: Array<SharedStateStripe> = Stripes.of(options.capacity, STRIPE_SHARE, STRIPES).let { count ->
        Array(count) { index ->
            SharedStateStripe(
                capacity = Stripes.share(options.capacity, count, index),
                options = options,
                timeSource = timeSource,
                monotonic = monotonic,
                ttlNanos = ttlNanos,
                heldBytes = heldBytes,
                evictions = evictions,
            )
        }
    }

    /** The number of views held. */
    val size: Int get() = stripes.sumOf { it.size }

    /** The bytes of the states held, two a character. */
    val bytes: Long get() = heldBytes.get()

    /**
     * Holds the state after [stream], which the executor is about to append, as the pending view of its aggregate,
     * when some reader reads [model]'s aggregate type: replaced by the aggregate's next one, made a view by [record],
     * dropped by [forget].
     */
    fun expect(model: AggregateModel<*>, stream: EventStreamRecord, state: CachedState) {
        if (model.type !in readersOf) {
            return
        }
        val view = SerializedState(
            stream.version,
            codec.stateText(state.state),
            stream.scope,
            state.deleted,
            state.schedules,
            state.first,
            stateEncodedByCodec = true,
            localEvents = stream.events,
            leftOut = state.leftOut,
        )
        Stripes.pick(stripes, stream.ref).expect(stream.ref, PendingState(stream, view))
    }

    /**
     * Records the state of [committed], when some reader reads [model]'s aggregate type: the pending view of its
     * stream, when one was [expect]ed, else the state serialized now. With [expectedOnly], a stream with no pending
     * view records nothing, and its readers read the store: a batch member's [CommandOutcome.Committed.state] is the
     * instance the members after it evolved further ([me.ahoo.wow.kernel.Kernel.executeBatch]), not its own.
     */
    fun record(model: AggregateModel<*>, committed: CommandOutcome.Committed, expectedOnly: Boolean = false) {
        recordCommitted(model, committed, expectedOnly)
    }

    /**
     * Same as [record], returning whether the aggregate's pending view for [committed] was cleared under the same lock
     * (so the caller's single-command cleanup can skip a redundant [forget] lock acquisition).
     */
    internal fun recordCommitted(
        model: AggregateModel<*>,
        committed: CommandOutcome.Committed,
        expectedOnly: Boolean = false,
    ): Boolean {
        val readers = readersOf[model.type] ?: return true
        val stream = committed.stream
        val stripe = Stripes.pick(stripes, stream.ref)
        if (stripe.commitPending(stream, readers)) {
            return true
        }
        if (expectedOnly) {
            return false
        }
        val view = SerializedState(
            stream.version,
            codec.stateText(committed.state),
            stream.scope,
            committed.deleted,
            committed.schedules,
            committed.first,
            stateEncodedByCodec = true,
            localEvents = stream.events,
            leftOut = committed.leftOut,
        )
        stripe.commit(stream.ref, view, readers)
        return true
    }

    /** Drops the pending view of [ref], if any: its lane is done with the command that [expect]ed it. */
    fun forget(ref: AggregateRef) {
        if (ref.type !in readersOf) {
            return
        }
        Stripes.pick(stripes, ref).forget(ref)
    }

    /**
     * Holds [view] of [ref], when some reader of its type may still read it: a view every reader already passed a later
     * version of is not kept, and one already held at its version is kept as it is.
     */
    fun put(ref: AggregateRef, view: SerializedState) {
        val readers = readersOf[ref.type] ?: return
        Stripes.pick(stripes, ref).put(ref, view, readers)
    }

    /** The view of [ref] taken at [version], or null when there is none at that version. */
    fun get(ref: AggregateRef, version: Int): SerializedState? = Stripes.pick(stripes, ref).get(ref, version)

    /**
     * The view after [stream], a committed stream a reader holds: the one taken at its version, else the pending
     * view [expect]ed for that very append, which then becomes a view the other readers get too; null without either.
     */
    fun get(stream: EventStreamRecord): SerializedState? =
        Stripes.pick(stripes, stream.ref).committed(stream, readersOf[stream.ref.type])

    /**
     * Looks up the committed view of [stream] and marks [reader] as having passed [stream]'s version under one hold of
     * the stripe lock, saving a second lock acquisition on the hot [SharedStateReader] path.
     */
    internal fun getAndPass(reader: String, stream: EventStreamRecord): SerializedState? {
        val readers = readersOf[stream.ref.type]
        val readerIndex = readers?.indexOf(reader) ?: -1
        return Stripes.pick(stripes, stream.ref).committedAndPass(stream, readers, readerIndex)
    }

    /** The latest view of [ref] before [version], or null when there is none. */
    fun floor(ref: AggregateRef, version: Int): SerializedState? = Stripes.pick(stripes, ref).floor(ref, version)

    /**
     * [reader] is done with [ref] up to [version]: the views every reader of the type passed a later version of are
     * evicted. A reader that reads none of the type passes nothing.
     */
    fun pass(reader: String, ref: AggregateRef, version: Int) {
        val readers = readersOf[ref.type] ?: return
        val readerIndex = readers.indexOf(reader)
        if (readerIndex < 0) {
            return
        }
        Stripes.pick(stripes, ref).pass(readerIndex, ref, version)
    }

    /** The rebuild of each aggregate that runs now ([rebuild]), done once it ends, however it ends. */
    private val rebuilding = ConcurrentHashMap<AggregateRef, CompletableDeferred<Unit>>()

    /** The number of rebuilds that run now: at most one an aggregate. */
    val rebuilds: Int get() = rebuilding.size

    /**
     * Runs [replay], a reader's rebuild of [ref]'s state that reads [streams] streams of its log, and returns what it
     * gives, unless another reader's rebuild of [ref] runs already: then it waits for that one to end, however it ends, and returns null, so
     * the caller looks again for the view that rebuild left, and rebuilds itself only without one. A rebuild that
     * fails, is cancelled or is refused by the gate ends like one that succeeds: one of the readers that waited
     * for it rebuilds next, and the others wait for that one; none fails with it.
     *
     * A wait is cancellable: a reader's own timeout, or the end of its lane, ends it, not the rebuild it waits for.
     *
     * A replay of more than one page ([VersionPages.SIZE] streams) runs under the [gate], which may make it wait for a
     * permit, or refuse it; one of a page or less runs at once.
     */
    suspend fun <T : Any> rebuild(ref: AggregateRef, streams: Int, replay: suspend () -> T): T? {
        val mine = CompletableDeferred<Unit>()
        rebuilding.putIfAbsent(ref, mine)?.let { running ->
            running.await()
            return null
        }
        try {
            if (streams <= VersionPages.SIZE) {
                observer.observed(
                    ObservedEvent.StateRebuilt(ref.type, gated = false, ObservedEvent.StateRebuilt.Outcome.RAN, 0),
                )
                return replay()
            }
            return gated(ref, replay)
        } finally {
            rebuilding.remove(ref, mine)
            mine.complete(Unit)
        }
    }

    /** Runs [replay] of [ref] under the [gate], told with how long it waited for a permit and whether it got one. */
    @Suppress("TooGenericExceptionCaught") // Whatever the gate refuses with is rethrown, once it is told.
    private suspend fun <T : Any> gated(ref: AggregateRef, replay: suspend () -> T): T {
        val asked = timeSource.markNow()
        var admitted = false
        try {
            return gate.replay(ref) {
                admitted = true
                observed(ref, ObservedEvent.StateRebuilt.Outcome.RAN, asked)
                replay()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: Exception) {
            if (!admitted) {
                observed(ref, ObservedEvent.StateRebuilt.Outcome.REFUSED, asked)
            }
            throw refused
        }
    }

    private fun observed(ref: AggregateRef, outcome: ObservedEvent.StateRebuilt.Outcome, asked: TimeMark) {
        observer.observed(ObservedEvent.StateRebuilt(ref.type, true, outcome, asked.elapsedNow().inWholeMilliseconds))
    }

    private companion object {
        /** The most stripes of the views. */
        const val STRIPES = 64

        /** The fewest views a stripe holds a share of. */
        const val STRIPE_SHARE = 64
    }

    /**
     * The views evicted, by why (#8687): over the [SharedStateOptions.capacity], over the [SharedStateOptions.maxBytes],
     * older than the [SharedStateOptions.ttl], and passed by every reader of their type (the usual end of a view). A
     * diagnostic the benchmark's pipeline line reads; cumulative.
     */
    @InternalWowApi
    class Evictions internal constructor() {
        internal val overCapacity = LongAdder()
        internal val overBytes = LongAdder()
        internal val overAge = LongAdder()
        internal val passedByAll = LongAdder()

        val capacity: Long get() = overCapacity.sum()
        val bytes: Long get() = overBytes.sum()
        val ttl: Long get() = overAge.sum()
        val passed: Long get() = passedByAll.sum()
    }
}
