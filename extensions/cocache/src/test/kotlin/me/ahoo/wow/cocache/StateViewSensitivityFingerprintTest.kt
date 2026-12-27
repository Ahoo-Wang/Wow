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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.test.query.MemoryQueries
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Adding, removing, or changing `@Sensitive` on an existing field keeps the JSON shape fingerprint
 * (`StateJson.fingerprint`) unchanged for snapshot compatibility, yet must be detected by `StateViewSink` so an older
 * node without the new mask evicts instead of writing raw sensitive data into Redis.
 */
class StateViewSensitivityFingerprintTest {
    data class PlainCustomer(var name: String = "", var phone: String = "", var secret: String = "")

    data class MaskedCustomer(
        var name: String = "",
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        var phone: String = "",
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        var secret: String = "",
    )

    data class Register(val name: String, val phone: String, val secret: String)

    data class Registered(val name: String, val phone: String, val secret: String)

    private fun newerModel() = aggregate<MaskedCustomer>("shop", "customer") {
        initial { MaskedCustomer() }
        decide<Register>(Creation.ALLOWED) { _, cmd ->
            Decision.events(Registered(cmd.name, cmd.phone, cmd.secret))
        }
        evolve<Registered> {
            name = it.name
            phone = it.phone
            secret = it.secret
        }
    }

