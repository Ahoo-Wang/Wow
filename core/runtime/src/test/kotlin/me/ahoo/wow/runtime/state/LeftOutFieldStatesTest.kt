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

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.snapshot.RebuiltSnapshots
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.util.concurrent.atomic.AtomicInteger

/**
 * The states of an aggregate whose events hold a field an older node does not know: that node says so with each state
 * it shares and each snapshot it writes, and a node that knows the field answers the log's state, whichever way it is
 * asked.
 */
class LeftOutFieldStatesTest {
    data class Placed(val amount: Int)
    data class Discounted(val amount: Int, val discount: Int = 0)
    data class Place(val amount: Int, val discount: Int)
    class Order {
        var total: Int = 0
    }

    private val older = aggregate<Order>(TYPE.context, TYPE.name) {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.amount)) }
        evolve<Placed>(PLACED) { total += it.amount }
    }
    private val newer = aggregate<Order>(TYPE.context, TYPE.name) {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Discounted(body.amount, body.discount)) }
        evolve<Discounted>(PLACED) { total += it.amount - it.discount }
    }
    private val log = InMemoryEventLog(partitions = 1)
    private val snapshots = InMemorySnapshotStore()
    private val ref = TYPE.ref("t", "o-1")
    private var replays = 0
    private val gate = object : ReplayGate {
        override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T {
            replays++
            return read()
        }
    }

    /** The aggregates whose snapshot is to be written again, as the kernel tells them. */
    private val told = ArrayList<AggregateRef>()

    private fun reads(model: AggregateModel<Order>, maxReplay: Int = KernelStateReads.DEFAULT_MAX_REPLAY) =
        KernelStateReads(
            ModelRegistry(listOf(model)),
            mapOf(
                TYPE.context to KernelStateReads.ContextReads(Kernel(log, discarded = { ref, _ -> told += ref }), snapshots),
            ),
            gate,
            maxReplay,
        )

    /** Two commits of 5 less a discount of 1 or 2, whose snapshot an older node writes, 10 where the log says 7. */
    private suspend fun snapshottedByOlderNode() {
        val kernel = Kernel(log)
        listOf(1, 2).forEach { kernel.execute(newer, Command("c-$it", "r-$it", ref, Place(5, it))) }
        val codec = EventCodec()
        val written = RebuiltSnapshots(Kernel(log, codec), codec, log).recordOf(older, ref)!!
        written.schemaFingerprint.assert().endsWith(" without OrderPlaced:${Placed::class.java.name}.discount")
        snapshots.save(written).written.assert().isTrue()
    }

    private fun Snapshot<JsonNode>?.total(): Int = this!!.state["total"].asInt()

    @Test
    fun `a node that knows the field answers the log's state`(): Unit = runBlocking {
        snapshottedByOlderNode()
        val reads = reads(newer)
        reads.latest(ref).total().assert().isEqualTo(7)
        reads.latest(ref, 1).total().assert().isEqualTo(7)
        reads.latest(ref, 2).total().assert().isEqualTo(7)
        reads.at(ref, 2).total().assert().isEqualTo(7)
        (reads.caughtUp(ref) as StateReads.CatchUp.Head).state.total().assert().isEqualTo(7)
        // Each under the gate, and refused past the limit rather than answered wrong.
        replays.assert().isEqualTo(5)
        // Each has the snapshot written again, the refused ones too: no later read would be answered otherwise (#10332).
        told.assert().hasSize(5).containsOnly(ref)
        listOf<suspend (StateReads) -> Unit>({ it.latest(ref) }, { it.latest(ref, 2) }).forEach { read ->
            told.clear()
            assertThrownBy<StateReplayLimitException> { runBlocking { read(reads(newer, maxReplay = 1)) } }
            told.assert().containsExactly(ref)
        }
    }

    /** However long the history: a read of a node that has just started would be refused past the limit for good. */
    @Test
    fun `an older node reads its own snapshot at once, and replays nothing`(): Unit = runBlocking {
        snapshottedByOlderNode()
        val reads = reads(older, maxReplay = 1)
        reads.latest(ref).total().assert().isEqualTo(10)
        reads.latest(ref, 2).total().assert().isEqualTo(10)
        reads.at(ref, 2).total().assert().isEqualTo(10)
        // The version read alone replays, from the snapshot.
        replays.assert().isEqualTo(1)
        told.assert().isEmpty()
    }

    @Test
    fun `a wait for a version replays the history once, not at each poll`(): Unit = runBlocking {
        snapshottedByOlderNode()
        val streams = AtomicInteger()
        val counted = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                log.read(ref, fromVersion, toVersion).onEach { streams.incrementAndGet() }
        }
        val loads = AtomicInteger()
        val polled = object : SnapshotStore by snapshots {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                snapshots.load(ref).also { loads.incrementAndGet() }
        }
        val reads = KernelStateReads(
            ModelRegistry(listOf(newer)),
            mapOf(TYPE.context to KernelStateReads.ContextReads(Kernel(counted), polled)),
        )
        coroutineScope {
            val read = async { reads.latest(ref, 3) }
            // Each poll loads the snapshot again.
            eventually { loads.get() >= 4 }
            streams.get().assert().isEqualTo(2)
            Kernel(log).execute(newer, Command("c-3", "r-3", ref, Place(5, 3)))
            read.await().total().assert().isEqualTo(9)
        }
        // The late commit, read to evolve the state and for the time and operator of the answer.
        streams.get().assert().isEqualTo(4)
    }

    @Test
    fun `an older node shares its states with the names of the fields they lack`(): Unit = runBlocking {
        Kernel(log).execute(newer, Command("c-1", "r-1", ref, Place(5, 1)))
        val codec = EventCodec()
        val kernel = Kernel(log, codec)
        val views = SharedStates(codec, mapOf(READER to setOf(TYPE), "behind" to setOf(TYPE)))
        val reader = SharedStateReader(READER, listOf(older), kernel, codec, views)
        val lacking = setOf("OrderPlaced:${Placed::class.java.name}.discount")
        reader.read(log.read(ref).first()).leftOut.assert().isEqualTo(lacking)
        // Its own commit on such a state, whose event it knows whole: evolved from the view before, and as recorded.
        val committed = kernel.execute(older, Command("c-2", "r-2", ref, Place(5, 0))) as CommandOutcome.Committed
        reader.read(committed.stream).leftOut.assert().isEqualTo(lacking)
        val recording = SharedStates(codec, mapOf(READER to setOf(TYPE)))
        recording.recordCommitted(older, committed)
        recording.get(committed.stream)!!.leftOut.assert().isEqualTo(lacking)
        val expecting = SharedStates(codec, mapOf(READER to setOf(TYPE)))
        kernel.execute(older, Command("c-3", "r-3", ref, Place(5, 0))) { stream, state ->
            expecting.expect(older, stream, state)
        }
        expecting.get(log.read(ref).toList().last())!!.leftOut.assert().isEqualTo(lacking)
    }

    private companion object {
        const val READER = "wow.snapshot"
        val TYPE = AggregateType("shop", "order")
        const val PLACED = "shop.order.OrderPlaced"
    }
}
