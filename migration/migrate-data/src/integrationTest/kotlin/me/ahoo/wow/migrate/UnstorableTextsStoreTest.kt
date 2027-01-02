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
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.migrate.UnstorableTextsTest.Companion.order
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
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
 * #10299 and #10387 on the stores themselves: PostgreSQL refuses each text holding U+0000, or too long for an index,
 * that the tool refuses first, and takes each it does not; MongoDB takes them all. `check` and `import` then name a
 * stream that holds one in a 9.x MongoDB store before the first append.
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
    fun `check names the stream in a 9x store, import writes nothing, and excluded the rest imports`() =
        namedThenExcluded("event 0 (order_created) address.detail") {
            (at("/body/0/body/address") as ObjectNode).put("detail", "a\u0000b")
        }

    /** #10387: the check passed, and the import stopped at the stream, the ones before it written. */
    @Test
    fun `check names the stream whose request id is too long for the log's index, and import writes nothing`() =
        namedThenExcluded("requestId (3000 bytes)") { put("requestId", OverlongIdsTest.text(3000)) }

    /**
     * Of a 9.x store holding the example and one more order, [change]d, `check` and `import` name that order's stream
     * and [field], and import nothing; once the map excludes it, the example imports.
     */
    private fun namedThenExcluded(field: String, change: ObjectNode.() -> Unit) {
        val nineX = NineXMongoStore.example()
        val stream = WowJson.mapper.readTree(NineXExample.resource("order-stream-v1.json")) as ObjectNode
        // Its id comes after the example's, so an import that reads it writes the example's streams first.
        stream.put("id", "s-bad").put("aggregateId", "bad").put("commandId", "c-bad").put("requestId", "r-bad")
        stream.change()
        NineXMongoStore.insert(nineX, WowJson.mapper.writeValueAsString(stream))
        val log = postgresLog()
        val example = NineXExample.stream("order-stream-v1.json").aggregateId
        val ref = NineXExample.orderModel.type.ref(example.tenantId, example.id)
        val imported = { runBlocking { log.read(ref).toList() } }

        listOf("check", "import").forEach { command ->
            output.reset()
            run(command, config(nineX.name, NineXExample.MAP_TEXT)).assert()
                .describedAs("%s: %s", command, output).isEqualTo(MigrateData.FAILED)
            output.toString().lines().single { it.startsWith("PROBLEM") }.assert()
                .contains("9.x stream s-bad (example-service.order/(0)/bad v1)")
                .contains(field)
        }
        imported().assert().isEmpty()

        val excluding = NineXExample.MAP_TEXT.replaceFirst(
            "{",
            """{ "excluded": [{ "aggregate": "example-service.order", "stream": "bad", "reason": "Unstorable" }],""",
        )
        run("import", config(nineX.name, excluding)).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        imported().assert().hasSize(4)
    }

    /**
     * #10387: PostgreSQL takes the longest texts, which do not compress, the tool lets through in each index, and refuses
     * a row past its own limit: in the import, or for an index of the snapshots after it. That row has a long tenant
     * beside a text of 2,048 bytes, as V10 itself takes no longer owner or space (`AccessValues.MAX_VALUE_BYTES`).
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("me.ahoo.wow.migrate.OverlongIdsTest#rows")
    fun `PostgreSQL takes each index row the tool does, and refuses one past its limit`(
        field: String,
        rest: Int,
        fill: NineXStream.(String) -> NineXStream,
    ) {
        stopOf(order("long") { fill(OverlongIdsTest.text(MAX_INDEXED - rest)) }).assert().isNull()
        val tenant = OverlongIdsTest.text(700)
        val past = OverlongIdsTest.text(if (field == "tenantId") 2704 else 2048)
        stopOf(order("past") { copy(aggregateId = aggregateId.copy(tenantId = tenant)).fill(past) }).assert()
            .contains("SQLSTATE 54000")
    }

    /**
     * The longest request ids the tool lets through, each stream converted for PostgreSQL, still fit the log's index with
     * the counter a second rewrite adds, which takes a row past the bound the tool counts by.
     */
    @Test
    fun `PostgreSQL takes the longest request id rewritten twice, and a run again finds it`(): Unit = runBlocking {
        val plan = MigrationPlan(NineXExample.map, NineXExample.manifest, keepsNul = false)
        // The tool counts the tenant (0), the request id and the stream's id. The second's row is the longest, just within
        // the bound: 3 bytes, the text and #s3, and 1. The third's, rewritten twice, is a byte past it in the index.
        val longest = OverlongIdsTest.text(MAX_INDEXED - 7)
        val twice = "$longest#s3#2"
        "(0)$twice".length.assert().isEqualTo(MAX_INDEXED + 1)
        val source = InMemoryNineXEventSource(
            listOf(
                order("order-1") { copy(id = "s1", requestId = longest) },
                order("order-2") { copy(id = "2", requestId = "$longest#s3") },
                order("order-3") { copy(id = "s3", requestId = longest) },
            ),
        )
        val log = postgresLog()
        val checkpoints = InMemoryCheckpointRepository()
        listOf(3L to 0L, 0L to 3L).forEach { (imported, skipped) ->
            val options = ImportOptions(pageSize = 1, concurrency = 1, readParallelism = 1, restart = true)
            EventStreamImporter(source, plan, { log }, checkpoints, options).importAll(ORDER).also {
                it.imported.assert().isEqualTo(imported)
                it.skipped.assert().isEqualTo(skipped)
            }
            log.read(NineXExample.orderModel.type.ref("(0)", "order-3")).toList().single().requestId.assert()
                .isEqualTo(twice)
        }
    }

    /**
     * What stops the import of [stream] and of another instance's with its request id, or fails their snapshots, when the
     * tool converts them as for MongoDB and refuses neither; null when PostgreSQL takes them all.
     */
    private fun stopOf(stream: NineXStream): String? = runBlocking {
        val id = stream.aggregateId
        val twin = stream.copy(id = stream.id.reversed(), aggregateId = id.copy(id = id.id.reversed()))
        val source = InMemoryNineXEventSource(listOf(stream, twin))
        val checkpoints = InMemoryCheckpointRepository()
        val log = postgresLog()
        val snapshots = PostgresSnapshotStore(dataSource, NineXExample.CONTEXT)
        val models = MigrationModels(listOf(NineXExample.orderModel))
        val failed = mutableListOf<String>()
        val report: (String) -> Unit = { failed += it }
        try {
            EventStreamImporter(source, NineXExample.plan, { log }, checkpoints).importAll(ORDER)
            SnapshotWriter(
                source,
                NineXExample.plan,
                models,
                { log },
                { snapshots },
                checkpoints,
                codec = EventCodec(),
                report = report,
            )
                .writeAll(ORDER)
            failed.firstOrNull()
        } catch (stopped: MigrationException) {
            stopped.message
        }
    }

    /**
     * Every walk stands at an id or a key that holds it, last in its page of one: an excluded instance by its id, one by
     * its tenant, a reserved key and a parked execution. The checkpoints are kept in the PostgreSQL target, as the
     * Kubernetes recipe keeps them. Each command goes on past them, and one stopped there resumes.
     */
    @Test
    fun `walks stand at ids and keys that hold it, their checkpoints kept in PostgreSQL`() {
        val nineX = NineXMongoStore.example()
        fun insert(id: String, tenant: String, streamId: String) {
            val stream = WowJson.mapper.readTree(NineXExample.resource("order-stream-v1.json")) as ObjectNode
            stream.put("id", streamId).put("aggregateId", id).put("tenantId", tenant)
            stream.put("commandId", "c-$streamId").put("requestId", "r-$streamId")
            NineXMongoStore.insert(nineX, WowJson.mapper.writeValueAsString(stream))
            val snapshot = WowJson.mapper.readTree(NineXExample.resource("order-snapshot.json")) as ObjectNode
            snapshot.put("aggregateId", id).put("tenantId", tenant)
            NineXMongoStore.saveSnapshot(nineX, WowJson.mapper.writeValueAsString(snapshot))
        }
        insert("y", "a\u0000b", "s-tenant")
        insert("z\u0000b", "(0)", "s-id")
        val owner = Document("orderId", NineXExample.stream("order-stream-v1.json").aggregateId.id)
        listOf("no-1", "no-2\u0000").forEach {
            NineXMongoStore.prepare(nineX, "order_no", it, owner, NineXPreparedKey.TTL_FOREVER)
        }
        val map = NineXExample.MAP_TEXT.replaceFirst(
            "{",
            """{ "excluded": [
              { "aggregate": "example-service.order", "stream": "y", "reason": "U+0000" },
              { "aggregate": "example-service.order", "stream": "z\u0000b", "reason": "U+0000" }],""",
        ).let(::reserving)
        postgresLog()
        val config = config(nineX.name, map, """"checkpoint": "target:orders", "pageSize": 1, "readParallelism": 1,""")
        run("check", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        // Stopped after every third page it imports, the import resumes until it is done: after one page alone it would
        // read an instance whose position is cut before U+0000 again for ever.
        val importing = {
            val printed = output.toString()
            "Conversion check passed" in printed || "has begun" in printed && "Converting the" !in printed
        }
        var runs = 0
        var pages = 0
        do {
            output.reset()
            run("import", config, running = { !importing() || ++pages % 3 != 0 }).assert()
                .describedAs(output.toString()).isEqualTo(MigrateData.OK)
        } while ("Import done." !in output.toString() && ++runs < 50)
        output.toString().assert().contains("Import done.")
        runs.assert().isGreaterThan(1)
        // The key PostgreSQL's import leaves out is free in V10: it differs, and nothing else does (#10685).
        output.reset()
        run("compare", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.DIFFERS)
        output.toString().lines().filter { it.startsWith("DIFFERS") || it.startsWith("MISSING") }.assert().containsExactly(
            "DIFFERS PrepareKey order_no/no-2\\u0000: it holds \\u0000, which PostgreSQL keeps in no text",
        )
        output.reset()
        run("snapshot", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        val example = NineXExample.stream("order-stream-v1.json").aggregateId
        val ref = NineXExample.orderModel.type.ref(example.tenantId, example.id)
        runBlocking { postgresLog().read(ref).toList() }.assert().hasSize(4)
    }

    /** #10387: a reserved key too long for the index of the reservations stopped the import; V10 indexes its digest. */
    @Test
    fun `a reserved key of any length goes into PostgreSQL, and compare finds it`() {
        val nineX = NineXMongoStore.example()
        val owner = Document("orderId", NineXExample.stream("order-stream-v1.json").aggregateId.id)
        NineXMongoStore.prepare(nineX, "order_no", OverlongIdsTest.text(3000), owner, NineXPreparedKey.TTL_FOREVER)
        postgresLog()
        // The import's own record of the key, its text, is in the target too.
        val config = config(nineX.name, reserving(NineXExample.MAP_TEXT), """"checkpoint": "target:orders",""")
        listOf("check", "import", "compare").forEach { command ->
            run(command, config).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        }
        output.toString().assert().contains("PrepareKey order_no reservations done: 1 keys, 1 imported")
            .doesNotContain("UNRESOLVED")
    }

    /** [map] with the `PrepareKey` `order_no` of its orders. */
    private fun reserving(map: String): String = map.replace(
        "\"to\": \"example.order\",",
        "\"to\": \"example.order\", " +
            "\"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\", \"ownerId\": \"orderId\" }],",
    )

    /** What the tail reads of the log first names the stream's id and tenant, which PostgreSQL refuses as they are. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("me.ahoo.wow.migrate.UnstorableTextsTest#late")
    fun `the tail names a stream PostgreSQL cannot hold`(why: String, change: NineXStream.() -> NineXStream) {
        val source = InMemoryNineXEventSource(NineXExample.streams())
        val plan = MigrationPlan(NineXExample.map, NineXExample.manifest, keepsNul = false)
        val log = postgresLog()
        val importer = EventStreamImporter(source, plan, { log }, InMemoryCheckpointRepository())
        runBlocking { importer.importAll(ORDER) }
        source.add(order("late") { copy(createTime = System.currentTimeMillis()) }.change())
        assertThrows<MigrationException> { runBlocking { importer.tailOnce(ORDER) } }.message.assert()
            .startsWith("9.x stream s-late ").contains(why)
    }

    private fun run(command: String, config: Path, running: () -> Boolean = { true }): Int = MigrateData(
        PrintStream(output, true),
        running = running,
        models = { MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel)) },
    ).run(listOf(command, "--config", config.toString()))

    private fun config(nineX: String, map: String, more: String = ""): Path {
        Files.writeString(directory.resolve("migration-map.json"), map)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        return directory.resolve("migrate-data.json").also {
            Files.writeString(
                it,
                """
                {
                  "map": "migration-map.json",
                  "manifests": ["manifest.json"], $more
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
        val ORDER = NineXAggregate("example-service", "order")
    }
}
