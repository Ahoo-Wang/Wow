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

package me.ahoo.wow.migrate

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.UnstorableTextsTest.Companion.order
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.postgresql.ds.PGSimpleDataSource
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * #10299 on the stores themselves: PostgreSQL refuses each text holding U+0000 that the tool refuses first, and takes
 * each it does not; MongoDB takes them all. `check` and `import` then name a stream that holds one in a 9.x MongoDB
 * store before the first append.
 */
internal class UnstorableTextsStoreTest {
    @TempDir
    lateinit var directory: Path

    private val output = ByteArrayOutputStream()
    private val database = "wow_nul_" + UUID.randomUUID().toString().replace("-", "")
    private val postgres = WowContainers.postgres
    private val jdbcUrl = postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$database")
    private val dataSource by lazy {
        admin(postgres.jdbcUrl).connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $database") }
        }
        admin(jdbcUrl)
    }

    private fun admin(url: String) = PGSimpleDataSource().apply {
        setURL(url)
        user = postgres.username
        password = postgres.password
    }

    private fun postgresLog() =
        PostgresEventLog(dataSource, NineXExample.CONTEXT, PARTITIONS).also { it.createSchema() }

    private fun mongoLog() = MongoEventLog(NineXMongoStore.client, database, NineXExample.CONTEXT, PARTITIONS)
        .also { it.createSchema() }

    private fun append(log: EventLog, record: EventStreamRecord) = runBlocking { log.append(record) }

    @ParameterizedTest(name = "{0}")
    @MethodSource("me.ahoo.wow.migrate.UnstorableTextsTest#texts")
    fun `PostgreSQL refuses each text the tool does, and MongoDB takes it`(
        @Suppress("UNUSED_PARAMETER") field: String,
        change: NineXStream.() -> NineXStream,
        written: (EventStreamRecord) -> String?,
    ) {
        val record = StreamConverter(NineXExample.plan).convert(order("nul", change))
        append(postgresLog(), record).assert().isInstanceOf(AppendOutcome.Rejected::class.java)
        val log = mongoLog()
        append(log, record).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        written(runBlocking { log.read(record.ref).toList() }.single()).assert().contains("\u0000")
    }

    @Test
    fun `PostgreSQL refuses a tenant that holds it, and takes a kept header that does`() {
        val plan = MigrationPlan(NineXExample.map.copy(headers = mapOf("app_id" to "app_id")), NineXExample.manifest)
        val converter = StreamConverter(plan)
        val log = postgresLog()
        val tenant = converter.convert(order("nul") { copy(aggregateId = aggregateId.copy(tenantId = "a\u0000b")) })
        append(log, tenant).assert().isInstanceOf(AppendOutcome.Rejected::class.java)
        val header = converter.convert(order("nul") { copy(header = header + ("app_id" to "a\u0000b")) })
        append(log, header).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        runBlocking { log.read(header.ref).toList() }.single().headers["app_id"].assert().isEqualTo("a\u0000b")
    }

    @Test
    fun `check names the stream in a 9x store, import writes nothing, and excluded the rest imports`() {
        val nineX = NineXMongoStore.example()
        val stream = WowJson.mapper.readTree(NineXExample.resource("order-stream-v1.json")) as ObjectNode
        stream.put("id", "s-nul").put("aggregateId", "nul").put("commandId", "c-nul").put("requestId", "r-nul")
        (stream.at("/body/0/body/address") as ObjectNode).put("detail", "a\u0000b")
        NineXMongoStore.insert(nineX, WowJson.mapper.writeValueAsString(stream))
        val log = postgresLog()
        val example = NineXExample.stream("order-stream-v1.json").aggregateId
        val ref = NineXExample.orderModel.type.ref(example.tenantId, example.id)
        val imported = { runBlocking { log.read(ref).toList() } }

        listOf("check", "import").forEach { command ->
            output.reset()
            run(command, config(nineX.name, NineXExample.MAP_TEXT)).assert().describedAs(output.toString())
                .isEqualTo(MigrateData.FAILED)
            output.toString().lines().single { it.startsWith("PROBLEM") }.assert()
                .contains("9.x stream s-nul (example-service.order/(0)/nul v1)")
                .contains("event 0 (order_created) address.detail")
        }
        imported().assert().isEmpty()

        val excluding = NineXExample.MAP_TEXT.replaceFirst(
            "{",
            """{ "excluded": [{ "aggregate": "example-service.order", "stream": "nul", "reason": "U+0000" }],""",
        )
        run("import", config(nineX.name, excluding)).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        imported().assert().hasSize(4)
    }

    @Test
    fun `the checkpoints' row says what keeps an id that holds it`() {
        val table = PostgresCheckpointTable(dataSource).also { it.createSchema() }
        val order = NineXAggregate("example-service", "order")
        fun at(id: String) = ImportCheckpoints.EMPTY
            .with(order, AggregateCheckpoint(0, ranges = listOf(RangeCheckpoint(after = NineXAggregateId(id, "(0)")))))
        assertThrows<MigrationException> { table.write("m", 0, at("z\u0000b"), emptyMap()) }.message.assert()
            .startsWith("The checkpoints hold \\u0000 in [aggregates.").endsWith("give \"checkpoint\" a file.")
        table.write("m", 0, at("z\\u0000b"), emptyMap()).assert().isTrue()
    }

    private fun run(command: String, config: Path): Int =
        MigrateData(PrintStream(output, true)).run(listOf(command, "--config", config.toString()))

    private fun config(nineX: String, map: String): Path {
        Files.writeString(directory.resolve("migration-map.json"), map)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        return directory.resolve("migrate-data.json").also {
            Files.writeString(
                it,
                """
                {
                  "map": "migration-map.json",
                  "manifests": ["manifest.json"],
                  "source": { "uri": "${WowContainers.mongoUrl}", "database": "$nineX" },
                  "target": { "type": "postgres", "jdbcUrl": "$jdbcUrl", "username": "${postgres.username}",
                              "password": "${postgres.password}" },
                  "partitions": { "${NineXExample.CONTEXT}": $PARTITIONS }
                }
                """.trimIndent(),
            )
        }
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
