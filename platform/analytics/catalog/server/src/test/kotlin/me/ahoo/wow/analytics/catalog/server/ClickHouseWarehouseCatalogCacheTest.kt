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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture

/** Database-level TTL caching and cache invalidation for `wow_catalog` checks in [ClickHouseWarehouseCatalog]. */
class ClickHouseWarehouseCatalogCacheTest {
    private val queries = mutableListOf<Pair<String, String>>()

    private fun responseOf(body: String): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        return CompletableFuture.completedFuture(response)
    }

    private fun clientOf(
        handler: (sql: String, params: Map<String, Any>) -> CompletableFuture<QueryResponse>,
    ): Client {
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val params = secondArg<Map<String, Any>>()
            queries += sql to (params["database"]?.toString().orEmpty())
            handler(sql, params)
        }
        return client
    }

    private fun catalogRowJson(
        database: String,
        table: String,
        writtenAt: String = "2026-01-01 00:00:00.000",
        access: String = "default",
    ): String = """{"format":1,"database":"$database","table":"$table","table_uuid":"u-$table","role":"state",""" +
        """"service":"svc","context":"shop","aggregate":"order","ownership":"tenant",""" +
        """"tenant_column":"tenant_id","owner_column":"","space_column":"","sensitive":[],""" +
        """"references":[],"event_revisions":{},"fingerprint":"fp-1","columns_hash":"h-1",""" +
        """"written_at":"$writtenAt","writer":"sink","access":"$access","declared_paths":[],""" +
        """"access_attributes":[],"access_policy_mode":"","access_policy_digest":"","access_policy_rule":""}"""

    /** Whether [sql] asks what the `wow_catalog` is, which is cached; the tables it speaks of are asked each time. */
    private fun isProbe(sql: String): Boolean = "system." in sql && "'wow_catalog'" in sql && "LEFT JOIN" !in sql

    private fun catalogWatchRow(database: String): String =
        """{"database":"$database","name":"wow_catalog","uuid":"u-cat-$database","engine":"ReplacingMergeTree",""" +
            """"modified":"0","columns":"1","engine_full":""}"""

    private suspend fun ClickHouseWarehouseCatalog.okSnapshot(database: String) =
        watchSnapshot().getValue(database).also { it.failure.assert().isNull() }

    private companion object {
        const val WRITER_ROW = """{"name":"writer","default_kind":"MATERIALIZED","default_expression":"currentUser()"}"""
    }

    @Test
    fun `caches trustworthy wow_catalog per database within TTL and re-checks after expiry`(): Unit = runBlocking {
        var nowNanos = 0L
        val watchRows = listOf(catalogWatchRow("db1"), catalogWatchRow("db2")).joinToString("\n")
        val client = clientOf { sql, params ->
            val db = params["database"].toString()
            when {
                "LEFT JOIN" in sql -> responseOf("$watchRows\n")
                "SELECT engine FROM system.tables" in sql ->
                    responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql -> responseOf("$WRITER_ROW\n")
                "max(written_at)" in sql ->
                    responseOf("""{"table":"t1","written_at":"2026-01-01 00:00:00.000"}""" + "\n")
                else -> responseOf(catalogRowJson(db, params["table"].toString()) + "\n")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("db1", "db2"),
            metadataTtl = Duration.ofSeconds(60),
            clock = { nowNanos },
        )

        // watchSnapshot observes wow_catalog via the batched scan (caches PRESENT without per-db probes).
        catalog.okSnapshot("db1").changes.assert().containsEntry("t1", "2026-01-01 00:00:00.000")
        // First catalogRows verifies trustworthiness (engine + writer) once and caches TRUSTWORTHY.
        catalog.catalogRows("db1", "t1").single().table.assert().isEqualTo("t1")
        // Subsequent catalogRows and watchSnapshot for db1 within TTL issue zero metadata probes.
        catalog.catalogRows("db1", "t2").single().table.assert().isEqualTo("t2")
        catalog.catalogRows("db1", "t3").single().table.assert().isEqualTo("t3")
        catalog.okSnapshot("db1").changes.assert().containsEntry("t1", "2026-01-01 00:00:00.000")

        val db1MetaBeforeExpiry = queries.count { (sql, db) ->
            db == "db1" && isProbe(sql)
        }
        // 2 probes from first catalogRows (engine + writer), zero from subsequent calls or watchSnapshot.
        db1MetaBeforeExpiry.assert().isEqualTo(2)

        // Another database is cached independently.
        catalog.catalogRows("db2", "t1").single().table.assert().isEqualTo("t1")
        catalog.catalogRows("db2", "t2").single().table.assert().isEqualTo("t2")
        queries.count { (sql, db) -> db == "db2" && isProbe(sql) }
            .assert().isEqualTo(2)

        // Advance time to TTL expiry -> db1 re-checks engine + writer once.
        nowNanos += Duration.ofSeconds(60).toNanos()
        catalog.catalogRows("db1", "t1").single().table.assert().isEqualTo("t1")
        catalog.catalogRows("db1", "t2").single().table.assert().isEqualTo("t2")
        queries.count { (sql, db) -> db == "db1" && isProbe(sql) }
            .assert().isEqualTo(4)
    }

    @Test
    fun `caches absent wow_catalog within TTL and re-checks after expiry`(): Unit = runBlocking {
        var nowNanos = 0L
        var present = false
        val client = clientOf { sql, params ->
            when {
                "LEFT JOIN" in sql -> responseOf("")
                "EXISTS TABLE" in sql -> responseOf(
                    if (present) """{"result":1}""" + "\n" else """{"result":0}""" + "\n"
                )
                "SELECT engine FROM system.tables" in sql ->
                    responseOf(if (present) """{"engine":"ReplacingMergeTree"}""" + "\n" else "")
                "FROM system.columns" in sql -> responseOf("$WRITER_ROW\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        val emptyCatalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("empty_db"),
            metadataTtl = Duration.ofSeconds(60),
            clock = { nowNanos },
        )

        // Absence discovered via watchSnapshot is reused by catalogRows and further watchSnapshot within TTL.
        emptyCatalog.okSnapshot("empty_db").changes.assert().isEmpty()
        emptyCatalog.catalogRows("empty_db", "t1").assert().isEmpty()
        emptyCatalog.okSnapshot("empty_db").changes.assert().isEmpty()
        queries.count { (sql, _) -> "EXISTS TABLE" in sql && "`empty_db`" in sql }.assert().isEqualTo(1)
        queries.count { (sql, db) -> db == "empty_db" && isProbe(sql) }.assert().isEqualTo(0)

        val coldCatalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("cold_db"),
            metadataTtl = Duration.ofSeconds(60),
            clock = { nowNanos },
        )
        // Absence discovered via cold catalogRows is reused by subsequent catalogRows within TTL.
        coldCatalog.catalogRows("cold_db", "t1").assert().isEmpty()
        coldCatalog.catalogRows("cold_db", "t2").assert().isEmpty()
        queries.count { (sql, db) -> db == "cold_db" || "`cold_db`" in sql }.assert().isEqualTo(2)

        // Once TTL expires and wow_catalog appears, catalogRows picks it up.
        present = true
        nowNanos += Duration.ofSeconds(60).toNanos()
        coldCatalog.catalogRows("cold_db", "t1").single().table.assert().isEqualTo("t1")
    }

    @Test
    fun `never caches an untrustworthy wow_catalog and always refuses forged tables`(): Unit = runBlocking {
        var nowNanos = 0L
        var engine = "MergeTree"
        var writerRow = """{"name":"writer","default_kind":"MATERIALIZED","default_expression":"currentUser()"}"""
        val client = clientOf { sql, _ ->
            when {
                "LEFT JOIN" in sql -> responseOf(catalogWatchRow("forged") + "\n")
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"$engine"}""" + "\n")
                "FROM system.columns" in sql -> responseOf(if (writerRow.isEmpty()) "" else "$writerRow\n")
                else -> responseOf("")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("forged"),
            metadataTtl = Duration.ofSeconds(60),
            clock = { nowNanos },
        )

        // watchSnapshot caches PRESENT, yet catalogRows still checks trustworthiness, refuses, and clears cache.
        catalog.okSnapshot("forged").changes.assert().isEmpty()
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("on MergeTree.")
        // Repeated call within TTL must STILL be refused (never cached trustworthy).
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("on MergeTree.")

        // Plain writer column -> refused.
        engine = "ReplacingMergeTree"
        writerRow = """{"name":"writer","default_kind":"","default_expression":""}"""
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("a plain `writer` column")

        // Missing writer column (other columns visible) -> refused as untrustworthy.
        writerRow = """{"name":"id","default_kind":"","default_expression":""}"""
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("no `writer` column")

        // Wrong materialized expression -> refused.
        writerRow = """{"name":"writer","default_kind":"MATERIALIZED","default_expression":"'trusted'"}"""
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("`writer` MATERIALIZED 'trusted'")
    }

    @Test
    fun `invalidates cached catalog metadata on query errors`(): Unit = runBlocking {
        var failDataQuery = false
        var failMetaQuery = false
        val client = clientOf { sql, params ->
            when {
                "LEFT JOIN" in sql -> responseOf(catalogWatchRow("db") + "\n")
                "EXISTS TABLE" in sql -> if (failMetaQuery) {
                    CompletableFuture.failedFuture(IllegalStateException("meta failed"))
                } else {
                    responseOf("""{"result":0}""" + "\n")
                }
                isProbe(sql) -> when {
                    failMetaQuery -> CompletableFuture.failedFuture(IllegalStateException("meta failed"))
                    "SELECT engine FROM system.tables" in sql ->
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    else -> responseOf("$WRITER_ROW\n")
                }
                failDataQuery -> CompletableFuture.failedFuture(IllegalStateException("UNKNOWN_TABLE"))
                "max(written_at)" in sql ->
                    responseOf("""{"table":"t1","written_at":"2026-01-01 00:00:00.000"}""" + "\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db"), Duration.ofSeconds(60), { 0L })

        // Warm up TRUSTWORTHY cache.
        catalog.catalogRows("db", "t1").single().table.assert().isEqualTo("t1")
        queries.clear()

        // Failure while reading catalogRows invalidates cache -> next call re-probes system.tables + system.columns.
        failDataQuery = true
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("db", "t1") } }
        failDataQuery = false
        catalog.catalogRows("db", "t1").single().table.assert().isEqualTo("t1")
        queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(2)
        queries.clear()

        // Failure while reading watchSnapshot catalog listing also invalidates cached TRUSTWORTHY state.
        failDataQuery = true
        catalog.watchSnapshot().getValue("db").failure.assert().isInstanceOf(IllegalStateException::class.java)
        failDataQuery = false
        catalog.catalogRows("db", "t1").single().table.assert().isEqualTo("t1")
        queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(2)
        queries.clear()

        // Failure during metadata probe does not cache anything.
        val db2Catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db2"), Duration.ofSeconds(60), { 0L })
        failMetaQuery = true
        assertThrows<IllegalStateException> { runBlocking { db2Catalog.catalogRows("db2", "t1") } }
        db2Catalog.watchSnapshot().getValue("db2").failure.assert().isInstanceOf(IllegalStateException::class.java)
        failMetaQuery = false
        db2Catalog.catalogRows("db2", "t1").single().table.assert().isEqualTo("t1")
    }

    @Test
    fun `propagates CancellationException from metadata probes and catalog reads`(): Unit = runBlocking {
        var cancelWhen: (String) -> Boolean = { false }
        val client = clientOf { sql, params ->
            if (cancelWhen(sql)) {
                return@clientOf CompletableFuture<QueryResponse>().apply { cancel(true) }
            }
            when {
                "LEFT JOIN" in sql -> responseOf(
                    if (params["databases"] == listOf("db")) catalogWatchRow("db") + "\n" else "",
                )
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql -> responseOf("$WRITER_ROW\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("db"),
            metadataTtl = Duration.ofSeconds(60),
            clock = { 0L },
        )

        // Warm TRUSTWORTHY for "db", then cancel on watchSnapshot listing, observe EXISTS probe, and catalogRows.
        catalog.catalogRows("db", "t1").single().table.assert().isEqualTo("t1")
        cancelWhen = { "max(written_at)" in it }
        assertThrows<CancellationException> { runBlocking { catalog.watchSnapshot() } }

        val coldCatalog = ClickHouseWarehouseCatalog(client, "ch", listOf("cold_db"), Duration.ofSeconds(60), { 0L })
        cancelWhen = { "EXISTS TABLE" in it }
        assertThrows<CancellationException> { runBlocking { coldCatalog.watchSnapshot() } }

        cancelWhen = { true }
        assertThrows<CancellationException> { runBlocking { catalog.catalogRows("db", "t1") } }
        assertThrows<CancellationException> { runBlocking { catalog.catalogRows("cold_db", "t1") } }
        assertThrows<CancellationException> { runBlocking { coldCatalog.watchSnapshot() } }
    }

    @Test
    fun `rejects negative TTL and skips caching when TTL is zero`(): Unit = runBlocking {
        val client = clientOf { sql, params ->
            when {
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql -> responseOf("$WRITER_ROW\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        assertThrows<IllegalArgumentException> {
            ClickHouseWarehouseCatalog(client, "ch", listOf("db"), metadataTtl = Duration.ofSeconds(-1))
        }

        val uncached = ClickHouseWarehouseCatalog(client, "ch", listOf("db"), metadataTtl = Duration.ZERO)
        uncached.catalogRows("db", "t1").single().table.assert().isEqualTo("t1")
        uncached.catalogRows("db", "t2").single().table.assert().isEqualTo("t2")
        queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(4)
    }

    @Test
    fun `default metadata TTL is five minutes`(): Unit = runBlocking {
        ClickHouseWarehouseCatalog.DEFAULT_METADATA_TTL.assert().isEqualTo(Duration.ofMinutes(5))
        var nowNanos = 0L
        val client = clientOf { sql, params ->
            when {
                "LEFT JOIN" in sql -> responseOf("")
                "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql -> responseOf("$WRITER_ROW\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("absent_db"),
            clock = { nowNanos },
        )

        catalog.okSnapshot("absent_db").changes.assert().isEmpty()
        nowNanos += Duration.ofMinutes(4).plusSeconds(59).toNanos()
        catalog.okSnapshot("absent_db").changes.assert().isEmpty()
        queries.count { (sql, _) -> "EXISTS TABLE" in sql }.assert().isEqualTo(1)

        nowNanos += Duration.ofSeconds(1).toNanos()
        catalog.okSnapshot("absent_db").changes.assert().isEmpty()
        queries.count { (sql, _) -> "EXISTS TABLE" in sql }.assert().isEqualTo(2)
    }

    private fun multiDatabaseWatchRows(): String = listOf(
        """{"database":"db1","name":"wow_catalog","uuid":"u-cat1","engine":"ReplacingMergeTree","modified":"0","columns":"1","engine_full":""}""",
        """{"database":"db1","name":"part","uuid":"u-part","engine":"MergeTree","modified":"2026-01-01 00:00:00","columns":"fp-1","engine_full":""}""",
        """{"database":"db1","name":"whole","uuid":"u-whole","engine":"Distributed","modified":"2026-01-01 00:00:00","columns":"fp-1","engine_full":"Distributed('default', 'db1', 'part')"}""",
        """{"database":"db1","name":"mv_part","uuid":"u-mv","engine":"MaterializedView","modified":"0","columns":"1","engine_full":""}""",
        """{"database":"db1","name":".inner.part","uuid":"u-in","engine":"MergeTree","modified":"0","columns":"1","engine_full":""}""",
        """{"database":"db2","name":"wow_catalog","uuid":"u-cat2","engine":"ReplacingMergeTree","modified":"0","columns":"1","engine_full":""}""",
        """{"database":"db2","name":"orders","uuid":"u-ord","engine":"MergeTree","modified":"2026-01-01 00:00:00","columns":"fp-2","engine_full":""}""",
        """{"database":"db3","name":"remote_view","uuid":"u-rem","engine":"Distributed","modified":"2026-01-01 00:00:00","columns":"fp-1","engine_full":"Distributed('default', 'db1', 'part')"}""",
        """{"database":"db3","name":"unreadable_dist","uuid":"u-unr","engine":"Distributed","modified":"2026-01-01 00:00:00","columns":"fp-1","engine_full":"Distributed('default')"}""",
        """{"database":"db4","name":"plain","uuid":"u-plain","engine":"MergeTree","modified":"2026-01-01 00:00:00","columns":"fp-4","engine_full":""}""",
    ).joinToString("\n")

    @Test
    fun `watchSnapshot scans system tables once across all databases without per-database spreads queries`(): Unit =
        runBlocking {
            var nowNanos = 0L
            var watchRows = multiDatabaseWatchRows()
            val db1Change = """{"table":"whole","written_at":"2026-01-01 00:00:00.000","rows":"11"}"""
            val db2Change = """{"table":"orders","written_at":"2026-01-01 00:01:00.000","rows":"22"}"""
            val client = clientOf { sql, params ->
                when {
                    "EXISTS TABLE" in sql -> responseOf("""{"result":0}""" + "\n")
                    "FROM system.tables LEFT JOIN" in sql -> responseOf("$watchRows\n")
                    "SELECT engine FROM system.tables" in sql ->
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    "FROM system.columns" in sql -> responseOf("$WRITER_ROW\n")
                    "max(written_at)" in sql -> when (params["database"]) {
                        "db1" -> responseOf("$db1Change\n")
                        "db2" -> responseOf("$db2Change\n")
                        else -> responseOf("")
                    }
                    else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
                }
            }
            val databases = listOf("db1", "db2", "db3", "db4", "db5")
            val catalog = ClickHouseWarehouseCatalog(client, "ch", databases, Duration.ofSeconds(60), { nowNanos })
            catalog.catalogRows("db1", "part").single().table.assert().isEqualTo("part")
            queries.clear()

            val snapshots = catalog.watchSnapshot()
            snapshots.keys.assert().containsExactlyElementsOf(databases)
            snapshots.getValue("db1").tables.map { it.name }.assert().containsExactly("part", "whole")
            snapshots.getValue("db1").changes.assert()
                .containsEntry("whole", "2026-01-01 00:00:00.000|11")
                .containsEntry("part", "whole=2026-01-01 00:00:00.000|11")
            snapshots.getValue("db2").changes.assert().containsEntry("orders", "2026-01-01 00:01:00.000|22")
            val db3Changes = snapshots.getValue("db3").changes
            db3Changes.assert().containsEntry("remote_view", "db1.whole=2026-01-01 00:00:00.000|11")
            snapshots.getValue("db4").tables.map { it.name }.assert().containsExactly("plain")
            snapshots.getValue("db5").tables.assert().isEmpty()

            queries.count { (sql, _) -> "system.tables" in sql }.assert().isEqualTo(1)
            queries.count { (sql, _) -> "SELECT database, name, engine, engine_full" in sql }.assert().isEqualTo(0)
            queries.count { (sql, _) -> "EXISTS TABLE" in sql }.assert().isEqualTo(3)
            queries.count { (sql, _) -> "max(written_at)" in sql }.assert().isEqualTo(2)
            queries.assert().hasSize(6)
            queries.clear()

            catalog.watchSnapshot()
            queries.count { (sql, _) -> "EXISTS TABLE" in sql }.assert().isEqualTo(0)
            queries.clear()

            catalog.catalogRows("db1", "part").single().table.assert().isEqualTo("part")
            catalog.catalogRows("db3", "remote_view").assert().isEmpty()
            queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(0)
            queries.clear()

            watchRows = """{"database":"db1","name":"part","uuid":"u-part","engine":"MergeTree","modified":"0","columns":"fp-1","engine_full":""}"""
            catalog.watchSnapshot().getValue("db1").changes.assert().isEmpty()
            queries.clear()
            catalog.catalogRows("db1", "part").assert().isEmpty()
            queries.assert().isEmpty()
            ClickHouseWarehouseCatalog(client, "ch", emptyList()).watchSnapshot().assert().isEmpty()
            queries.assert().isEmpty()
        }

    @Test
    fun `catalogRows uses UUID query without system tables subquery when given a valid UUID`(): Unit = runBlocking {
        val capturedParams = mutableListOf<Map<String, Any>>()
        val client = clientOf { sql, params ->
            capturedParams += params
            when {
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql -> responseOf("$WRITER_ROW\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("db"),
            metadataTtl = Duration.ofSeconds(60),
            clock = { 0L },
        )

        val uuid = "550e8400-e29b-41d4-a716-446655440000"
        catalog.catalogRows("db", "t1", uuid).single().table.assert().isEqualTo("t1")
        val directQuery = queries.last().first
        directQuery.assert()
            .contains("c.table_uuid = toUUID({table_uuid:String})")
            .doesNotContain("system.tables")
        capturedParams.last()["table_uuid"].assert().isEqualTo(uuid)

        // Non-UUID or null falls back to catalogRowsSql with the system.tables subquery.
        catalog.catalogRows("db", "t1", "not-a-uuid").single().table.assert().isEqualTo("t1")
        queries.last().first.assert().contains("SELECT uuid FROM system.tables")

        catalog.catalogRows("db", "t1", null).single().table.assert().isEqualTo("t1")
        queries.last().first.assert().contains("SELECT uuid FROM system.tables")
    }

    @Test
    fun `watchSnapshot isolates catalog listing failure per database in both orders`(): Unit = runBlocking {
        val watchRows = listOf(
            """{"database":"bad_db","name":"wow_catalog","uuid":"u-c1","engine":"ReplacingMergeTree","modified":"0","columns":"1","engine_full":""}""",
            """{"database":"bad_db","name":"t_bad","uuid":"u-b1","engine":"MergeTree","modified":"0","columns":"1","engine_full":""}""",
            """{"database":"good_db","name":"wow_catalog","uuid":"u-c2","engine":"ReplacingMergeTree","modified":"0","columns":"1","engine_full":""}""",
            """{"database":"good_db","name":"t_good","uuid":"u-g1","engine":"MergeTree","modified":"0","columns":"1","engine_full":""}""",
        ).joinToString("\n")
        val client = clientOf { sql, params ->
            when {
                "FROM system.tables LEFT JOIN" in sql -> responseOf("$watchRows\n")
                "max(written_at)" in sql && params["database"] == "bad_db" ->
                    CompletableFuture.failedFuture(IllegalStateException("ACCESS_DENIED on bad_db.wow_catalog"))
                "max(written_at)" in sql && params["database"] == "good_db" ->
                    responseOf("""{"table":"t_good","written_at":"2026-01-01 00:00:00.000","rows":"9"}""" + "\n")
                else -> responseOf("")
            }
        }
        for (order in listOf(listOf("bad_db", "good_db"), listOf("good_db", "bad_db"))) {
            val catalog = ClickHouseWarehouseCatalog(client, "ch", order)
            val snapshots = catalog.watchSnapshot()
            snapshots.getValue("bad_db").failure.assert().isNotNull()
            snapshots.getValue("good_db").failure.assert().isNull()
            snapshots.getValue("good_db").tables.map { it.name }.assert().containsExactly("t_good")
            snapshots.getValue("good_db").changes.assert()
                .containsEntry("t_good", "2026-01-01 00:00:00.000|9")
        }
    }
}
