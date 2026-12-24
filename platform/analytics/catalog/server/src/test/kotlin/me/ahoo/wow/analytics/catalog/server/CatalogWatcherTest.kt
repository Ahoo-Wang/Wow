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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.domain.warehouse.BatchedWarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.test.answeringCommandClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** The watcher sends `SyncSource` through the node's [CommandClient] as the catalog administrator (decision D257). */
class CatalogWatcherTest {
    private val sent = CopyOnWriteArrayList<Pair<Caller?, CommandRequest<*>>>()

    /** Whether table `down` fails. */
    private var down = true

    /** Succeeds for table `ok`, rejects `bad`, fails `down` while [down]; every request is kept in [sent]. */
    private fun commands() = answeringCommandClient { call ->
        sent += call.caller to call.request
        val ref = AnalyticsCatalogContract.Source.ref(call.caller!!.tenantId, call.request.aggregateId!!)
        when ((call.request.command as SyncSource).table) {
            "bad" -> call.rejected("analytics.source.bad", ref = ref)
            "down" -> if (down) call.failed("wow.storage.unavailable", ref = ref) else call.committed(ref = ref)
            else -> call.committed(ref = ref)
        }
    }

    private val catalog = object : WarehouseCatalog by WarehouseCatalog.NONE {
        override val connection: String = "ch"
        override val databases: List<String> = listOf("db")

        override suspend fun tables(database: String): List<WarehouseTableInfo> =
            listOf("ok", "bad", "down").map { WarehouseTableInfo(it, "u-$it", "MergeTree", "0") }
    }

    @Test
    fun `a table is synced until its SyncSource succeeds, as the catalog administrator`(): Unit = runBlocking {
        var nowNanos = 0L
        val commands = commands()
        val watcher = CatalogWatcher(catalog, { commands }, Duration.ofSeconds(1), NONE, clock = { nowNanos })
        watcher.look().assert().isEqualTo(1)
        sent.map { (it.second.command as SyncSource).table }.assert().containsExactly("ok", "bad", "down")
        sent.all { it.first == CatalogWatcher.CALLER }.assert().isTrue()
        // The source's type comes from its command's class; its id is the table's.
        sent.first().second.assert()
            .isEqualTo(CommandRequest.of(SyncSource("db", "ok"), AnalyticsCatalogContext.sourceIdOf("ch", "db", "ok")))
        sent.clear()
        down = false
        // Within the backoff window, unchanged failing tables are skipped.
        watcher.look().assert().isEqualTo(0)
        sent.assert().isEmpty()
        // Once the backoff window elapses, the table that synced is not sent again; the two that did not are.
        nowNanos += Duration.ofSeconds(1).toNanos()
        watcher.look().assert().isEqualTo(1)
        sent.map { (it.second.command as SyncSource).table }.assert().containsExactly("bad", "down")
    }

