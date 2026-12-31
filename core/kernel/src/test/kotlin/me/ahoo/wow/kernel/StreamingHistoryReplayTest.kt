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

package me.ahoo.wow.kernel

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.log.readSnapshotTailApart
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that [Kernel.load] (without a fitting snapshot) and [Kernel.replay] over a [Flow] fold streams
 * incrementally as they are emitted without materializing the full history into a list (#8893), and that a load holds
 * one page of a tail, with or without a snapshot, and folds what follows it as the log emits it (#10415).
 */
class StreamingHistoryReplayTest {
    data class Increment(val by: Int = 1)
    data class Incremented(val by: Int = 1)
    data class Counter(val total: Int = 0)

    private val type = AggregateType("shop", "counter")
    private val ref = type.ref("tenant", "c-1")

    private fun model(onEvolve: (Int) -> Unit = {}): AggregateModel<Counter> = aggregate("shop", "counter") {
        initial { Counter() }
        decide<Increment>(Creation.ALLOWED) { _, cmd -> Decision.events(Incremented(cmd.by)) }
        evolveTo<Incremented> { state, event ->
            val next = state.total + event.by
            onEvolve(next)
            Counter(next)
        }
    }

    private suspend fun seed(log: InMemoryEventLog, count: Int): List<EventStreamRecord> {
        val seeder = Kernel(log)
        val m = model()
        repeat(count) { i ->
            seeder.execute(m, Command("cmd-${i + 1}", "req-${i + 1}", ref, Increment(1)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        return log.read(ref).toList()
    }

    private fun countingLog(backing: EventLog, emitted: AtomicInteger): EventLog = object : EventLog by backing {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
            backing.read(ref, fromVersion, toVersion).collect { stream ->
                emitted.incrementAndGet()
                emit(stream)
            }
        }
    }

    @Test
    fun `Kernel load without a snapshot folds each stream before the next is emitted and bounds recent requests`() =
        runTest {
            val backing = InMemoryEventLog()
            seed(backing, 5)

            val emitted = AtomicInteger(0)
            val observedEmittedAtEvolve = ArrayList<Int>()
            val log = countingLog(backing, emitted)
            val states = TrackingStateCache()
            val kernel = Kernel(
                log = log,
                states = states,
                options = KernelOptions(recentRequests = 2),
            )
            val m = model { observedEmittedAtEvolve += emitted.get() }

            val outcome = kernel.execute(m, Command("cmd-6", "req-6", ref, Increment(1)))
            outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
            (outcome as CommandOutcome.Committed).stream.version.assert().isEqualTo(6)
            // Versions 1..5 were each folded immediately as emitted (emitted == version), never buffered first.
            observedEmittedAtEvolve.take(5).assert().containsExactly(1, 2, 3, 4, 5)

            // Bounded recent-request ring keeps the newest 2 requests (req-5 and req-6) and evicted req-1..req-4.
            val cached = checkNotNull(states.peek(ref))
            cached.recentVersionOf("req-6").assert().isEqualTo(6)
            cached.recentVersionOf("req-5").assert().isEqualTo(5)
            cached.recentVersionOf("req-1").assert().isNull()
        }

    @Test
    fun `Kernel load streams when snapshot store misses, snapshot does not fit, or tail reader times out`() = runTest {
        val backing = InMemoryEventLog()
        seed(backing, 4)

        // 1. SnapshotStore miss (no SnapshotTailReader) streams directly without readWithoutSnapshot buffering.
        run {
            val emitted = AtomicInteger(0)
            val atEvolve = ArrayList<Int>()
            val kernel = Kernel(
                log = countingLog(backing, emitted),
                snapshots = InMemorySnapshotStore(),
                options = KernelOptions(recentRequests = 0),
            )
            val outcome = kernel.execute(
                model { atEvolve += emitted.get() },
                Command("cmd-miss", "req-miss", ref, Increment(1)),
            )
            (outcome as CommandOutcome.Committed).stream.version.assert().isEqualTo(5)
            atEvolve.take(4).assert().containsExactly(1, 2, 3, 4)
        }

        // 2. Unfitting snapshot (wrong stateRevision) falls back to streaming replay.
        run {
            val emitted = AtomicInteger(0)
            val atEvolve = ArrayList<Int>()
            val snapshots = InMemorySnapshotStore()
            snapshots.save(
                SnapshotRecord.of(
                    ref = ref,
                    version = 5,
                    state = "{}",
                    stateRevision = 99,
                    schemaFingerprint = "stale",
                    scope = Scope.NONE,
                    firstEventTime = 0,
                    lastEventTime = 0,
                ),
            )
            val kernel = Kernel(log = countingLog(backing, emitted), snapshots = snapshots)
            val outcome = kernel.execute(
                model { atEvolve += emitted.get() },
                Command("cmd-unfit", "req-unfit", ref, Increment(1)),
            )
            (outcome as CommandOutcome.Committed).stream.version.assert().isEqualTo(6)
            atEvolve.take(5).assert().containsExactly(1, 2, 3, 4, 5)
        }

        // 3. Timed-out SnapshotTailReader falls back to streaming replay without loading snapshot apart.
        run {
            val emitted = AtomicInteger(0)
            val atEvolve = ArrayList<Int>()
            val kernel = Kernel(
                log = countingLog(backing, emitted),
                snapshots = InMemorySnapshotStore(),
                snapshotTailReaders = { SnapshotTailReader { _, _ -> awaitCancellation() } },
                options = KernelOptions(snapshotLoadTimeout = 50.milliseconds),
            )
            val outcome = kernel.execute(
                model { atEvolve += emitted.get() },
                Command("cmd-timeout", "req-timeout", ref, Increment(1)),
            )
            (outcome as CommandOutcome.Committed).stream.version.assert().isEqualTo(7)
            atEvolve.take(6).assert().containsExactly(1, 2, 3, 4, 5, 6)
        }
    }

    @Test
    fun `Kernel load reuses streams from one-round-trip SnapshotTailReader without a second log read`() = runTest {
        val backing = InMemoryEventLog()
        val seeded = seed(backing, 3)
        var logReads = 0
        val guardedLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
                logReads++
                return backing.read(ref, fromVersion, toVersion)
            }
        }
        val kernel = Kernel(
            log = guardedLog,
            snapshots = InMemorySnapshotStore(),
            snapshotTailReaders = {
                SnapshotTailReader { _, _ -> SnapshotTail.of(null, AggregateTail.of(seeded, emptyList())) }
            },
        )
        val outcome = kernel.execute(model(), Command("cmd-4", "req-4", ref, Increment(1)))
        (outcome as CommandOutcome.Committed).stream.version.assert().isEqualTo(4)
        logReads.assert().isZero()
    }

    /** A log of [count] versions of [ref], each adding one. */
    private suspend fun history(count: Int): InMemoryEventLog {
        val log = InMemoryEventLog()
        val first = seed(log, 1).single()
        for (version in 2..count) {
            log.append(first.copyWith(version = version, commandId = "cmd-$version", requestId = "req-$version"))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        return log
    }

    /** The snapshots of [log], holding [ref]'s at version [SNAPSHOT]. */
    private suspend fun snapshotsOf(log: EventLog): InMemorySnapshotStore {
        val own = log.read(ref, SNAPSHOT, SNAPSHOT).single()
        val snapshot = EventCodec().snapshotOf(
            model(),
            ref,
            Counter(SNAPSHOT),
            SNAPSHOT,
            own.scope,
            firstEventTime = own.commitTime,
            lastEventTime = own.commitTime,
            operator = own.operator,
        )
        return InMemorySnapshotStore().apply { save(snapshot) }
    }

    /** [backing], recording the version each [read] of it starts at and the version it emitted last. */
    private class ReadLog(private val backing: EventLog) : EventLog by backing {
        val readsFrom = ArrayList<Int>()
        var emitted = 0

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
            readsFrom += fromVersion
            backing.read(ref, fromVersion, toVersion).collect { stream ->
                emitted = stream.version
                emit(stream)
            }
        }
    }

    /**
     * What a kernel read to load [ref] for one command: the versions its reads of the log started at, a tail's page
     * aside, each fold's total with the version the log had emitted by then, and the state the command left cached.
     */
    private class Loaded(val readsFrom: List<Int>, val folds: List<Pair<Int, Int>>, val state: CachedState)

    /** Loads [ref] for one command from [backing] and [snapshots], apart, or through the reader [joint] when given. */
    private suspend fun load(
        backing: EventLog,
        snapshots: SnapshotStore = InMemorySnapshotStore(),
        recentRequests: Int = Kernel.DEFAULT_RECENT_REQUESTS,
        joint: SnapshotTailReader? = null,
    ): Loaded {
        val log = ReadLog(backing)
        val folds = ArrayList<Pair<Int, Int>>()
        val states = TrackingStateCache()
        val kernel = Kernel(
            log = log,
            states = states,
            snapshots = snapshots,
            snapshotTailReaders = { joint },
            options = KernelOptions(recentRequests = recentRequests),
        )
        kernel.execute(model { folds += it to log.emitted }, Command("cmd-next", "req-next", ref, Increment(1)))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        return Loaded(log.readsFrom, folds, checkNotNull(states.peek(ref)))
    }

    /** The one-round-trip read of [log] and [snapshots], as a store that holds both gives it. */
    private fun jointReader(log: EventLog, snapshots: SnapshotStore = InMemorySnapshotStore()) =
        SnapshotTailReader { aggregate, earlier -> log.readSnapshotTailApart(aggregate, snapshots, earlier) }

    /**
     * That the load of [LONG] versions folded each from [from] on once, in order: a page in hand, then the log read on
     * once from [next], each stream folded before the next was emitted.
     */
    private fun Loaded.assertReadOn(from: Int, next: Int) {
        readsFrom.assert().containsExactly(next)
        folds.take(LONG - from + 1).assert()
            .isEqualTo((from..LONG).map { version -> version to if (version < next) 0 else version })
        state.version.assert().isEqualTo(LONG + 1)
        state.state.assert().isEqualTo(Counter(LONG + 1))
    }

    @Test
    fun `a one-round-trip read without a snapshot holds one page, and the log is read on after it`() = runTest {
        val log = history(LONG)
        load(log, joint = jointReader(log)).assertReadOn(from = 1, next = VersionPages.SIZE + 1)
    }

    @Test
    fun `a one-round-trip read with an old snapshot holds one page of its tail, and the log is read on after it`() =
        runTest {
            val log = history(LONG)
            val snapshots = snapshotsOf(log)
            // The page starts with the snapshot's own stream, which is not folded again.
            load(log, snapshots, joint = jointReader(log, snapshots))
                .assertReadOn(from = SNAPSHOT + 1, next = SNAPSHOT + VersionPages.SIZE)
        }

    @Test
    fun `an old snapshot read apart from its tail holds one page of it, and the log is read on after it`() = runTest {
        val log = history(LONG)
        load(log, snapshotsOf(log)).assertReadOn(from = SNAPSHOT + 1, next = SNAPSHOT + VersionPages.SIZE)
    }

    @Test
    fun `a full page is read on after, one stream fewer is the end of the tail`() = runTest {
        for (joint in listOf(true, false)) {
            for (streams in listOf(VersionPages.SIZE, VersionPages.SIZE - 1)) {
                val last = SNAPSHOT + streams - 1
                val log = history(last)
                val snapshots = snapshotsOf(log)
                val loaded = load(log, snapshots, joint = if (joint) jointReader(log, snapshots) else null)
                // The read past a page that ends the log finds nothing.
                val readsFrom = if (streams == VersionPages.SIZE) listOf(last + 1) else emptyList<Int>()
                loaded.readsFrom.assert().isEqualTo(readsFrom)
                loaded.state.state.assert().isEqualTo(Counter(last + 1))
            }
        }
    }

    @Test
    fun `a reader that gives more than a page costs one read that finds nothing, never a wrong state`() = runTest {
        val log = history(LONG)
        val whole = SnapshotTail.of(null, AggregateTail.of(log.read(ref).toList(), emptyList()))
        load(log, joint = SnapshotTailReader { _, _ -> whole }).assertReadOn(from = 1, next = LONG + 1)
    }

    @Test
    fun `the recent requests of a tail of several pages are its latest`() = runTest {
        val late = 900
        for (joint in listOf(true, false)) {
            val log = history(LONG)
            val snapshots = snapshotsOf(log)
            val reader = if (joint) jointReader(log, snapshots) else null
            val kept = 256
            val state = load(log, snapshots, recentRequests = kept, joint = reader).state
            state.recentVersionOf("req-next").assert().isEqualTo(LONG + 1)
            state.recentVersionOf("req-$late").assert().isEqualTo(late)
            // Those kept end with the command's own, so those of the first page are gone.
            val oldest = LONG + 1 - kept + 1
            state.recentVersionOf("req-$oldest").assert().isEqualTo(oldest)
            state.recentVersionOf("req-${oldest - 1}").assert().isNull()
            state.recentVersionOf("req-${VersionPages.SIZE}").assert().isNull()
        }
        // Room for all of them holds the keys before the snapshot, the page and what follows it.
        val log = history(LONG)
        val all = load(log, snapshotsOf(log), recentRequests = 2 * LONG).state
        for (version in listOf(1, SNAPSHOT, VersionPages.SIZE, late, LONG)) {
            all.recentVersionOf("req-$version").assert().isEqualTo(version)
        }
    }

    @Test
    fun `a version lost within a page or right after it fails the load, never ends the tail`() = runTest {
        for (lost in listOf(VersionPages.SIZE, VersionPages.SIZE + 1)) {
            val whole = history(LONG)
            val broken = object : EventLog by whole {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    whole.read(ref, fromVersion, toVersion).filter { it.version != lost }

                // Counted once the lost version is out: a page past it is still full, so it is never read as the end.
                override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
                    val held = whole.read(ref).filter { it.version != lost }.toList()
                    val (tail, before) = held.partition { it.version >= fromVersion }
                    val keys = before.takeLast(earlier).asReversed().map(CommittedRequest::of)
                    return AggregateTail.of(tail.take(VersionPages.SIZE), keys)
                }
            }
            val snapshots = snapshotsOf(whole)
            listOf<suspend () -> Loaded>(
                { load(broken, joint = jointReader(broken)) },
                { load(broken, snapshots, joint = jointReader(broken, snapshots)) },
                { load(broken, snapshots) },
            ).forEach { loading ->
                val failure = assertThrows<NonContiguousHistoryException> { loading() }
                failure.expected.assert().isEqualTo(lost)
                failure.actual.assert().isEqualTo(lost + 1)
            }
        }
    }

    /** [log], whose every read of streams answers after [wait]. */
    private fun slowLog(log: EventLog, wait: Duration): EventLog = object : EventLog by log {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            log.read(ref, fromVersion, toVersion).onStart { delay(wait) }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            delay(wait)
            return log.readTail(ref, fromVersion, earlier)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the reads of one load share one timeout, others have each their own`() = runTest {
        val log = history(LONG)
        val bounded = BoundedEventLog(slowLog(log, 600.milliseconds), 1.seconds, testScheduler.timeSource)
        repeat(2) {
            bounded.readTail(ref, 1, 0).streams.assert().hasSize(VersionPages.SIZE)
            bounded.read(ref, VersionPages.SIZE + 1).toList().assert().hasSize(LONG - VersionPages.SIZE)
        }
        val started = currentTime
        val shared = bounded.forLoad()
        shared.readTail(ref, 1, 0).streams.assert().hasSize(VersionPages.SIZE)
        val failure = assertThrows<StorageUnavailableException> { shared.read(ref, VersionPages.SIZE + 1).toList() }
        failure.message.assert().contains("1s", "reading streams")
        (currentTime - started).assert().isEqualTo(1_000L)
        // A log with no timeout to share is read as it is.
        log.forLoad().assert().isSameAs(log)
    }

    @Test
    fun `a load read in parts fails once they outlast one log read timeout together`(): Unit = runBlocking {
        // On the wall clock, as the kernel's timeout is: a machine that stalls only makes the reads slower yet.
        val log = history(LONG)
        val fitting = snapshotsOf(log)
        // The page and the replay in place of a snapshot that does not fit; the page and what follows it.
        val another = checkNotNull(fitting.load(ref)).copyWith(stateRevision = 99)
        val misfit = InMemorySnapshotStore().apply { save(another) }
        for (snapshots in listOf(misfit, fitting)) {
            val kernel = Kernel(
                log = slowLog(log, 300.milliseconds),
                snapshots = snapshots,
                options = KernelOptions(logReadTimeout = 500.milliseconds),
            )
            val failure = assertThrows<DecideTimeoutException> {
                kernel.execute(model(), Command("cmd-next", "req-next", ref, Increment(1)))
            }
            failure.cause.assert().isNull()
            failure.message.assert().contains("wow.log.read-timeout")
        }
    }

    @Test
    fun `Kernel streaming replay returns null on empty flow and folds single and multi-stream histories`() = runTest {
        val backing = InMemoryEventLog()
        val streams = seed(backing, 4)
        val kernel = Kernel(backing)

        // Empty flow returns null without invoking initialState.
        var initialCalled = false
        val emptyModel = aggregate<Counter>("shop", "counter") {
            initial {
                initialCalled = true
                Counter()
            }
            evolveTo<Incremented> { state, event -> Counter(state.total + event.by) }
        }
        kernel.replay(emptyModel, ref, emptyFlow()).assert().isNull()
        initialCalled.assert().isFalse()

        // Wrong aggregate type is rejected immediately.
        assertThrows<IllegalArgumentException> {
            kernel.replay(model(), AggregateType("shop", "other").ref("tenant", "x"), emptyFlow())
        }

        // Single stream: first == last.
        val single = checkNotNull(kernel.replay(model(), ref, flow { emit(streams.first()) }))
        single.first.assert().isEqualTo(streams.first())
        single.last.assert().isEqualTo(streams.first())
        (single.state.state as Counter).total.assert().isEqualTo(1)

        // Multi-stream: folded one by one as emitted; first == v1, last == v4.
        val emitted = AtomicInteger(0)
        val atEvolve = ArrayList<Int>()
        val replayed = checkNotNull(
            kernel.replay(
                model { atEvolve += emitted.get() },
                ref,
                flow {
                    streams.forEach {
                        emitted.incrementAndGet()
                        emit(it)
                    }
                },
            ),
        )
        atEvolve.assert().containsExactly(1, 2, 3, 4)
        replayed.first.version.assert().isEqualTo(1)
        replayed.last.version.assert().isEqualTo(4)
        (replayed.state.state as Counter).total.assert().isEqualTo(4)
    }

    @Test
    fun `Kernel streaming replay keeps store errors raw and stops immediately on fold failures`() = runTest {
        val backing = InMemoryEventLog()
        val streams = seed(backing, 4)
        val kernel = Kernel(backing)

        // Store failure during Flow pull propagates raw (never wrapped by fold).
        val storeFailure = assertThrows<StorageUnavailableException> {
            kernel.replay(
                model(),
                ref,
                flow {
                    emit(streams[0])
                    throw StorageUnavailableException("log down")
                },
            ) { block ->
                try {
                    block()
                } catch (e: Throwable) {
                    throw IllegalStateException("wrapped-fold", e)
                }
            }
        }
        storeFailure.message.assert().isEqualTo("log down")

        // Non-contiguous stream stops pulling upstream immediately and runs inside fold.
        val pulled = AtomicInteger(0)
        val wrapped = assertThrows<IllegalStateException> {
            kernel.replay(
                model(),
                ref,
                flow {
                    pulled.incrementAndGet()
                    emit(streams[0]) // v1
                    pulled.incrementAndGet()
                    emit(streams[2]) // v3 (gap!)
                    pulled.incrementAndGet()
                    emit(streams[3]) // v4 must never be pulled
                },
            ) { block ->
                try {
                    block()
                } catch (e: NonContiguousHistoryException) {
                    throw IllegalStateException("folded-gap:${e.expected}:${e.actual}", e)
                }
            }
        }
        wrapped.message.assert().isEqualTo("folded-gap:2:3")
        pulled.get().assert().isEqualTo(2)
    }

    private class TrackingStateCache : StateCache {
        private val map = HashMap<AggregateRef, CachedState>()

        fun peek(ref: AggregateRef): CachedState? = map[ref]

        override fun take(ref: AggregateRef): CachedState? = map.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            map[ref] = state
        }
    }

    private companion object {
        /** The versions of a history of more than two pages. */
        const val LONG = 2 * VersionPages.SIZE + 5

        /** The version of an old snapshot. */
        const val SNAPSHOT = 10
    }
}
