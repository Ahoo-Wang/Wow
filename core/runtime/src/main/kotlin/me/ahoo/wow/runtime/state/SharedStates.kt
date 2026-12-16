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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FirstCommit
import me.ahoo.wow.runtime.Stripes
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The state of an aggregate after its stream [version]: its [state] as the kernel's codec
 * serialized it, the [scope] of the stream, whether it is [deleted] and its [schedules],
 * as the kernel committed them.
 * A view is serialized once and decoded afresh by each reader, so no reader sees another's changes nor the live
 * instance. This is the runtime's form, the text a snapshot stores; what a sink publishes is the `:spi`
 * [me.ahoo.wow.spi.state.PublishedState], a JSON tree with its schema's fingerprint, which
 * [me.ahoo.wow.runtime.sink.SinkSubscription] maps this one to.
 */
@InternalWowApi
class SerializedState(
    val version: Int,
    val state: String,
    val scope: Scope = Scope.NONE,
    val deleted: Boolean = false,
    val schedules: Map<String, ScheduleRule> = emptyMap(),
    /** What the aggregate's first stream recorded, when the kernel knew it. */
    val first: FirstCommit? = null,
    /** Whether [state] was produced in-process by this node's [EventCodec] for the model's current state class. */
    internal val stateEncodedByCodec: Boolean = false,
    /** The event records committed locally by this node for this version, when this view came from its executor. */
    private val localEvents: List<EventRecord>? = null,
) {
    init {
        require(version >= 1) { "A committed state has a version from 1." }
    }

    /** Whether [events] matches the exact event records this node's [EventCodec] encoded and committed locally. */
    internal fun hasLocalEvents(events: List<EventRecord>): Boolean {
        val local = localEvents ?: return false
        if (local === events) return true
        if (local.size != events.size) return false
        for (i in local.indices) {
            val a = local[i]
            val b = events[i]
            if (a === b) continue
            if (a.revision != b.revision || a.name != b.name || a.body != b.body) {
                return false
            }
        }
        return true
    }

    override fun toString(): String = "SerializedState(version=$version)"
}

/**
 * The bounds of a context's [SharedStates]: at most [capacity] views, holding at most [maxBytes] of serialized state
 * (a few aggregates with states of hundreds of kilobytes would otherwise take gigabytes within the
 * count), none older than [ttl]. The host configures them (`wow.shared-states.*`).
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class SharedStateOptions @InternalWowApi constructor(
    val capacity: Int = DEFAULT_CAPACITY,
    val ttl: Duration = DEFAULT_TTL,
    val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    init {
        require(capacity >= 1) { "The shared states hold at least one view." }
        require(ttl.isPositive()) { "A shared state is kept for a positive time." }
        require(maxBytes >= 1) { "The shared states hold at least one byte." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is SharedStateOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "SharedStateOptions(capacity=$capacity, ttl=$ttl, maxBytes=$maxBytes)"

    private fun valueFields(): List<Any?> = listOf(capacity, ttl, maxBytes)

    companion object {
        const val DEFAULT_CAPACITY: Int = 65_536
        val DEFAULT_TTL: Duration = 1.minutes

        /** 64 MiB of serialized state per context, strictly bounding memory across up to [DEFAULT_CAPACITY] views. */
        const val DEFAULT_MAX_BYTES: Long = 64L * 1024 * 1024
    }
}