    @Test
    fun `a table whose columns change in the same second as the last look is synced again`(): Unit = runBlocking {
        val commands = commands().also { down = false }
        var fingerprint = "f-1"
        val altered = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val connection: String = "ch"
            override val databases: List<String> = listOf("db")

            // The metadata time stays the same second: only the columns' fingerprint tells the ALTER.
            override suspend fun tables(database: String): List<WarehouseTableInfo> =
                listOf(WarehouseTableInfo("ok", "u-ok", "MergeTree", "2026-10-20 10:00:00", fingerprint))
        }
        val watcher = CatalogWatcher(altered, { commands }, Duration.ofSeconds(1), NONE)
        watcher.look().assert().isEqualTo(1)
        watcher.look().assert().isEqualTo(0)
        fingerprint = "f-2"
        watcher.look().assert().isEqualTo(1)
    }

    @Test
    fun `a table dropped while the catalog was down is synced at the first look after it starts`(): Unit =
        runBlocking {
            val commands = commands().also { down = false }
            var listed = listOf("ok", "orders")
            val warehouse = object : WarehouseCatalog by WarehouseCatalog.NONE {
                override val connection: String = "ch"
                override val databases: List<String> = listOf("db")

                override suspend fun tables(database: String): List<WarehouseTableInfo> =
                    listed.map { WarehouseTableInfo(it, "u-$it", "MergeTree", "0") }
            }
            // The catalog holds both sources: the first process synced them.
            val held = mutableListOf<Pair<String, String>>()
            val sources = CatalogSources { connection, database ->
                held += connection to database
                setOf("ok", "orders")
            }
            CatalogWatcher(warehouse, { commands }, Duration.ofSeconds(1), sources).look().assert().isEqualTo(2)
            // The table is dropped while no watcher runs; the next process's watcher syncs it, once.
            listed = listOf("ok")
            sent.clear()
            held.clear()
            val restarted = CatalogWatcher(warehouse, { commands }, Duration.ofSeconds(1), sources)
            restarted.look().assert().isEqualTo(2)
            sent.map { (it.second.command as SyncSource).table }.assert().containsExactlyInAnyOrder("ok", "orders")
            sent.clear()
            restarted.look().assert().isEqualTo(0)
            restarted.look().assert().isEqualTo(0)
            sent.assert().isEmpty()
            // The sources the catalog holds are read once, at the first look of the database.
            held.assert().containsExactly("ch" to "db")
        }

    @Test
    fun `a dropped table whose sync failed is synced again once its backoff elapses`(): Unit = runBlocking {
        var nowNanos = 0L
        val commands = commands()
        val warehouse = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val connection: String = "ch"
            override val databases: List<String> = listOf("db")
        }
        val watcher = CatalogWatcher(
            warehouse,
            { commands },
            Duration.ofSeconds(1),
            CatalogSources { _, _ -> setOf("down") },
            clock = { nowNanos },
        )
        watcher.look().assert().isEqualTo(0)
        down = false
        // Before backoff elapses, the failed drop sync is skipped.
        watcher.look().assert().isEqualTo(0)
        nowNanos += Duration.ofSeconds(1).toNanos()
        watcher.look().assert().isEqualTo(1)
        sent.map { (it.second.command as SyncSource).table }.assert().containsExactly("down", "down")
    }

    @Test
    fun `backs off failing tables exponentially up to maxBackoff and resets on recovery`(): Unit = runBlocking {
        var nowNanos = 0L
        val commands = commands()
        val singleBad = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val connection: String = "ch"
            override val databases: List<String> = listOf("db")

            override suspend fun tables(database: String): List<WarehouseTableInfo> =
                listOf(WarehouseTableInfo("down", "u-down", "MergeTree", "0"))
        }
        val watcher = CatalogWatcher(
            catalog = singleBad,
            commands = { commands },
            interval = Duration.ofSeconds(10),
            sources = NONE,
            maxBackoff = Duration.ofSeconds(35),
            clock = { nowNanos },
        )

        // Attempt 1 fails -> 10s backoff.
        watcher.look().assert().isEqualTo(0)
        sent.assert().hasSize(1)

        // 9s later: still in backoff.
        nowNanos += Duration.ofSeconds(9).toNanos()
        watcher.look().assert().isEqualTo(0)
        sent.assert().hasSize(1)

        // 10s total: attempt 2 fails -> 20s backoff.
        nowNanos += Duration.ofSeconds(1).toNanos()
        watcher.look().assert().isEqualTo(0)
        sent.assert().hasSize(2)

        // 19s later: still in backoff.
        nowNanos += Duration.ofSeconds(19).toNanos()
        watcher.look().assert().isEqualTo(0)
        sent.assert().hasSize(2)

        // 20s later: attempt 3 fails -> capped at 35s maxBackoff (instead of 40s).
        nowNanos += Duration.ofSeconds(1).toNanos()
        watcher.look().assert().isEqualTo(0)
        sent.assert().hasSize(3)

        // 34s later: still in backoff.
        nowNanos += Duration.ofSeconds(34).toNanos()
        watcher.look().assert().isEqualTo(0)
        sent.assert().hasSize(3)

        // 35s later: recovers and clears backoff.
        down = false
        nowNanos += Duration.ofSeconds(1).toNanos()
        watcher.look().assert().isEqualTo(1)
        sent.assert().hasSize(4)

        // Subsequent look sends nothing because table is now seen.
        nowNanos += Duration.ofMinutes(10).toNanos()
        watcher.look().assert().isEqualTo(0)
        sent.assert().hasSize(4)
    }

    @Test
    fun `immediately clears backoff and retries when a failing table listing or catalog change updates`(): Unit =
        runBlocking {
            var nowNanos = 0L
            var columnsFingerprint = "c-1"
            var catalogWrittenAt = "2026-01-01 00:00:00"
            val commands = commands()
            val dynamicWarehouse = object : WarehouseCatalog by WarehouseCatalog.NONE {
                override val connection: String = "ch"
                override val databases: List<String> = listOf("db")

                override suspend fun tables(database: String): List<WarehouseTableInfo> =
                    listOf(WarehouseTableInfo("down", "u-down", "MergeTree", "0", columnsFingerprint))

                override suspend fun catalogChanges(database: String): Map<String, String> =
                    mapOf("down" to catalogWrittenAt)
            }
            val watcher = CatalogWatcher(
                catalog = dynamicWarehouse,
                commands = { commands },
                interval = Duration.ofSeconds(30),
                sources = NONE,
                maxBackoff = Duration.ofMinutes(30),
                clock = { nowNanos },
            )

            // Attempt 1 fails -> 30s backoff; attempt 2 at +30s fails -> 60s backoff.
            watcher.look().assert().isEqualTo(0)
            nowNanos += Duration.ofSeconds(30).toNanos()
            watcher.look().assert().isEqualTo(0)
            sent.assert().hasSize(2)

            // Still inside 60s backoff: unchanged listing is skipped.
            nowNanos += Duration.ofSeconds(10).toNanos()
            watcher.look().assert().isEqualTo(0)
            sent.assert().hasSize(2)

            // Columns change -> backoff is cleared immediately and retried right away (even still failing -> resets to 30s).
            columnsFingerprint = "c-2"
            watcher.look().assert().isEqualTo(0)
            sent.assert().hasSize(3)

            // Because attempt counter reset to 1, backoff is 30s (not 120s).
            nowNanos += Duration.ofSeconds(29).toNanos()
            watcher.look().assert().isEqualTo(0)
            sent.assert().hasSize(3)

            // Catalog written_at changes while still in backoff -> immediately retries and succeeds.
            down = false
            catalogWrittenAt = "2026-01-01 00:01:00"
            watcher.look().assert().isEqualTo(1)
            sent.assert().hasSize(4)
        }

    @Test
    fun `cleans up backoff when an unseen failing table disappears and immediately syncs a seen failing table when dropped`(): Unit =
        runBlocking {
            var nowNanos = 0L
            var tables = listOf(
                WarehouseTableInfo("down", "u-down", "MergeTree", "0", "c-1"),
                WarehouseTableInfo("bad", "u-bad", "MergeTree", "0", "c-1"),
            )
            val commands = commands()
            val dynamicWarehouse = object : WarehouseCatalog by WarehouseCatalog.NONE {
                override val connection: String = "ch"
                override val databases: List<String> = listOf("db")

                override suspend fun tables(database: String): List<WarehouseTableInfo> = tables
            }
            val watcher = CatalogWatcher(
                catalog = dynamicWarehouse,
                commands = { commands },
                interval = Duration.ofSeconds(30),
                sources = NONE,
                clock = { nowNanos },
            )

            // First sync "down" successfully so it enters seen, while "bad" fails (not in seen).
            down = false
            watcher.look().assert().isEqualTo(1)
            sent.map { (it.second.command as SyncSource).table }.assert().containsExactly("down", "bad")
            sent.clear()

            // "down" changes and fails -> enters backoff while still in seen.
            down = true
            tables = listOf(
                WarehouseTableInfo("down", "u-down", "MergeTree", "0", "c-2"),
                WarehouseTableInfo("bad", "u-bad", "MergeTree", "0", "c-1"),
            )
            watcher.look().assert().isEqualTo(0)
            sent.map { (it.second.command as SyncSource).table }.assert().containsExactly("down")
            sent.clear()

            // Both tables disappear before backoff expires:
            // - "down" was in seen, so its listing changes from non-null to null (gone) and syncs immediately!
            // - "bad" was never in seen, so its backoff is evicted cleanly.
            down = false
            tables = emptyList()
            watcher.look().assert().isEqualTo(1)
            sent.map { (it.second.command as SyncSource).table }.assert().containsExactly("down")
            sent.clear()

            // If "bad" reappears immediately (without advancing clock), it is synced right away because its stale backoff was removed.
            tables = listOf(WarehouseTableInfo("bad", "u-bad", "MergeTree", "0", "c-1"))
            watcher.look().assert().isEqualTo(0)
            sent.map { (it.second.command as SyncSource).table }.assert().containsExactly("bad")
        }

    @Test
    fun `validates non-negative durations and handles zero interval or interval above maxBackoff`(): Unit = runBlocking {
        val commands = commands()
        assertThrows<IllegalArgumentException> {
            CatalogWatcher(catalog, { commands }, Duration.ofSeconds(-1), NONE)
        }
        assertThrows<IllegalArgumentException> {
            CatalogWatcher(catalog, { commands }, Duration.ofSeconds(1), NONE, maxBackoff = Duration.ofSeconds(-1))
        }

        // Zero interval retries on every look without overflow or division by zero.
        val zeroWatcher = CatalogWatcher(catalog, { commands }, Duration.ZERO, NONE, clock = { 0L })
        zeroWatcher.look().assert().isEqualTo(1)
        down = false
        zeroWatcher.look().assert().isEqualTo(1)

        // Interval larger than maxBackoff never shrinks below interval.
        var nowNanos = 0L
        down = true
        val wideWatcher = CatalogWatcher(
            catalog,
            { commands },
            Duration.ofSeconds(60),
            NONE,
            maxBackoff = Duration.ofSeconds(10),
            clock = { nowNanos },
        )
        wideWatcher.look().assert().isEqualTo(1)
        nowNanos += Duration.ofSeconds(59).toNanos()
        wideWatcher.look().assert().isEqualTo(0)
        down = false
        nowNanos += Duration.ofSeconds(1).toNanos()
        wideWatcher.look().assert().isEqualTo(1)
    }

    @Test
    fun `uses batched watchSnapshot once per tick across multiple databases and skips empty database list`(): Unit =
        runBlocking {
            val commands = commands().also { down = false }
            var snapshotCalls = 0
            val batched = object : BatchedWarehouseCatalog, WarehouseCatalog by WarehouseCatalog.NONE {
                override val connection: String = "ch"
                override val databases: List<String> = listOf("db1", "db2", "db3")

                override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
                    snapshotCalls++
                    return mapOf(
                        "db1" to DatabaseWatchSnapshot(
                            tables = listOf(WarehouseTableInfo("ok", "u-1", "MergeTree", "0", "f-1")),
                            changes = mapOf("ok" to "c-1"),
                        ),
                        "db2" to DatabaseWatchSnapshot(
                            tables = listOf(WarehouseTableInfo("orders", "u-2", "MergeTree", "0", "f-2")),
                            changes = emptyMap(),
                        ),
                    )
                }

                override suspend fun catalogRows(database: String, table: String, tableUuid: String?): List<CatalogRow> =
                    emptyList()

                override suspend fun tables(database: String): List<WarehouseTableInfo> =
                    error("tables() must not be called when BatchedWarehouseCatalog is used")

                override suspend fun catalogChanges(database: String): Map<String, String> =
                    error("catalogChanges() must not be called when BatchedWarehouseCatalog is used")
            }

            val watcher = CatalogWatcher(batched, { commands }, Duration.ofSeconds(1), NONE)
            watcher.look().assert().isEqualTo(2)
            snapshotCalls.assert().isEqualTo(1)
            sent.map { (it.second.command as SyncSource).let { cmd -> "${cmd.database}.${cmd.table}" } }
                .assert().containsExactly("db1.ok", "db2.orders")

            watcher.look().assert().isEqualTo(0)
            snapshotCalls.assert().isEqualTo(2)

            val emptyWatcher = CatalogWatcher(WarehouseCatalog.NONE, { commands }, Duration.ofSeconds(1), NONE)
            emptyWatcher.look().assert().isEqualTo(0)
        }

    @Test
    fun `isolates per-database watch failure in both orders without dropping failed db tables or stalling healthy dbs`(): Unit =
        runBlocking {
            val commands = commands().also { down = false }
            for (order in listOf(listOf("bad_db", "good_db"), listOf("good_db", "bad_db"))) {
                sent.clear()
                var failBad = false
                var goodFingerprint = "f-1"
                val batched = object : BatchedWarehouseCatalog, WarehouseCatalog by WarehouseCatalog.NONE {
                    override val connection: String = "ch"
                    override val databases: List<String> = order

                    override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> = mapOf(
                        "bad_db" to if (failBad) {
                            DatabaseWatchSnapshot(emptyList(), emptyMap(), IllegalStateException("forged wow_catalog"))
                        } else {
                            DatabaseWatchSnapshot(
                                listOf(WarehouseTableInfo("kept", "u-kept", "MergeTree", "0", "k-1")),
                                emptyMap(),
                            )
                        },
                        "good_db" to DatabaseWatchSnapshot(
                            listOf(WarehouseTableInfo("ok", "u-ok", "MergeTree", "0", goodFingerprint)),
                            emptyMap(),
                        ),
                    )

                    override suspend fun catalogRows(database: String, table: String, tableUuid: String?): List<CatalogRow> =
                        emptyList()
                }
                val watcher = CatalogWatcher(batched, { commands }, Duration.ofSeconds(1), NONE)
                watcher.look().assert().isEqualTo(2)
                sent.clear()

                // bad_db fails while good_db changes: good_db MUST still sync, bad_db.kept MUST NOT be synced as dropped,
                // and look() still throws the bad_db failure so the watcher logs it.
                failBad = true
                goodFingerprint = "f-2"
                assertThrows<IllegalStateException> { runBlocking { watcher.look() } }
                    .message.assert().contains("forged wow_catalog")
                sent.map { (it.second.command as SyncSource).let { cmd -> "${cmd.database}.${cmd.table}" } }
                    .assert().containsExactly("good_db.ok")
            }
        }

    private companion object {
        /** A catalog that holds no source yet. */
        val NONE = CatalogSources { _, _ -> emptySet() }
    }
}
