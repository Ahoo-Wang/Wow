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

package me.ahoo.wow.clickhouse.sink

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.temporal.ChronoUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Verifies [ClientStatements.insert] streams `JSONEachRow` payloads directly over HTTP via `DataStreamWriter`,
 * carries every expected ClickHouse insert setting, and propagates server and transport errors cleanly.
 */
class ClickHouseStatementsStreamingTest {
    private data class CapturedInsert(val query: String, val body: String)

    @Test
    fun `ClientStatements should stream byte-bounded JSONEachRow inserts directly over HTTP`(): Unit = runBlocking {
        val captured = CopyOnWriteArrayList<CapturedInsert>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.use { it.readAllBytes().toString(Charsets.UTF_8) }
            captured += CapturedInsert(exchange.requestURI.rawQuery.orEmpty(), body)
            exchange.responseHeaders.add("X-ClickHouse-Summary", """{"written_rows":"1"}""")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.close()
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
        try {
            val endpoint = "http://127.0.0.1:${server.address.port}"
            Client.Builder()
                .addEndpoint(endpoint)
                .setUsername("default")
                .setPassword("")
                .compressClientRequest(false)
                .compressServerResponse(false)
                .build()
                .use { client ->
                    val statements = ClientStatements(client)
                    val wide = """{"status":"CREATED","note":"中文\"escaped\"${"a".repeat(300)}","quantity":1}"""
                    val r1 = SinkFixtures.recordOf(version = 1, state = wide)
                    val r2 = SinkFixtures.recordOf(version = 2, state = wide)
                    val r3 = SinkFixtures.recordOf(version = 3, state = wide)
                    val limit = (ClickHouseRows.rowBytes(r1) + ClickHouseRows.rowBytes(r2)).toInt()
                    val schema = ClickHouseSinks(
                        statements,
                        SinkFixtures.MANIFEST,
                        ClickHouseSinkOptions(ddl = Ddl.NONE),
                    ).schemaOf(SinkFixtures.ORDER)
                    val sink = ClickHouseSink(
                        schema = schema,
                        statements = statements,
                        ddl = Ddl.NONE,
                        batchSize = 100,
                        maxBatchBytes = limit,
                    )

                    sink.write(listOf(r1, r2, r3))

                    captured.size.assert().isEqualTo(2)
                    captured[0].body.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r1, r2)).toString(Charsets.UTF_8))
                    captured[1].body.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r3)).toString(Charsets.UTF_8))
                    captured[0].query.assert()
                        .contains("insert_deduplication_token=")
                        .contains("${ClientStatements.DEDUPLICATE_VIEWS}=1")
                        .contains("${ClientStatements.INSERT_DISTRIBUTED_SYNC}=1")
                        .contains("${ClientStatements.MAX_PARTITIONS}=0")
                        .contains("${ClientStatements.SKIP_UNKNOWN_FIELDS}=0")
                        .contains("${ClientStatements.IGNORE_UNKNOWN_TUPLE_KEYS}=0")
                }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ClientStatements should propagate HTTP server errors cleanly`(): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readAllBytes() }
            val error = "Code: 117. DB::Exception: Unknown field found while parsing JSONEachRow format."
            val bytes = error.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("X-ClickHouse-Exception-Code", "117")
            exchange.sendResponseHeaders(500, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
        try {
            Client.Builder()
                .addEndpoint("http://127.0.0.1:${server.address.port}")
                .setUsername("default")
                .setPassword("")
                .compressClientRequest(false)
                .compressServerResponse(false)
                .setMaxRetries(0)
                .build()
                .use { client ->
                    val statements = ClientStatements(client)
                    val failure = assertThrows<ServerException> {
                        statements.insert("`default`.`t`", "tok-1") { output ->
                            ClickHouseRows.writeBody(listOf(SinkFixtures.recordOf()), output)
                        }
                    }
                    failure.code.assert().isEqualTo(117)
                }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ClientStatements should propagate streaming writer failures cleanly without hanging`(): Unit = runBlocking {
        ServerSocket(0).use { socket ->
            val accept = Thread.ofVirtual().start {
                runCatching {
                    socket.accept().use { conn ->
                        conn.getInputStream().read()
                    }
                }
            }
            try {
                Client.Builder()
                    .addEndpoint("http://127.0.0.1:${socket.localPort}")
                    .setUsername("default")
                    .setPassword("")
                    .compressClientRequest(false)
                    .setMaxRetries(0)
                    .setSocketTimeout(2, ChronoUnit.SECONDS)
                    .build()
                    .use { client ->
                        val statements = ClientStatements(client)
                        val failure = runCatching {
                            statements.insert("`default`.`t`", "tok-2") { _ ->
                                throw IOException("writer boom")
                            }
                        }.exceptionOrNull()
                        failure.assert().isNotNull()
                        (failure is StorageUnavailableException || failure is RuntimeException || failure is IOException)
                            .assert().isTrue()
                    }
            } finally {
                accept.interrupt()
            }
        }
    }

    @Test
    fun `ClientStatements asyncInsert should always pair async_insert with wait_for_async_insert and deduplicate`():
        Unit = runBlocking {
        val queries = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readAllBytes() }
            queries += exchange.requestURI.rawQuery.orEmpty()
            exchange.responseHeaders.add("X-ClickHouse-Summary", """{"written_rows":"1"}""")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.close()
        }
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.start()
        try {
            Client.Builder()
                .addEndpoint("http://127.0.0.1:${server.address.port}")
                .setUsername("iam_sink")
                .setPassword("")
                .compressClientRequest(false)
                .compressServerResponse(false)
                .build()
                .use { client ->
                    val sync = ClientStatements(client, asyncInsert = false)
                    sync.writerAccount.assert().isEqualTo("iam_sink")
                    sync.insert("`default`.`t`", "tok-sync") {
                        ClickHouseRows.writeBody(listOf(SinkFixtures.recordOf()), it)
                    }
                    queries.last().assert().doesNotContain("${ClientStatements.ASYNC_INSERT}=1")

                    val async = ClientStatements(client, asyncInsert = true)
                    async.insert("`default`.`t`", "tok-async") {
                        ClickHouseRows.writeBody(listOf(SinkFixtures.recordOf()), it)
                    }
                    queries.last().assert()
                        .contains("${ClientStatements.ASYNC_INSERT}=1")
                        .contains("${ClientStatements.WAIT_FOR_ASYNC_INSERT}=1")
                        .contains("${ClientStatements.ASYNC_INSERT_DEDUPLICATE}=1")
                }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ClickHouseSink prepare should use 1 batched snapshot and skip DDL when tables already exist`(): Unit =
        runBlocking {
            val recording = RecordingStatements()
            val sinks = ClickHouseSinks(recording, SinkFixtures.MANIFEST, ClickHouseSinkOptions())
            val schema = sinks.schemaOf(SinkFixtures.ORDER)
            var snapshotCalls = 0
            var perTableCalls = 0
            var catalogCheckCalls = 0
            var catalogAlreadyExists = false

            val batched = object : ClickHouseStatements by recording {
                override val writerAccount: String = "shop_sink"

                override suspend fun snapshot(
                    database: String,
                    names: Collection<String>,
                    includeColumns: Boolean,
                ): DatabaseMetadata {
                    snapshotCalls++
                    val tables = LinkedHashMap<String, TableSnapshot>()
                    val cols = LinkedHashMap<String, List<ClickHouseColumn>>()
                    val lineageComment =
                        "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(schema.flatFingerprint)).comment}"
                    schema.expected.forEach { expected ->
                        if (expected.name !in names) return@forEach
                        val engine = expected.engine
                        val view = expected.view
                        tables[expected.name] = TableSnapshot(
                            name = expected.name,
                            uuid = recording.uuidOf(expected.name),
                            comment = if (expected.name == schema.stateFlat) lineageComment else ClickHouseSinkSchema.FORMAT_COMMENT,
                            engine = engine?.engine ?: view?.engine ?: "View",
                            engineFull = when {
                                engine == null -> "View"
                                engine.version != null -> "${engine.engine}(${engine.version})"
                                else -> engine.engine
                            },
                            sortingKey = engine?.sortingKey.orEmpty(),
                            partitionKey = engine?.partitionKey.orEmpty(),
                            asSelect = view?.select.orEmpty(),
                            createTableQuery = view?.let {
                                "CREATE MATERIALIZED VIEW ${schema.qualified(expected.name)} TO ${it.target} AS (${it.select})"
                            }.orEmpty(),
                        )
                        cols[expected.name] = expected.columns.orEmpty() +
                            expected.computed.map { ClickHouseColumn(it.name, it.type, it.comment) }
                    }
                    if (ClickHouseCatalog.TABLE in names) {
                        tables[ClickHouseCatalog.TABLE] = TableSnapshot(
                            name = ClickHouseCatalog.TABLE,
                            uuid = recording.uuidOf(ClickHouseCatalog.TABLE),
                            comment = "",
                            engine = "ReplacingMergeTree",
                            engineFull = "ReplacingMergeTree(written_at)",
                            sortingKey = "database, table, fingerprint, writer",
                            partitionKey = "",
                            asSelect = "",
                            createTableQuery = ClickHouseCatalog.ddl(database),
                        )
                        cols[ClickHouseCatalog.TABLE] = ClickHouseCatalog.COLUMNS
                    }
                    return DatabaseMetadata(tables, cols)
                }

                override suspend fun catalogAlreadyDescribed(
                    database: String,
                    expected: Map<String, Pair<String, String>>,
                ): Boolean {
                    catalogCheckCalls++
                    return catalogAlreadyExists
                }

                override suspend fun comment(database: String, name: String): String? {
                    perTableCalls++
                    return recording.comment(database, name)
                }

                override suspend fun columns(database: String, name: String): List<ClickHouseColumn> {
                    perTableCalls++
                    return recording.columns(database, name)
                }

                override suspend fun engine(database: String, name: String): ClickHouseEngine? {
                    perTableCalls++
                    return recording.engine(database, name)
                }

                override suspend fun uuid(database: String, name: String): String? {
                    perTableCalls++
                    return recording.uuid(database, name)
                }

                override suspend fun view(database: String, name: String): ClickHouseMaterializedView? {
                    perTableCalls++
                    return recording.view(database, name)
                }
            }

            var now = 0L
            val sink = ClickHouseSink(
                schema = schema,
                statements = batched,
                ddl = Ddl.AUTO,
                catalog = { sinks.catalogOf(SinkFixtures.ORDER) },
                clock = { now },
            )
            // First prepare on already-valid tables: 1 batched snapshot (2 SQL queries), 0 per-table queries, 0 DDL!
            sink.prepare()
            snapshotCalls.assert().isEqualTo(1)
            perTableCalls.assert().isEqualTo(0)
            recording.executed.assert().isEmpty()
            // Dedup token includes writerAccount + instanceId so rollbacks are never silently dropped.
            recording.catalog.single().third.assert().startsWith("catalog:shop_sink:")
            catalogCheckCalls.assert().isEqualTo(1)

            // Periodic recheck after 1h: again 1 snapshot, 0 per-table queries, 0 DDL, 0 extra wow_catalog inserts.
            now += ClickHouseSink.DEFAULT_RECHECK.inWholeMilliseconds
            sink.prepare()
            snapshotCalls.assert().isEqualTo(2)
            perTableCalls.assert().isEqualTo(0)
            recording.executed.assert().isEmpty()
            recording.catalog.size.assert().isEqualTo(1)

            // Restarted pod sees wow_catalog already described by currentUser(): skips redundant INSERT completely!
            catalogAlreadyExists = true
            val restarted = ClickHouseSink(
                schema = schema,
                statements = batched,
                ddl = Ddl.AUTO,
                catalog = { sinks.catalogOf(SinkFixtures.ORDER) },
                clock = { now },
            )
            restarted.prepare()
            recording.catalog.size.assert().isEqualTo(1)
        }

    @Test
    fun `ClickHouseSink describe uses distinct dedup token on v1 to v2 to v1 rollback and skips columns under ddl NONE`():
        Unit = runBlocking {
        val recording = RecordingStatements()
        val sinks = ClickHouseSinks(recording, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.NONE))
        val schema = sinks.schemaOf(SinkFixtures.ORDER)
        val includeColumnsSeen = CopyOnWriteArrayList<Boolean>()
        val batched = object : ClickHouseStatements by recording {
            override val writerAccount: String = "shop_sink"

            override suspend fun snapshot(
                database: String,
                names: Collection<String>,
                includeColumns: Boolean,
            ): DatabaseMetadata {
                includeColumnsSeen += includeColumns
                val tables = names.associateWith { name ->
                    TableSnapshot(name, recording.uuidOf(name), "", "", "", "", "", "", "")
                }
                return DatabaseMetadata(tables, emptyMap())
            }

            override suspend fun catalogAlreadyDescribed(
                database: String,
                expected: Map<String, Pair<String, String>>,
            ): Boolean = false
        }

        // Deploy v1 -> deploy v2 -> roll back to v1: the rolled-back v1 pod MUST emit a distinct dedup token so
        // ClickHouse's replicated_deduplication_window does not drop the rollback row.
        val v1Catalog = sinks.catalogOf(SinkFixtures.ORDER)
        val v2Catalog = v1Catalog.map { it.copy(columnsHash = "${it.columnsHash}-v2") }
        val podV1 = ClickHouseSink(schema = schema, statements = batched, ddl = Ddl.NONE, catalog = { v1Catalog })
        val podV2 = ClickHouseSink(schema = schema, statements = batched, ddl = Ddl.NONE, catalog = { v2Catalog })
        val podRollbackV1 =
            ClickHouseSink(schema = schema, statements = batched, ddl = Ddl.NONE, catalog = { v1Catalog })

        podV1.prepare()
        podV2.prepare()
        podRollbackV1.prepare()

        includeColumnsSeen.toList().assert().containsExactly(false, false, false)
        recording.catalog.size.assert().isEqualTo(3)
        val tokenV1 = recording.catalog[0].third
        val tokenRollbackV1 = recording.catalog[2].third
        tokenV1.assert().isNotEqualTo(tokenRollbackV1)
    }

    @Test
    fun `ClientStatements writerAccount returns null when USER is unset or blank`() {
        val unset = io.mockk.mockk<Client> { io.mockk.every { configuration } returns emptyMap() }
        ClientStatements(unset).writerAccount.assert().isNull()

        val blank = io.mockk.mockk<Client> {
            io.mockk.every { configuration } returns mapOf(
                com.clickhouse.client.api.ClientConfigProperties.USER.key to "  ",
            )
        }
        ClientStatements(blank).writerAccount.assert().isNull()
    }

    @Test
    fun `SnapshotStatements caches per-table fallback lookups and invalidates on execute`(): Unit = runBlocking {
        val recording = RecordingStatements()
        var columnCalls = 0
        var uuidCalls = 0
        var commentCalls = 0
        var engineCalls = 0
        var definitionCalls = 0
        var viewCalls = 0
        val delegate = object : ClickHouseStatements by recording {
            override suspend fun columns(database: String, name: String): List<ClickHouseColumn> {
                columnCalls++
                return recording.columns(database, name)
            }

            override suspend fun uuid(database: String, name: String): String? {
                uuidCalls++
                return recording.uuid(database, name)
            }

            override suspend fun comment(database: String, name: String): String? {
                commentCalls++
                return recording.comment(database, name)
            }

            override suspend fun engine(database: String, name: String): ClickHouseEngine? {
                engineCalls++
                return recording.engine(database, name)
            }

            override suspend fun definition(database: String, name: String): String? {
                definitionCalls++
                return recording.definition(database, name)
            }

            override suspend fun view(database: String, name: String): ClickHouseMaterializedView? {
                viewCalls++
                return recording.view(database, name)
            }
        }
        val snap = SnapshotStatements(delegate, "default", setOf("t1"))
        repeat(2) {
            snap.columns("default", "t1")
            snap.uuid("default", "t1")
            snap.comment("default", "t1")
            snap.engine("default", "t1")
            snap.definition("default", "t1")
            snap.view("default", "t1")
        }
        listOf(columnCalls, uuidCalls, commentCalls, engineCalls, definitionCalls, viewCalls)
            .assert().containsExactly(1, 1, 1, 1, 1, 1)

        snap.catalogOwner("default", "t1").assert().isNull()
        snap.serverVersion().assert().isNull()
        snap.stateRows("default", "t1", emptyList()).assert().isEmpty()
        snap.execute("CREATE TABLE IF NOT EXISTS t1 (id Int64) ENGINE = Memory")
        snap.comment("default", "t1")
        commentCalls.assert().isEqualTo(2)
    }
}
