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

package me.ahoo.wow.clickhouse

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.GenericRecord
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.clickhouse.query.ClickHouseExecutor
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkProvider
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.clickhouse.sink.ClickHouseStatements
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.store.StoreResources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

class ClickHouseServerVersionTest {
    private fun captureLogs(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(ClickHouseServerVersion::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            runBlocking { block() }
            appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
    }

    @Test
    fun `parse handles standard, 4-part, rc, alpine, and invalid strings`() {
        ClickHouseServerVersion.parse("25.3.14.14").assert().isEqualTo(ClickHouseServerVersion.Parsed(25, 3))
        ClickHouseServerVersion.parse("25.3.0").assert().isEqualTo(ClickHouseServerVersion.Parsed(25, 3))
        ClickHouseServerVersion.parse("25.2.9").assert().isEqualTo(ClickHouseServerVersion.Parsed(25, 2))
        ClickHouseServerVersion.parse("25.3.0-rc1").assert().isEqualTo(ClickHouseServerVersion.Parsed(25, 3))
        ClickHouseServerVersion.parse("24.8.1.1-alpine").assert().isEqualTo(ClickHouseServerVersion.Parsed(24, 8))

        ClickHouseServerVersion.parse(null).assert().isNull()
        ClickHouseServerVersion.parse("").assert().isNull()
        ClickHouseServerVersion.parse("   ").assert().isNull()
        ClickHouseServerVersion.parse("25").assert().isNull()
        ClickHouseServerVersion.parse("unknown").assert().isNull()
        ClickHouseServerVersion.parse("99999999999999999999.3").assert().isNull()
        ClickHouseServerVersion.parse("25.99999999999999999999").assert().isNull()
    }

    @Test
    fun `isSupported checks documented minimum ClickHouse 25_3`() {
        ClickHouseServerVersion.isSupported(ClickHouseServerVersion.Parsed(24, 12)).assert().isFalse()
        ClickHouseServerVersion.isSupported(ClickHouseServerVersion.Parsed(25, 2)).assert().isFalse()
        ClickHouseServerVersion.isSupported(ClickHouseServerVersion.Parsed(25, 3)).assert().isTrue()
        ClickHouseServerVersion.isSupported(ClickHouseServerVersion.Parsed(25, 4)).assert().isTrue()
        ClickHouseServerVersion.isSupported(ClickHouseServerVersion.Parsed(26, 1)).assert().isTrue()
    }

    @Test
    fun `check warns below minimum, logs debug at or above minimum, degrades on errors, and rethrows cancellation`() {
        val belowEvents = captureLogs {
            ClickHouseServerVersion.check { "25.2.9.42" }
        }
        val warnings = belowEvents.filter { it.level == Level.WARN }
        warnings.size.assert().isEqualTo(1)
        warnings.single().formattedMessage.assert()
            .contains("ClickHouse")
            .contains("25.2.9.42")
            .contains("25.3")

        val supportedEvents = captureLogs {
            ClickHouseServerVersion.check { "25.3.0" }
            ClickHouseServerVersion.check { "25.3.14.14" }
            ClickHouseServerVersion.check { "25.3.0-rc1" }
        }
        supportedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        supportedEvents.count { it.level == Level.DEBUG && "supported version" in it.formattedMessage }
            .assert().isEqualTo(3)

        val degradedEvents = captureLogs {
            ClickHouseServerVersion.check { "unrecognized" }
            ClickHouseServerVersion.check { null }
            ClickHouseServerVersion.check { error("access denied") }
        }
        degradedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        degradedEvents.count { it.level == Level.DEBUG }.assert().isEqualTo(3)

        assertThrows<CancellationException> {
            runBlocking { ClickHouseServerVersion.check { throw CancellationException("cancelled") } }
        }.message.assert().isEqualTo("cancelled")
    }

    @Test
    fun `ClientStatements and ClickHouseSinks probe server version at most once`() {
        val record = mockk<GenericRecord> {
            every { getString("version") } returns "25.2.9.1"
        }
        val capturedSettings = mutableListOf<com.clickhouse.client.api.query.QuerySettings>()
        val client = mockk<Client> {
            every { queryAll(ClickHouseServerVersion.VERSION_QUERY, capture(capturedSettings)) } returns listOf(record)
        }
        runBlocking {
            ClientStatements(client, dispatcher = Dispatchers.Unconfined).serverVersion().assert().isEqualTo("25.2.9.1")
        }
        capturedSettings.single().allSettings.mapKeys { it.key.substringAfterLast("clickhouse_setting_") }
            .assert().containsAllEntriesOf(ClickHouseMetadata.READ_SETTINGS)
        val emptyClient = mockk<Client> {
            every {
                queryAll(
                    ClickHouseServerVersion.VERSION_QUERY,
                    any<com.clickhouse.client.api.query.QuerySettings>(),
                )
            } returns emptyList()
        }
        runBlocking {
            ClientStatements(emptyClient, dispatcher = Dispatchers.Unconfined).serverVersion().assert().isNull()
        }

        val manifest = Manifest(
            service = ServiceInfo("shop-service"),
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(name = "order", state = StateManifest(schema = "#/\$defs/OrderState")),
                        AggregateManifest(name = "cart", state = StateManifest(schema = "#/\$defs/CartState")),
                    ),
                ),
            ),
        )
        val statements = mockk<ClickHouseStatements>(relaxed = true) {
            coEvery { serverVersion() } returns "25.2.9"
        }
        val sinks = ClickHouseSinks(statements, manifest, ClickHouseSinkOptions(ddl = Ddl.NONE))
        val sinkEvents = captureLogs {
            sinks.sinkOf("shop", "order").prepare()
            sinks.sinkOf("shop", "cart").prepare()
        }
        sinkEvents.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
        sinkEvents.single { it.level == Level.WARN }.formattedMessage.assert().contains("25.2.9").contains("25.3")
        coVerify(exactly = 1) { statements.serverVersion() }
    }

    @Test
    fun `ClickHouseExecutor and ClickHouseDatasetBindings probe server version at most once`() {
        fun jsonResponse(vararg lines: String): CompletableFuture<QueryResponse> {
            val payload = lines.joinToString("\n", postfix = "\n").toByteArray()
            val response = mockk<QueryResponse>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(payload)
            }
            return CompletableFuture.completedFuture(response)
        }

        val queryClient = mockk<Client>(relaxed = true) {
            every {
                query(ClickHouseServerVersion.VERSION_QUERY, any<Map<String, Any>>(), any<QuerySettings>())
            } answers { jsonResponse("""{"version":"24.12.1.1"}""") }
            every {
                query(
                    match { it.startsWith("SELECT engine, engine_full FROM system.tables") },
                    any<Map<String, Any>>(),
                    any<QuerySettings>(),
                )
            } answers { jsonResponse("""{"engine":"MergeTree","engine_full":"MergeTree ORDER BY id"}""") }
            every {
                query(match { it.startsWith("SELECT name, type FROM system.columns") }, any<Map<String, Any>>(), any<QuerySettings>())
            } answers { jsonResponse("""{"name":"id","type":"String"}""", """{"name":"tenant_id","type":"String"}""") }
        }
        runBlocking {
            ClickHouseExecutor(queryClient, dispatcher = Dispatchers.Unconfined).serverVersion()
                .assert().isEqualTo("24.12.1.1")
        }

        val bindings = ClickHouseDatasetBindings(queryClient)
        fun simpleDataset(name: String): QueryDataset = QueryDataset.of(DatasetName.of("shop", name)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", name))
            listOf("id", "tenant_id").forEach { col ->
                field(col) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
        }
        val dataset1 = simpleDataset("sales")
        val dataset2 = simpleDataset("orders")
        val compiler = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset1, dataset2)))
        val datasetEvents = captureLogs {
            compiler.compile(
                QuerySchemaContext(QueryModelRef.Dataset(dataset1.name)),
                bindings.binding(dataset1)!!.storage,
            ).schema()
            compiler.compile(
                QuerySchemaContext(QueryModelRef.Dataset(dataset2.name)),
                bindings.binding(dataset2)!!.storage,
            ).schema()
        }
        datasetEvents.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
        datasetEvents.single { it.level == Level.WARN }.formattedMessage.assert().contains("24.12.1.1").contains("25.3")

        val guard = AtomicBoolean(false)
        captureLogs {
            ClickHouseServerVersion.checkOnce(guard) { "25.2.0" }
            ClickHouseServerVersion.checkOnce(guard) { "25.1.0" }
        }.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
    }

    @Test
    fun `failing version probe via ClickHouseSinkProvider emits NodeStepFailed with class name only`() {
        val seen = mutableListOf<NodeStepFailed>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is NodeStepFailed) seen += event
            }
        }
        val manifest = Manifest(
            service = ServiceInfo("shop-service"),
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(name = "order", state = StateManifest(schema = "#/\$defs/OrderState")),
                    ),
                ),
            ),
        )
        val client = mockk<Client>(relaxed = true) {
            every {
                queryAll(ClickHouseServerVersion.VERSION_QUERY, any<QuerySettings>())
            } throws IllegalStateException("secret clickhouse host 10.0.0.1")
            every {
                query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } answers {
                CompletableFuture.completedFuture(
                    mockk<QueryResponse>(relaxed = true) {
                        every { inputStream } returns ByteArrayInputStream("""{"result":0}""".toByteArray())
                    },
                )
            }
        }
        val config = SinkConfig.of(
            name = "clickhouse",
            type = ClickHouseSinkProvider.TYPE,
            options = mapOf("sink.enabled" to "true", "ddl" to "none"),
            resources = StoreResources.of(mapOf("manifest" to manifest)),
            observer = observer,
        )
        val streams = ClickHouseSinkProvider().open(config) { ClickHouseClients.OwnedClient(client, owned = false) }
        try {
            runBlocking {
                (streams.sinkOf("shop", "order") as me.ahoo.wow.spi.sink.PreparableSink).prepare()
            }
        } finally {
            streams.close()
        }
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "clickhouse", IllegalStateException::class.java.name),
        )
    }
}
