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

import io.lettuce.core.RedisURI
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.redis.RedisBackend
import me.ahoo.cocache.redis.RedisBackendOptions
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.cocache.api.StateViewCache
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.ResolvableType
import org.testcontainers.containers.GenericContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.Enumeration
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A state view of `shop.order` for Redis sink and auto-configuration integration tests. */
@StateView("shop.order")
data class RedisSinkOrderView(val item: String, val secretTag: String? = null)

/**
 * End-to-end Redis container integration tests for [StateViewSink], [StateViewCaches], and
 * [WowCoCacheAutoConfiguration]: versioned writes, tombstones, schema-fingerprint mismatch eviction,
 * Spring Boot auto-configured beans, publish/ttl parsing, `NodeQueryApi` precedence, and fail-closed checks.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisCoCacheSinkAndAutoConfigurationTest {
    private val redis = GenericContainer(REDIS_IMAGE).withExposedPorts(REDIS_PORT).also { it.start() }
    private val order = AggregateType("shop", "order")

    private fun newRuntime(): CacheRuntime = CacheRuntime.builder().backend(
        RedisBackend.standalone(
            RedisURI.create(redis.host, redis.getMappedPort(REDIS_PORT)),
            RedisBackendOptions(clientName = "wow-cocache-it-" + UUID.randomUUID()),
        ),
    ).build()

    private fun keyOf(): StateKey = StateKey("t1", UUID.randomUUID().toString())

    private val epochClock: Clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)

    private fun recordOf(
        key: StateKey,
        version: Int,
        state: String?,
        deleted: Boolean = false,
        fingerprint: String = "fp-1",
        commitTime: Long = version.toLong(),
    ): StateEventRecord = StateEventRecord.of(
        ref = order.ref(key.tenantId, key.id),
        version = version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Update",
        commitTime = commitTime,
        events = listOf(StateEventPayload.of("Updated", 1, WowJson.mapper.readTree("{}"))),
        state = state?.let { PublishedState.of(version, fingerprint, WowJson.mapper.readTree(it)) },
        deleted = deleted,
        appendId = "append-$version",
    )

    private suspend fun <T> reads(expected: T, read: suspend () -> T) {
        var last = read()
        withTimeoutOrNull(SETTLED) {
            while (last != expected) {
                delay(POLL)
                last = read()
            }
        }
        last.assert().isEqualTo(expected)
    }

    /** [rows] whose every list reports itself `current` to [listener] before its first row. */
    private fun currentlyListed(
        rows: TenantSnapshotQueries<ObjectNode>,
        listener: FreshnessListener,
    ): TenantSnapshotQueries<ObjectNode> = object : TenantSnapshotQueries<ObjectNode> by rows {
        override fun list(query: ListQuery): Flow<Snapshot<ObjectNode>> =
            rows.list(query).onStart { listener.read(ReadFreshness.CURRENT) }
    }

    @AfterAll
    fun close() {
        redis.stop()
    }

    @Test
    @Suppress("LongMethod")
    fun `StateViewSink writes versioned commits, enforces tombstones, and evicts on fingerprint mismatch on Redis`(): Unit =
        runBlocking {
            val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
            val api: TenantQueryApi = mockk {
                every { tenant(any()) } answers {
                    mockk<SubscriptionQueries> {
                        fun observed(listener: FreshnessListener): SubscriptionQueries = mockk {
                            every { snapshots(order) } returns currentlyListed(snapshots, listener)
                        }
                        every { snapshots(order) } returns snapshots
                        every { observing(any()) } answers { observed(firstArg()) }
                        every { (this@mockk as Queries).observing(any()) } answers { observed(firstArg()) }
                    }
                }
            }
            newRuntime().use { ownerRuntime ->
                newRuntime().use { readerRuntime ->
                    val ownerCaches = StateViewCaches(CoCacheFactory(ownerRuntime)) { api }
                    val readerCaches = StateViewCaches(CoCacheFactory(readerRuntime)) { api }
                    val writer = ownerCaches.writerOf(RedisSinkOrderView::class.java, Duration.ofMinutes(5))
                    val sink = StateViewSink(
                        RedisSinkOrderView::class.java,
                        writer,
                        mask = null,
                        clock = epochClock,
                        schemaFingerprint = "fp-1",
                    )

                    val k1 = keyOf()
                    sink.write(
                        listOf(
                            recordOf(k1, 1, """{"item":"book"}"""),
                            recordOf(k1, 2, """{"item":"pen"}"""),
                        ),
                    )
                    reads(RedisSinkOrderView("pen")) { readerCaches.of<RedisSinkOrderView>().get(k1) }

                    // Stale replay does not roll back v2
                    sink.write(listOf(recordOf(k1, 1, """{"item":"book"}""")))
                    readerCaches.of<RedisSinkOrderView>().get(k1).assert().isEqualTo(RedisSinkOrderView("pen"))

                    // Deleting commit writes tombstone not undone by replay
                    sink.write(listOf(recordOf(k1, 3, null, deleted = true)))
                    reads(null) { readerCaches.of<RedisSinkOrderView>().get(k1) }
                    sink.write(listOf(recordOf(k1, 2, """{"item":"pen"}""")))
                    readerCaches.of<RedisSinkOrderView>().get(k1).assert().isNull()
                    sink.toString().assert().contains("wow.shop.order")

                    // Missing state on non-deleting commit fails
                    assertThrownBy<IllegalStateException> {
                        runBlocking { sink.write(listOf(recordOf(keyOf(), 1, null))) }
                    }

                    // Mismatched schema fingerprint evicts stale entry so reader loads masked v2 from owner
                    val k2 = keyOf()
                    coEvery { snapshots.state(k2.id) } returns Snapshot.of(
                        order.ref(k2.tenantId, k2.id),
                        2,
                        Scope.NONE,
                        emptyMap(),
                        false,
                        null,
                        0,
                        0,
                        WowJson.mapper.readTree("""{"item":"lamp","secretTag":"***"}""") as ObjectNode,
                    )
                    sink.write(listOf(recordOf(k2, 1, """{"item":"lamp-old"}""", fingerprint = "fp-1")))
                    reads(RedisSinkOrderView("lamp-old")) { readerCaches.of<RedisSinkOrderView>().get(k2) }

                    sink.write(
                        listOf(
                            recordOf(k2, 2, """{"item":"lamp","secretTag":"raw"}""", fingerprint = "fp-2"),
                        ),
                    )
                    reads(RedisSinkOrderView("lamp", "***")) { readerCaches.of<RedisSinkOrderView>().get(k2) }

                    // Batch getAll against Redis and owner miss fill
                    val k3 = keyOf()
                    every { snapshots.list(any()) } returns flowOf(
                        Snapshot.of(
                            order.ref(k3.tenantId, k3.id),
                            1,
                            Scope.NONE,
                            emptyMap(),
                            false,
                            null,
                            0,
                            0,
                            WowJson.mapper.readTree("""{"item":"desk"}""") as ObjectNode,
                        ),
                    )
                    val batch = readerCaches.of<RedisSinkOrderView>().getAll(listOf(k2, k3))
                    batch[k2].assert().isEqualTo(RedisSinkOrderView("lamp", "***"))
                    batch[k3].assert().isEqualTo(RedisSinkOrderView("desk"))

                    // Late commit (>= 5s old) evicts rather than writing an older state back onto Redis (#10621).
                    val k4 = keyOf()
                    coEvery { snapshots.state(k4.id) } returns Snapshot.of(
                        order.ref(k4.tenantId, k4.id),
                        9,
                        Scope.NONE,
                        emptyMap(),
                        false,
                        null,
                        0,
                        0,
                        WowJson.mapper.readTree("""{"item":"newest-v9"}""") as ObjectNode,
                    )
                    val lateSink = StateViewSink(
                        RedisSinkOrderView::class.java,
                        writer,
                        mask = null,
                        clock = Clock.fixed(Instant.ofEpochMilli(10_000), ZoneOffset.UTC),
                        schemaFingerprint = "fp-1",
                    )
                    lateSink.write(listOf(recordOf(k4, 4, """{"item":"stale-v4"}""", commitTime = 0)))
                    readerCaches.of<RedisSinkOrderView>().get(k4).assert().isEqualTo(RedisSinkOrderView("newest-v9"))
                }
            }
        }

    @Test
    @Suppress("LongMethod")
    fun `WowCoCacheAutoConfiguration wires StateViewCache and masked PublishedSinks against real Redis`(): Unit =
        runBlocking {
            val viewClass = RedisSinkOrderView::class.java.name
            val contractLoader = ContractViewsClassLoader(javaClass.classLoader, listOf(viewClass))
            val cacheType = ResolvableType.forClassWithGenerics(
                StateViewCache::class.java,
                RedisSinkOrderView::class.java,
            )
            val manifest = Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                name = "order",
                                state = StateManifest(
                                    schema = Manifest.schemaRef("shop.OrderState"),
                                    fingerprint = "fp-1",
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val masks = object : StateMasks {
                override fun stateMaskOf(
                    type: AggregateType,
                    revealsDisplay: Boolean,
                ): (JsonNode) -> JsonNode? = { node ->
                    (node.deepCopy() as ObjectNode).apply {
                        if (has("secretTag")) put("secretTag", "******")
                    }
                }

                override fun eventMaskOf(
                    type: AggregateType,
                    event: String,
                    revealsDisplay: Boolean,
                ): ((JsonNode) -> JsonNode?)? = null
            }
            val model = mockk<AggregateModel<Any>> {
                every { type } returns order
            }
            val nodeApi = mockk<NodeQueryApi>()
            val fallbackApi = mockk<QueryApi>()
            val key = keyOf()

            fun runnerWith(runtime: CacheRuntime): ApplicationContextRunner = ApplicationContextRunner()
                .withClassLoader(contractLoader)
                .withConfiguration(AutoConfigurations.of(WowCoCacheAutoConfiguration::class.java))
                .withBean(CacheRuntime::class.java, { runtime })
                .withBean(Manifest::class.java, { manifest })
                .withBean("peerQueryApi", QueryApi::class.java, { fallbackApi })
                .withBean("wowQueryApi", NodeQueryApi::class.java, { nodeApi })

            // Auto-configured publish + TTL + StateMasks registers sink subscription and masked Redis writes
            newRuntime().use { runtime ->
                runnerWith(runtime)
                    .withBean(StateMasks::class.java, { masks })
                    .withPropertyValues(
                        "wow.cocache.publish=shop.order",
                        "wow.cocache.ttl=5m",
                    )
                    .run { context ->
                        context.startupFailure.assert().isNull()
                        val cache = context.getBeanProvider<StateViewCache<RedisSinkOrderView>>(cacheType).getObject()
                        cache.name.assert().isEqualTo("wow.shop.order")
                        val published = context.getBean(PublishedSinks::class.java)
                        published.factory.stateReaders("shop", listOf(model))
                            .assert().isEqualTo(mapOf("wow.cocache-sink.order" to setOf(order)))

                        val caches = context.getBean(StateViewCaches::class.java)
                        val maskedSink = StateViewSink(
                            RedisSinkOrderView::class.java,
                            caches.writerOf(RedisSinkOrderView::class.java, Duration.ofMinutes(5)),
                            mask = masks.stateMaskOf(order, revealsDisplay = false),
                            clock = epochClock,
                            schemaFingerprint = "fp-1",
                        )
                        runBlocking {
                            maskedSink.write(
                                listOf(
                                    recordOf(
                                        key,
                                        1,
                                        """{"item":"sofa","secretTag":"top-secret"}""",
                                        fingerprint = "fp-1",
                                    ),
                                ),
                            )
                            cache.get(key).assert().isEqualTo(RedisSinkOrderView("sofa", "******"))
                        }
                    }
            }

            // Missing StateMasks fails closed when wow.cocache.publish is non-empty
            newRuntime().use { runtime ->
                runnerWith(runtime)
                    .withPropertyValues("wow.cocache.publish[0]=shop.order")
                    .run { context ->
                        context.startupFailure.assert().isNotNull()
                        hasCause<WowConfigurationException>(context.startupFailure).assert().isTrue()
                    }
            }

            // Unknown aggregate in wow.cocache.publish fails closed
            newRuntime().use { runtime ->
                runnerWith(runtime)
                    .withBean(StateMasks::class.java, { masks })
                    .withPropertyValues("wow.cocache.publish[0]=shop.unknown")
                    .run { context ->
                        context.startupFailure.assert().isNotNull()
                        hasCause<WowConfigurationException>(context.startupFailure).assert().isTrue()
                    }
            }
        }

    private inline fun <reified T : Throwable> hasCause(error: Throwable?): Boolean {
        var cur = error
        while (cur != null) {
            if (cur is T) return true
            cur = cur.cause
        }
        return false
    }

    private class ContractViewsClassLoader(
        parent: ClassLoader,
        private val viewClasses: List<String>,
    ) : ClassLoader(parent) {
        override fun getResources(name: String): Enumeration<URL> {
            if (name != PeerContracts.STATE_VIEWS_RESOURCE) {
                return super.getResources(name)
            }
            val bytes = (listOf("#format 1") + viewClasses).joinToString("\n", postfix = "\n").toByteArray()
            val url = URL.of(
                URI("memory", "cocache-it", "/${PeerContracts.STATE_VIEWS_RESOURCE}", null),
                object : URLStreamHandler() {
                    override fun openConnection(u: URL): URLConnection = object : URLConnection(u) {
                        override fun connect() = Unit
                        override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
                    }
                },
            )
            return Collections.enumeration(listOf(url))
        }
    }

    private companion object {
        const val REDIS_IMAGE = "redis:7.4-alpine"
        const val REDIS_PORT = 6379
        val POLL = 25.milliseconds
        val SETTLED = 5.seconds
    }
}
