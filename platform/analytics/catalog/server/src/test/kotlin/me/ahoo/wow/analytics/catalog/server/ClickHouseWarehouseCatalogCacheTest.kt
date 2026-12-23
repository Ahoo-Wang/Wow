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
        includeAccessColumns: Boolean = false,
    ): String {
        val extras = if (includeAccessColumns) {
            ""","access_attributes":[{"name":"owner","type":"string","multiple":false},""" +
                """{"name":"salesOwnerId","type":"string","multiple":false}],""" +
                """"access_policy_mode":"delegated","access_policy_digest":"dig-1","access_policy_rule":"r-1""""
        } else {
            ""
        }
        return """{"database":"$database","table":"$table","table_uuid":"u-$table","role":"state",""" +
            """"service":"svc","context":"shop","aggregate":"order","ownership":"tenant",""" +
            """"tenant_column":"tenant_id","owner_column":"","space_column":"","sensitive":[],""" +
            """"references":[],"event_revisions":{},"fingerprint":"fp-1","columns_hash":"h-1",""" +
            """"written_at":"$writtenAt","writer":"sink","access":"$access","declared_paths":[]$extras}"""
    }

    /** Whether [sql] asks what the `wow_catalog` is, which is cached; the tables it speaks of are asked each time. */
    private fun isProbe(sql: String): Boolean = "system." in sql && "'wow_catalog'" in sql

    private fun catalogColumnsBody(migrated: Boolean): String = buildString {
        appendLine("""{"name":"writer","default_kind":"MATERIALIZED","default_expression":"currentUser()"}""")
        appendLine("""{"name":"declared_paths","default_kind":"","default_expression":""}""")
        if (migrated) {
            appendLine("""{"name":"access_attributes","default_kind":"","default_expression":""}""")
            appendLine("""{"name":"access_policy_mode","default_kind":"","default_expression":""}""")
            appendLine("""{"name":"access_policy_digest","default_kind":"","default_expression":""}""")
            appendLine("""{"name":"access_policy_rule","default_kind":"","default_expression":""}""")
        }
    }

    @Test
    fun `caches trustworthy wow_catalog per database within TTL and re-checks after expiry`(): Unit = runBlocking {
        var nowNanos = 0L
        val client = clientOf { sql, params ->
            val db = params["database"].toString()
            when {
                "SELECT name FROM system.tables" in sql -> responseOf("""{"name":"wow_catalog"}""" + "\n")
                "SELECT engine FROM system.tables" in sql ->
                    responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql ->
                    responseOf("""{"default_kind":"MATERIALIZED","default_expression":"currentUser()"}""" + "\n")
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

        // catalogChanges probes system.tables once (caches PRESENT).
        catalog.catalogChanges("db1").assert().containsEntry("t1", "2026-01-01 00:00:00.000")
        // First catalogRows verifies trustworthiness (engine + writer) once and caches TRUSTWORTHY.
        catalog.catalogRows("db1", "t1").single().table.assert().isEqualTo("t1")
        // Subsequent catalogRows and catalogChanges for db1 within TTL issue zero system.tables / system.columns probes.
        catalog.catalogRows("db1", "t2").single().table.assert().isEqualTo("t2")
        catalog.catalogRows("db1", "t3").single().table.assert().isEqualTo("t3")
        catalog.catalogChanges("db1").assert().containsEntry("t1", "2026-01-01 00:00:00.000")

        val db1MetaBeforeExpiry = queries.count { (sql, db) ->
            db == "db1" && isProbe(sql)
        }
        // 1 from catalogChanges (name) + 2 from first catalogRows (engine + writer) = 3 total across 5 calls.
        db1MetaBeforeExpiry.assert().isEqualTo(3)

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
            .assert().isEqualTo(5)
    }

    @Test
    fun `caches absent wow_catalog within TTL and re-checks after expiry`(): Unit = runBlocking {
        var nowNanos = 0L
        var present = false
        val client = clientOf { sql, params ->
            when {
                "SELECT name FROM system.tables" in sql ->
                    responseOf(if (present) """{"name":"wow_catalog"}""" + "\n" else "")
                "SELECT engine FROM system.tables" in sql ->
                    responseOf(if (present) """{"engine":"ReplacingMergeTree"}""" + "\n" else "")
                "FROM system.columns" in sql ->
                    responseOf("""{"default_kind":"MATERIALIZED","default_expression":"currentUser()"}""" + "\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("empty_db", "cold_db"),
            metadataTtl = Duration.ofSeconds(60),
            clock = { nowNanos },
        )

        // Absence discovered via catalogChanges is reused by catalogRows and further catalogChanges within TTL.
        catalog.catalogChanges("empty_db").assert().isEmpty()
        catalog.catalogRows("empty_db", "t1").assert().isEmpty()
        catalog.catalogChanges("empty_db").assert().isEmpty()
        queries.count { (_, db) -> db == "empty_db" }.assert().isEqualTo(1)

        // Absence discovered via cold catalogRows is reused by subsequent catalogRows within TTL.
        catalog.catalogRows("cold_db", "t1").assert().isEmpty()
        catalog.catalogRows("cold_db", "t2").assert().isEmpty()
        queries.count { (_, db) -> db == "cold_db" }.assert().isEqualTo(1)

        // Once TTL expires and wow_catalog appears, catalogRows picks it up.
        present = true
        nowNanos += Duration.ofSeconds(60).toNanos()
        catalog.catalogRows("cold_db", "t1").single().table.assert().isEqualTo("t1")
    }

    @Test
    fun `never caches an untrustworthy wow_catalog and always refuses forged tables`(): Unit = runBlocking {
        var nowNanos = 0L
        var engine = "MergeTree"
        var writerRow = """{"default_kind":"MATERIALIZED","default_expression":"currentUser()"}"""
        val client = clientOf { sql, _ ->
            when {
                "SELECT name FROM system.tables" in sql -> responseOf("""{"name":"wow_catalog"}""" + "\n")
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

        // catalogChanges caches PRESENT, yet catalogRows still checks trustworthiness, refuses, and clears cache.
        catalog.catalogChanges("forged").assert().isEmpty()
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("on MergeTree.")
        // Repeated call within TTL must STILL be refused (never cached trustworthy).
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("on MergeTree.")

        // Plain writer column -> refused.
        engine = "ReplacingMergeTree"
        writerRow = """{"default_kind":"","default_expression":""}"""
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("a plain `writer` column")

        // Missing writer column -> refused.
        writerRow = ""
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("no `writer` column")

        // Wrong materialized expression -> refused.
        writerRow = """{"default_kind":"MATERIALIZED","default_expression":"'trusted'"}"""
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("forged", "t1") } }
            .message.assert().contains("`writer` MATERIALIZED 'trusted'")
    }

    @Test
    fun `invalidates cached catalog metadata on query errors`(): Unit = runBlocking {
        var failDataQuery = false
        var failMetaQuery = false
        val client = clientOf { sql, params ->
            when {
                isProbe(sql) -> {
                    if (failMetaQuery) {
                        CompletableFuture<QueryResponse>().apply {
                            completeExceptionally(IllegalStateException("meta failed"))
                        }
                    } else if ("SELECT name FROM system.tables" in sql) {
                        responseOf("""{"name":"wow_catalog"}""" + "\n")
                    } else if ("SELECT engine FROM system.tables" in sql) {
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    } else {
                        responseOf("""{"default_kind":"MATERIALIZED","default_expression":"currentUser()"}""" + "\n")
                    }
                }
                failDataQuery -> CompletableFuture<QueryResponse>().apply {
                    completeExceptionally(IllegalStateException("UNKNOWN_TABLE"))
                }
                "max(written_at)" in sql ->
                    responseOf("""{"table":"t1","written_at":"2026-01-01 00:00:00.000"}""" + "\n")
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

        // Failure while reading catalogChanges also invalidates cache.
        failDataQuery = true
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogChanges("db") } }
        failDataQuery = false
        catalog.catalogChanges("db").assert().containsKey("t1")
        queries.count { (sql, _) -> isProbe(sql) && "system.tables" in sql }.assert().isEqualTo(1)
        queries.clear()

        // Failure during metadata probe does not cache anything.
        failMetaQuery = true
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogRows("db2", "t1") } }
        assertThrows<IllegalStateException> { runBlocking { catalog.catalogChanges("db2") } }
        failMetaQuery = false
        catalog.catalogRows("db2", "t1").single().table.assert().isEqualTo("t1")
    }

    @Test
    fun `propagates CancellationException from metadata probes and catalog reads`(): Unit = runBlocking {
        var cancelQuery = false
        val client = clientOf { sql, params ->
            if (cancelQuery) {
                return@clientOf CompletableFuture<QueryResponse>().apply { cancel(true) }
            }
            when {
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql ->
                    responseOf("""{"default_kind":"MATERIALIZED","default_expression":"currentUser()"}""" + "\n")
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

        // Warm TRUSTWORTHY for "db", then cancel on cached data reads and cold metadata probes.
        catalog.catalogRows("db", "t1").single().table.assert().isEqualTo("t1")
        cancelQuery = true
        assertThrows<CancellationException> { runBlocking { catalog.catalogRows("db", "t1") } }
        assertThrows<CancellationException> { runBlocking { catalog.catalogChanges("db") } }
        assertThrows<CancellationException> { runBlocking { catalog.catalogRows("cold_db", "t1") } }
        assertThrows<CancellationException> { runBlocking { catalog.catalogChanges("cold_db") } }
    }

    @Test
    fun `rejects negative TTL and skips caching when TTL is zero`(): Unit = runBlocking {
        val client = clientOf { sql, params ->
            when {
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql ->
                    responseOf("""{"default_kind":"MATERIALIZED","default_expression":"currentUser()"}""" + "\n")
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
                "SELECT name FROM system.tables" in sql -> responseOf("""{"name":"wow_catalog"}""" + "\n")
                "max(written_at)" in sql ->
                    responseOf("""{"table":"t1","written_at":"2026-01-01 00:00:00.000"}""" + "\n")
                else -> responseOf(catalogRowJson(params["database"].toString(), params["table"].toString()) + "\n")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("db"),
            clock = { nowNanos },
        )

        catalog.catalogChanges("db").assert().containsKey("t1")
        nowNanos += Duration.ofMinutes(4).plusSeconds(59).toNanos()
        catalog.catalogChanges("db").assert().containsKey("t1")
        queries.count { (sql, _) -> isProbe(sql) && "system.tables" in sql }.assert().isEqualTo(1)

        nowNanos += Duration.ofSeconds(1).toNanos()
        catalog.catalogChanges("db").assert().containsKey("t1")
        queries.count { (sql, _) -> isProbe(sql) && "system.tables" in sql }.assert().isEqualTo(2)
    }

    @Test
    fun `invalidates cached legacy catalog columns when catalogChanges observes a newer written_at`(): Unit =
        runBlocking {
            var nowNanos = 0L
            var migrated = false
            var writtenAt = "2026-01-01 00:00:00.000"
            var access = "policy"
            val client = clientOf { sql, params ->
                val db = params["database"].toString()
                when {
                    "SELECT name FROM system.tables" in sql -> responseOf("""{"name":"wow_catalog"}""" + "\n")
                    "SELECT engine FROM system.tables" in sql ->
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    "FROM system.columns" in sql -> responseOf(catalogColumnsBody(migrated))
                    "max(written_at)" in sql -> responseOf("""{"table":"t1","written_at":"$writtenAt"}""" + "\n")
                    else -> responseOf(
                        catalogRowJson(
                            database = db,
                            table = params["table"].toString(),
                            writtenAt = writtenAt,
                            access = access,
                            includeAccessColumns = migrated && "access_attributes" in sql,
                        ) + "\n",
                    )
                }
            }
            val catalog = ClickHouseWarehouseCatalog(
                client = client,
                connection = "ch",
                databases = listOf("db"),
                metadataTtl = Duration.ofMinutes(5),
                clock = { nowNanos },
            )

            // 1. Initial sync before additive migration caches legacy columns (no access_attributes).
            catalog.catalogChanges("db").assert().containsEntry("t1", "2026-01-01 00:00:00.000")
            val legacyRow = catalog.catalogRows("db", "t1").single()
            legacyRow.accessAttributes.assert().isEmpty()
            queries.clear()

            // 2. Unchanged steady-state poll within TTL triggers zero metadata probes.
            nowNanos += Duration.ofSeconds(30).toNanos()
            catalog.catalogChanges("db").assert().containsEntry("t1", "2026-01-01 00:00:00.000")
            queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(0)

            // 3. Business service upgrades, adds access_* columns and writes a newer written_at within TTL.
            migrated = true
            writtenAt = "2026-01-01 00:01:00.000"
            nowNanos += Duration.ofSeconds(30).toNanos()
            catalog.catalogChanges("db").assert().containsEntry("t1", "2026-01-01 00:01:00.000")
            val migratedRow = catalog.catalogRows("db", "t1").single()
            migratedRow.accessAttributes.map { it.name }.assert().containsExactly("owner", "salesOwnerId")
            migratedRow.accessPolicyMode.assert().isEqualTo("delegated")
            migratedRow.accessPolicyDigest.assert().isEqualTo("dig-1")
            migratedRow.accessPolicyRule.assert().isEqualTo("r-1")
            queries.clear()

            // 4. Once all optional columns are cached, later writes within TTL incur zero metadata probes.
            writtenAt = "2026-01-01 00:02:00.000"
            nowNanos += Duration.ofSeconds(30).toNanos()
            catalog.catalogChanges("db").assert().containsEntry("t1", "2026-01-01 00:02:00.000")
            catalog.catalogRows("db", "t1").single().accessAttributes.map { it.name }
                .assert().containsExactly("owner", "salesOwnerId")
            queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(0)
        }

    @Test
    fun `refreshes cached legacy catalog columns on direct catalogRows when newer written_at arrives`(): Unit =
        runBlocking {
            var migrated = false
            var writtenAt = "2026-01-01 00:00:00.000"
            val client = clientOf { sql, params ->
                val db = params["database"].toString()
                when {
                    "SELECT engine FROM system.tables" in sql ->
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    "FROM system.columns" in sql -> responseOf(catalogColumnsBody(migrated))
                    else -> responseOf(
                        catalogRowJson(
                            database = db,
                            table = params["table"].toString(),
                            writtenAt = writtenAt,
                            access = "policy",
                            includeAccessColumns = migrated && "access_attributes" in sql,
                        ) + "\n",
                    )
                }
            }
            val catalog = ClickHouseWarehouseCatalog(
                client = client,
                connection = "ch",
                databases = listOf("db"),
                metadataTtl = Duration.ofMinutes(5),
                clock = { 0L },
            )

            // Warm legacy cache directly via catalogRows without catalogChanges.
            catalog.catalogRows("db", "t1").single().accessAttributes.assert().isEmpty()
            queries.clear()

            // Same written_at on another unmigrated policy table does not re-probe.
            catalog.catalogRows("db", "t2").single().accessAttributes.assert().isEmpty()
            queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(0)

            // Migration + newer written_at within TTL immediately refreshes columns and re-reads with accessAttributes.
            migrated = true
            writtenAt = "2026-01-01 00:01:00.000"
            val upgraded = catalog.catalogRows("db", "t1").single()
            upgraded.accessAttributes.map { it.name }.assert().containsExactly("owner", "salesOwnerId")
            upgraded.accessPolicyMode.assert().isEqualTo("delegated")
        }

    @Test
    fun `probes once on cached legacy schema when reading a policy row and caches result when still unmigrated`(): Unit =
        runBlocking {
            var migrated = false
            val accessByTable = mutableMapOf("t1" to "default", "t2" to "policy", "t3" to "policy")
            val client = clientOf { sql, params ->
                val db = params["database"].toString()
                val tbl = params["table"]?.toString().orEmpty()
                when {
                    "SELECT engine FROM system.tables" in sql ->
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    "FROM system.columns" in sql -> responseOf(catalogColumnsBody(migrated))
                    else -> responseOf(
                        catalogRowJson(
                            database = db,
                            table = tbl,
                            access = accessByTable[tbl] ?: "default",
                            includeAccessColumns = migrated && "access_attributes" in sql,
                        ) + "\n",
                    )
                }
            }
            val catalog = ClickHouseWarehouseCatalog(
                client = client,
                connection = "ch",
                databases = listOf("db"),
                metadataTtl = Duration.ofMinutes(5),
                clock = { 0L },
            )

            // Warm legacy cache on a default-access table.
            catalog.catalogRows("db", "t1").single().access.assert().isEqualTo("default")
            queries.clear()

            // First policy row on an unmigrated DB triggers one metadata refresh, sees still legacy, and avoids re-reading.
            catalog.catalogRows("db", "t2").single().accessAttributes.assert().isEmpty()
            queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(2)
            queries.count { (sql, _) -> "FROM `db`.wow_catalog WHERE" in sql && "table_uuid" in sql }.assert().isEqualTo(
                1
            )
            queries.clear()

            // Second policy row on the same unmigrated DB with same written_at triggers zero extra probes.
            catalog.catalogRows("db", "t3").single().accessAttributes.assert().isEmpty()
            queries.count { (sql, _) -> isProbe(sql) }.assert().isEqualTo(0)

            // Fresh instance: warm default-access legacy cache, migrate without changing written_at, then read policy row.
            val catalog2 = ClickHouseWarehouseCatalog(
                client = client,
                connection = "ch",
                databases = listOf("db"),
                metadataTtl = Duration.ofMinutes(5),
                clock = { 0L },
            )
            catalog2.catalogRows("db", "t1").single().access.assert().isEqualTo("default")
            migrated = true
            val row = catalog2.catalogRows("db", "t2").single()
            row.accessAttributes.map { it.name }.assert().containsExactly("owner", "salesOwnerId")
            row.accessPolicyMode.assert().isEqualTo("delegated")
        }

    @Test
    fun `first catalogChanges after cold catalogRows invalidates legacy cache when written_at advanced`(): Unit =
        runBlocking {
            var migrated = false
            var writtenAt = "2026-01-01 00:00:00.000"
            val client = clientOf { sql, params ->
                val db = params["database"].toString()
                when {
                    "SELECT name FROM system.tables" in sql -> responseOf("""{"name":"wow_catalog"}""" + "\n")
                    "SELECT engine FROM system.tables" in sql ->
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    "FROM system.columns" in sql -> responseOf(catalogColumnsBody(migrated))
                    "max(written_at)" in sql -> responseOf("""{"table":"t1","written_at":"$writtenAt"}""" + "\n")
                    else -> responseOf(
                        catalogRowJson(
                            database = db,
                            table = params["table"].toString(),
                            writtenAt = writtenAt,
                            access = "default",
                            includeAccessColumns = migrated && "access_attributes" in sql,
                        ) + "\n",
                    )
                }
            }
            val catalog = ClickHouseWarehouseCatalog(
                client = client,
                connection = "ch",
                databases = listOf("db"),
                metadataTtl = Duration.ofMinutes(5),
                clock = { 0L },
            )

            // Cold catalogRows warms legacy cache before catalogChanges has ever been called.
            catalog.catalogRows("db", "t1").single().accessPolicyMode.assert().isEmpty()

            // Migration adds access_* columns and advances written_at.
            migrated = true
            writtenAt = "2026-01-01 00:01:00.000"
            catalog.catalogChanges("db").assert().containsEntry("t1", "2026-01-01 00:01:00.000")
            catalog.catalogRows("db", "t1").single().accessPolicyMode.assert().isEqualTo("delegated")
        }

    @Test
    fun `caches Distributed spreads across databases within TTL and invalidates on Distributed table change`():
        Unit = runBlocking {
        var nowNanos = 0L
        var distModified = "2026-01-01 00:00:00"
        val client = clientOf { sql, _ ->
            when {
                "engine = 'Distributed'" in sql -> responseOf(
                    """{"database":"db1","name":"dist_orders","engine_full":"Distributed('c', 'db1', 'orders')"}""" + "\n",
                )
                "SELECT name FROM system.tables" in sql -> responseOf("""{"name":"wow_catalog"}""" + "\n")
                "max(written_at)" in sql -> responseOf("""{"table":"orders","written_at":"t1","rows":"7"}""" + "\n")
                "metadata_modification_time" in sql -> responseOf(
                    """{"name":"dist_orders","uuid":"u-d","engine":"Distributed",""" +
                        """"modified":"$distModified","server_now":"2026-01-01 00:05:00"}""" + "\n",
                )
                "GROUP BY table" in sql -> responseOf("""{"table":"dist_orders","fingerprint":"fp-1"}""" + "\n")
                else -> responseOf("")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("db1", "db2", "db3"),
            metadataTtl = Duration.ofMinutes(5),
            clock = { nowNanos },
        )

        // Three databases calling catalogChanges + sameRows within TTL trigger ONLY 1 Distributed spreads query (not O(D^2)).
        catalog.catalogChanges("db1")
        catalog.catalogChanges("db2")
        catalog.catalogChanges("db3")
        catalog.sameRows("db1", "orders")
        queries.count { (sql, _) -> "engine = 'Distributed'" in sql }.assert().isEqualTo(1)

        // When tables() sees a Distributed table modified, spreads cache is invalidated immediately.
        catalog.tables("db1")
        distModified = "2026-01-01 00:01:00"
        catalog.tables("db1")
        catalog.catalogChanges("db1")
        queries.count { (sql, _) -> "engine = 'Distributed'" in sql }.assert().isEqualTo(2)

        // Expiry after metadataTtl also refreshes spreads once.
        nowNanos += Duration.ofMinutes(5).toNanos()
        catalog.catalogChanges("db1")
        catalog.catalogChanges("db2")
        queries.count { (sql, _) -> "engine = 'Distributed'" in sql }.assert().isEqualTo(3)
    }

    @Test
    fun `tables skips system columns when unchanged outside 1s window, rechecks within 1s window, and reconciles periodically`():
        Unit = runBlocking {
        var nowNanos = 0L
        var serverNow = "2026-10-20 10:00:00"
        var modified = "2026-10-20 10:00:00"
        var fingerprint = "fp-1"
        val client = clientOf { sql, _ ->
            when {
                "metadata_modification_time" in sql -> responseOf(
                    """{"name":"orders","uuid":"u-orders","engine":"MergeTree",""" +
                        """"modified":"$modified","server_now":"$serverNow"}""" + "\n",
                )
                "GROUP BY table" in sql -> responseOf("""{"table":"orders","fingerprint":"$fingerprint"}""" + "\n")
                else -> error("Unexpected SQL: $sql")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("db"),
            metadataTtl = Duration.ofMinutes(5),
            clock = { nowNanos },
            columnReconcileInterval = Duration.ofMinutes(10),
        )

        // Poll 1 (cold): queries system.tables + system.columns.
        catalog.tables("db").single().columns.assert().isEqualTo("fp-1")
        queries.count { (sql, _) -> "FROM system.columns" in sql }.assert().isEqualTo(1)

        // Poll 2: an ALTER occurred in the SAME second (10:00:00) as Poll 1's serverNow -> modified is within 1s of
        // previous serverNow, so system.columns IS re-queried and detects fp-2!
        fingerprint = "fp-2"
        serverNow = "2026-10-20 10:02:00"
        nowNanos += Duration.ofMinutes(2).toNanos()
        catalog.tables("db").single().columns.assert().isEqualTo("fp-2")
        queries.count { (sql, _) -> "FROM system.columns" in sql }.assert().isEqualTo(2)

        // Poll 3: modified (10:00:00) is now 2 minutes older than Poll 2's serverNow (10:02:00) -> ZERO system.columns query!
        serverNow = "2026-10-20 10:04:00"
        nowNanos += Duration.ofMinutes(2).toNanos()
        catalog.tables("db").single().columns.assert().isEqualTo("fp-2")
        queries.count { (sql, _) -> "FROM system.columns" in sql }.assert().isEqualTo(2)

        // Poll 4: once columnReconcileInterval (10m) elapses, full column reconcile runs as defense-in-depth.
        fingerprint = "fp-3"
        serverNow = "2026-10-20 10:12:00"
        nowNanos += Duration.ofMinutes(8).toNanos()
        catalog.tables("db").single().columns.assert().isEqualTo("fp-3")
        queries.count { (sql, _) -> "FROM system.columns" in sql }.assert().isEqualTo(3)
    }
}