    private fun newerManifest(shapeFingerprint: String): Manifest {
        val base = customerManifest()
        val ctx = base.contexts.single()
        val agg = ctx.aggregates.single()
        val commands = listOf(
            CommandManifest("Register", schema = Manifest.schemaRef("Register"), creation = Creation.ALLOWED),
        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle("shop", "customer", it) }
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    name = ctx.name,
                    aggregates = listOf(
                        AggregateManifest(
                            name = agg.name,
                            state = StateManifest(agg.state.schema, fingerprint = shapeFingerprint),
                            commands = commands,
                            events = listOf(EventManifest("Registered", schema = Manifest.schemaRef("Registered"))),
                            queries = agg.queries,
                        ),
                    ),
                ),
            ),
            defs = base.defs + mapOf(
                "Register" to mapOf("type" to "object"),
                "Registered" to mapOf("type" to "object"),
            ),
        )
    }

    private fun olderManifest(shapeFingerprint: String): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "customer",
                        state = StateManifest(
                            schema = Manifest.schemaRef("shop.CustomerState"),
                            fingerprint = shapeFingerprint,
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "shop.CustomerState" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "name" to mapOf("type" to "string"),
                    "phone" to mapOf("type" to "string"),
                    "secret" to mapOf("type" to "string"),
                ),
            ),
        ),
    )

    private suspend fun captureNewerRecord(newerManifest: Manifest): StateEventRecord {
        val model = newerModel()
        val captured = CompletableDeferred<StateEventRecord>()
        val capturingSink = PublishedSinks(
            published = mapOf("shop" to listOf(PublishedManifest("customer", "wow.shop.customer.state", true))),
            processor = "test.capture",
            masks = null,
        ) { _, _ ->
            Sink { records -> records.firstOrNull()?.let { captured.complete(it) } }
        }
        val node = ServiceNode(
            "shop-service",
            "newer-node",
            "newer.internal:9090",
            listOf(model),
            newerManifest,
            InMemoryBackends(partitions = 1),
            LoopbackClusterChannel(),
            subscriptions = capturingSink.factory,
        )
        node.start()
        return try {
            val ref = CUSTOMER.ref("t", "c-1")
            node.context("shop").kernel.execute(
                model,
                Command("c-1", "r-1", ref, Register("Ann", "13812345678", "s3cr3t"), scope = Scope.NONE),
            )
            withTimeout(5.seconds) { captured.await() }
        } finally {
            node.stop()
        }
    }

    @Test
    fun `older sink without newly added Sensitive annotation evicts instead of writing unmasked value`() =
        runBlocking<Unit> {
            val shapeFingerprint = StateJson.fingerprint(PlainCustomer::class.java)
            StateJson.fingerprint(MaskedCustomer::class.java).assert().isEqualTo(shapeFingerprint)

            val newerManifest = newerManifest(shapeFingerprint)
            val olderManifest = olderManifest(shapeFingerprint)
            val recordFromNewerNode = captureNewerRecord(newerManifest)

            val owner = MemoryQueries(newerManifest, mapOf(CUSTOMER to CustomerView::class.java))
                .snapshot(CUSTOMER, "c-1", CustomerView("Ann", "13812345678", "s3cr3t"), tenantId = "t")

            runtimeOn(InMemoryBackend()).use { cacheRuntime ->
                val nodeCaches = StateViewCaches(CoCacheFactory(cacheRuntime)) { owner }
                val olderSink = WowCoCacheAutoConfiguration.sinksByTypeOf(
                    publish = listOf("shop.customer"),
                    ttl = HOUR,
                    manifest = olderManifest,
                    views = mapOf(CUSTOMER to CustomerView::class.java),
                    caches = nodeCaches,
                    masks = PayloadMasks(olderManifest),
                    clock = Clock.systemUTC(),
                ).getValue(CUSTOMER)

                olderSink.write(listOf(recordFromNewerNode))
                nodeCaches.of<CustomerView>().get(StateKey("t", "c-1")).assert()
                    .isEqualTo(CustomerView("Ann", "138****5678", "******"))
            }
        }

    /** Release N, whose `customer` declares nothing sensitive, and N+1, which masks its phone, over one shared cache. */
    @Test
    fun `an owner of the release before evicts what it would write unmasked, from when the newer one is there until it is gone`() =
        runBlocking<Unit> {
            val clock = ManualClock()
            val backend = InMemoryBackend(clock)
            val key = StateKey("t", "c-1")
            val owner = mockk<TenantSnapshotQueries<ObjectNode>>()

            fun record(version: Int): StateEventRecord = recordOf(
                CUSTOMER.ref("t", "c-1"),
                version,
                """{"name":"v$version","phone":"13812345678","secret":"s"}""",
                commitTime = clock.nowMillis(),
            )

            // What a miss reads now: the newer release's owner, at the version.
            fun answers(version: Int) = coEvery { owner.state("c-1") } returns
                rawStateOf("c-1", version, """{"name":"read","phone":"138****5678","secret":"s"}""", CUSTOMER)

            runtimeOn(backend).use { first ->
                runtimeOn(backend).use { second ->
                    val (olderCaches, newerCaches) = listOf(first, second)
                        .map { StateViewCaches(CoCacheFactory(it)) { queryApiOf(owner, CUSTOMER) } }
                    suspend fun cached() = checkNotNull(newerCaches.of<CustomerView>().get(key))
                    val older = StateViewSink(
                        CustomerView::class.java,
                        olderCaches.writerOf(CustomerView::class.java, HOUR),
                        mask = null,
                        clock = clockOf(clock),
                        sensitivityFingerprint = "release-n",
                    )
                    val newer = StateViewSink(
                        CustomerView::class.java,
                        newerCaches.writerOf(CustomerView::class.java, HOUR),
                        mask = { state -> (state as ObjectNode).put("phone", "masked") },
                        clock = clockOf(clock),
                        sensitivityFingerprint = "release-n+1",
                    )
                    val lines = LoggerLines(StateViewSink::class.java)

                    // Alone, the release before writes as it masks.
                    older.write(listOf(record(1)))
                    cached().assert().isEqualTo(CustomerView("v1", "13812345678", "s"))

                    // A partition starts on the newer release: it is announced before it writes anything.
                    newer.markIn(0).assert().isNull()
                    clock.advance(StateViewSensitivities.REFRESH)
                    answers(2)
                    older.write(listOf(record(2)))
                    cached().assert().isEqualTo(CustomerView("read", "138****5678", "s"))
                    // Neither writes while both are there.
                    answers(3)
                    newer.write(listOf(record(3)))
                    cached().name.assert().isEqualTo("read")
                    lines.of(Level.WARN).assert().hasSize(2)

                    // The release before stopped, and its lease ran out: the newer one writes, masked by its own rules.
                    clock.advance(StateViewSensitivities.LEASE)
                    newer.write(listOf(record(4), record(5)))
                    cached().assert().isEqualTo(CustomerView("v5", "masked", "s"))
                    lines.of(Level.INFO).assert().hasSize(1)
                    lines.of(Level.WARN).assert().hasSize(2)
                    lines.close()
                }
            }
        }

    /** What [type]'s logger logs from now on. */
    private class LoggerLines(type: Class<*>) : AutoCloseable {
        private val logger = LoggerFactory.getLogger(type) as Logger
        private val appender = ListAppender<ILoggingEvent>().apply { start() }.also { logger.addAppender(it) }

        fun of(level: Level): List<String> = appender.list.filter { it.level == level }.map { it.formattedMessage }

        override fun close() {
            logger.detachAppender(appender)
        }
    }
}
