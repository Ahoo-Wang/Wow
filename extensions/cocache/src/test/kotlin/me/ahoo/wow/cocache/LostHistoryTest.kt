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

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.seconds

/**
 * The owner's node after its log was restored to an earlier point and the shared cache was not cleared (#10449): it
 * refuses to start, naming the type, until the cache is cleared; the readers then get the restored states.
 */
class LostHistoryTest {
    data class Placed(val item: String)
    data class Order(var item: String = "")

    private val order = aggregate<Order>("shop", "order") {
        initial { Order() }
        evolve<Placed> { item = it.item }
    }

    /** The shop's Manifest with what [order] names: a node starts on no other. */
    private val manifest: Manifest = shopManifest().let { shop ->
        val context = shop.contexts.single()
        val listed = context.aggregates.single().copyWith(
            commands = Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle("shop", "order", it) },
            events = listOf(EventManifest("Placed", schema = Manifest.schemaRef("shop.Placed"))),
        )
        shop.copyWith(contexts = listOf(context.copyWith(aggregates = listOf(listed))))
    }
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
    private val nodes = ArrayList<ServiceNode>()
    private val runtimes = ArrayList<CacheRuntime>()

    /** An order of partition 0 and one of partition 1. */
    private val ids = (0 until PARTITIONS).map { partition ->
        generateSequence(1) { it + 1 }.map { "o-$it" }
            .first { Partitioner.partitionOf(ORDER.ref("t", it), PARTITIONS) == partition }
    }

    @AfterEach
    fun close() {
        runBlocking { nodes.forEach { it.stop() } }
        runtimes.forEach { it.close() }
    }

    private fun cachesOn(shared: InMemoryBackend): StateViewCaches {
        val runtime = runtimeOn(shared).also { runtimes += it }
        return StateViewCaches(CoCacheFactory(runtime)) { queryApiOf(snapshots) }
    }

    private fun node(backends: InMemoryBackends, caches: StateViewCaches): ServiceNode = ServiceNode(
        "shop-service",
        "node-${nodes.size + 1}",
        "node.internal:9090",
        listOf(order),
        manifest,
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = WowCoCacheAutoConfiguration.sinksOf(
            listOf("shop.order"),
            HOUR,
            manifest,
            mapOf(ORDER to OrderView::class.java),
            caches,
            NO_MASKS,
            EPOCH_CLOCK,
        ).factory,
    ).also { nodes += it }

    private suspend fun EventLog.commit(id: String, version: Int, item: String?) {
        val event = if (item == null) {
            EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}")
        } else {
            EventRecord("shop.order.Placed", 1, """{"item":"$item"}""")
        }
        append(
            EventStreamRecord(
                ref = ORDER.ref("t", id),
                version = version,
                commandId = "c-$id-$version-$item",
                requestId = "r-$id-$version-$item",
                commandType = "shop.order.Place",
                commitTime = version.toLong(),
                events = listOf(event),
                scope = Scope.NONE,
                appendId = "append-$id-$version-$item",
            ),
        )
    }

    /** A log restored to its first [kept] commits of each partition. */
    private suspend fun EventLog.restored(vararg kept: Int): InMemoryBackends {
        val to = InMemoryBackends(PARTITIONS)
        kept.forEachIndexed { partition, commits ->
            tail(partition).take(commits).toList().forEach { to.backends("shop").log.append(it.stream) }
        }
        return to
    }

    private suspend fun eventually(condition: suspend () -> Boolean) = withTimeout(10.seconds) {
        while (!condition()) delay(5)
    }

    private suspend fun StateViewCaches.item(id: String): String? = of<OrderView>().get(StateKey("t", id))?.item

    /** The owner's log at [ids] with two versions each, the second of the last one [last], and all of it cached. */
    private suspend fun filled(shared: InMemoryBackend, last: String?): EventLog {
        val backends = InMemoryBackends(PARTITIONS)
        val log = backends.backends("shop").log
        ids.forEach { log.commit(it, 1, "first") }
        log.commit(ids[0], 2, "second")
        log.commit(ids[1], 2, last)
        val caches = cachesOn(shared)
        val sink = StateViewSink(OrderView::class.java, caches.writerOf(OrderView::class.java), null, EPOCH_CLOCK)
        val node = node(backends, caches)
        node.start()
        eventually { (0 until PARTITIONS).map { sink.markIn(it)?.version } == listOf(2, 2) }
        ids.forEach { id -> coEvery { snapshots.state(id) } returns stateOf(id, 1, "first") }
        eventually { caches.item(ids[0]) == "second" && caches.item(ids[1]) == last }
        node.stop()
        return log
    }

    private fun refusedThenCleared(last: String?): Unit = runBlocking {
        val shared = InMemoryBackend()
        val restored = filled(shared, last).restored(2, 1)
        // Neither lost commit is followed by another: only the start can tell.
        val refused = assertThrows<IllegalStateException> { node(restored, cachesOn(shared)).start() }
        refused.message.assert().contains("wow.cocache-sink.order partition 1", "shop.order/t/${ids[1]}@2")
            .contains("cocache:wow.shop.order:*").doesNotContain("partition 0")
        // Cleared: the shared cache holds nothing of the type.
        val cleared = InMemoryBackend()
        val caches = cachesOn(cleared)
        node(restored, caches).start()
        eventually { caches.item(ids[0]) == "second" }
        caches.item(ids[1]).assert().isEqualTo("first")
    }

    @Test
    fun `a lost commit in one partition alone should refuse the start until the cache is cleared`() =
        refusedThenCleared("lost")

    @Test
    fun `a lost deletion should refuse the start, and the aggregate is read again once the cache is cleared`() =
        refusedThenCleared(null)

    @Test
    fun `a log that holds what the cache names should start`() = runBlocking<Unit> {
        val shared = InMemoryBackend()
        val whole = filled(shared, "third").restored(2, 2)
        val caches = cachesOn(shared)
        node(whole, caches).start()
        caches.item(ids[1]).assert().isEqualTo("third")
    }

    private companion object {
        const val PARTITIONS = 2
    }
}
