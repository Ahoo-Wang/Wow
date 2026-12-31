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

package me.ahoo.wow.cocache

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A batch read's miss of an aggregate whose snapshot a node of N wrote, in a rolling upgrade that adds a field to an
 * event (#10399). It lists the stored rows, unlike the read of one state, which reads the log over such a snapshot: so
 * it caches N's state, for as long as a reader's fill lives and no longer, once the owner's node of N+1 rebuilt the row.
 */
class IncompleteSnapshotFillTest {
    data class Placed(val item: String)
    data class Bought(val item: String, val quantity: Int = 0)
    data class Order(var item: String = "", var quantity: Int? = null)

    private val older = aggregate<Order>("shop", "order") {
        initial { Order() }
        evolve<Placed>(PLACED) { item = it.item }
    }
    private val newer = aggregate<Order>("shop", "order") {
        initial { Order() }
        evolve<Bought>(PLACED) {
            item = it.item
            quantity = it.quantity
        }
    }

    private val backends = InMemoryBackends(partitions = 1)
    private val nodes = ArrayList<ServiceNode>()
    private val clock = ManualClock()
    private val runtime = CacheRuntime.builder().backend(InMemoryBackend(clock)).clock(clock).build()

    /** The owner's list query: the rows as they are stored when it runs. */
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>> {
        every { list(any()) } answers { flow { rows().load(REF)?.let { emit(rawStateOf(REF.id, it.version, it.state)) } } }
    }
    private val caches = StateViewCaches(CoCacheFactory(runtime)) { queryApiOf(snapshots) }

    @AfterEach
    fun close() {
        runBlocking { nodes.forEach { it.stop() } }
        runtime.close()
    }

    private fun rows() = backends.backends("shop").snapshots!!.primary

    private suspend fun getAll(): OrderView? = caches.of<OrderView>().getAll(listOf(KEY))[KEY]

    /** N+1's commit, whose snapshot a node of N wrote before it stopped. */
    private suspend fun snapshottedByN() {
        // The service as it ran before the upgrade: its first node walks a log it finds written, rewriting snapshots.
        node(older).stop()
        backends.backends("shop").log.append(
            EventStreamRecord(
                ref = REF,
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.Place",
                commitTime = 1,
                events = listOf(EventRecord(PLACED, 1, """{"item":"book","quantity":7}""")),
                scope = Scope.NONE,
                appendId = "append-1",
            ),
        )
        val between = node(older)
        withTimeout(10.seconds) { while (rows().load(REF) == null) delay(5) }
        between.stop()
    }

    private suspend fun rebuiltByN1() = node(newer).context("shop").snapshotMaintenance!!.maintain()

    @Test
    fun `a batch read should give the log's state once N+1 rebuilt the row and the fill of N's ran out`(): Unit =
        runBlocking {
            snapshottedByN()
            getAll().assert().isEqualTo(OrderView("book", null))

            rebuiltByN1()
            clock.advance(Duration.ofSeconds(10))

            getAll().assert().isEqualTo(OrderView("book", 7))
        }

    @Test
    fun `a batch read should give the log's state once N+1 rebuilt the row and the fill of N's was evicted`(): Unit =
        runBlocking {
            snapshottedByN()
            getAll().assert().isEqualTo(OrderView("book", null))

            rebuiltByN1()
            caches.writerOf(OrderView::class.java).evict(KEY)

            getAll().assert().isEqualTo(OrderView("book", 7))
        }

    private suspend fun node(model: AggregateModel<Order>): ServiceNode {
        val node = ServiceNode(
            "shop-service",
            "node-${nodes.size + 1}",
            "node.internal:9090",
            listOf(model),
            manifest,
            backends,
            LoopbackClusterChannel(),
            // The snapshot maintenance runs only when the test drives it.
            options = fastNodeOptions().copyWith(
                snapshots = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
            ),
        )
        nodes += node
        node.start()
        return node
    }

    /** The shop's Manifest with what the models name: a node starts on no other. */
    private val manifest: Manifest = shopManifest().let { shop ->
        val context = shop.contexts.single()
        val listed = context.aggregates.single().copyWith(
            commands = Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle("shop", "order", it) },
            events = listOf(EventManifest("OrderPlaced", schema = Manifest.schemaRef("shop.OrderPlaced"))),
        )
        shop.copyWith(contexts = listOf(context.copyWith(aggregates = listOf(listed))))
    }

    private companion object {
        const val PLACED = "shop.order.OrderPlaced"
        val REF = ORDER.ref("t", "o-1")
        val KEY = StateKey("t", "o-1")
    }
}
