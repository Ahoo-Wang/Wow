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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.ORDER
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.binding.orderModel
import me.ahoo.wow.runtime.binding.shopManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.node.pauses
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A sink whose destination outlives a restore of the log (#10449): the node looks up the commits the destination names
 * before it starts, or, where the destination cannot be read then, before the sink takes an entry of the partition.
 */
class SinkHistoryTest {
    private val destination = Destination()
    private val nodes = ArrayList<ServiceNode>()

    /** Ids of orders, by partition. */
    private val orders = (0 until PARTITIONS).map { partition ->
        generateSequence(1) { it + 1 }.map { "o-$it" }
            .filter { Partitioner.partitionOf(ORDER.ref(TENANT, it), PARTITIONS) == partition }.take(3).toList()
    }

    /** The orders placed first, the first two in partition 0 and the last two in partition 1. */
    private val ids = orders.flatMap { it.take(2) }

    /** An order of each partition placed later. */
    private val more = orders.map { it.last() }

    @AfterEach
    fun stop(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private fun node(backends: InMemoryBackends): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        "node-${nodes.size + 1}",
        "node.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = PublishedSinks(
            mapOf(SHOP to listOf(PublishedManifest("order", PublishedManifest.defaultTopic(SHOP, "order")))),
            "marking",
            masks = null,
        ) { _, _ -> destination }.factory,
    ).also { nodes += it }

    private suspend fun ServiceNode.place(id: String) = gateway.execute(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "order",
            command = "Place",
            body = CommandBody.of("""{"items":["apple"]}"""),
            caller = Caller(TENANT, Scope(ownerId = "alice")),
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        ),
    )

    /** A node that placed [ids] and stopped, all of them written to the [destination]: its log. */
    private suspend fun filled(): EventLog {
        val backends = InMemoryBackends(PARTITIONS)
        val node = node(backends)
        node.start()
        ids.forEach { node.place(it) }
        eventually { destination.written.size == ids.size }
        node.stop()
        return backends.backends(SHOP).log
    }

    /** The backends of a log restored to its first [kept] commits of each partition. */
    private suspend fun EventLog.restored(vararg kept: Int): InMemoryBackends {
        val to = InMemoryBackends(PARTITIONS)
        kept.forEachIndexed { partition, commits ->
            if (commits > 0) {
                tail(partition).take(commits).toList().forEach { to.backends(SHOP).log.append(it.stream) }
            }
        }
        return to
    }

    @Test
    fun `a commit is named before it is written, and the last one of each partition stays`(): Unit = runBlocking {
        filled()
        val first = ids[0]
        destination.steps.filter { it.endsWith(" $first") }.assert().containsExactly("mark $first", "write $first")
        destination.marks.mapValues { it.value.ref.id }.assert().isEqualTo(mapOf(0 to ids[1], 1 to ids[3]))
        destination.marks.values.map { it.position.sequence }.assert().containsExactly(2L, 2L)
    }

    @Test
    fun `a node refuses to start on a history lost in one partition, until the destination is cleared`(): Unit =
        runBlocking {
            val restored = filled().restored(2, 1)
            val refused = assertThrows<LostHistoryException> { node(restored).start() }
            refused.message.assert().contains("marking.order partition 1", ids[3], Destination.REMEDY)
                .doesNotContain("partition 0")
            destination.clear()
            val node = node(restored)
            node.start()
            eventually { destination.written.map { it.ref.id }.toSet() == ids.take(3).toSet() }
        }

    @Test
    fun `a log that holds another commit at the named version is refused too`(): Unit = runBlocking {
        val restored = filled().restored(2, 1)
        // A node without the sink goes on after the restore, and commits the lost order again.
        val without = ServiceNode(
            SHOP_SERVICE,
            "without",
            "node.internal:9090",
            listOf(orderModel(), cartModel()),
            shopManifest(),
            restored,
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
        ).also { nodes += it }
        without.start()
        without.place(ids[3])
        without.stop()
        assertThrows<LostHistoryException> { node(restored).start() }.message.assert().contains(ids[3])
    }

    /** The same command at the same version in the same millisecond: only its append tells it from the lost commit. */
    @Test
    fun `a log that holds the named command and time of another append is refused, and its own is not`(): Unit =
        runBlocking {
            val log = filled()
            val again = InMemoryEventLog(PARTITIONS)
            (0 until PARTITIONS).forEach { partition ->
                log.tail(partition).take(2).toList().map { it.stream }.forEach { stream ->
                    again.append(if (stream.ref.id == ids[3]) stream.copyWith(appendId = "append-again") else stream)
                }
            }
            SinkHistory(SINK, destination, again).lost().map { it.mark.ref.id }.assert().containsExactly(ids[3])
            SinkHistory(SINK, destination, log).lost().assert().isEmpty()
        }

    @Test
    fun `a log that holds every named commit starts, and only a destination that names none at all is not known`(): Unit =
        runBlocking {
            val whole = filled().restored(2, 2)
            fun started(): List<String> = LoggedEvents.of<SinkSubscription>().use { logged ->
                runBlocking { node(whole).also { it.start() }.stop() }
                logged.messages.filter { "names no commit" in it }
            }
            started().assert().isEmpty()
            destination.marks.remove(1)
            started().assert().isEmpty()
            destination.clear()
            started().single().assert().contains("marking.order", "not known")
        }

    @Test
    fun `a history lost where no commit follows is found once the destination can be read, and holds that partition`():
        Unit = runBlocking {
        // The log and the sink's checkpoints restored together: the sink has nothing to write again.
        val restored = filled().restored(2, 1)
        listOf(2L, 1L).forEachIndexed { partition, at ->
            restored.backends(SHOP).checkpoints.saveAll(GROUP, listOf(Checkpoint.of(SINK, partition, at)))
        }
        destination.written.clear()
        destination.away = setOf(0, 1)
        val node = LoggedEvents.of<SinkSubscription>().use { logged ->
            node(restored).also {
                it.start()
                logged.messages.single { line -> "cannot be read now" in line }.assert().contains(SINK, "[0, 1]")
            }
        }
        eventually { node.failing().keys == setOf(0, 1) }
        node.failing().values.forEach {
            it["failure"].assert().isEqualTo(StorageUnavailableException::class.java.name)
            it.keys.assert().doesNotContain("remedy")
        }

        // Read again, with no commit since: the partition of the lost history is found, the other one runs.
        destination.away = emptySet()
        eventually { node.failing().values.map { it["failure"] } == listOf(LostHistoryException::class.java.name) }
        node.failing().getValue(1)["remedy"].assert().isEqualTo(Destination.REMEDY)
        node.place(more[1])
        node.place(more[0])
        eventually { destination.written.map { it.ref.id } == listOf(more[0]) }
        destination.marks.getValue(1).ref.id.assert().isEqualTo(ids[3])
        node.pauses.paused().assert().isEmpty()

        // Cleared, the partition goes on by itself.
        destination.clear()
        eventually { destination.written.map { it.ref.id } == listOf(more[1]) }
        eventually { node.failing().isEmpty() }
    }

    @Test
    fun `a partition that cannot be read hides no history lost in another, and is alone checked later`(): Unit =
        runBlocking {
            val log = filled()
            destination.away = setOf(0)
            assertThrows<LostHistoryException> { node(log.restored(2, 1)).start() }.message.assert()
                .contains("marking.order partition 1").doesNotContain("partition 0")
            destination.asked.clear()
            val node = node(log.restored(2, 2)).also { it.start() }
            eventually { node.failing().keys == setOf(0) }
            node.place(more[1])
            eventually { destination.written.any { it.ref.id == more[1] } }
            destination.asked.count { it == 1 }.assert().isEqualTo(1)
            destination.away = emptySet()
            eventually { node.failing().isEmpty() }
        }

    /** A parked entry's retry does not wait for its partition's reads. */
    @Test
    fun `nothing is named in a partition that is not checked`(): Unit = runBlocking {
        val log = filled()
        val marks = destination.marks.toMap()
        val history = SinkHistory(SINK, destination, log)
        val next = log.tail(0).first().let {
            SubscribedEntry(it.stream.copyWith(version = 2), LogPosition(0, 3), emptyList())
        }
        assertThrows<StorageUnavailableException> { runBlocking { history.before(next) } }
        destination.marks.toMap().assert().isEqualTo(marks)
        history.awaitChecked(0)
        history.before(next)
        destination.marks.getValue(0).version.assert().isEqualTo(2)
    }

    /** The partitions the node's health says the sink cannot read, with what it says of each. */
    @Suppress("UNCHECKED_CAST")
    private fun ServiceNode.failing(): Map<Int, Map<String, Any?>> =
        NodeHealth(this, NodeSampler(this), HealthOptions()).health().component(NodeHealth.SUBSCRIPTIONS)!!
            .component(GROUP.display)!!.component(SINK)!!
            .details["failing"].let { it as List<Map<String, Any?>>? }.orEmpty().associateBy { it["partition"] as Int }

    /** A destination in memory that names the commits it was written from, except in the partitions [away]. */
    private class Destination : MarkingSink {
        val marks = ConcurrentHashMap<Int, CommitMark>()
        val written = CopyOnWriteArrayList<StateEventRecord>()
        val steps = CopyOnWriteArrayList<String>()

        /** The partitions whose mark was asked for, each time. */
        val asked = CopyOnWriteArrayList<Int>()

        @Volatile
        var away = emptySet<Int>()

        override val remedy: String get() = REMEDY

        override suspend fun mark(mark: CommitMark) {
            requireReachable(mark.position.partition)
            steps += "mark ${mark.ref.id}"
            marks.merge(mark.position.partition, mark) { held, new ->
                if (new.position.sequence > held.position.sequence) new else held
            }
        }

        override suspend fun markIn(partition: Int): CommitMark? {
            asked += partition
            requireReachable(partition)
            return marks[partition]
        }

        override suspend fun write(records: List<StateEventRecord>) {
            steps += records.map { "write ${it.ref.id}" }
            written += records
        }

        fun clear() {
            marks.clear()
            written.clear()
        }

        private fun requireReachable(partition: Int) {
            if (partition in away) throw StorageUnavailableException("The destination is not reachable.")
        }

        companion object {
            const val REMEDY = "Clear the destination."
        }
    }

    private companion object {
        const val PARTITIONS = 2
        const val SINK = "marking.order"
        val GROUP: CheckpointGroup = CheckpointGroup.of(LeaseGroup.of(SHOP_SERVICE, SHOP))
    }
}
