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

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.WaitPlan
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
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.node.pauses
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A sink whose destination outlives a restore of the log (#10449): the node looks up the commits the destination names
 * before it starts, or before the sink's first write in a partition when the destination could not be read then.
 */
class SinkHistoryTest {
    private val destination = Destination()
    private val nodes = ArrayList<ServiceNode>()

    /** Ids of orders, the first two in partition 0 and the last two in partition 1. */
    private val ids = (0 until PARTITIONS).flatMap { partition ->
        generateSequence(1) { it + 1 }.map { "o-$it" }
            .filter { Partitioner.partitionOf(ORDER.ref(TENANT, it), PARTITIONS) == partition }.take(2).toList()
    }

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

    @Test
    fun `a log that holds every named commit starts, one that names none is not known`(): Unit = runBlocking {
        val whole = filled().restored(2, 2)
        node(whole).also { it.start() }.stop()
        destination.clear()
        LoggedEvents.of<SinkSubscription>().use { logged ->
            node(whole).start()
            logged.messages.single { "names no commit" in it }.assert().contains("marking.order", "[0, 1]", "not known")
        }
    }

    @Test
    fun `a destination that cannot be read at the start is checked before the first write in each partition`(): Unit =
        runBlocking {
            val restored = filled().restored(2, 1)
            destination.written.clear()
            destination.reachable = false
            val node = LoggedEvents.of<SinkSubscription>().use { logged ->
                node(restored).also {
                    it.start()
                    logged.messages.single { line -> "cannot be read now" in line }.assert().contains("marking.order")
                }
            }
            destination.reachable = true
            // The lost history is partition 1's: its writes wait, and say what clears it; the others go on.
            eventually { destination.written.map { it.ref.id }.toSet() == setOf(ids[0], ids[1]) }
            eventually { node.pauses.paused().any { it.failure == LostHistoryException::class.java.name } }
            val paused = node.pauses.paused().single { it.remedy != null }
            paused.subscription.assert().isEqualTo("marking.order")
            paused.partition.assert().isEqualTo(1)
            paused.remedy.assert().isEqualTo(Destination.REMEDY)
            destination.written.map { it.ref.id }.assert().doesNotContain(ids[2])
            // Cleared, the partition goes on by itself.
            destination.clear()
            eventually { destination.written.any { it.ref.id == ids[2] } }
            eventually { node.pauses.paused().isEmpty() }
        }

    /** A destination in memory that names the commits it was written from, unless it is not [reachable]. */
    private class Destination : MarkingSink {
        val marks = ConcurrentHashMap<Int, CommitMark>()
        val written = CopyOnWriteArrayList<StateEventRecord>()
        val steps = CopyOnWriteArrayList<String>()

        @Volatile
        var reachable = true

        override val remedy: String get() = REMEDY

        override suspend fun mark(mark: CommitMark) {
            requireReachable()
            steps += "mark ${mark.ref.id}"
            marks.merge(mark.position.partition, mark) { held, new ->
                if (new.position.sequence > held.position.sequence) new else held
            }
        }

        override suspend fun marks(partitions: Collection<Int>): Map<Int, CommitMark> {
            requireReachable()
            return marks.filterKeys { it in partitions }
        }

        override suspend fun write(records: List<StateEventRecord>) {
            requireReachable()
            steps += records.map { "write ${it.ref.id}" }
            written += records
        }

        fun clear() {
            marks.clear()
            written.clear()
        }

        private fun requireReachable() {
            if (!reachable) throw StorageUnavailableException("The destination is not reachable.")
        }

        companion object {
            const val REMEDY = "Clear the destination."
        }
    }

    private companion object {
        const val PARTITIONS = 2
    }
}
