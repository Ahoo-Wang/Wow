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

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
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
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies that [Kernel.load] (without a fitting snapshot) and [Kernel.replay] over a [Flow] fold streams
 * incrementally as they are emitted without materializing the full history into a list (#8893).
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
}
