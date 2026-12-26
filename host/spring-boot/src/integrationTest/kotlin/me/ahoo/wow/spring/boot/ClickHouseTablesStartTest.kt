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

package me.ahoo.wow.spring.boot

import com.clickhouse.client.api.Client
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.sink.AggregateSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.clickhouse.sink.FlatLineage
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.transport.HostClickHouseSinkTest
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.JsonNode
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The ClickHouse sink tables of each published aggregate are checked as the host starts (#10436): missing tables under
 * `ddl: validate`, incompatible tables under `ddl: auto` or `validate`, or tables declaring another `wow-sink-format`
 * under `ddl: none` refuse the start, named, before the node takes traffic. What the host cannot tell, ClickHouse
 * being down, does not.
 */
class ClickHouseTablesStartTest {
    private val run = UUID.randomUUID().toString().replace("-", "").take(SUFFIX)
    private val database = "ch_start_$run"
    private val client: Client = Client.Builder()
        .addEndpoint(WowContainers.clickHouse.httpUrl)
        .setUsername(WowContainers.clickHouse.username)
        .setPassword(WowContainers.clickHouse.password)
        .build()

    @AfterEach
    fun cleanup() {
        runCatching { execute("DROP DATABASE IF EXISTS $database SYNC") }
        client.close()
    }

    @Test
    fun `under validate a host whose ClickHouse tables are missing should not start, each named`() {
        execute("CREATE DATABASE IF NOT EXISTS $database")
        val refusal = refusal(
            *properties("validate"),
            sources = listOf(
                TreasuryApp::class.java,
                HostClickHouseSinkTest.PublishingManifest::class.java,
                MongoClientConfiguration::class.java,
            ),
        )

        refusal.key.assert().isEqualTo("wow.clickhouse")
        listOf("vault", "ledger").forEach { aggregate ->
            refusal.message.assert()
                .contains("wow.clickhouse-sink@2.treasury.$aggregate")
                .contains("treasury__${aggregate}__state_events does not exist")
                .contains("treasury__${aggregate}__state does not exist")
            tableExists("treasury__${aggregate}__state_events").assert().isFalse()
            tableExists("treasury__${aggregate}__state").assert().isFalse()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["auto", "validate"])
    fun `under auto and validate a host with an incompatible table should not start, naming it`(ddl: String) {
        execute("CREATE DATABASE IF NOT EXISTS $database")
        val schema = accountSchema()
        schema.ddl
            .map { it.replace("`tenant_id` String CODEC(ZSTD(1))", "`tenant_id` UInt64") }
            .forEach(::execute)
        execute(schema.flatView(FlatLineage(listOf(schema.flatFingerprint))))

        refusal(*properties(ddl)).message.assert()
            .contains("wow.clickhouse-sink@2.$BANK.account")
            .contains("bank__account__state has tenant_id UInt64, not String")
    }

    @Test
    fun `under none a host whose table declares another format should not start`() {
        execute("CREATE DATABASE IF NOT EXISTS $database")
        val schema = accountSchema()
        schema.ddl
            .map { it.replace("COMMENT 'wow-sink-format:1'", "COMMENT 'wow-sink-format:2'") }
            .forEach(::execute)

        refusal(*properties("none")).message.assert()
            .contains("wow.clickhouse-sink@2.$BANK.account")
            .contains("bank__account__state (format 2)")
            .contains("format 1")
    }

    @Test
    fun `under none a host whose tables are missing should start cleanly`() {
        execute("CREATE DATABASE IF NOT EXISTS $database")
        startHost(*properties("none"), sources = SOURCES).use { host ->
            host.open()
        }
    }

    @Test
    fun `under validate a host whose ClickHouse tables exist should start and write a commit`() {
        execute("CREATE DATABASE IF NOT EXISTS $database")
        // Create valid tables once through ddl=auto, then restart on the same tables under ddl=validate.
        startHost(*properties("auto"), sources = SOURCES).use { host ->
            host.open()
            eventually("initial auto commit written") { count("bank__account__state") == 1L }
        }
        startHost(*properties("validate"), sources = SOURCES).use { host ->
            host.open()
            eventually("second commit written under validate") { count("bank__account__state") == 2L }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["auto", "validate", "none"])
    fun `a host whose ClickHouse endpoint is unreachable should start, its sinks degraded`(ddl: String) {
        val closedPort = ServerSocket(0).use { it.localPort }
        startHost(
            *properties(ddl, endpoint = "http://127.0.0.1:$closedPort"),
            sources = SOURCES,
        ).use { host ->
            host.open()
            eventually("the sinks degraded") { host.sinks()?.get("status")?.asString() == "DEGRADED" }
        }
    }

    private fun accountSchema(): ClickHouseSinkSchema =
        ClickHouseSinkSchema(AggregateType(BANK, "account"), database, AggregateSinkOptions(), emptyList())

    private fun refusal(
        vararg properties: Pair<String, Any>,
        sources: List<Class<*>> = SOURCES,
    ): WowConfigurationException {
        val failure = assertThrows<Exception> { startHost(*properties, sources = sources).close() }
        return generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<WowConfigurationException>().first()
    }

    private fun Host.open() {
        post("/bank/account/open-account", """{"owner":"start"}""").status.assert().isEqualTo(OK)
    }

    private fun Host.sinks(): JsonNode? =
        get("/actuator/health").body?.get("components")?.get("wow")?.get("components")?.get("sinks")

    private fun tableExists(table: String): Boolean = client.queryAll(
        "SELECT count() AS n FROM system.tables WHERE database = '$database' AND name = '$table'",
    ).single().getLong("n") > 0

    private fun count(table: String): Long = if (!tableExists(table)) {
        0L
    } else {
        client.queryAll("SELECT count() AS n FROM $database.$table FINAL").single().getLong("n")
    }

    private fun execute(sql: String) {
        client.execute(sql).get(TIMEOUT_SECONDS, TimeUnit.SECONDS).close()
    }

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time: $what." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun properties(
        ddl: String,
        endpoint: String = WowContainers.clickHouse.httpUrl,
    ): Array<Pair<String, Any>> = arrayOf(
        "wow.log.partitions" to 2,
        "wow.stores.mongo.type" to "mongo",
        "wow.stores.mongo.database" to "ch_start_$run",
        "test.mongo.url" to WowContainers.mongoUrl,
        "wow.log.store" to "mongo",
        "wow.clickhouse.sink.enabled" to "true",
        "wow.clickhouse.endpoint" to endpoint,
        "wow.clickhouse.username" to WowContainers.clickHouse.username,
        "wow.clickhouse.password" to WowContainers.clickHouse.password,
        "wow.clickhouse.database" to database,
        "wow.clickhouse.ddl" to ddl,
        "wow.clickhouse.sink.insert-interval" to "0s",
        "management.endpoints.web.exposure.include" to "health",
        "management.endpoint.health.show-details" to "always",
    )

    private companion object {
        val SOURCES = listOf(
            HostTestApp::class.java,
            HostClickHouseSinkTest.PublishingManifest::class.java,
            MongoClientConfiguration::class.java,
        )
        const val OK = 200
        const val SUFFIX = 8
        const val TIMEOUT_SECONDS = 30L
        const val TIMEOUT_NANOS = 60_000_000_000L
        const val POLL_MILLIS = 250L
    }
}
