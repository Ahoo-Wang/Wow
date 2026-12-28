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

@file:OptIn(InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.test.answeringCommandClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.security.MessageDigest
import java.time.Duration

/**
 * Which node watches the warehouse, and what a watcher that starts or takes over syncs: every table but those whose
 * source the catalog holds as the warehouse lists them.
 */
class CatalogWatcherTakeoverTest {
    /** The tables synced, in order; `down` fails while [down]. */
    private val synced = mutableListOf<String>()
    private var down = false

    private val commands = answeringCommandClient { call ->
        val ref = AnalyticsCatalogContract.Source.ref(call.caller!!.tenantId, call.request.aggregateId!!)
        val table = (call.request.command as SyncSource).table
        synced += table
        if (down && table == "down") call.failed("wow.storage.unavailable", ref = ref) else call.committed(ref = ref)
    }

    /** A warehouse of the one database `db`, which lists [tables] and counts the [passes] that asked it. */
    private class ListedWarehouse(
        var tables: List<WarehouseTableInfo>,
        var changes: Map<String, String> = emptyMap(),
    ) : WarehouseCatalog by WarehouseCatalog.NONE {
        var passes = 0
        override val connection: String = "ch"
        override val databases: List<String> = listOf("db")

        override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
            passes++
            return mapOf("db" to DatabaseWatchSnapshot(tables, changes))
        }
    }

    @Test
    fun `a node that does not watch asks nothing, and one that takes over looks as at its start`(): Unit = runBlocking {
        down = true
        val warehouse = ListedWarehouse(listOf("ok", "down").map { WarehouseTableInfo(it, "u-$it", "MergeTree", "0") })
        var asked = 0
        var leader = false
        val watcher = CatalogWatcher(
            warehouse,
            { commands },
            Duration.ofSeconds(1),
            CatalogSources { _, _ ->
                asked++
                setOf("ok", "gone")
            },
            testCatalogServerLaunch,
            isLeader = { leader },
        )
        watcher.look().assert().isEqualTo(0)
        (warehouse.passes + asked + synced.size).assert().isEqualTo(0)
        watcher.healthSnapshot().assert().isEqualTo(CatalogWatcher.HealthSnapshot(watching = false))

        leader = true
        watcher.look().assert().isEqualTo(2)
        watcher.look().assert().isEqualTo(0)
        watcher.healthSnapshot().watching.assert().isTrue()
        watcher.healthSnapshot().failingTables.keys.assert().containsExactly("db.down")
        warehouse.passes.assert().isEqualTo(2)

        // Another node watches: what this one failed to sync and its old lastSuccess are no longer reported.
        leader = false
        watcher.look().assert().isEqualTo(0)
        warehouse.passes.assert().isEqualTo(2)
        watcher.healthSnapshot().assert().isEqualTo(CatalogWatcher.HealthSnapshot(watching = false))

        // It takes over again: every table, the ones dropped meanwhile included, without waiting for an old backoff.
        leader = true
        down = false
        synced.clear()
        watcher.look().assert().isEqualTo(3)
        synced.assert().containsExactlyInAnyOrder("ok", "down", "gone")
        asked.assert().isEqualTo(2)
    }

    @Test
    fun `a lease store that does not answer marks every database failing until who watches is known`(): Unit =
        runBlocking {
            val warehouse = ListedWarehouse(listOf(WarehouseTableInfo("ok", "u-ok", "MergeTree", "0")))
            var failure: Exception? = IOException("secret lease detail")
            var leader = true
            val watcher = CatalogWatcher(
                warehouse,
                { commands },
                Duration.ofSeconds(1),
                CatalogSources { _, _ -> emptySet() },
                testCatalogServerLaunch,
                isLeader = {
                    failure?.let { throw it }
                    leader
                },
            )
            assertThrows<IOException> { watcher.look() }
            val failing = mapOf("db" to IOException::class.java.name)
            watcher.healthSnapshot().failingDatabases.assert().isEqualTo(failing)
            warehouse.passes.assert().isEqualTo(0)

            // A look cancelled says nothing, and a wrapped fatal error is the node's to end on.
            failure = CancellationException("stopped")
            assertThrows<CancellationException> { watcher.look() }
            failure = IllegalStateException("wrapped", OutOfMemoryError("lease-oom"))
            assertThrows<OutOfMemoryError> { watcher.look() }
            watcher.healthSnapshot().failingDatabases.assert().isEqualTo(failing)

            failure = null
            watcher.look().assert().isEqualTo(1)
            watcher.healthSnapshot().failingDatabases.assert().isEmpty()

            failure = IOException("again")
            assertThrows<IOException> { watcher.look() }
            failure = null
            leader = false
            watcher.look().assert().isEqualTo(0)
            watcher.healthSnapshot().failingDatabases.assert().isEmpty()
        }

    /** The Sink's table `orders`, as a watch pass lists it. */
    private val orders = WarehouseTableInfo(
        name = "orders",
        uuid = "u-orders",
        tableEngine = "ReplacingMergeTree",
        modifiedAt = "2026-10-20 10:00:00",
        columns = "columns-1",
        readState = "FINAL",
    )

    /** The Wow source of [orders], adopted from the row of the account `sink` whose access is [access]. */
    private fun heldWow(access: String) = HeldCatalogSource(
        table = "orders",
        tableUuid = "u-orders",
        tableEngine = "ReplacingMergeTree",
        readState = "FINAL",
        columnsHash = "columns-1",
        kind = SourceKind.WOW,
        enrichment = WowEnrichment(
            service = "shop-service",
            context = "shop",
            aggregate = "order",
            role = "state",
            ownership = "owner",
            fingerprint = "fp-1",
            writer = "sink",
            writtenAt = "2026-10-20 10:00:00.000",
            access = access,
        ),
    )

    /** The digest `catalogChangesSql` gives the row [heldWow] was adopted from, when the table has no other. */
    private fun soleOf(access: String, fingerprint: String = "fp-1"): String = MessageDigest.getInstance("SHA-256")
        .digest("sink\u0000$fingerprint\u0000$access\u00001\u0000u-orders".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    /** A watcher just started over [warehouse] whose catalog holds [held] of `orders`. */
    private fun restarted(
        warehouse: WarehouseCatalog,
        held: HeldCatalogSource?,
        writers: TrustedWriters = TrustedWriters.of(mapOf("sink" to listOf("shop"))),
    ): CatalogWatcher = CatalogWatcher(
        warehouse,
        { commands },
        Duration.ofSeconds(1),
        object : CatalogSources {
            override suspend fun present(connection: String, database: String): Set<String> = setOf("orders")

            override suspend fun held(connection: String, database: String): Map<String, HeldCatalogSource?> =
                mapOf("orders" to held)
        },
        testCatalogServerLaunch,
        trustedWriters = writers,
    )

    @Test
    fun `restart skips a Wow source on tick 1, paced-rechecks on subsequent look, and syncs its next change`(): Unit =
        runBlocking {
            val analyst = heldWow("default").copy(kind = SourceKind.ANALYST, enrichment = null)
            val policy = "t1|7|${soleOf("policy")}"
            listOf(
                Triple("default access", heldWow("default"), "t1|7|${soleOf("default")}"),
                Triple("policy access", heldWow("policy"), policy),
                // The rows of the tables that have its rows decide nothing of a source a policy governs.
                Triple("policy, linked", heldWow("policy"), "$policy|db.local=t2|8|${soleOf("default")}"),
                Triple("analyst", analyst, ""),
            ).forEach { (what, held, token) ->
                val warehouse = ListedWarehouse(listOf(orders), mapOf("orders" to token))
                val watcher = restarted(warehouse, held)
                // Tick 1 skips the unchanged source (no startup burst).
                watcher.look().assert().describedAs("$what tick 1").isEqualTo(0)
                // Tick 2 drains the paced startup recheck queue once so rule upgrades still re-evaluate it.
                watcher.look().assert().describedAs("$what tick 2 recheck").isEqualTo(1)
                // Tick 3 is completely quiet.
                watcher.look().assert().describedAs("$what tick 3").isEqualTo(0)
                // Its Sink wrote the row again: a change as any other from now on.
                warehouse.changes = mapOf("orders" to "t9|$token")
                watcher.look().assert().describedAs("$what changed").isEqualTo(1)
            }
        }

    @Test
    fun `paced startup recheck drains skipped tables smoothly without a burst and clears on standby`(): Unit =
        runBlocking {
            val names = listOf("t1", "t2", "t3", "t4", "t5")
            val infos = names.map { name ->
                WarehouseTableInfo(name, "u-$name", "MergeTree", "0", "col-$name", "DIRECT")
            }
            val held = names.associateWith { name ->
                HeldCatalogSource(name, "u-$name", "MergeTree", "DIRECT", "col-$name", SourceKind.ANALYST)
            }
            val warehouse = ListedWarehouse(infos)
            val watcher = CatalogWatcher(
                warehouse,
                { commands },
                Duration.ofSeconds(1),
                object : CatalogSources {
                    override suspend fun present(connection: String, database: String): Set<String> = held.keys

                    override suspend fun held(
                        connection: String,
                        database: String,
                    ): Map<String, HeldCatalogSource?> = held
                },
                testCatalogServerLaunch,
                recheckPerLook = 2,
            )

            // Tick 1 skips all 5 matching tables; ticks 2-4 drain at most 2 per look (2, 2, 1), tick 5 is 0.
            watcher.look().assert().isEqualTo(0)
            watcher.look().assert().isEqualTo(2)
            watcher.look().assert().isEqualTo(2)
            watcher.look().assert().isEqualTo(1)
            watcher.look().assert().isEqualTo(0)
            synced.assert().containsExactlyInAnyOrder("t1", "t2", "t3", "t4", "t5")

            assertThrows<IllegalArgumentException> {
                CatalogWatcher(
                    warehouse,
                    { commands },
                    Duration.ofSeconds(1),
                    CatalogSources { _, _ -> emptySet() },
                    testCatalogServerLaunch,
                    recheckPerLook = -1,
                )
            }
        }

    @Test
    fun `start records foreign CancellationException into failingDatabases, recovers, and releases lease on stop`() {
        var failCancel = true
        var released = false
        val warehouse = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val connection: String = "ch"
            override val databases: List<String> = listOf("db")

            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
                if (failCancel) throw CancellationException("foreign cancel")
                return mapOf("db" to DatabaseWatchSnapshot(emptyList(), emptyMap()))
            }
        }
        val watcher = CatalogWatcher(
            warehouse,
            { commands },
            Duration.ofMillis(10),
            CatalogSources { _, _ -> emptySet() },
            testCatalogServerLaunch,
            releaseLeader = { released = true },
        )
        watcher.start()
        try {
            eventually("CatalogWatcher records foreign cancellation in failingDatabases", Duration.ofSeconds(2)) {
                watcher.healthSnapshot().failingDatabases["db"] == CancellationException::class.java.name
            }
            failCancel = false
            eventually("CatalogWatcher clears failingDatabases on recovery", Duration.ofSeconds(2)) {
                watcher.healthSnapshot().failingDatabases.isEmpty() &&
                    watcher.healthSnapshot().lastAllSucceededAt != null
            }
        } finally {
            watcher.stop()
        }
        eventually("CatalogWatcher releases watch lease on stop", Duration.ofSeconds(2)) { released }
    }

    @Test
    fun `long look renews watch lease mid-pass so two watchers never swap leadership or drop backoffs`(): Unit =
        runBlocking {
            var nowMillis = 1_000_000L
            val clock = object : java.time.Clock() {
                override fun getZone() = java.time.ZoneOffset.UTC
                override fun withZone(zone: java.time.ZoneId?) = this
                override fun instant() = java.time.Instant.ofEpochMilli(nowMillis)
            }
            val leases = me.ahoo.wow.kernel.memory.InMemoryLeaseStore(clock)
            val group = me.ahoo.wow.spi.subscription.LeaseGroup.of(
                "catalog",
                AnalyticsCatalogConfiguration.WATCH_LEASE_GROUP,
            )
            val leaseTtl = kotlin.time.Duration.parse("90s")
            val tables = (1..10).map { WarehouseTableInfo("slow-$it", "u-$it", "MergeTree", "0") }
            val warehouseA = ListedWarehouse(tables)
            val warehouseB = ListedWarehouse(tables)
            val slowCommands = answeringCommandClient { call ->
                val ref = AnalyticsCatalogContract.Source.ref(call.caller!!.tenantId, call.request.aggregateId!!)
                // Each failing table takes 10 s so a full 10-table look takes 100 s (> 90 s lease TTL).
                nowMillis += 10_000L
                call.failed("wow.storage.unavailable", ref = ref)
            }
            fun watcherOf(node: String, warehouse: ListedWarehouse) = CatalogWatcher(
                warehouse,
                { slowCommands },
                Duration.ofSeconds(30),
                CatalogSources { _, _ -> emptySet() },
                testCatalogServerLaunch,
                clock = { nowMillis * 1_000_000L },
                wallClock = clock,
                isLeader = { leases.acquire(group, 0, node, leaseTtl) != null },
                leaseRenewEvery = Duration.ofSeconds(30),
            )
            val nodeA = watcherOf("node-a", warehouseA)
            val nodeB = watcherOf("node-b", warehouseB)

            // Node A's look lasts 100 s (> 90 s TTL) yet renews its lease mid-look and keeps all 10 backoffs.
            nodeA.look().assert().isEqualTo(0)
            nodeA.healthSnapshot().watching.assert().isTrue()
            nodeA.healthSnapshot().failingTables.assert().hasSize(10)

            // Even after sleeping 30 s, Node A's renewed lease is still live so Node B stands by with 0 scans.
            nowMillis += 30_000L
            nodeB.look().assert().isEqualTo(0)
            warehouseB.passes.assert().isEqualTo(0)
            nodeB.healthSnapshot().watching.assert().isFalse()

            // Node A's next look skips all 10 tables in backoff and stays leader.
            nodeA.look().assert().isEqualTo(0)
            nodeA.healthSnapshot().watching.assert().isTrue()
            nodeA.healthSnapshot().failingTables.assert().hasSize(10)
        }

    @Test
    fun `losing lease mid-look stops remaining syncs`(): Unit = runBlocking {
        var nowNanos = 0L
        var stillLeader = true
        val syncedOnLoss = mutableListOf<String>()
        val lossCommands = answeringCommandClient { call ->
            val ref = AnalyticsCatalogContract.Source.ref(call.caller!!.tenantId, call.request.aggregateId!!)
            val table = (call.request.command as SyncSource).table
            syncedOnLoss += table
            nowNanos += Duration.ofSeconds(35).toNanos()
            stillLeader = false
            call.committed(ref = ref)
        }
        val threeTables = ListedWarehouse(
            listOf("a", "b", "c").map { WarehouseTableInfo(it, "u-$it", "MergeTree", "0") },
        )
        val losingWatcher = CatalogWatcher(
            threeTables,
            { lossCommands },
            Duration.ofSeconds(30),
            CatalogSources { _, _ -> emptySet() },
            testCatalogServerLaunch,
            clock = { nowNanos },
            isLeader = { stillLeader },
            leaseRenewEvery = Duration.ofSeconds(30),
        )
        losingWatcher.look().assert().isEqualTo(1)
        syncedOnLoss.assert().containsExactly("a")
        losingWatcher.healthSnapshot().assert().isEqualTo(CatalogWatcher.HealthSnapshot(watching = false))
    }

    @Test
    fun `foreign cancellation keeps remaining recheck batch queued`(): Unit = runBlocking {
        // Foreign cancellation on table 1 of a paced recheck batch preserves all 3 tables for the next look.
        var cancelOnce = true
        val recheckSynced = mutableListOf<String>()
        val cancelCommands = answeringCommandClient { call ->
            val ref = AnalyticsCatalogContract.Source.ref(call.caller!!.tenantId, call.request.aggregateId!!)
            val table = (call.request.command as SyncSource).table
            if (cancelOnce) {
                cancelOnce = false
                throw CancellationException("foreign cancel during recheck")
            }
            recheckSynced += table
            call.committed(ref = ref)
        }
        val names = listOf("r1", "r2", "r3")
        val infos = names.map { WarehouseTableInfo(it, "u-$it", "MergeTree", "0", "col-$it", "DIRECT") }
        val held = names.associateWith {
            HeldCatalogSource(it, "u-$it", "MergeTree", "DIRECT", "col-$it", SourceKind.ANALYST)
        }
        val recheckWatcher = CatalogWatcher(
            ListedWarehouse(infos),
            { cancelCommands },
            Duration.ofSeconds(1),
            object : CatalogSources {
                override suspend fun present(connection: String, database: String): Set<String> = held.keys
                override suspend fun held(
                    connection: String,
                    database: String,
                ): Map<String, HeldCatalogSource?> = held
            },
            testCatalogServerLaunch,
            recheckPerLook = 3,
        )
        recheckWatcher.look().assert().isEqualTo(0)
        assertThrows<CancellationException> { recheckWatcher.look() }
        // None of r1, r2, r3 were dropped from pendingRecheck: the next look syncs all 3.
        recheckWatcher.look().assert().isEqualTo(3)
        recheckSynced.assert().containsExactly("r1", "r2", "r3")
        recheckWatcher.look().assert().isEqualTo(0)
    }

    @Test
    fun `restart syncs a source whenever the listing cannot tell that a sync would change nothing`(): Unit = runBlocking {
        val held = heldWow("default")
        val sole = "t1|7|${soleOf("default")}"
        suspend fun syncedAtStart(
            what: String,
            source: HeldCatalogSource? = held,
            token: String? = sole,
            table: WarehouseTableInfo = orders,
            writers: TrustedWriters = TrustedWriters.of(mapOf("sink" to listOf("shop"))),
        ) {
            val warehouse = ListedWarehouse(listOf(table), token?.let { mapOf("orders" to it) }.orEmpty())
            restarted(warehouse, source, writers).look().assert().describedAs(what).isEqualTo(1)
        }
        syncedAtStart("nothing known of the source", source = null)

        // Whom the catalog trusts changed with its configuration.
        syncedAtStart("no writer trusted", writers = TrustedWriters.NONE)
        syncedAtStart("trusted for another context", writers = TrustedWriters.of(mapOf("sink" to listOf("crm"))))

        // The table's rows.
        syncedAtStart("no row any more", token = null)
        syncedAtStart("several rows, so no sole one", token = "t1|7")
        syncedAtStart("another row", token = "t1|7|${soleOf("default", fingerprint = "fp-2")}")
        syncedAtStart("a row of another access", token = "t1|7|${soleOf("policy")}")
        syncedAtStart("a token of another shape", token = "|$sole")
        syncedAtStart("a table that has its rows has one", token = "$sole|db.local=t2|8|x")
        val policy = soleOf("policy")
        syncedAtStart("policy, no row of its own", heldWow("policy"), "db.local=t1|7|$policy")
        syncedAtStart("policy, several of its own", heldWow("policy"), "t1|7|db.local=t1|7|$policy")
        // UUID-only policy claims (referencing this table's UUID under another name) must never be skipped.
        syncedAtStart(
            "analyst with UUID-only claim",
            held.copy(kind = SourceKind.ANALYST, enrichment = null),
            "uuid=t1|7",
        )
        syncedAtStart("default Wow with UUID-only claim", held, "$sole|uuid=t1|7")
        syncedAtStart("policy Wow with UUID-only claim", heldWow("policy"), "t1|7|$policy|uuid=t1|7")

        // The table.
        syncedAtStart("made again", table = orders.copy(uuid = "u-new"))
        syncedAtStart("another engine", table = orders.copy(tableEngine = "MergeTree"))
        syncedAtStart("other columns", table = orders.copy(columns = "columns-2"))
        syncedAtStart("read otherwise", table = orders.copy(readState = "UNSUPPORTED:is a Merge table"))
        syncedAtStart("a hidden backing table", table = orders.copy(readState = "FINAL:hidden=db.orders"))
        syncedAtStart("no uuid", held.copy(tableUuid = ""), table = orders.copy(uuid = ""))
        syncedAtStart("no columns", held.copy(columnsHash = ""), table = orders.copy(columns = ""))
        syncedAtStart("no read state", held.copy(readState = ""), table = orders.copy(readState = ""))

        // What disputes the source, which the listing says nothing of.
        syncedAtStart("refused rows", held.copy(refusals = listOf("columns do not match")))
        syncedAtStart("governed by a policy", held.copy(governedBy = listOf("a policy decides its rows")))
        syncedAtStart("its row lost", held.copy(enrichmentLost = true))
        syncedAtStart("no row adopted", held.copy(enrichment = null))
        syncedAtStart("an analyst's table that got a row", held.copy(kind = SourceKind.ANALYST, enrichment = null))
    }
}
