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
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * Verifies distinguishing grant-hidden tables from absent tables across `wow_catalog` lookups (`catalogRows`,
 * `watchSnapshot`, `CatalogInserterWatcher`) and backing `_state` inspection behind `_state_flat`.
 */
class ClickHouseCatalogVisibilityTest {
    private fun responseOf(body: String): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        return CompletableFuture.completedFuture(response)
    }

    private fun denied(table: String): CompletableFuture<QueryResponse> = CompletableFuture.failedFuture(
        ServerException(497, "Not enough privileges to access $table", 403, "q-497"),
    )

    @Test
    fun `hidden wow_catalog is refused on catalogRows and watchSnapshot and never cached`(): Unit = runBlocking {
        var existsCalls = 0
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            when {
                "EXISTS TABLE" in sql -> {
                    existsCalls++
                    denied("hidden_db.wow_catalog")
                }
                else -> responseOf("")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("hidden_db"),
            metadataTtl = Duration.ofMinutes(5),
            clock = { 0L },
        )

        val rowsErr1 = assertThrows<ClickHouseCatalogHiddenException> {
            runBlocking { catalog.catalogRows("hidden_db", "t1") }
        }
        rowsErr1.database.assert().isEqualTo("hidden_db")
        rowsErr1.message.assert().contains("hidden_db.wow_catalog", "SELECT")
        val rowsErr2 = assertThrows<ClickHouseCatalogHiddenException> {
            runBlocking { catalog.catalogRows("hidden_db", "t1") }
        }
        rowsErr2.message.assert().contains("hidden_db.wow_catalog", "SELECT")
        val watchErr = checkNotNull(catalog.watchSnapshot().getValue("hidden_db").failure)
        watchErr.assert().isInstanceOf(ClickHouseCatalogHiddenException::class.java)
        watchErr.message.assert().contains("hidden_db.wow_catalog", "SELECT")
        // Never cached: all three calls probed EXISTS TABLE.
        existsCalls.assert().isEqualTo(3)
    }

    @Test
    fun `watchSnapshot isolates hidden wow_catalog per database while sibling databases stay healthy`(): Unit =
        runBlocking {
            val watchRows = listOf(
                """{"database":"good_db","name":"wow_catalog","uuid":"u-c","engine":"ReplacingMergeTree","modified":"0","columns":"1","engine_full":"","comment":"","sorting_key":""}""",
                """{"database":"good_db","name":"orders","uuid":"u-o","engine":"MergeTree","modified":"2026-01-01 00:00:00","columns":"1","engine_full":"","comment":"","sorting_key":"id"}""",
                """{"database":"hidden_db","name":"events","uuid":"u-e","engine":"MergeTree","modified":"2026-01-01 00:00:00","columns":"1","engine_full":"","comment":"","sorting_key":"id"}""",
                """{"database":"absent_db","name":"plain","uuid":"u-p","engine":"MergeTree","modified":"2026-01-01 00:00:00","columns":"1","engine_full":"","comment":"","sorting_key":"id"}""",
            ).joinToString("\n")
            var hiddenExistsCalls = 0
            var absentExistsCalls = 0
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                when {
                    "FROM system.tables LEFT JOIN" in sql -> responseOf("$watchRows\n")
                    "EXISTS TABLE `hidden_db`.`wow_catalog`" in sql -> {
                        hiddenExistsCalls++
                        denied("hidden_db.wow_catalog")
                    }
                    "EXISTS TABLE `absent_db`.`wow_catalog`" in sql -> {
                        absentExistsCalls++
                        responseOf("""{"result":0}""" + "\n")
                    }
                    "max(written_at)" in sql ->
                        responseOf("""{"table":"orders","written_at":"2026-01-01 00:00:00.000","rows":"7"}""" + "\n")
                    else -> responseOf("")
                }
            }
            val catalog = ClickHouseWarehouseCatalog(
                client = client,
                connection = "ch",
                databases = listOf("good_db", "hidden_db", "absent_db"),
                metadataTtl = Duration.ofMinutes(5),
                clock = { 0L },
            )

            val first = catalog.watchSnapshot()
            first.getValue("good_db").failure.assert().isNull()
            first.getValue("good_db").tables.map { it.name }.assert().containsExactly("orders")
            first.getValue("good_db").changes.assert().containsEntry("orders", "2026-01-01 00:00:00.000|7")
            first.getValue("absent_db").failure.assert().isNull()
            first.getValue("absent_db").tables.map { it.name }.assert().containsExactly("plain")
            val hiddenFailure = checkNotNull(first.getValue("hidden_db").failure)
            hiddenFailure.assert().isInstanceOf(ClickHouseCatalogHiddenException::class.java)
            hiddenFailure.message.assert().contains("hidden_db.wow_catalog", "SELECT")

            // Second watch within TTL: absent_db stays cached (0 more EXISTS), hidden_db is NEVER cached (re-probed).
            val second = catalog.watchSnapshot()
            second.getValue("hidden_db").failure.assert().isNotNull()
            second.getValue("good_db").failure.assert().isNull()
            second.getValue("absent_db").failure.assert().isNull()
            hiddenExistsCalls.assert().isEqualTo(2)
            absentExistsCalls.assert().isEqualTo(1)
        }

    @Test
    fun `CatalogInserterWatcher flags hidden wow_catalog without stalling healthy sibling databases`(): Unit =
        runBlocking {
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                when {
                    "WHERE name = 'wow_catalog'" in sql -> responseOf("""{"database":"good_db"}""" + "\n")
                    "EXISTS TABLE `hidden_db`.`wow_catalog`" in sql -> denied("hidden_db.wow_catalog")
                    "system.grants" in sql -> responseOf(
                        """{"user_name":"etl","role_name":null,"database":"good_db","table":null,"column":null,"is_partial_revoke":0}""" + "\n",
                    )
                    "system.role_grants" in sql -> responseOf("")
                    else -> responseOf("")
                }
            }
            val watcher =
                CatalogInserterWatcher(client, listOf("hidden_db", "good_db"), setOf("sink"), testCatalogServerLaunch)
            val warnings = watcher.look()
            warnings.any { "hidden_db.wow_catalog" in it && "SELECT" in it }.assert().isTrue()
            warnings.any { "good_db.wow_catalog" in it && "[etl]" in it }.assert().isTrue()
            watcher.healthSnapshot().assert().isEqualTo(
                CatalogInserterWatcher.HealthSnapshot(
                    grantsReadable = true,
                    grantsError = null,
                    warnedDatabases = listOf("good_db"),
                    hiddenCatalogDatabases = listOf("hidden_db"),
                ),
            )
            // Repeat look suppresses duplicate warning while keeping health degraded.
            watcher.look().assert().isEmpty()
            val health = AnalyticsCatalogConfiguration.catalogWatchHealth(
                CatalogWatcher.HealthSnapshot(),
                watcher.healthSnapshot(),
            )
            health.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            health.details["hiddenCatalogDatabases"].assert().isEqualTo(listOf("hidden_db"))
        }

    @Test
    fun `CatalogInserterWatcher flags hidden-only database as DEGRADED and clears once absent`(): Unit =
        runBlocking {
            var hidden = true
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                when {
                    "EXISTS TABLE `only_db`.`wow_catalog`" in sql ->
                        if (hidden) denied("only_db.wow_catalog") else responseOf("""{"result":0}""" + "\n")
                    else -> responseOf("")
                }
            }
            var nowNanos = 0L
            val watcher = CatalogInserterWatcher(
                databases = listOf("only_db"),
                trusted = setOf("sink"),
                launch = testCatalogServerLaunch,
                interval = CatalogInserterWatcher.DEFAULT_INTERVAL,
                clock = { nowNanos },
                readRows = { sql, params -> ClickHouseDatasetWarehouse.readJsonRows(client, sql, params) },
            )
            watcher.look().single().assert().contains("only_db.wow_catalog", "SELECT")
            watcher.healthSnapshot().hiddenCatalogDatabases.assert().containsExactly("only_db")
            AnalyticsCatalogConfiguration.catalogWatchHealth(
                CatalogWatcher.HealthSnapshot(),
                watcher.healthSnapshot(),
            ).status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)

            hidden = false
            watcher.look().assert().isEmpty()
            watcher.healthSnapshot().hiddenCatalogDatabases.assert().isEmpty()
            AnalyticsCatalogConfiguration.catalogWatchHealth(
                CatalogWatcher.HealthSnapshot(),
                watcher.healthSnapshot(),
            ).status.assert().isEqualTo(org.springframework.boot.health.contributor.Status.UP)

            // Hidden again re-emits the warning, once the absence found before is asked about again.
            hidden = true
            nowNanos += CatalogInserterWatcher.DEFAULT_METADATA_TTL.toNanos()
            watcher.look().single().assert().contains("only_db.wow_catalog")
        }

    @Test
    fun `observe handles concurrent wow_catalog creation and unlisted EXISTS=1 as Hidden`(): Unit = runBlocking {
        var existsProbeCount = 0
        val watchRows =
            """{"database":"race_db","name":"orders","uuid":"u1","engine":"MergeTree","modified":"0","columns":"1","engine_full":"","comment":"","sorting_key":"id"}""" + "\n" +
                """{"database":"ghost_db","name":"orders","uuid":"u2","engine":"MergeTree","modified":"0","columns":"1","engine_full":"","comment":"","sorting_key":"id"}""" + "\n"
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val db = secondArg<Map<String, Any>>()["database"]?.toString()
            when {
                "FROM system.tables LEFT JOIN" in sql -> responseOf(watchRows)
                "EXISTS TABLE" in sql -> responseOf("""{"result":1}""" + "\n")
                "SELECT name FROM system.tables" in sql -> if (db == "race_db") {
                    existsProbeCount++
                    responseOf("""{"name":"wow_catalog"}""" + "\n")
                } else {
                    responseOf("")
                }
                "max(written_at)" in sql ->
                    responseOf("""{"table":"orders","written_at":"2026-01-01 00:00:00.000","rows":"1"}""" + "\n")
                else -> responseOf("")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("race_db", "ghost_db"))
        val snapshots = catalog.watchSnapshot()
        existsProbeCount.assert().isEqualTo(1)
        snapshots.getValue("race_db").failure.assert().isNull()
        snapshots.getValue("race_db").changes.assert().containsKey("orders")
        snapshots.getValue("ghost_db").failure.assert().isInstanceOf(ClickHouseCatalogHiddenException::class.java)
    }

    @Test
    fun `backing _state lookup handles concurrent creation and unlisted EXISTS=1 as Hidden`(): Unit = runBlocking {
        var backingReads = 0
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val table = secondArg<Map<String, Any>>()["table"]?.toString()
            when {
                "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                "EXISTS TABLE" in sql -> responseOf("""{"result":1}""" + "\n")
                "SELECT engine, engine_full, sorting_key FROM system.tables" in sql ->
                    if (table == "shop__race__state" && ++backingReads > 1) {
                        responseOf("""{"engine":"MergeTree","engine_full":"MergeTree","sorting_key":"id"}""" + "\n")
                    } else {
                        responseOf("")
                    }
                "FROM system.tables" in sql -> responseOf(sinkFlat(table))
                else -> responseOf("")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db"), Duration.ZERO)
        val created = checkNotNull(catalog.table("db", "shop__race__state_flat"))
        created.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
        created.readProblem.assert().contains("[MergeTree]", "does not support FINAL")
        val ghost = checkNotNull(catalog.table("db", "shop__ghost__state_flat"))
        ghost.readMode.assert().isEqualTo(TableReadMode.DIRECT)
        ghost.hiddenBackingState.assert().isEqualTo("db.shop__ghost__state")
    }

    @Test
    fun `sink _state_flat with hidden backing _state stays DIRECT with hiddenBackingState and caches Hidden for metadataTtl`(): Unit =
        runBlocking {
            var nowNanos = 0L
            var existsCalls = 0
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                val table = secondArg<Map<String, Any>>()["table"]?.toString()
                when {
                    "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                    "EXISTS TABLE `db`.`shop__order__state`" in sql -> {
                        existsCalls++
                        denied("db.shop__order__state")
                    }
                    "EXISTS TABLE `db`.`user__" in sql -> denied("a table of db")
                    "SELECT engine, engine_full, sorting_key FROM system.tables" in sql -> responseOf("")
                    "FROM system.tables" in sql && table == "shop__order__state_flat" -> responseOf(sinkFlat(table))
                    "FROM system.tables" in sql && table == "user__order__state_flat" ->
                        responseOf(sinkFlat(table, comment = ""))
                    "FROM system.tables" in sql && table == "user__custom__state_flat" ->
                        responseOf(
                            """{"uuid":"u2","engine":"View","engine_full":"","comment":"","as_select":"SELECT 1"}""" + "\n",
                        )
                    else -> responseOf("")
                }
            }
            val catalog = ClickHouseWarehouseCatalog(
                client = client,
                connection = "ch",
                databases = listOf("db"),
                metadataTtl = Duration.ofSeconds(60),
                clock = { nowNanos },
            )

            suspend fun hiddenDirect() = checkNotNull(catalog.table("db", "shop__order__state_flat")).let {
                it.readMode.assert().isEqualTo(TableReadMode.DIRECT)
                it.readProblem.assert().isNull()
                it.hiddenBackingState.assert().isEqualTo("db.shop__order__state")
            }
            hiddenDirect()
            // Repeated lookup within TTL reuses cached Hidden (no extra EXISTS TABLE).
            hiddenDirect()
            existsCalls.assert().isEqualTo(1)
            // After TTL expires, EXISTS TABLE is probed again.
            nowNanos += Duration.ofSeconds(60).toNanos()
            hiddenDirect()
            existsCalls.assert().isEqualTo(2)

            // A view of another's making is held to what it reads, whatever table its name says.
            val plain = checkNotNull(catalog.table("db", "user__custom__state_flat"))
            plain.readMode.assert().isEqualTo(TableReadMode.DIRECT)
            plain.readProblem.assert().isNull()
            plain.hiddenBackingState.assert().isNull()
            val over = checkNotNull(catalog.table("db", "user__order__state_flat"))
            over.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
            over.readProblem.assert().contains("[db.user__order__state]", "cannot see", "grant SHOW TABLES")
        }

    /** The row of a flat view [table] over the `_state` its name says, made by the Sink unless [comment] is another's. */
    private fun sinkFlat(table: String?, comment: String = "wow-sink-format:1"): String {
        val backing = table.orEmpty().removeSuffix("_flat")
        return """{"uuid":"u1","engine":"View","engine_full":"","comment":"$comment",""" +
            """"as_select":"SELECT * FROM db.$backing FINAL"}""" + "\n"
    }

    @Test
    fun `EXISTS=1 with empty re-read does not cache Hidden for backing _state`(): Unit = runBlocking {
        var existsResult = 1
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val table = secondArg<Map<String, Any>>()["table"]?.toString()
            when {
                "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                "EXISTS TABLE `db`.`shop__race__state`" in sql -> responseOf("""{"result":$existsResult}""" + "\n")
                "SELECT engine, engine_full, sorting_key FROM system.tables" in sql -> responseOf("")
                "FROM system.tables" in sql -> responseOf(sinkFlat(table))
                else -> responseOf("")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db"), Duration.ofSeconds(60), { 0L })
        // First call: EXISTS=1 + empty re-read (transient drop race) -> DIRECT with hiddenBackingState, NOT cached.
        val racing = checkNotNull(catalog.table("db", "shop__race__state_flat"))
        racing.readMode.assert().isEqualTo(TableReadMode.DIRECT)
        racing.hiddenBackingState.assert().isEqualTo("db.shop__race__state")
        // Second call within TTL: EXISTS=0 -> immediately observes Absent.
        existsResult = 0
        val dropped = checkNotNull(catalog.table("db", "shop__race__state_flat"))
        dropped.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
        dropped.readProblem.assert().contains("does not exist")
    }

    @Test
    fun `Distributed backing _state distinguishes hidden _state_local from absent _state_local`(): Unit = runBlocking {
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val table = secondArg<Map<String, Any>>()["table"]?.toString()
            when {
                "FROM system.columns" in sql -> responseOf("""{"name":"tenant_id","type":"String"}""" + "\n")
                "EXISTS TABLE `db`.`shop__dist__state_local`" in sql -> denied("db.shop__dist__state_local")
                "EXISTS TABLE `db`.`shop__gone__state_local`" in sql -> responseOf("""{"result":0}""" + "\n")
                "SELECT engine, engine_full, sorting_key FROM system.tables" in sql -> when (table) {
                    "shop__dist__state" -> responseOf(
                        """{"engine":"Distributed","engine_full":"Distributed('default', 'db', 'shop__dist__state_local', sipHash64(tenant_id))","sorting_key":""}""" +
                            "\n",
                    )
                    "shop__gone__state" -> responseOf(
                        """{"engine":"Distributed","engine_full":"Distributed('default', 'db', 'shop__gone__state_local', sipHash64(tenant_id))","sorting_key":""}""" +
                            "\n",
                    )
                    else -> responseOf("")
                }
                "FROM system.tables" in sql -> responseOf(sinkFlat(table))
                else -> responseOf("")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("db"), Duration.ZERO)

        val hiddenLocal = checkNotNull(catalog.table("db", "shop__dist__state_flat"))
        hiddenLocal.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
        hiddenLocal.readProblem.assert()
            .contains("db.shop__dist__state_local", "not visible", "SHOW TABLES")
            .doesNotContain("does not exist")

        val absentLocal = checkNotNull(catalog.table("db", "shop__gone__state_flat"))
        absentLocal.readMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
        absentLocal.readProblem.assert()
            .contains("db.shop__gone__state_local", "does not exist")
            .doesNotContain("not visible")
    }

    @Test
    fun `SHOW TABLES-only grant on wow_catalog throws ClickHouseCatalogHiddenException across all catalog paths`(): Unit =
        runBlocking {
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                when {
                    "FROM system.tables LEFT JOIN" in sql -> responseOf(
                        """{"database":"show_db","name":"wow_catalog","uuid":"u-c","engine":"ReplacingMergeTree","modified":"0","columns":"0","engine_full":"","comment":"","sorting_key":""}""" +
                            "\n" +
                            """{"database":"show_db","name":"orders","uuid":"u-o","engine":"MergeTree","modified":"0","columns":"1","engine_full":"","comment":"","sorting_key":"id"}""" +
                            "\n",
                    )
                    "SELECT engine FROM system.tables" in sql ->
                        responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                    "SELECT name FROM system.tables" in sql ->
                        responseOf("""{"name":"wow_catalog"}""" + "\n")
                    "FROM system.columns" in sql -> responseOf("")
                    "max(written_at)" in sql -> denied("show_db.wow_catalog")
                    else -> denied("show_db.wow_catalog")
                }
            }
            val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("show_db"), Duration.ZERO)

            // system.columns returning 0 rows -> ClickHouseCatalogHiddenException (not "no writer column").
            assertThrows<ClickHouseCatalogHiddenException> {
                runBlocking { catalog.catalogRows("show_db", "orders") }
            }.message.assert().contains("show_db.wow_catalog", "SELECT")

            // Direct 497 from watchSnapshot listing -> ClickHouseCatalogHiddenException with cause.
            val watchFailure = checkNotNull(catalog.watchSnapshot().getValue("show_db").failure)
            watchFailure.assert().isInstanceOf(ClickHouseCatalogHiddenException::class.java)
            watchFailure.message.assert().contains("show_db.wow_catalog", "SELECT")
            watchFailure.cause.assert().isNotNull()
        }

    @Test
    fun `CatalogInserterWatcher isolates per-database probe errors so healthy databases are still audited`(): Unit =
        runBlocking {
            val client = mockk<Client>()
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                when {
                    "FROM system.tables" in sql -> responseOf("""{"database":"good_db"}""" + "\n")
                    "EXISTS TABLE `broken_db`.`wow_catalog`" in sql ->
                        CompletableFuture.failedFuture(IllegalStateException("probe boom"))
                    "FROM system.grants" in sql -> responseOf(
                        """{"user_name":"evil","role_name":null,"database":"good_db","table":"wow_catalog","column":null,"is_partial_revoke":0}""" +
                            "\n",
                    )
                    "FROM system.role_grants" in sql -> responseOf("")
                    else -> responseOf("")
                }
            }
            val watcher =
                CatalogInserterWatcher(client, listOf("broken_db", "good_db"), setOf("sink"), testCatalogServerLaunch)
            val warnings = watcher.look()
            warnings.any { "broken_db.wow_catalog" in it }.assert().isTrue()
            warnings.any { "good_db.wow_catalog" in it && "evil" in it }.assert().isTrue()
            watcher.healthSnapshot().warnedDatabases.assert().containsExactly("good_db")
            watcher.healthSnapshot().grantsReadable.assert().isEqualTo(true)
            watcher.healthSnapshot().grantsError.assert().isNull()
            watcher.healthSnapshot().failingCatalogDatabases.assert().containsExactly("broken_db")
            val health = AnalyticsCatalogConfiguration.catalogWatchHealth(
                CatalogWatcher.HealthSnapshot(),
                watcher.healthSnapshot(),
            )
            health.status.assert().isEqualTo(AnalyticsCatalogConfiguration.DEGRADED)
            health.details["failingCatalogDatabases"].assert().isEqualTo(listOf("broken_db"))
            // Repeat look dedupes both warnings.
            watcher.look().assert().isEmpty()
        }
}
