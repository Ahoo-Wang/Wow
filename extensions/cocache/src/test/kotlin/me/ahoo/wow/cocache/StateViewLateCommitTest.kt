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
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.spring.boot.CoCacheAutoConfiguration
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.read.QueryApi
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
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.read.StateMasks
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A state view sink that reaches a commit past the freshness bound ([StateViewSink.LATE]) evicts the key rather than
 * writing an older state or tombstone after a reader's ten-second fill has ended (#10621).
 */
class StateViewLateCommitTest {
    data class Placed(val item: String)
    data class Order(var item: String = "")

    private val order = aggregate<Order>("shop", "order") {
        initial { Order() }
        evolve<Placed> { item = it.item }
    }

    private val manifest: Manifest = shopManifest().let { shop ->
        val context = shop.contexts.single()
        val listed = context.aggregates.single().copyWith(
            commands = Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle("shop", "order", it) },
            events = listOf(EventManifest("Placed", schema = Manifest.schemaRef("shop.Placed"))),
        )
        shop.copyWith(contexts = listOf(context.copyWith(aggregates = listOf(listed))))
    }

    private val clock = ManualClock()
    private val sinkClock: Clock = clockOf(clock)
    private val backend = InMemoryBackend(clock)
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
    private val nodes = ArrayList<ServiceNode>()
    private val runtimes = ArrayList<CacheRuntime>()
    private val key = StateKey("t", "o-1")
    private val ref = ORDER.ref("t", "o-1")

    @AfterEach
    fun close() {
        runBlocking { nodes.forEach { it.stop() } }
        runtimes.forEach { it.close() }
    }

    private fun cachesOn(): StateViewCaches {
        val runtime = CacheRuntime.builder().backend(backend).clock(clock).build().also { runtimes += it }
        return StateViewCaches(CoCacheFactory(runtime)) { queryApiOf(snapshots) }
    }

    private fun sinkOn(caches: StateViewCaches): StateViewSink<OrderView> =
        StateViewSink(OrderView::class.java, caches.writerOf(OrderView::class.java), null, sinkClock)

    @Test
    fun `a backlog of five commits after a reader fill has ended never puts an older state back`() = runBlocking<Unit> {
        val backends = InMemoryBackends(partitions = 1)
        val log = backends.backends("shop").log
        for (version in 1..5) {
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = version,
                    commandId = "c-$version",
                    requestId = "r-$version",
                    commandType = "shop.order.Place",
                    commitTime = clock.nowMillis(),
                    events = listOf(EventRecord("shop.order.Placed", 1, """{"item":"v$version"}""")),
                    scope = Scope.NONE,
                ),
            )
        }

        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 5, "v5")
        val reader = cachesOn().of<OrderView>()
        // Reader fills the newest state (v5), then its ten-second fill lifetime ends.
        reader.get(key).assert().isEqualTo(OrderView("v5"))
        clock.advance(Duration.ofSeconds(11))

        val seen = CopyOnWriteArrayList<OrderView?>()
        // Inspect a reader's view between every commit of the sink's backlog, advancing past the fill TTL after each
        // observation so every subsequent commit meets an expired cache rather than a fresh fill.
        val observingMasks = object : StateMasks {
            override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): (JsonNode) -> JsonNode? = { node ->
                seen += runBlocking { reader.get(key) }
                clock.advance(Duration.ofSeconds(11))
                node
            }

            override fun eventMaskOf(
                type: AggregateType,
                event: String,
                revealsDisplay: Boolean,
            ): ((JsonNode) -> JsonNode?)? = null
        }

        val ownerCaches = cachesOn()
        val sink = sinkOn(ownerCaches)
        val node = ServiceNode(
            "shop-service",
            "node-1",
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
                ownerCaches,
                observingMasks,
                sinkClock,
            ).factory,
        ).also { nodes += it }

        node.start()
        withTimeout(10.seconds) {
            while (sink.markIn(0)?.version != 5) {
                delay(5)
            }
        }
        seen += reader.get(key)
        seen.assert().hasSize(6)
        seen.forEach { view -> view.assert().isEqualTo(OrderView("v5")) }
    }

    @Test
    fun `a lone late commit after a reader fill expires does not put the older state back`() = runBlocking<Unit> {
        val caches = cachesOn()
        val sink = sinkOn(caches)
        val reader = cachesOn().of<OrderView>()
        val commitTime = clock.nowMillis()
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 9, "v9")
        reader.get(key).assert().isEqualTo(OrderView("v9"))

        clock.advance(Duration.ofSeconds(11))
        sink.write(listOf(recordOf(ref, 4, """{"item":"v4"}""", commitTime = commitTime)))
        reader.get(key).assert().isEqualTo(OrderView("v9"))
    }

    @Test
    fun `a late commit evicts an older on-time state so readers load the current state instead of waiting an hour`() =
        runBlocking<Unit> {
            val caches = cachesOn()
            val sink = sinkOn(caches)
            val reader = cachesOn().of<OrderView>()
            sink.write(listOf(recordOf(ref, 3, """{"item":"v3"}""", commitTime = clock.nowMillis())))
            reader.get(key).assert().isEqualTo(OrderView("v3"))

            val v4CommitTime = clock.nowMillis()
            clock.advance(StateViewSink.LATE)
            coEvery { snapshots.state("o-1") } returns stateOf("o-1", 4, "v4")
            sink.write(listOf(recordOf(ref, 4, """{"item":"v4"}""", commitTime = v4CommitTime)))
            reader.get(key).assert().isEqualTo(OrderView("v4"))
        }

    @Test
    fun `a late deleting commit evicts rather than writing a stale tombstone over an expired fill`() =
        runBlocking<Unit> {
            val caches = cachesOn()
            val sink = sinkOn(caches)
            val reader = cachesOn().of<OrderView>()
            val deleteTime = clock.nowMillis()
            coEvery { snapshots.state("o-1") } returns stateOf("o-1", 9, "v9")
            reader.get(key).assert().isEqualTo(OrderView("v9"))

            // Fill expires; late v4 tombstone must not hide live v9.
            clock.advance(Duration.ofSeconds(11))
            sink.write(listOf(recordOf(ref, 4, null, commitTime = deleteTime)))
            reader.get(key).assert().isEqualTo(OrderView("v9"))

            // A late deleting commit over an on-time cached state still evicts it so readers see the owner's deletion.
            val other = StateKey("t", "o-2")
            val otherRef = ORDER.ref("t", "o-2")
            sink.write(listOf(recordOf(otherRef, 3, """{"item":"v3"}""", commitTime = clock.nowMillis())))
            reader.get(other).assert().isEqualTo(OrderView("v3"))
            val otherDeleteTime = clock.nowMillis()
            clock.advance(StateViewSink.LATE)
            coEvery { snapshots.state("o-2") } returns stateOf("o-2", 4, "gone", deleted = true)
            sink.write(listOf(recordOf(otherRef, 4, null, commitTime = otherDeleteTime)))
            reader.get(other).assert().isNull()
        }

    @Test
    fun `commits under five seconds from writtenAt write normally and commits at five seconds evict`() =
        runBlocking<Unit> {
            val caches = cachesOn()
            val sink = sinkOn(caches)
            val reader = cachesOn().of<OrderView>()
            val commitTime = clock.nowMillis()

            // Literal 4,999 ms behind: state and delete write normally for the owner's full TTL (1 hour).
            clock.advance(Duration.ofMillis(4_999L))
            sink.write(listOf(recordOf(ref, 1, """{"item":"on-time"}""", commitTime = commitTime)))
            reader.get(key).assert().isEqualTo(OrderView("on-time"))
            coVerify(exactly = 0) { snapshots.state("o-1") }
            val onTimeDeleted = StateKey("t", "o-del-1")
            sink.write(listOf(recordOf(ORDER.ref("t", "o-del-1"), 1, null, commitTime = commitTime)))
            reader.get(onTimeDeleted).assert().isNull()
            coVerify(exactly = 0) { snapshots.state("o-del-1") }

            // Literal 5,000 ms behind: state and delete evict instead of writing.
            val lateKey = StateKey("t", "o-2")
            val lateRef = ORDER.ref("t", "o-2")
            clock.advance(Duration.ofMillis(1L))
            coEvery { snapshots.state("o-2") } returns stateOf("o-2", 5, "from-owner")
            sink.write(listOf(recordOf(lateRef, 1, """{"item":"at-bound"}""", commitTime = commitTime)))
            reader.get(lateKey).assert().isEqualTo(OrderView("from-owner"))
            coVerify(exactly = 1) { snapshots.state("o-2") }
            val lateDeleted = StateKey("t", "o-del-2")
            coEvery { snapshots.state("o-del-2") } returns stateOf("o-del-2", 5, "still-live")
            sink.write(listOf(recordOf(ORDER.ref("t", "o-del-2"), 1, null, commitTime = commitTime)))
            reader.get(lateDeleted).assert().isEqualTo(OrderView("still-live"))
            coVerify(exactly = 1) { snapshots.state("o-del-2") }
        }

    @Test
    fun `freshness uses writtenAt header over declared commitTime`() = runBlocking<Unit> {
        val caches = cachesOn()
        val sink = sinkOn(caches)
        val reader = cachesOn().of<OrderView>()
        clock.advance(Duration.ofMinutes(10))
        val now = clock.nowMillis()

        // Declared @OccurredAt / imported commitTime is 10 minutes old, but writtenAt is fresh -> writes.
        val occurredKey = StateKey("t", "o-occ")
        sink.write(
            listOf(
                recordOf(
                    ORDER.ref("t", "o-occ"),
                    1,
                    """{"item":"occurred-fresh"}""",
                    commitTime = now - 600_000L,
                    headers = mapOf(EventStreamRecord.WRITTEN_AT to now.toString()),
                ),
            ),
        )
        reader.get(occurredKey).assert().isEqualTo(OrderView("occurred-fresh"))
        coVerify(exactly = 0) { snapshots.state("o-occ") }

        // Old writtenAt header evicts even when commitTime is current.
        val staleHeaderKey = StateKey("t", "o-stale-hdr")
        coEvery { snapshots.state("o-stale-hdr") } returns stateOf("o-stale-hdr", 5, "from-owner")
        sink.write(
            listOf(
                recordOf(
                    ORDER.ref("t", "o-stale-hdr"),
                    1,
                    """{"item":"stale-header"}""",
                    commitTime = now,
                    headers = mapOf(EventStreamRecord.WRITTEN_AT to (now - 5_000L).toString()),
                ),
            ),
        )
        reader.get(staleHeaderKey).assert().isEqualTo(OrderView("from-owner"))
    }

    @Test
    fun `commits five seconds or more ahead of the clock evict while nearer future commits write`() =
        runBlocking<Unit> {
            val caches = cachesOn()
            val sink = sinkOn(caches)
            val reader = cachesOn().of<OrderView>()
            val now = clock.nowMillis()

            // Future-dated commit (e.g. simulated schedule run): +4,999 ms writes, +5,000 ms evicts.
            val nearFutureKey = StateKey("t", "o-fut-ok")
            sink.write(
                listOf(
                    recordOf(
                        ORDER.ref("t", "o-fut-ok"),
                        1,
                        """{"item":"near-future"}""",
                        commitTime = now + 4_999L,
                    ),
                ),
            )
            reader.get(nearFutureKey).assert().isEqualTo(OrderView("near-future"))
            coVerify(exactly = 0) { snapshots.state("o-fut-ok") }

            val farFutureKey = StateKey("t", "o-fut-evict")
            coEvery { snapshots.state("o-fut-evict") } returns stateOf("o-fut-evict", 5, "from-owner")
            sink.write(
                listOf(
                    recordOf(
                        ORDER.ref("t", "o-fut-evict"),
                        1,
                        """{"item":"far-future"}""",
                        commitTime = now + 5_000L,
                    ),
                ),
            )
            reader.get(farFutureKey).assert().isEqualTo(OrderView("from-owner"))
        }

    @Test
    fun `a late unreadable state still fails view validation rather than evicting silently`() = runBlocking<Unit> {
        val caches = cachesOn()
        val sink = sinkOn(caches)
        val commitTime = clock.nowMillis()
        clock.advance(Duration.ofSeconds(11))
        assertThrows<JacksonException> {
            sink.write(listOf(recordOf(ref, 1, """{"wrong":1}""", commitTime = commitTime)))
        }
    }

    private suspend fun appendPlaced(
        backends: InMemoryBackends,
        version: Int,
        item: String,
        commitTime: Long,
    ) {
        backends.backends("shop").log.append(
            EventStreamRecord(
                ref = ref,
                version = version,
                commandId = "c-$version",
                requestId = "r-$version",
                commandType = "shop.order.Place",
                commitTime = commitTime,
                events = listOf(EventRecord("shop.order.Placed", 1, """{"item":"$item"}""")),
                scope = Scope.NONE,
            ),
        )
    }

    @Test
    fun `auto-configuration wires the Spring Clock bean into state view sinks`() {
        val autoClock = ManualClock()
        val autoBackend = InMemoryBackend(autoClock)
        val autoRuntime = CacheRuntime.builder().backend(autoBackend).clock(autoClock).build().also { runtimes += it }
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 5, "from-owner")

        ApplicationContextRunner()
            .withClassLoader(ContractClassLoader(javaClass.classLoader, ORDER_VIEWS))
            .withConfiguration(
                AutoConfigurations.of(CoCacheAutoConfiguration::class.java, WowCoCacheAutoConfiguration::class.java),
            )
            .withBean(CacheRuntime::class.java, { autoRuntime })
            .withBean(QueryApi::class.java, { queryApiOf(snapshots) })
            .withBean(Manifest::class.java, { manifest })
            .withBean(StateMasks::class.java, { NO_MASKS })
            .withBean(Clock::class.java, { clockOf(autoClock) })
            .withPropertyValues("cocache.backend=memory", "wow.cocache.publish=shop.order")
            .run { context ->
                context.startupFailure.assert().isNull()
                val published = context.getBean(PublishedSinks::class.java)
                val caches = context.getBean(StateViewCaches::class.java)
                val backends = InMemoryBackends(partitions = 1)
                runBlocking {
                    appendPlaced(backends, 1, "late", autoClock.nowMillis())
                    autoClock.advance(StateViewSink.LATE)
                    val node = ServiceNode(
                        "shop-service",
                        "node-auto",
                        "node.internal:9090",
                        listOf(order),
                        manifest,
                        backends,
                        LoopbackClusterChannel(),
                        options = fastNodeOptions(),
                        subscriptions = published.factory,
                    ).also { nodes += it }
                    val markSink = StateViewSink(
                        OrderView::class.java,
                        caches.writerOf(OrderView::class.java),
                        null,
                        clockOf(autoClock),
                    )
                    node.start()
                    withTimeout(10.seconds) {
                        while (markSink.markIn(0)?.version != 1) delay(5)
                    }
                    caches.of<OrderView>().get(key).assert().isEqualTo(OrderView("from-owner"))
                }
            }
    }

    @Test
    fun `auto-configuration falls back to UTC system clock when no unique Clock bean exists`() {
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 5, "from-owner")
        ApplicationContextRunner()
            .withClassLoader(ContractClassLoader(javaClass.classLoader, ORDER_VIEWS))
            .withConfiguration(
                AutoConfigurations.of(CoCacheAutoConfiguration::class.java, WowCoCacheAutoConfiguration::class.java),
            )
            .withBean(QueryApi::class.java, { queryApiOf(snapshots) })
            .withBean(Manifest::class.java, { manifest })
            .withBean(StateMasks::class.java, { NO_MASKS })
            .withBean("clockA", Clock::class.java, { EPOCH_CLOCK })
            .withBean("clockB", Clock::class.java, { Clock.systemUTC() })
            .withPropertyValues("cocache.backend=memory", "wow.cocache.publish=shop.order")
            .run { context ->
                context.startupFailure.assert().isNull()
                val published = context.getBean(PublishedSinks::class.java)
                val caches = context.getBean(StateViewCaches::class.java)
                val backends = InMemoryBackends(partitions = 1)
                runBlocking {
                    appendPlaced(backends, 1, "epoch-late", 0L)
                    val node = ServiceNode(
                        "shop-service",
                        "node-fallback",
                        "node.internal:9090",
                        listOf(order),
                        manifest,
                        backends,
                        LoopbackClusterChannel(),
                        options = fastNodeOptions(),
                        subscriptions = published.factory,
                    ).also { nodes += it }
                    val markSink = StateViewSink(
                        OrderView::class.java,
                        caches.writerOf(OrderView::class.java),
                        null,
                        EPOCH_CLOCK,
                    )
                    node.start()
                    withTimeout(10.seconds) {
                        while (markSink.markIn(0)?.version != 1) delay(5)
                    }
                    caches.of<OrderView>().get(key).assert().isEqualTo(OrderView("from-owner"))
                }
            }
    }
}