/**
 * The shared states of one bounded context, shared by every state consumer of it: the
 * snapshot subscription, the subscriptions of annotated processors, and later the sinks. Each of them is a named
 * [readers] entry with the aggregate types it reads.
 *
 * - **Recording**: the executor [record]s the state after each commit of an aggregate type some reader reads, while
 *   the aggregate's lane still holds it; a reader that had to rebuild a state ([SharedStateReader]) [put]s it here too,
 *   so the other readers, and its own next entry of the aggregate, start from it.
 * - **Expecting**: the log hands a commit to this node's subscriptions as it commits,
 * before the executor can record it. So the executor first [expect]s the state of the stream it is about to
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
 *   cache miss, and runs at once. Each is told to the [observer] ([ObservedEvent.StateRebuilt]).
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
     * The views, striped by aggregate as [me.ahoo.wow.runtime.LruStateCache] is: each stripe holds its
     * share of [SharedStateOptions.capacity] under its own lock, so the executor's [record] and the consumers' [get] and
     * [pass] of different aggregates rarely take the same lock; age and capacity are then bounded per stripe, and the
     * bytes across them ([heldBytes]). A commit takes its aggregate's stripe several times (the executor's expectation
     * and record, each reader's read and pass), so the views are spread finer than the state cache's: shares of
     * [STRIPE_SHARE] views, up to [STRIPES] stripes, 64 stripes at the default capacity.
     */
    private val stripes: Array<Stripe> = Stripes.of(options.capacity, STRIPE_SHARE, STRIPES).let { count ->
        Array(count) { index ->
            Stripe(Stripes.share(options.capacity, count, index))
        }
    }

    /** The number of views held. */
    val size: Int get() = stripes.sumOf { it.size }

    /**
     * The bytes of the states held, two a character, across every stripe: [SharedStateOptions.maxBytes] bounds this
     * sum, not each stripe's share of it, so a stripe whose aggregates' states are large keeps as many views as the
     * whole allows ([Stripe.put]).
     */
    private val heldBytes = AtomicLong()

    /** The bytes of the states held, two a character. */
    val bytes: Long get() = heldBytes.get()

    /** The views evicted so far, by why ([Evictions]): a diagnostic, one add an eviction. */
    val evictions: Evictions = Evictions()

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
        )
        Stripes.pick(stripes, stream.ref).expect(stream.ref, Pending(stream, view))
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

    /**
     * One stripe of the views, under its own lock: at most [capacity] of them, and its views evicted while the views of
     * every stripe hold more than [SharedStateOptions.maxBytes] of states.
     */
    private inner class Stripe(private val capacity: Int) {
        private val lock = ReentrantLock()
        private val slots = HashMap<AggregateRef, Slot>()

        /** The pending view of each aggregate whose lane is appending ([expect]): not counted against the bounds. */
        private val expected = HashMap<AggregateRef, Pending>()

        @Volatile
        private var expectedCount = 0

        /** The pending view of [stream]'s very append, among those expected of its aggregate. */
        private fun pendingOf(stream: EventStreamRecord): Pending? {
            var pending = expected[stream.ref]
            while (pending != null && !pending.isOf(stream)) pending = pending.earlier
            return pending
        }

        /** Drops [ref]'s pending views up to [version]: committed. */
        private fun committedUpTo(ref: AggregateRef, version: Int) {
            var pending = expected[ref] ?: return
            if (pending.version <= version) {
                expected.remove(ref)
                expectedCount = expected.size
                return
            }
            while (true) {
                val earlier = pending.earlier ?: return
                if (earlier.version <= version) {
                    pending.earlier = null
                    return
                }
                pending = earlier
            }
        }

        /** Views at least one reader has not passed yet, in the order they were put: oldest first. */
        private val unpassed = EntryQueue(isPassedQueue = false)

        /**
         * Views every reader has already passed (kept as the latest base for each aggregate's next version), in the
         * order they became passed: evicted before [unpassed] under capacity or byte pressure so active readers do not
         * lose unconsumed views to already-consumed ones.
         */
        private val passed = EntryQueue(isPassedQueue = true)

        val size: Int get() = lock.withLock { unpassed.size + passed.size }

        fun put(ref: AggregateRef, view: SerializedState, readers: TypeReaders) {
            val nowNanos = if (monotonic) System.nanoTime() else 0L
            lock.withLock {
                putLocked(ref, view, readers, nowNanos)
            }
        }

        private fun putLocked(ref: AggregateRef, view: SerializedState, readers: TypeReaders, nowNanos: Long) {
            expire(nowNanos)
            val held = slots[ref]
            val minPassed = if (held != null) {
                if (held.contains(view.version)) {
                    return
                }
                held.minPassed().also {
                    if (it > view.version) {
                        return
                    }
                }
            } else {
                0
            }
            val slot = held ?: Slot(readers.count).also { slots[ref] = it }
            val entry = Entry(ref, view, nowNanos, if (monotonic) null else timeSource.markNow())
            slot.put(entry)
            if (minPassed == view.version) {
                passed.addLast(entry)
            } else {
                unpassed.addLast(entry)
            }
            heldBytes.addAndGet(entry.bytes)
            // The view just put stays, even alone over the bytes: its readers are about to read it. A stripe evicts its
            // own views alone, under its lock, so the sum may exceed the bound by at most each stripe's last view
            // until those stripes' next puts. Already-passed views are evicted before unpassed ones.
            while (totalViews() > capacity || heldBytes.get() > options.maxBytes && totalViews() > 1) {
                evictEldest(if (totalViews() > capacity) evictions.overCapacity else evictions.overBytes, entry)
            }
        }

        fun get(ref: AggregateRef, version: Int): SerializedState? = lock.withLock {
            slots[ref]?.get(version)?.view
        }

        fun expect(ref: AggregateRef, pending: Pending) = lock.withLock {
            // One expected again replaces it and those after it: they were decided on a state that did not commit.
            var earlier = expected[ref]
            while (earlier != null && earlier.version >= pending.version) earlier = earlier.earlier
            pending.earlier = earlier
            expected[ref] = pending
            expectedCount = expected.size
        }

        fun forget(ref: AggregateRef): Pending? {
            if (expectedCount == 0) {
                return null
            }
            return lock.withLock {
                expected.remove(ref)?.also { expectedCount = expected.size }
            }
        }

        /**
         * Promotes the pending view of [stream] and drops its pending chain under a single hold of the lock; returns
         * false if no pending view matched [stream].
         */
        fun commitPending(stream: EventStreamRecord, readers: TypeReaders): Boolean {
            if (expectedCount == 0) {
                return false
            }
            val nowNanos = if (monotonic) System.nanoTime() else 0L
            return lock.withLock {
                val view = pendingOf(stream)?.view ?: return false
                putLocked(stream.ref, view, readers, nowNanos)
                committedUpTo(stream.ref, view.version)
                true
            }
        }

        /**
         * Puts [view] of [ref] and drops the aggregate's pending view under one hold of the lock: a reader
         * between the two would find neither, and read the store.
         */
        fun commit(ref: AggregateRef, view: SerializedState, readers: TypeReaders) {
            val nowNanos = if (monotonic) System.nanoTime() else 0L
            lock.withLock {
                putLocked(ref, view, readers, nowNanos)
                committedUpTo(ref, view.version)
            }
        }

        /**
         * The view at [stream]'s version, else the pending view of that very append, made a view when some [readers]
         * read its type: both looked up under one hold of the lock, so a [commit] in between cannot hide the view.
         */
        fun committed(stream: EventStreamRecord, readers: TypeReaders?): SerializedState? {
            val nowNanos = if (monotonic) System.nanoTime() else 0L
            return lock.withLock {
                val ref = stream.ref
                slots[ref]?.get(stream.version)?.view ?: pendingOf(stream)?.view?.also { view ->
                    readers?.let { putLocked(ref, view, it, nowNanos) }
                }
            }
        }

        /**
         * Looks up [stream]'s view (promoting a pending view when needed) and marks [readerIndex] as passed at
         * [stream]'s version under one lock acquisition.
         */
        fun committedAndPass(stream: EventStreamRecord, readers: TypeReaders?, readerIndex: Int): SerializedState? {
            val nowNanos = if (monotonic) System.nanoTime() else 0L
            return lock.withLock {
                val ref = stream.ref
                val view = slots[ref]?.get(stream.version)?.view ?: pendingOf(stream)?.view?.also { pending ->
                    readers?.let { putLocked(ref, pending, it, nowNanos) }
                } ?: return null
                if (readers != null && readerIndex >= 0) {
                    passLocked(readerIndex, ref, stream.version)
                }
                view
            }
        }

        fun floor(ref: AggregateRef, version: Int): SerializedState? = lock.withLock {
            slots[ref]?.lower(version)?.view
        }

        fun pass(readerIndex: Int, ref: AggregateRef, version: Int) {
            lock.withLock {
                passLocked(readerIndex, ref, version)
            }
        }

        private fun passLocked(readerIndex: Int, ref: AggregateRef, version: Int) {
            val slot = slots[ref] ?: return
            slot.markPassed(readerIndex, version)
            val minPassed = slot.minPassed()
            if (minPassed == 0) {
                return
            }
            val evictedCount = slot.evictBefore(minPassed) { entry ->
                unlink(entry)
                heldBytes.addAndGet(-entry.bytes)
            }
            if (evictedCount > 0) {
                evictions.passedByAll.add(evictedCount.toLong())
            }
            slot.get(minPassed)?.let { entry ->
                if (entry.linked && !entry.inPassed) {
                    unpassed.remove(entry)
                    passed.addLast(entry)
                }
            }
            if (slot.isEmpty) {
                slots.remove(ref)
            }
        }

        private fun totalViews(): Int = unpassed.size + passed.size

        /** Called under the lock, from [putLocked] alone: evicts the views older than the maximum age, oldest first. */
        private fun expire(nowNanos: Long) {
            expireFrom(passed, nowNanos)
            expireFrom(unpassed, nowNanos)
        }

        private fun expireFrom(queue: EntryQueue, nowNanos: Long) {
            var first = queue.head
            while (first != null && isExpired(first, nowNanos)) {
                evictFrom(queue, evictions.overAge)
                first = queue.head
            }
        }

        private fun isExpired(entry: Entry, nowNanos: Long): Boolean = if (monotonic) {
            nowNanos - entry.recordedNanos > ttlNanos
        } else {
            checkNotNull(entry.recorded).elapsedNow() > options.ttl
        }

        /** Called under the lock: evicts an already-passed view first, never evicting [keep]. */
        private fun evictEldest(cause: LongAdder, keep: Entry) {
            val source = if (passed.size > 0 && passed.head !== keep) passed else unpassed
            evictFrom(source, cause)
        }

        /** Called under the lock. */
        private fun evictFrom(queue: EntryQueue, cause: LongAdder) {
            cause.increment()
            val entry = queue.pollFirst()
            heldBytes.addAndGet(-entry.bytes)
            val slot = slots[entry.ref] ?: return
            slot.remove(entry.version)
            if (slot.isEmpty) {
                slots.remove(entry.ref)
            }
        }

        private fun unlink(entry: Entry) {
            if (!entry.linked) {
                return
            }
            if (entry.inPassed) {
                passed.remove(entry)
            } else {
                unpassed.remove(entry)
            }
        }
    }

    private companion object {
        /** The most stripes of the views. */
        const val STRIPES = 64

        /** The fewest views a stripe holds a share of. */
        const val STRIPE_SHARE = 64
    }

    /** Fixed reader roster for one aggregate type, mapping each reader name to a dense primitive index. */
    private class TypeReaders(names: Set<String>) {
        val count: Int = names.size
        private val indexByName: Map<String, Int> = buildMap(names.size) {
            names.forEachIndexed { index, name -> put(name, index) }
        }

        fun indexOf(reader: String): Int = indexByName[reader] ?: -1
    }

    /** The [view] after [stream], expected before [stream] is appended. */
    private class Pending(private val stream: EventStreamRecord, val view: SerializedState) {
        val version: Int get() = stream.version

        /** The pending view of the aggregate's stream before this one, appended in the same batch. */
        var earlier: Pending? = null

        /** Whether [committed] is this very append: the same command, request and commit time at the same version. */
        fun isOf(committed: EventStreamRecord): Boolean =
            committed.version == stream.version &&
                committed.commandId == stream.commandId &&
                committed.requestId == stream.requestId &&
                committed.commitTime == stream.commitTime
    }

    private class Entry(
        val ref: AggregateRef,
        val view: SerializedState,
        val recordedNanos: Long,
        val recorded: TimeMark?,
    ) {
        val version: Int get() = view.version

        /** What the view's state takes in memory: two bytes a character. */
        val bytes: Long = view.state.length * 2L

        var prev: Entry? = null
        var next: Entry? = null
        var inPassed: Boolean = false
        var linked: Boolean = false
    }

    /** Intrusive FIFO queue of [Entry] nodes with O(1) append, unlink, and eldest poll without map or key allocations. */
    private class EntryQueue(private val isPassedQueue: Boolean) {
        var head: Entry? = null
            private set
        private var tail: Entry? = null
        var size: Int = 0
            private set

        fun addLast(entry: Entry) {
            val prevTail = tail
            entry.prev = prevTail
            entry.next = null
            entry.inPassed = isPassedQueue
            entry.linked = true
            if (prevTail == null) {
                head = entry
            } else {
                prevTail.next = entry
            }
            tail = entry
            size++
        }

        fun remove(entry: Entry) {
            val prev = entry.prev
            val next = entry.next
            if (prev == null) {
                head = next
            } else {
                prev.next = next
            }
            if (next == null) {
                tail = prev
            } else {
                next.prev = prev
            }
            entry.prev = null
            entry.next = null
            entry.linked = false
            size--
        }

        fun pollFirst(): Entry {
            val first = checkNotNull(head)
            remove(first)
            return first
        }
    }

    /**
     * The views of one aggregate by version, and the version each reader passed while it had some.
     * Holds a single view inline without allocating a [TreeMap]; promotes to a [TreeMap] only when multiple versions
     * of the same aggregate coexist in the cache.
     */
    private class Slot(readerCount: Int) {
        private var single: Entry? = null
        private var many: TreeMap<Int, Entry>? = null
        private val passed = IntArray(readerCount)

        val isEmpty: Boolean get() = single == null && many?.isEmpty() != false

        fun contains(version: Int): Boolean =
            single?.version == version || many?.containsKey(version) == true

        fun get(version: Int): Entry? {
            single?.let { return if (it.version == version) it else null }
            return many?.get(version)
        }

        fun put(entry: Entry) {
            val map = many
            if (map != null) {
                map[entry.version] = entry
                return
            }
            val current = single
            if (current == null || current.version == entry.version) {
                single = entry
                return
            }
            val promoted = TreeMap<Int, Entry>()
            promoted[current.version] = current
            promoted[entry.version] = entry
            single = null
            many = promoted
        }

        fun remove(version: Int) {
            val current = single
            if (current != null) {
                if (current.version == version) {
                    single = null
                }
                return
            }
            many?.remove(version)
        }

        fun lower(version: Int): Entry? {
            single?.let { return if (it.version < version) it else null }
            return many?.lowerEntry(version)?.value
        }

        fun markPassed(readerIndex: Int, version: Int) {
            if (version > passed[readerIndex]) {
                passed[readerIndex] = version
            }
        }

        fun minPassed(): Int {
            if (passed.isEmpty()) {
                return 0
            }
            var min = passed[0]
            if (min == 0) {
                return 0
            }
            for (i in 1 until passed.size) {
                val value = passed[i]
                if (value == 0) {
                    return 0
                }
                if (value < min) {
                    min = value
                }
            }
            return min
        }

        inline fun evictBefore(minPassed: Int, onEvict: (Entry) -> Unit): Int {
            val current = single
            if (current != null) {
                if (current.version < minPassed) {
                    single = null
                    onEvict(current)
                    return 1
                }
                return 0
            }
            val map = many ?: return 0
            val evicted = map.headMap(minPassed, false)
            if (evicted.isEmpty()) {
                return 0
            }
            val count = evicted.size
            for (entry in evicted.values) {
                onEvict(entry)
            }
            evicted.clear()
            return count
        }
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
