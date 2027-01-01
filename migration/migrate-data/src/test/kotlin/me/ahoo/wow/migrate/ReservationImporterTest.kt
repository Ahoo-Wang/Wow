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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class ReservationImporterTest {
    private val order = NineXAggregate("example-service", "order")
    private val created = NineXExample.stream("order-stream-v1.json")
    private val orderId = created.aggregateId.id
    private val now = 1_800_000_000_000L
    private val events = InMemoryNineXEventSource(
        NineXExample.streams() + created.copy(id = "stream-b", aggregateId = NineXAggregateId("order-b", "tenant-b")),
    )
    private val keys = InMemoryNineXReservationSource(
        listOf(
            key("order_no", "NO-1", """{"orderId":"$orderId"}"""),
            key("order_no", "NO-2", """{"orderId":"order-b"}""", ttlAt = null),
            key("order_no", "NO-3", """{"orderId":"missing"}"""),
            key("order_no", "NO-4", """{"orderId":"$orderId"}""", ttlAt = now + 1),
            key("order_no", "NO-5", """{"orderId":"$orderId"}""", ttlAt = now - 1),
            key("order_no", "NO-6", """{"other":1}"""),
            key("order_code", "C-1", "\"$orderId\""),
        ),
    )
    private val plan = MigrationPlan(
        NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.map {
                if (it.source() != order) {
                    it
                } else {
                    it.copy(
                        reservations = listOf(
                            ReservationMapping("order_no", "order.no", ownerId = "orderId"),
                            ReservationMapping("order_code", "order.code", ReservationTenancy.SYSTEM),
                        ),
                    )
                }
            },
        ),
        NineXExample.manifest,
    )
    private val store = InMemoryReservationStore()
    private val checkpoints = InMemoryCheckpointRepository(
        ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 0, completed = true)),
    )
    private val reports = mutableListOf<String>()
    private val owner = NineXExample.orderModel.type.ref(created.aggregateId.tenantId, orderId)
    private val ownerB = NineXExample.orderModel.type.ref("tenant-b", "order-b")

    private fun key(name: String, key: String, value: String, ttlAt: Long? = NineXPreparedKey.TTL_FOREVER) =
        NineXPreparedKey(name, key, WowJson.mapper.readTree(value), ttlAt)

    private fun scope(tenantId: String, namespace: String = "order.no") =
        ReservationScope.of(NineXExample.orderModel.type, tenantId, namespace)

    private val imported = InMemoryImportedKeys()

    private fun importer(options: ImportOptions = ImportOptions(pageSize = 2)) = ReservationImporter(
        events,
        keys,
        plan,
        { store },
        { OneByOneReservationBatchOps(store) },
        checkpoints,
        options,
        { reports += it.render() },
        { reports += it },
        { now },
        imported,
    )

    private fun comparison(report: (String) -> Unit = { reports += it }) = ReservationComparison(
        events,
        keys,
        plan,
        { store },
        { OneByOneReservationBatchOps(store) },
        2,
        imported,
        report,
    )

    private fun ReservationProgress.withoutTimings(): ReservationProgress =
        copy(elapsedMillis = 0, phases = ReservationPhases())

    private fun ReservationComparisonResult.withoutTimings(): ReservationComparisonResult =
        copy(elapsedMillis = 0)

    @Test
    fun `confirmed keys are reserved for their owners in their tenants, pending and expired ones skipped`(): Unit =
        runTest {
            val progress = importer().importAll("order_no")
            progress.withoutTimings().assert().isEqualTo(
                ReservationProgress("order_no", 2, 0, 1, 1, 2, true, total = 6, handledInRun = 6),
            )
            store.held(scope("(0)"), "NO-1").assert().isEqualTo(owner)
            store.held(scope("tenant-b"), "NO-2").assert().isEqualTo(ownerB)
            store.held(scope("(0)"), "NO-4").assert().isNull()
            store.held(scope("(0)"), "NO-5").assert().isNull()
            reports.assert()
                .contains(
                    "UNRESOLVED PrepareKey order_no/NO-3: no 9.x stream of example-service.order has the id " +
                        "missing; the key is not imported",
                )
                .contains("UNRESOLVED PrepareKey order_no/NO-6: its value has no id at orderId; $NOT_IMPORTED")
                .anyMatch {
                    it.startsWith(
                        "PrepareKey order_no reservations done: 6 keys, 2 imported, 0 already there, 1 pending and 1 " +
                            "expired skipped, 2 without an owner, ",
                    ) && it.contains("keys/s in ") && it.contains("; worker time: read 9.x ")
                }
            checkpoints.load().reservationsOf("order_no")!!.after.assert().isEqualTo("NO-6")

            // Complete: a run again does nothing; a restart finds every key already there.
            importer().importAll("order_no").imported.assert().isEqualTo(2)
            importer(ImportOptions(pageSize = 2, restart = true)).importAll("order_no").withoutTimings()
                .assert().isEqualTo(
                    ReservationProgress("order_no", 0, 2, 1, 1, 2, true, total = 6, handledInRun = 6),
                )
        }

    @Test
    fun `an empty key, or half a character, which no aggregate can reserve, is unresolved and stops nothing`() {
        val reservationPlan = plan.reservations.getValue("order_no")
        val owners = reservationPlan.ownersOf(
            listOf("", "NO\uD83D", "NO-1").map { key("order_no", it, """{"orderId":"${owner.id}"}""") },
            events,
        )
        val refused = KeyOwner.Unresolved("it is empty or no well-formed text, which no aggregate can reserve")
        val found = scope("(0)").let { KeyOwner.Found(owner, it, it.digestOf("NO-1")) }
        owners.assert().containsExactly(refused, refused, found)
    }

    @Test
    fun `a key whose owner the map excludes, or records no tenant, should have no owner`() {
        val excluded = Exclusion(aggregate = "example-service.order", reason = "A 9.x defect", stream = "order-b")
        val excluding = MigrationPlan(plan.map.copy(excluded = listOf(excluded)), NineXExample.manifest)
        val leftOut = KeyOwner.Unresolved(
            "its owner, the 9.x stream example-service.order \"order-b\", is excluded: A 9.x defect",
            excluded = true,
        )
        excluding.reservations.getValue(
            "order_no"
        ).ownerOf(key("order_no", "NO-2", """{"orderId":"order-b"}"""), events)
            .assert()
            .isEqualTo(leftOut)
        // Whatever the key holds: a person left its owner out, which the target's texts do not change (#10685).
        val postgres = MigrationPlan(excluding.map, NineXExample.manifest, keepsNul = false).reservations
            .getValue("order_no")
        postgres.ownerOf(key("order_no", "NO\u00002", """{"orderId":"order-b"}"""), events).assert().isEqualTo(leftOut)
        val tenantless = InMemoryNineXEventSource(listOf(created.copy(aggregateId = NineXAggregateId("order-c", ""))))
        plan.reservations.getValue("order_no").ownerOf(key("order_no", "NO-7", """{"orderId":"order-c"}"""), tenantless)
            .assert().isEqualTo(
                KeyOwner.Unresolved("the streams of its owner order-c of example-service.order record no tenant")
            )
        // On one line of a report, whatever the id its value names holds.
        plan.reservations.getValue("order_no").ownerOf(key("order_no", "NO-8", """{"orderId":"a\nb"}"""), events)
            .assert().isEqualTo(KeyOwner.Unresolved("no 9.x stream of example-service.order has the id a\\u000ab"))
    }

    @Test
    fun `a system mapping reserves across tenants, its owner still in its tenant`(): Unit = runTest {
        importer().importAll("order_code").imported.assert().isEqualTo(1)
        store.held(scope(ReservationScope.SYSTEM_TENANT, "order.code"), "C-1").assert().isEqualTo(owner)
        keys.add(key("order_code", "C-2", "{}"))
        importer(ImportOptions(restart = true)).importAll("order_code").already.assert().isEqualTo(1)
        reports.assert().contains("UNRESOLVED PrepareKey order_code/C-2: its value is not an id; $NOT_IMPORTED")
    }

    private companion object {
        const val NOT_IMPORTED = "the key is not imported"

        /** A page size of which two pages, and three, are more keys than an Int counts. */
        const val HUGE_PAGE = 1_300_000_000
    }

    @Test
    fun `a key another owner holds in V10 stops the import`(): Unit = runTest {
        store.give(scope("(0)"), "NO-1", ownerB)
        assertThrows<MigrationException> { importer().importAll("order_no") }.message!!.assert()
            .contains("order_no/NO-1").contains(owner.toString()).contains(ownerB.toString())
    }

    @Test
    fun `a dry run resolves every key and reserves none`(): Unit = runTest {
        importer(ImportOptions(dryRun = true)).importAll("order_no").imported.assert().isEqualTo(2)
        store.held(scope("(0)"), "NO-1").assert().isNull()
        // The dry run of the streams before it recorded no checkpoint.
        ReservationImporter(
            events,
            keys,
            plan,
            { store },
            { error("A dry run opens no batch.") },
            InMemoryCheckpointRepository(),
            ImportOptions(dryRun = true),
        ).importAll("order_no").imported.assert().isEqualTo(2)
    }

    @Test
    fun `the owner's streams are imported first, and the PrepareKey must be mapped`(): Unit = runTest {
        val fresh = ReservationImporter(
            events,
            keys,
            plan,
            { store },
            { OneByOneReservationBatchOps(store) },
            InMemoryCheckpointRepository(),
        )
        assertThrows<MigrationException> { fresh.importAll("order_no") }.message!!.assert()
            .contains("The full import of example-service.order has not completed")
        assertThrows<MigrationException> { importer().importAll("user_name") }.message!!.assert()
            .contains("does not map the 9.x PrepareKey user_name")
        assertThrows<MigrationException> { comparison().compare("user_name") }
    }

    @Test
    fun `compare finds every confirmed key reserved for its owner, and reports one that is not`(): Unit = runTest {
        importer().importAll("order_no")
        // NO-3 and NO-6 have no single owner: not reserved, so each differs, by the reason the import gave (#10685).
        val ownerless = comparison().compare("order_no")
        ownerless.withoutTimings().assert().isEqualTo(
            ReservationComparisonResult("order_no", 4, 2, 2, total = 6, walked = 6, done = true),
        )
        ownerless.passed.assert().isFalse()
        reports.filter { it.startsWith("DIFFERS") }.assert().containsExactly(
            "DIFFERS PrepareKey order_no/NO-3: no 9.x stream of example-service.order has the id missing",
            "DIFFERS PrepareKey order_no/NO-6: its value has no id at orderId",
        )
        reports.assert().anyMatch {
            it.startsWith(
                "PrepareKey order_no compared: 4 confirmed keys, 2 differ, 2 of them without an owner; 0 imported " +
                    "keys no longer confirmed to their owner in 9.x, ",
            ) && it.contains("keys/s in ")
        }
        withoutOwnerless()
        comparison().compare("order_no").passed.assert().isTrue()

        store.free(scope("(0)"), "NO-1", owner)
        val pending =
            ReservationHold("hold", owner, "r-hold", version = 1, sourceAppendId = null, expiresAt = Long.MAX_VALUE)
        store.replace(scope("(0)"), scope("(0)").digestOf("NO-1"), null, ReservationRow.first(pending))
            .assert().isTrue()
        store.free(scope("tenant-b"), "NO-2", ownerB)
        val result = comparison().compare("order_no")
        result.differ.assert().isEqualTo(2)
        result.passed.assert().isFalse()
        reports.assert()
            .contains("DIFFERS PrepareKey order_no/NO-1: 9.x $owner, V10 $owner pending")
            .contains("DIFFERS PrepareKey order_no/NO-2: 9.x $ownerB, V10 (none)")
        store.give(scope("tenant-b"), "NO-2", owner)
        comparison().compare("order_no")
        reports.assert().contains("DIFFERS PrepareKey order_no/NO-2: 9.x $ownerB, V10 $owner")
    }

    @Test
    fun `a run stopped while recording keys resumes to what a run never stopped records`(
        @TempDir directory: Path
    ): Unit =
        runTest {
            suspend fun recorded(stopAfterFirstPage: Boolean): List<ImportedKey> {
                val path = directory.resolve("stopped-$stopAfterFirstPage.jsonl")
                val keys = FileImportedKeys(path)
                val store = InMemoryReservationStore()
                val checkpoints = InMemoryCheckpointRepository(
                    ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 0, completed = true)),
                )
                fun importer(restart: Boolean = false, stop: Boolean = false) = ReservationImporter(
                    events, this@ReservationImporterTest.keys, plan,
                    { store }, { OneByOneReservationBatchOps(store) }, checkpoints,
                    ImportOptions(pageSize = 1, restart = restart),
                    { if (stop) throw MigrationException("stopped") }, {}, { now }, keys,
                )
                if (stopAfterFirstPage) {
                    assertThrows<MigrationException> { importer(stop = true).importAll("order_no") }
                    // The stop came while the next key was being appended: its line is cut short.
                    Files.writeString(path, "{\"name\":\"order_no\",\"cont", StandardOpenOption.APPEND)
                }
                importer().importAll("order_no").done.assert().isTrue()
                importer(restart = true).importAll("order_no").done.assert().isTrue()
                listOf(scope("(0)") to "NO-1", scope("tenant-b") to "NO-2").forEach { (scope, key) ->
                    store.held(scope, key).assert().isNotNull()
                }
                return mutableListOf<ImportedKey>().also { all -> keys.forEach("order_no") { all += it } }
            }
            val uninterrupted = recorded(stopAfterFirstPage = false)
            uninterrupted.map { it.key }.assert().containsExactly("NO-1", "NO-2")
            recorded(stopAfterFirstPage = true).assert().isEqualTo(uninterrupted)
        }

    @Test
    fun `a key 9x released after the import is released by the restart, and compare reports it`(): Unit = runTest {
        importer().importAll("order_no").imported.assert().isEqualTo(2)
        imported.all.map { it.key }.assert().containsExactly("NO-1", "NO-2")

        // 9.x rolls NO-1 back during the migration window (a rename): compare finds V10 still holding it.
        keys.remove("order_no", "NO-1")
        val stale = comparison().compare("order_no")
        stale.stale.assert().isEqualTo(1)
        stale.passed.assert().isFalse()
        reports.assert().contains("DIFFERS PrepareKey order_no/NO-1: V10 $owner, which 9.x no longer confirms it to")

        // A resumed run does not converge; the final restart releases it and forgets it.
        importer(ImportOptions(pageSize = 2, restart = true)).importAll("order_no").withoutTimings()
            .assert().isEqualTo(
                ReservationProgress("order_no", 0, 1, 1, 1, 2, true, released = 1, total = 5, handledInRun = 5),
            )
        store.held(scope("(0)"), "NO-1").assert().isNull()
        store.held(scope("tenant-b"), "NO-2").assert().isEqualTo(ownerB)
        imported.all.map { it.key }.assert().containsExactly("NO-2")
        reports.assert().contains("RELEASED PrepareKey order_no/NO-1 of $owner: 9.x no longer confirms it to them")
        comparison().compare("order_no").withoutTimings().assert().isEqualTo(
            ReservationComparisonResult("order_no", 3, 2, 2, total = 5, walked = 5, done = true),
        )
        // The two without a single owner alone still differ.
        withoutOwnerless()
        comparison().compare("order_no").passed.assert().isTrue()
    }

    /** 9.x releases the two confirmed keys of order_no without a single owner. */
    private fun withoutOwnerless() = listOf("NO-3", "NO-6").forEach { keys.remove("order_no", it) }

    @Test
    fun `a key 9x gave to another owner moves to it on the final restart instead of stopping the import`(): Unit =
        runTest {
            importer().importAll("order_code").imported.assert().isEqualTo(1)
            val system = scope(ReservationScope.SYSTEM_TENANT, "order.code")
            store.held(system, "C-1").assert().isEqualTo(owner)

            // 9.x reprepares C-1 for order-b.
            keys.update(key("order_code", "C-1", "\"order-b\""))
            comparison().compare("order_code").also {
                it.differ.assert().isEqualTo(1)
                it.stale.assert().isEqualTo(1)
            }
            importer(ImportOptions(restart = true)).importAll("order_code").withoutTimings()
                .assert().isEqualTo(
                    ReservationProgress("order_code", 1, 0, 0, 0, 0, true, released = 1, total = 1, handledInRun = 1),
                )
            store.held(system, "C-1").assert().isEqualTo(ownerB)
            imported.all.map { it.owner() }.assert().containsExactly(ownerB)
            comparison().compare("order_code").passed.assert().isTrue()
        }

    @Test
    fun `keys V10 holds that the import did not confirm are never released`(): Unit = runTest {
        // V10 already holds NO-1 for its owner, and holds NO-9 of its own, which 9.x never had.
        store.give(scope("(0)"), "NO-1", owner)
        store.give(scope("(0)"), "NO-9", owner)
        importer().importAll("order_no").withoutTimings().assert().isEqualTo(
            ReservationProgress("order_no", 1, 1, 1, 1, 2, true, total = 6, handledInRun = 6),
        )
        imported.all.map { it.key }.assert().containsExactly("NO-2")

        keys.remove("order_no", "NO-1")
        importer(ImportOptions(pageSize = 2, restart = true)).importAll("order_no").released.assert().isEqualTo(0)
        store.held(scope("(0)"), "NO-1").assert().isEqualTo(owner)
        store.held(scope("(0)"), "NO-9").assert().isEqualTo(owner)
        comparison().compare("order_no").stale.assert().isEqualTo(0)
    }

    @Test
    fun `a recorded key V10 no longer holds for its owner is forgotten, not released`(): Unit = runTest {
        importer().importAll("order_no")
        // Released in V10 (an operator), then taken by another owner.
        store.free(scope("(0)"), "NO-1", owner)
        store.give(scope("(0)"), "NO-1", ownerB)
        keys.remove("order_no", "NO-1")
        importer(ImportOptions(pageSize = 2, restart = true)).importAll("order_no").released.assert().isEqualTo(0)
        store.held(scope("(0)"), "NO-1").assert().isEqualTo(ownerB)
        imported.all.map { it.key }.assert().containsExactly("NO-2")
    }

    @Test
    fun `a 9x key is confirmed when prepared forever, and names its owner by its value`() {
        val forever = key("n", "k", """{"owner":{"id":"o-1","n":2}}""")
        forever.confirmed.assert().isTrue()
        forever.expired(Long.MAX_VALUE).assert().isFalse()
        forever.ownerId("owner.id").assert().isEqualTo("o-1")
        forever.ownerId("owner.n").assert().isNull()
        forever.ownerId("owner.id.x").assert().isNull()
        forever.ownerId(null).assert().isNull()
        key("n", "k", "\" \"").ownerId(null).assert().isNull()
        key("n", "k", "\"o\"", ttlAt = null).confirmed.assert().isTrue()
        key("n", "k", "\"o\"", ttlAt = 5).also {
            it.confirmed.assert().isFalse()
            it.expired(5).assert().isTrue()
            it.expired(4).assert().isFalse()
            it.toString().assert().isEqualTo("n/k")
        }
    }

    @Test
    fun `a mid-page confirm failure does not record keys twice on resume, and compare counts a moved key once (#9415)`(
        @TempDir directory: Path,
    ): Unit = runTest {
        val pagedEvents = InMemoryNineXEventSource(
            NineXExample.streams() + (1..8).map { number ->
                created.copy(id = "stream-$number", aggregateId = NineXAggregateId("order-$number", "tenant-$number"))
            } + created.copy(
                id = "stream-moved",
                aggregateId = NineXAggregateId("order-moved", "tenant-moved"),
            ),
        )
        val pagedKeys = InMemoryNineXReservationSource(
            (1..8).map { number ->
                key("order_no", "NO-$number", """{"orderId":"order-$number"}""")
            },
        )
        val pagedStore = InMemoryReservationStore()
        val pagedCheckpoints = InMemoryCheckpointRepository(
            ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 0, completed = true)),
        )
        val recordPath = directory.resolve("imported-keys.jsonl")
        fun recordStore() = FileImportedKeys(recordPath)
        suspend fun recordedKeys(): List<String> = mutableListOf<String>().also { found ->
            recordStore().forEach("order_no") { found += it.key }
        }
        fun storeOf(failNo3Once: Boolean): ReservationStore = object : ReservationStore by pagedStore {
            var failNext = failNo3Once
            override suspend fun replace(
                scope: ReservationScope,
                digest: String,
                before: String?,
                after: String?,
            ): Boolean {
                if (failNext && digest == scope.digestOf("NO-3")) {
                    failNext = false
                    throw StorageUnavailableException("The reservation store is unavailable; retry later.")
                }
                return pagedStore.replace(scope, digest, before, after)
            }
        }
        fun runImporter(failNo3Once: Boolean) = ReservationImporter(
            pagedEvents,
            pagedKeys,
            plan,
            { storeOf(failNo3Once) },
            { OneByOneReservationBatchOps(storeOf(failNo3Once)) },
            pagedCheckpoints,
            ImportOptions(pageSize = 2),
            {},
            {},
            { now },
            recordStore(),
        )

        // Run 1: page 1 lands, page 2 records NO-3 and NO-4, then NO-3's insert fails.
        assertThrows<StorageUnavailableException> { runImporter(failNo3Once = true).importAll("order_no") }
        recordedKeys().assert().containsExactly("NO-1", "NO-2", "NO-3", "NO-4")

        // Run 2 (resume): checkpoint stands at NO-2, page 2 is retried without duplicating NO-3/NO-4 in ImportedKeys.
        val progress = runImporter(failNo3Once = false).importAll("order_no")
        progress.imported.assert().isEqualTo(8L)
        progress.already.assert().isEqualTo(0L)
        (1..8).forEach { number ->
            pagedStore.held(scope("tenant-$number"), "NO-$number")
                .assert().isEqualTo(NineXExample.orderModel.type.ref("tenant-$number", "order-$number"))
        }
        recordedKeys().assert().containsExactly("NO-1", "NO-2", "NO-3", "NO-4", "NO-5", "NO-6", "NO-7", "NO-8")

        // Move NO-3 in 9.x: compare reports and counts the moved key exactly once.
        pagedKeys.update(key("order_no", "NO-3", """{"orderId":"order-moved"}"""))
        val compareReports = mutableListOf<String>()
        val compared = ReservationComparison(
            pagedEvents,
            pagedKeys,
            plan,
            { pagedStore },
            { OneByOneReservationBatchOps(pagedStore) },
            2,
            recordStore(),
            { compareReports += it },
        ).compare("order_no")
        compared.differ.assert().isEqualTo(1L)
        compared.stale.assert().isEqualTo(1L)
        compareReports.count {
            it.startsWith("DIFFERS PrepareKey order_no/NO-3: V10 ") && it.endsWith("which 9.x no longer confirms it to")
        }.assert().isEqualTo(1)
    }

    @Test
    fun `a resume records the interrupted page's keys once, with a smaller page or a record read in another order (#9851)`(
        @TempDir directory: Path,
    ): Unit = runTest {
        val numbers = (1..50).map { "%02d".format(it) }
        val pagedEvents = InMemoryNineXEventSource(
            NineXExample.streams() + numbers.map { number ->
                created.copy(id = "stream-$number", aggregateId = NineXAggregateId("order-$number", "tenant-$number"))
            },
        )
        val pagedKeys = InMemoryNineXReservationSource(
            numbers.map { number -> key("order_no", "NO-$number", """{"orderId":"order-$number"}""") },
        )

        /**
         * Runs the import with each of [runs]' page sizes, each but the last stopped at its key's confirm, and the last
         * to its end, [beforeLast] run on the checkpoints before it, which then record the page size [saved].
         */
        suspend fun resumed(
            case: String,
            runs: List<Pair<Int, String?>>,
            saved: Int = runs.maxOf { it.first },
            beforeLast: suspend (InMemoryCheckpointRepository) -> Unit = {},
            record: (ImportedKeys) -> ImportedKeys = { it },
        ) {
            val pagedStore = InMemoryReservationStore()
            val pagedCheckpoints = InMemoryCheckpointRepository(
                ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 0, completed = true)),
            )
            val recordPath = directory.resolve("$case.jsonl")
            fun storeOf(failAt: String?): ReservationStore = object : ReservationStore by pagedStore {
                var failNext = failAt != null
                override suspend fun replace(
                    scope: ReservationScope,
                    digest: String,
                    before: String?,
                    after: String?,
                ): Boolean {
                    if (failNext && digest == failAt?.let(scope::digestOf)) {
                        failNext = false
                        throw StorageUnavailableException("The reservation store is unavailable; retry later.")
                    }
                    return pagedStore.replace(scope, digest, before, after)
                }
            }
            fun runImporter(failAt: String?, pageSize: Int) = ReservationImporter(
                pagedEvents,
                pagedKeys,
                plan,
                { storeOf(failAt) },
                { OneByOneReservationBatchOps(storeOf(failAt)) },
                pagedCheckpoints,
                ImportOptions(pageSize = pageSize),
                {},
                {},
                { now },
                record(FileImportedKeys(recordPath)),
            )
            runs.dropLast(1).forEach { (pageSize, failAt) ->
                assertThrows<StorageUnavailableException> { runImporter(failAt, pageSize).importAll("order_no") }
            }
            // The largest page any run took.
            pagedCheckpoints.load().reservationsOf("order_no")!!.pageSize.assert().describedAs(case)
                .isEqualTo(runs.dropLast(1).maxOf { it.first })
            beforeLast(pagedCheckpoints)
            runImporter(null, runs.last().first).importAll("order_no").let { it.imported + it.already }
                .assert().describedAs(case).isEqualTo(50L)
            // A resume saves its page when it is the larger, or when none is recorded.
            pagedCheckpoints.load().reservationsOf("order_no")!!.pageSize.assert().describedAs(case).isEqualTo(saved)
            val recorded = mutableListOf<String>()
            FileImportedKeys(recordPath).forEach("order_no") { recorded += it.key }
            recorded.assert().describedAs(case).hasSize(50).doesNotHaveDuplicates()
        }

        // The interrupted page was 10 keys, the resume's 2: its window of 6 would hold 6 of the 10.
        resumed("smaller page", listOf(10 to "NO-13", 2 to null))
        // A resume with a larger page, stopped inside it, then one with a smaller: the larger is the one recorded.
        resumed("page changed twice", listOf(10 to "NO-13", 30 to "NO-35", 2 to null))
        // A checkpoint an earlier version wrote, without the page size: the resume's own counts.
        resumed("no page size", listOf(10 to "NO-13", 10 to null), beforeLast = { checkpoints ->
            checkpoints.update { it.with("order_no", it.reservationsOf("order_no")!!.copy(pageSize = null)) }
            WowJson.mapper.writeValueAsString(checkpoints.load()).assert().doesNotContain("pageSize")
        })
        // One an earlier version wrote with a page size it did not bound: two or three pages of it overflow an Int.
        resumed("huge page size", listOf(10 to "NO-13", 10 to null), saved = HUGE_PAGE, beforeLast = { checkpoints ->
            checkpoints.update { it.with("order_no", it.reservationsOf("order_no")!!.copy(pageSize = HUGE_PAGE)) }
        })
        // The record read in another order than it was written, as a MongoDB target's client ids may sort across
        // machines: the 30 keys read last are not the 10 of the interrupted page.
        resumed("read order", listOf(10 to "NO-33", 10 to null)) { inner ->
            object : ImportedKeys by inner {
                override suspend fun forEach(name: String, action: suspend (ImportedKey) -> Unit) {
                    val all = mutableListOf<ImportedKey>()
                    inner.forEach(name) { all += it }
                    all.asReversed().forEach { action(it) }
                }
            }
        }
    }

    @Test
    fun `pre-existing duplicate records in ImportedKeys are counted once by compare and collapsed by converge (#9415)`():
        Unit = runTest {
        importer().importAll("order_no")
        // Simulate a record store that already holds duplicate records for NO-1 and NO-2.
        val existing = imported.all.toList()
        imported.add(existing)
        imported.all.map { it.key }.assert().containsExactly("NO-1", "NO-2", "NO-1", "NO-2")

        // Compare deduplicates stale keys even if the record store holds duplicates.
        keys.remove("order_no", "NO-1")
        val compareReports = mutableListOf<String>()
        val result = comparison { compareReports += it }.compare("order_no")
        result.stale.assert().isEqualTo(1L)
        compareReports.count { it.startsWith("DIFFERS PrepareKey order_no/NO-1:") }.assert().isEqualTo(1)

        // A restart converge releases NO-1 once and collapses duplicate CURRENT records for NO-2 to a single entry.
        val restarted = importer(ImportOptions(pageSize = 2, restart = true)).importAll("order_no")
        restarted.released.assert().isEqualTo(1L)
        imported.all.map { it.key }.assert().containsExactly("NO-2")
    }

    @Test
    fun `each page runs one batched tenant query, one batched V10 lookup, and one batched V10 import (#7954, #7955)`():
        Unit = runTest {
        val fixture = batchFixture()
        var clockNow = now
        val lines = mutableListOf<String>()
        val batchCheckpoints = InMemoryCheckpointRepository(
            ImportCheckpoints.EMPTY.with(order, AggregateCheckpoint(startedAt = 0, completed = true)),
        )
        val done = ReservationImporter(
            source = fixture.source,
            reservations = fixture.keys,
            plan = plan,
            store = { fixture.store },
            checkpoints = batchCheckpoints,
            options = ImportOptions(pageSize = 5),
            progress = { lines += it.render() },
            report = { lines += it },
            clock = { clockNow.also { clockNow += 1_000 } },
            batchOps = { fixture.batch },
        ).importAll("order_no")

        fixture.source.tenantBatches.assert().isEqualTo(1)
        fixture.source.queriedIds.single().assert().containsExactly("order-1", "order-2", "order-3", "order-4")
        fixture.batch.findBatches.assert().isEqualTo(1)
        fixture.batch.importBatches.assert().isEqualTo(1)
        fixture.batch.importedKeys.assert().containsExactly(
            scope("tenant-1").digestOf("K-1"),
            scope("tenant-3").digestOf("K-3"),
            scope("tenant-4").digestOf("K-5"),
        )
        done.imported.assert().isEqualTo(3)
        done.already.assert().isEqualTo(1)
        done.pending.assert().isEqualTo(1)
        done.total.assert().isEqualTo(5)
        lines.first().assert().contains("keys/s (100.0% of 5)")
        lines.last().assert().contains("keys/s in ").contains("worker time: read 9.x ")
            .contains("tenants 9.x ").contains("lookup V10 ").contains("confirm V10 ").contains("checkpoints ")
    }

    @Test
    fun `ReservationComparison batches tenant queries and V10 lookups per page and reports progress (#7954, #7955)`():
        Unit = runTest {
        val fixture = batchFixture()
        listOf("1" to "K-1", "3" to "K-3", "4" to "K-5").forEach { (n, k) ->
            fixture.store.give(scope("tenant-$n"), k, NineXExample.orderModel.type.ref("tenant-$n", "order-$n"))
        }
        var clockNow = now
        val compareLines = mutableListOf<String>()
        val compared = ReservationComparison(
            source = fixture.source,
            reservations = fixture.keys,
            plan = plan,
            store = { fixture.store },
            pageSize = 5,
            report = { compareLines += it },
            clock = { clockNow.also { clockNow += 1_000 } },
            batchOps = { fixture.batch },
        ).compare("order_no")
        fixture.source.tenantBatches.assert().isEqualTo(1)
        fixture.batch.findBatches.assert().isEqualTo(1)
        compared.passed.assert().isTrue()
        compared.compared.assert().isEqualTo(4)
        compareLines.first().assert().contains("PrepareKey order_no comparing: 5 keys").contains("keys/s (100.0% of 5)")
        compareLines.last().assert().contains("PrepareKey order_no compared: 4 confirmed keys").contains("keys/s in ")
    }

    private class CountingTenantSource(private val delegate: NineXEventSource) : NineXEventSource by delegate {
        var tenantBatches = 0
        val queriedIds = mutableListOf<List<String>>()
        override fun tenantsOf(aggregate: NineXAggregate, ids: Collection<String>): Map<String, List<String>> {
            tenantBatches++
            queriedIds += ids.toList()
            return delegate.tenantsOf(aggregate, ids)
        }
    }

    private class CountingBatchOps(store: ReservationStore) : ReservationBatchOps {
        private val delegate = OneByOneReservationBatchOps(store)
        var findBatches = 0
        var importBatches = 0
        val importedKeys = mutableListOf<String>()

        override suspend fun findAll(
            type: me.ahoo.wow.api.aggregate.AggregateType,
            keys: List<ReservationKeyRef>,
        ) = delegate.findAll(type, keys).also { findBatches++ }

        override suspend fun importAll(
            type: me.ahoo.wow.api.aggregate.AggregateType,
            entries: List<ReservationImport>,
        ) = delegate.importAll(type, entries).also {
            importBatches++
            importedKeys += entries.map { it.key.digest }
        }
    }

    private data class BatchFixture(
        val source: CountingTenantSource,
        val keys: InMemoryNineXReservationSource,
        val store: InMemoryReservationStore,
        val batch: CountingBatchOps,
    )

    private suspend fun batchFixture(): BatchFixture {
        val batchEvents = InMemoryNineXEventSource(
            NineXExample.streams() + (1..4).map { n ->
                created.copy(id = "stream-b-$n", aggregateId = NineXAggregateId("order-$n", "tenant-$n"))
            },
        )
        val batchKeys = InMemoryNineXReservationSource(
            listOf(
                key("order_no", "K-1", """{"orderId":"order-1"}"""),
                key("order_no", "K-2", """{"orderId":"order-2"}"""),
                key("order_no", "K-3", """{"orderId":"order-3"}"""),
                key("order_no", "K-4", """{"orderId":"order-4"}""", ttlAt = now + 60_000),
                key("order_no", "K-5", """{"orderId":"order-4"}"""),
            ),
        )
        val batchStore = InMemoryReservationStore()
        batchStore.give(scope("tenant-2"), "K-2", NineXExample.orderModel.type.ref("tenant-2", "order-2"))
        return BatchFixture(CountingTenantSource(batchEvents), batchKeys, batchStore, CountingBatchOps(batchStore))
    }
}
