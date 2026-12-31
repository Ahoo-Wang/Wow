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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.snapshot.SnapshotWrites
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class SharedStatesHotPathTest {
    data class Inc(val by: Int)
    data class Inced(val by: Int)
    class Counter {
        var count: Int = 0
    }

    private val type = AggregateType("shop", "counter")
    private val otherType = AggregateType("shop", "other")
    private val model = aggregate<Counter>("shop", "counter") {
        initial { Counter() }
        decide<Inc>(Creation.ALLOWED) { _, cmd -> Decision.events(Inced(cmd.by)) }
        evolve<Inced> { count += it.by }
    }
    private val codec = EventCodec()

    private fun stream(id: String, version: Int): EventStreamRecord = EventStreamRecord(
        ref = type.ref("t", id),
        version = version,
        commandId = "cmd-$id-$version",
        requestId = "req-$id-$version",
        commandType = "$type.Inc",
        commitTime = version * 1_000L,
        events = listOf(EventRecord("$type.Inced", 1, """{"by":1}""")),
        scope = Scope.NONE,
        appendId = "append-$id-$version",
    )

    private fun committed(stream: EventStreamRecord, count: Int): CommandOutcome.Committed = CommandOutcome.Committed(
        stream = stream,
        position = LogPosition(0, stream.version.toLong()),
        state = Counter().apply { this.count = count },
        results = emptyMap(),
    )

    @Test
    fun `recordCommitted should promote pending view in one lock and fall back when absent`() {
        val views = SharedStates(codec, mapOf("snapshot" to setOf(type), "sink" to setOf(type)))
        val s1 = stream("a", 1)
        val state1 = CachedState(Counter().apply { count = 1 }, 1)

        // Expect then recordCommitted clears pending and stores view.
        views.expect(model, s1, state1)
        views.recordCommitted(model, committed(s1, 1), expectedOnly = true).assert().isTrue()
        views.at(s1.ref, 1)!!.state.assert().isEqualTo("""{"count":1}""")
        // Subsequent forget hits the zero-pending fast path.
        views.forget(s1.ref)

        // Without expect: expectedOnly returns false; fallback serializes and stores view.
        val s2 = stream("a", 2)
        views.recordCommitted(model, committed(s2, 2), expectedOnly = true).assert().isFalse()
        views.at(s2.ref, 2).assert().isNull()
        views.recordCommitted(model, committed(s2, 2), expectedOnly = false).assert().isTrue()
        views.at(s2.ref, 2)!!.state.assert().isEqualTo("""{"count":2}""")

        // Unread type returns true immediately without storing.
        val otherModel = aggregate<Counter>("shop", "other") {
            initial { Counter() }
            decide<Inc>(Creation.ALLOWED) { _, cmd -> Decision.events(Inced(cmd.by)) }
            evolve<Inced> { count += it.by }
        }
        val otherStream = EventStreamRecord(
            ref = otherType.ref("t", "x"),
            version = 1,
            commandId = "c",
            requestId = "r",
            commandType = "$otherType.Inc",
            commitTime = 1L,
            events = listOf(EventRecord("$otherType.Inced", 1, """{"by":1}""")),
            scope = Scope.NONE,
        )
        views.recordCommitted(otherModel, committed(otherStream, 1)).assert().isTrue()
        views.at(otherStream.ref, 1).assert().isNull()
    }

    @Test
    fun `getAndPass should promote pending views, pass readers, and transition slots from single to multi`() {
        val views = SharedStates(codec, mapOf("r1" to setOf(type), "r2" to setOf(type)))
        val ref = type.ref("t", "a")
        val s1 = stream("a", 1)
        val s2 = stream("a", 2)
        val s3 = stream("a", 3)

        // Missing stream returns null.
        views.getAndPass("r1", s1).assert().isNull()

        // Pending view promoted and passed in one call.
        views.expect(model, s1, CachedState(Counter().apply { count = 1 }, 1))
        views.getAndPass("r1", s1)!!.state.assert().isEqualTo("""{"count":1}""")
        views.getAndPass("r2", s1)!!.state.assert().isEqualTo("""{"count":1}""")
        // Both passed v1: kept as base in passed queue.
        views.at(ref, 1).assert().isNotNull()

        // Putting v2 promotes Slot from inline single to TreeMap.
        views.put(ref, SerializedState(2, """{"count":2}"""))
        views.floor(ref, 2)!!.version.assert().isEqualTo(1)
        views.floor(ref, 1).assert().isNull()
        views.at(ref, 2)!!.state.assert().isEqualTo("""{"count":2}""")

        // Passing v2 on both readers evicts v1 and keeps v2.
        views.getAndPass("r1", s2)!!.version.assert().isEqualTo(2)
        views.getAndPass("r2", s2)!!.version.assert().isEqualTo(2)
        views.at(ref, 1).assert().isNull()
        views.at(ref, 2).assert().isNotNull()
        views.evictions.passed.assert().isEqualTo(1L)

        // Passing v3 directly on a single-entry slot clears it cleanly.
        val viewsSingle = SharedStates(codec, mapOf("r1" to setOf(type)))
        viewsSingle.put(ref, SerializedState(1, """{"count":1}"""))
        viewsSingle.floor(ref, 2)!!.version.assert().isEqualTo(1)
        viewsSingle.floor(ref, 1).assert().isNull()
        viewsSingle.pass("r1", ref, 3)
        viewsSingle.at(ref, 1).assert().isNull()
        viewsSingle.size.assert().isEqualTo(0)
        // Unknown reader is ignored cleanly.
        viewsSingle.put(ref, SerializedState(3, """{"count":3}"""))
        viewsSingle.getAndPass("unknown", s3)!!.version.assert().isEqualTo(3)
    }

    @Test
    fun `intrusive entry queues should evict passed before unpassed and honor ttl`() {
        val time = TestTimeSource()
        val views = SharedStates(
            codec = codec,
            readers = mapOf("r1" to setOf(type)),
            options = SharedStateOptions(capacity = 2, ttl = 10.seconds),
            timeSource = time,
        )
        val a = type.ref("t", "a")
        val b = type.ref("t", "b")
        val c = type.ref("t", "c")

        views.put(a, SerializedState(1, """{"count":1}"""))
        views.pass("r1", a, 1)
        views.put(b, SerializedState(1, """{"count":2}"""))
        // Adding c over capacity 2 should evict already-passed a before unpassed b.
        views.put(c, SerializedState(1, """{"count":3}"""))
        views.at(a, 1).assert().isNull()
        views.at(b, 1).assert().isNotNull()
        views.at(c, 1).assert().isNotNull()

        // Advancing past TTL expires remaining views on next put.
        time += 11.seconds
        views.put(a, SerializedState(2, """{"count":4}"""))
        views.at(b, 1).assert().isNull()
        views.at(c, 1).assert().isNull()
        views.at(a, 2).assert().isNotNull()
        views.evictions.ttl.assert().isEqualTo(2L)
    }

    @Test
    fun `snapshot writes should handle single, multi-distinct, and coalesced batches identically`(): Unit = runBlocking {
        val batches = mutableListOf<List<SnapshotRecord>>()
        val store = object : SnapshotStore by me.ahoo.wow.kernel.memory.InMemorySnapshotStore() {
            override suspend fun load(ref: me.ahoo.wow.api.aggregate.AggregateRef): SnapshotRecord? = null
            override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
                batches += listOf(snapshot)
                return SnapshotSaveOutcome.Written
            }

            override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
                batches += snapshots
                return snapshots.map { SnapshotSaveOutcome.Written }
            }
        }
        val writes = SnapshotWrites(store, maxBatch = 16, committers = 1)
        fun snap(id: String, version: Int) = SnapshotRecord(
            ref = type.ref("t", id),
            version = version,
            schemaFingerprint = "0123456789abcdef",
            stateRevision = 1,
            state = """{"count":$version}""",
            scope = Scope.NONE,
            deleted = false,
            firstEventTime = 1L,
            lastEventTime = version.toLong(),
            appendId = "append-$version",
        )

        // Single-item batch fast path.
        writes.save(snap("single", 1), partition = 0).assert().isTrue()
        batches.last().size.assert().isEqualTo(1)

        // Distinct refs batch.
        val distinctResults = listOf(
            async { writes.save(snap("d1", 1), 0) },
            async { writes.save(snap("d2", 1), 0) },
        ).awaitAll()
        distinctResults.assert().containsExactly(true, true)

        // Coalesced batch with duplicate ref (higher version wins, lower gets false/Refused).
        val gate = CompletableDeferred<Unit>()
        val firstEntered = CompletableDeferred<Unit>()
        val coalescedBatches = mutableListOf<List<SnapshotRecord>>()
        val coalescedStore = object : SnapshotStore by me.ahoo.wow.kernel.memory.InMemorySnapshotStore() {
            override suspend fun load(ref: me.ahoo.wow.api.aggregate.AggregateRef): SnapshotRecord? = null
            override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome = SnapshotSaveOutcome.Written
            override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
                coalescedBatches += snapshots
                if (coalescedBatches.size == 1) {
                    firstEntered.complete(Unit)
                    gate.await()
                }
                return snapshots.map { SnapshotSaveOutcome.Written }
            }
        }
        val coalescedWrites = SnapshotWrites(coalescedStore, maxBatch = 16, committers = 1)
        val blocker = async { coalescedWrites.save(snap("blocker", 1), 0) }
        firstEntered.await()
        val firstDup = async { coalescedWrites.save(snap("dup", 1), 0) }
        val secondDup = async { coalescedWrites.save(snap("dup", 2), 0) }
        val thirdDup = async { coalescedWrites.save(snap("dup", 1), 0) }
        val otherRef = async { coalescedWrites.save(snap("other", 1), 0) }
        while (coalescedWrites.waiting < 4) {
            delay(1)
        }
        gate.complete(Unit)
        blocker.await().assert().isTrue()
        firstDup.await().assert().isFalse()
        secondDup.await().assert().isTrue()
        thirdDup.await().assert().isFalse()
        otherRef.await().assert().isTrue()
        coalescedBatches.last().map { it.ref.id to it.version }.assert().containsExactly("dup" to 2, "other" to 1)
    }
}
