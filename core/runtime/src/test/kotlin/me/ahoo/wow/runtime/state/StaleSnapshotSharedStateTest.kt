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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FirstCommit
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/**
 * Stale snapshot verification in [SharedStateReader] (#8771): a stored snapshot at, right before, or earlier than the
 * stream's version must never be adopted or evolved when it disagrees with the log, while a matching snapshot at the
 * stream's version is verified in memory with zero log reads.
 */
class StaleSnapshotSharedStateTest {
    class Bag {
        var items: List<String> = emptyList()
    }

    data class Packed(val items: List<String>)

    private class CountingLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var streamsRead = 0

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).onEach { streamsRead++ }
    }

    private val codec = EventCodec()
    private val bagModel = aggregate<Bag>("snapbag", "bag") {
        initial { Bag() }
        decide<Packed>(Creation.ALLOWED) { _, body -> Decision.events(Packed(body.items)) }
        evolve<Packed> { items = items + it.items }
    }
    private val type: AggregateType = bagModel.type
    private val ref: AggregateRef = type.ref("t", "bag-1")
    private val scope = Scope("alice", null)

    private suspend fun restoredLog(): CountingLog {
        val log = CountingLog()
        listOf("apple", "pear", "mango", "kiwi", "plum").forEachIndexed { index, item ->
            val version = index + 1
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = version,
                    commandId = "cmd-$version",
                    requestId = "req-$version",
                    commandType = "snapbag.bag.Pack",
                    commitTime = 1_000L * version,
                    events = listOf(codec.encode(bagModel, Packed(listOf(item)))),
                    scope = scope,
                    operator = Operator.of("op-$version", "t"),
                ),
            )
        }
        return log
    }

    private fun lostSnapshotAtThree(): SnapshotRecord = codec.snapshotOf(
        bagModel,
        ref,
        Bag().apply { items = listOf("lost") },
        3,
        scope,
        firstEventTime = 500L,
        lastEventTime = 9_000L,
        operator = Operator.of("op-3", "t"),
        firstOperator = Operator.of("lost-creator", "t"),
    )

    private fun validSnapshotAtThree(): SnapshotRecord = codec.snapshotOf(
        bagModel,
        ref,
        Bag().apply { items = listOf("apple", "pear", "mango") },
        3,
        scope,
        firstEventTime = 1_000L,
        lastEventTime = 3_000L,
        operator = Operator.of("op-3", "t"),
        firstOperator = Operator.of("op-1", "t"),
    )

    private suspend fun readAfter(
        version: Int,
        snapshots: InMemorySnapshotStore,
        log: CountingLog? = null,
        views: SharedStates = SharedStates(codec, mapOf(READER to setOf(type))),
    ): Pair<SerializedState, SerializedState?> {
        val activeLog = log ?: restoredLog()
        val reader = SharedStateReader(READER, listOf(bagModel), Kernel(activeLog, codec), codec, views, snapshots)
        val stream = activeLog.read(ref, version, version).toList().single()
        activeLog.streamsRead = 0
        val read = reader.read(stream)
        return read to views.get(ref, version)
    }

    private fun SerializedState.items(): List<String> = codec.decodeState(bagModel, state).items

    @Test
    fun `control matching snapshot at the stream's version is verified in memory with zero log reads`(): Unit =
        runBlocking {
            val log = restoredLog()
            val snapshots = InMemorySnapshotStore().apply { save(validSnapshotAtThree()) }
            val (read, shared) = readAfter(3, snapshots, log)
            read.items().assert().containsExactly("apple", "pear", "mango")
            read.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
            shared!!.items().assert().containsExactly("apple", "pear", "mango")
            log.streamsRead.assert().isEqualTo(0)
        }

    @Test
    fun `a matching snapshot at the stream's version that does not fit falls back to an earlier view or replay`(): Unit =
        runBlocking {
            val snapshots = InMemorySnapshotStore().apply {
                save(validSnapshotAtThree().copyWith(schemaFingerprint = "other-schema"))
            }
            val (replayed, _) = readAfter(3, snapshots)
            replayed.items().assert().containsExactly("apple", "pear", "mango")
        }

    @Test
    fun `a stale snapshot at the stream's version is ignored, warned, and replayed from the log`(): Unit = runBlocking {
        val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
        LoggedEvents.of<SharedStateReader>().use { logged ->
            val (read, shared) = readAfter(3, snapshots)
            read.items().assert().containsExactly("apple", "pear", "mango")
            read.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
            shared!!.items().assert().containsExactly("apple", "pear", "mango")
            logged.messages.any { "does not match its log" in it }.assert().isTrue()
        }
    }

    @Test
    fun `a stale snapshot at the version before or earlier is neither evolved nor shared`(): Unit = runBlocking {
        val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }

        // Version right after stale snapshot (v3 -> v4).
        val (atFour, sharedFour) = readAfter(4, snapshots)
        atFour.items().assert().containsExactly("apple", "pear", "mango", "kiwi")
        atFour.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
        sharedFour!!.items().assert().containsExactly("apple", "pear", "mango", "kiwi")

        // Gap after stale snapshot (v3 -> v5).
        val (atFive, sharedFive) = readAfter(5, snapshots)
        atFive.items().assert().containsExactly("apple", "pear", "mango", "kiwi", "plum")
        atFive.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
        sharedFive!!.items().assert().containsExactly("apple", "pear", "mango", "kiwi", "plum")
    }

    @Test
    fun `a stale snapshot at the stream's version falls back to an earlier verified view when present`(): Unit =
        runBlocking {
            val log = restoredLog()
            val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
            val views = SharedStates(codec, mapOf(READER to setOf(type)))
            views.put(
                ref,
                SerializedState(
                    1,
                    codec.stateText(Bag().apply { items = listOf("apple") }),
                    scope,
                    first = FirstCommit(1_000L, Operator.of("op-1", "t")),
                ),
            )
            val (read, _) = readAfter(3, snapshots, log, views)
            read.items().assert().containsExactly("apple", "pear", "mango")
            read.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
            // Evolved from the verified view at v1 (streams 2 and 3), not replayed from v1.
            log.streamsRead.assert().isEqualTo(2)
        }

    @Test
    fun `a snapshot of another aggregate is ignored by read with snapshot`(): Unit = runBlocking {
        val log = restoredLog()
        val views = SharedStates(codec, mapOf(READER to setOf(type)))
        val reader = SharedStateReader(READER, listOf(bagModel), Kernel(log, codec), codec, views)
        val other = validSnapshotAtThree().copyWith(ref = type.ref("t", "other-bag"))
        val stream = log.read(ref, 3, 3).toList().single()
        reader.read(stream, other).items().assert().containsExactly("apple", "pear", "mango")
    }

    private companion object {
        const val READER = "stale-snap-reader"
    }
}
