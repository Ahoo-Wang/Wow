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

package me.ahoo.wow.mongo

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.AGGREGATE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CHECKPOINT_GROUP
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CLAIM_REQUEST_ID
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CODEC
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CONTEXT
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.DELETED_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.FIXED_CLOCK
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.FIXED_TIME
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.FrozenRelease
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.INDEXES_FILE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.LEASE_GROUP
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.OPEN_BLOCK_PARTITION
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.OPEN_BLOCK_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_MODEL
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_NO_DIGEST
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_NO_SCOPE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_PARTITION
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_TYPE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.OrderState
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.PARTITIONS
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.RECORDS_FILE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SERVICE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.STREAM_TRANSPORT
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SUBSCRIPTION_ID
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SYSTEM_LOCK_DIGEST
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SYSTEM_LOCK_SCOPE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.UPDATE_PROP
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.VOID_REQUEST_ID
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.currentProjectRelease
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.dumpCollections
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.dumpIndexes
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.expectedOf
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.restoreDatabase
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.versionedDirectories
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.query.MongoEventQueryStorage
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * Persisted sample regression tests for MongoDB (#10425):
 * 1. **Writer:** writes a record of every MongoDB store kind through the SPI ports with fixed ids and times (log
 *    streams with placeholders, closing range placeholder, void, open counter block, creation claim, access walk,
 *    snapshots and table registry, timers and registry, reservations, checkpoints, leases and members, failure ledger),
 *    checks that the current minor's `frozen/<x.Y.0>/` directory exists, compares normalized raw BSON documents and
 *    index definitions while the version is a pre-release of that minor, and stops comparing once `x.Y.0` ships.
 * 2. **Reader:** for every `frozen/<x.Y.0>/` directory, creates collections and indexes from `indexes.json` and inserts
 *    every raw BSON document from `records.json` (including `wow_format`) into an empty database, runs the running
 *    version's `auto` schema step over them as at an upgrade, reads every record kind through its SPI port (plus
 *    snapshot/event queries), compares all fields, and replays the aggregate's log entries through [Kernel] to the
 *    state named in the sample.
 */
class MongoFrozenSamplesTest {
    @Test
    fun `current minor's frozen directory exists and matches raw MongoDB collections while pre-release`(): Unit =
        runBlocking {
            val release = currentProjectRelease()
            val update = System.getProperty(UPDATE_PROP) == "true"
            val captured = captureCurrentDatabase(release.minorDirectory)
            verifyOrUpdateReleaseDirectory(GOLDEN_DIR, release, captured, update)
        }

    @Test
    fun `every frozen release directory loads into an empty database, upgrades under auto, reads every port and replays state`(): Unit =
        runBlocking {
            val directories = versionedDirectories(GOLDEN_DIR)
            directories.assert().describedAs("Versioned frozen sample directories under $GOLDEN_DIR").isNotEmpty()
            directories.forEach { directory ->
                verifyFrozenDirectory(directory)
            }
        }

    @Test
    fun `release version rules distinguish pre-releases from released minors and protect released directories on update`(
        @TempDir root: Path,
    ) {
        val rc = FrozenRelease.parse("10.0.0-rc.32")
        rc.minorDirectory.assert().isEqualTo("10.0.0")
        rc.isPreReleaseOfMinor.assert().isTrue()

        val ga = FrozenRelease.parse("10.0.0")
        ga.minorDirectory.assert().isEqualTo("10.0.0")
        ga.isPreReleaseOfMinor.assert().isFalse()

        val patch = FrozenRelease.parse("10.0.1")
        patch.minorDirectory.assert().isEqualTo("10.0.0")
        patch.isPreReleaseOfMinor.assert().isFalse()

        val nextAlpha = FrozenRelease.parse("10.1.0-alpha.1")
        nextAlpha.minorDirectory.assert().isEqualTo("10.1.0")
        nextAlpha.isPreReleaseOfMinor.assert().isTrue()

        val dir10 = root.resolve("10.0.0").apply { createDirectories() }
        dir10.resolve(INDEXES_FILE).writeText("{\"released\":true}\n")
        dir10.resolve(RECORDS_FILE).writeText("{\"released\":true}\n")

        val changed = CapturedSample("{\"released\":false}\n", "{\"released\":false}\n")
        verifyOrUpdateReleaseDirectory(root, ga, changed, update = false)
        verifyOrUpdateReleaseDirectory(root, ga, changed, update = true)
        verifyOrUpdateReleaseDirectory(root, patch, changed, update = true)
        dir10.resolve(INDEXES_FILE).readText().assert().isEqualTo("{\"released\":true}\n")
        dir10.resolve(RECORDS_FILE).readText().assert().isEqualTo("{\"released\":true}\n")

        verifyOrUpdateReleaseDirectory(root, nextAlpha, changed, update = true)
        root.resolve("10.1.0/$INDEXES_FILE").readText().assert().isEqualTo("{\"released\":false}\n")
        root.resolve("10.1.0/$RECORDS_FILE").readText().assert().isEqualTo("{\"released\":false}\n")
        dir10.resolve(RECORDS_FILE).readText().assert().isEqualTo("{\"released\":true}\n")
    }

    private data class CapturedSample(val indexesJson: String, val recordsJson: String)

    private suspend fun captureCurrentDatabase(release: String): CapturedSample =
        withIsolatedDatabase("frozen_write") { dbName ->
            writeAllStores(dbName, release)
            val database = MongoLogFixture.client.getDatabase(dbName)
            val indexesJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpIndexes(database)) + "\n"
            val recordsJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpCollections(database)) + "\n"
            CapturedSample(indexesJson, recordsJson)
        }

    private suspend fun writeAllStores(dbName: String, release: String) {
        val client = MongoLogFixture.client
        val expected = expectedOf(release)

        // 1. Event log: streams v1 + v2, conflict gap placeholder, range closing placeholder via handedOff,
        //    open counter block on OPEN_BLOCK_PARTITION, void document, creation claim, and access walk.
        val log = MongoEventLog(
            client,
            dbName,
            CONTEXT,
            PARTITIONS,
            options = MongoEventLogOptions(sharding = MongoSharding.NONE),
        ).also {
            it.createSchema()
            it.createCollection(AGGREGATE)
        }
        expected.streams.forEach { stream ->
            (log.append(stream, STREAM_TRANSPORT) is AppendOutcome.Committed).assert().isTrue()
        }
        // Trigger a single-sequence gap placeholder at sequence 3 via a version conflict on ord-1.
        val conflict = expected.streams.first().copyWith(
            commandId = "cmd-conflict",
            requestId = "req-conflict",
        )
        (log.append(conflict) is AppendOutcome.Conflict).assert().isTrue()
        // Close the remainder of ORDER_PARTITION's block as a range closing placeholder.
        log.handedOff(ORDER_PARTITION)
        // Leave an open block on OPEN_BLOCK_PARTITION so wow_log_partition__shop carries an open counter block.
        (log.append(expected.openBlockStream, STREAM_TRANSPORT) is AppendOutcome.Committed).assert().isTrue()
        // Void document and creation claim.
        log.voidRequest(ORDER_REF, VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)
        log.claimCreation(ORDER_TYPE, "t1", CLAIM_REQUEST_ID, expected.creationClaim).assert()
            .isEqualTo(expected.creationClaim)
        log.accessWalks.replace(ORDER_TYPE, null, expected.accessWalk).assert().isTrue()

        // 2. Snapshots (active + stale mark, deleted) & snapshot table registry.
        val snapshots = MongoSnapshotStore(client, dbName, CONTEXT, sharding = MongoSharding.NONE).also {
            it.createSchema()
            it.createCollection(AGGREGATE)
        }
        snapshots.save(expected.activeSnapshot).written.assert().isTrue()
        snapshots.markStale(ORDER_REF).assert().isTrue()
        snapshots.save(expected.deletedSnapshot).written.assert().isTrue()
        snapshots.rebuilds.replace(ORDER_TYPE, null, expected.snapshotTable).assert().isTrue()

        // 3. Timers (registry + pending with causation/attempts/outcome + parked).
        val timers = MongoTimerStore(client, dbName, CONTEXT, PARTITIONS, sharding = MongoSharding.NONE)
            .also { it.createSchema() }
        writeTimer(timers, expected.pendingTimer)
        writeTimer(timers, expected.parkedTimer)

        // 4. Reservations (tenant confirmed + system held).
        val reservations = MongoReservationStore(client, dbName, sharding = MongoSharding.NONE)
            .also { it.createSchema() }
        reservations.replace(ORDER_NO_SCOPE, ORDER_NO_DIGEST, null, expected.tenantReservation).assert().isTrue()
        reservations.replace(SYSTEM_LOCK_SCOPE, SYSTEM_LOCK_DIGEST, null, expected.systemReservation).assert().isTrue()

        // 5. Checkpoints (with leaderEpoch and without leaderEpoch).
        val checkpoints = MongoCheckpointStore(client, dbName).also { it.createSchema() }
        checkpoints.saveAll(CHECKPOINT_GROUP, expected.checkpoints)

        // 6. Leases & lease members (fixed clock and fixed wowVersion).
        val leases = MongoLeaseStore(client, dbName, clock = FIXED_CLOCK, wowVersion = "10.0.0")
            .also { it.createSchema() }
        leases.acquire(LEASE_GROUP, ORDER_PARTITION, "node-1", 15.seconds).assert().isNotNull()
        leases.heartbeat(SERVICE, "node-1", "10.0.0.1:9090", 15.seconds, setOf(LEASE_GROUP.name), "")

        // 7. Failure ledger (active retryable + skip-only permanent).
        val ledger = MongoFailureLedger(client, dbName, service = SERVICE).also { it.createSchema() }
        ledger.replace(null, expected.parkedActive).assert().isTrue()
        ledger.replace(null, expected.parkedSkipOnly).assert().isTrue()
    }

    private suspend fun writeTimer(store: MongoTimerStore, target: Timer) {
        val initial = target.copyWith(status = TimerStatus.PENDING, attempts = 0, outcome = null)
        store.put(initial).assert().isTrue()
        val loaded = checkNotNull(store.find(target.owner, target.key))
        store.settle(listOf(TimerChange(loaded, target))).assert().containsExactly(true)
    }

    private data class UpgradedMongoStores(
        val log: MongoEventLog,
        val snapshots: MongoSnapshotStore,
        val timers: MongoTimerStore,
        val reservations: MongoReservationStore,
        val checkpoints: MongoCheckpointStore,
        val leases: MongoLeaseStore,
        val ledger: MongoFailureLedger,
    )

    private fun openAndUpgradeStores(dbName: String): UpgradedMongoStores {
        val client = MongoLogFixture.client
        val log = MongoEventLog(
            client,
            dbName,
            CONTEXT,
            PARTITIONS,
            options = MongoEventLogOptions(ddl = Ddl.AUTO, sharding = MongoSharding.NONE),
        ).also {
            it.createSchema()
            it.createCollection(AGGREGATE)
        }
        val snapshots = MongoSnapshotStore(
            client,
            dbName,
            CONTEXT,
            ddl = Ddl.AUTO,
            sharding = MongoSharding.NONE,
        ).also {
            it.createSchema()
            it.createCollection(AGGREGATE)
        }
        val timers = MongoTimerStore(
            client,
            dbName,
            CONTEXT,
            PARTITIONS,
            ddl = Ddl.AUTO,
            sharding = MongoSharding.NONE,
        ).also { it.createSchema() }
        val reservations = MongoReservationStore(
            client,
            dbName,
            ddl = Ddl.AUTO,
            sharding = MongoSharding.NONE,
        ).also { it.createSchema() }
        val checkpoints = MongoCheckpointStore(client, dbName, ddl = Ddl.AUTO).also { it.createSchema() }
        val leases = MongoLeaseStore(
            client,
            dbName,
            clock = FIXED_CLOCK,
            ddl = Ddl.AUTO,
            wowVersion = "10.0.0",
        ).also { it.createSchema() }
        val ledger = MongoFailureLedger(client, dbName, service = SERVICE, ddl = Ddl.AUTO)
            .also { it.createSchema() }
        return UpgradedMongoStores(log, snapshots, timers, reservations, checkpoints, leases, ledger)
    }

    private suspend fun verifyFrozenDirectory(directory: Path) {
        val release = directory.name
        val expected = expectedOf(release)
        val indexes = WowJson.mapper.readTree(directory.resolve(INDEXES_FILE).readText())
        val records = WowJson.mapper.readTree(directory.resolve(RECORDS_FILE).readText())
        val sampleState = WowJson.mapper.treeToValue(records.get("expected_state"), OrderState::class.java)

        withIsolatedDatabase("frozen_read") { dbName ->
            restoreDatabase(MongoLogFixture.client.getDatabase(dbName), indexes, records)
            // Run the running version's auto schema step over the loaded collections + indexes + wow_format + docs.
            val stores = openAndUpgradeStores(dbName)

            verifyLogAndReplay(release, stores.log, expected, sampleState)
            verifySnapshots(release, dbName, stores.snapshots, expected)
            verifyTimers(release, stores.timers, expected)
            verifyReservations(release, stores.reservations, expected)
            verifyCheckpoints(release, stores.checkpoints, expected)
            stores.leases.owners(LEASE_GROUP).assert().describedAs("$release leases").containsExactly(expected.lease)
            stores.leases.members(SERVICE, "").assert().describedAs("$release members")
                .containsExactly(expected.member)
            verifyLedger(release, stores.ledger, expected)
            verifyPostReadWrites(release, stores.log, expected)
        }
    }

    private suspend fun verifyPostReadWrites(
        release: String,
        log: MongoEventLog,
        expected: MongoFrozenSamplesFixture.ExpectedMongoSample,
    ) {
        // Frozen void document refuses a later append carrying the voided request id.
        val voidedAttempt = expected.streams.last().copyWith(
            version = 3,
            commandId = "cmd-void-retry",
            requestId = VOID_REQUEST_ID,
        )
        log.append(voidedAttempt).assert().describedAs("$release void refusal").isEqualTo(AppendOutcome.Voided)

        // Frozen conflict placeholder (seq 3) and range closing placeholder (seq 4..256) are stepped over by tail.
        val afterPlaceholders = expected.streams.last().copyWith(
            version = 3,
            commandId = "cmd-after-gap",
            requestId = "req-after-gap",
        )
        val committed = log.append(afterPlaceholders) as AppendOutcome.Committed
        val next = withTimeout(10.seconds) { log.tail(ORDER_PARTITION, after = 2L).first() }
        next.position.assert().describedAs("$release tail stepped over placeholders").isEqualTo(committed.position)
        next.stream.version.assert().isEqualTo(3)
    }

    private suspend fun verifyLogAndReplay(
        release: String,
        log: MongoEventLog,
        expected: MongoFrozenSamplesFixture.ExpectedMongoSample,
        sampleState: OrderState,
    ) {
        log.read(ORDER_REF).toList().assert().describedAs("$release log.read").isEqualTo(expected.streams)
        log.read(OPEN_BLOCK_REF).toList().assert().describedAs("$release openBlock log.read")
            .containsExactly(expected.openBlockStream)
        log.findByRequestId(ORDER_TYPE, "t1", "req-1").assert()
            .isEqualTo(expected.streams.first())
        log.findByRequestId(ORDER_TYPE, "t1", VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)
        log.claimCreation(ORDER_TYPE, "t1", CLAIM_REQUEST_ID, CreationClaim.of("different-id", Scope.NONE)).assert()
            .describedAs("$release creationClaim").isEqualTo(expected.creationClaim)

        log.head(ORDER_PARTITION).assert().isEqualTo(2L)
        log.head(OPEN_BLOCK_PARTITION).assert().isEqualTo(1L)

        val entries = log.readEntries(ORDER_REF).toList()
        entries.map { it.stream }.assert().describedAs("$release readEntries streams").isEqualTo(expected.streams)
        entries.map { it.position.sequence }.assert().containsExactly(1L, 2L)
        entries.forEach { entry ->
            entry.transport.assert().isNotNull()
            entry.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue()
        }

        val tailed = log.tail(ORDER_PARTITION, after = 0L).take(2).toList()
        tailed.map { it.stream }.assert().describedAs("$release tail streams").isEqualTo(expected.streams)
        tailed.forEach { it.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue() }

        log.accessWalks.holds(ORDER_TYPE).assert().isTrue()
        log.accessWalks.walk(ORDER_TYPE).assert().describedAs("$release accessWalk").isEqualTo(expected.accessWalk)
        log.accessWalks.aggregates(ORDER_TYPE, after = null, limit = 10).refs.assert()
            .containsExactlyInAnyOrder(ORDER_REF, OPEN_BLOCK_REF)

        val replayed = checkNotNull(Kernel(log, CODEC).stateAt(ORDER_MODEL, ORDER_REF, version = 2))
        replayed.version.assert().isEqualTo(2)
        replayed.state.assert().describedAs("$release replayed state").isEqualTo(expected.expectedState)
        replayed.state.assert().describedAs("$release sample named state").isEqualTo(sampleState)
    }

    private suspend fun verifySnapshots(
        release: String,
        dbName: String,
        snapshots: MongoSnapshotStore,
        expected: MongoFrozenSamplesFixture.ExpectedMongoSample,
    ) {
        snapshots.load(ORDER_REF).assert().describedAs("$release active snapshot")
            .isEqualTo(expected.activeSnapshot.copyWith(staleVersion = expected.activeSnapshot.version))
        snapshots.load(DELETED_REF).assert().describedAs("$release deleted snapshot")
            .isEqualTo(expected.deletedSnapshot)
        snapshots.rebuilds.table(ORDER_TYPE).assert()
            .describedAs("$release snapshot table").isEqualTo(expected.snapshotTable)
        val pending = snapshots.rebuilds.pending(ORDER_TYPE, epoch = expected.snapshotTable.epoch, limit = 10)
        pending.map { it.ref }.assert().containsExactly(ORDER_REF)
        pending.single().tag.staleVersion.assert().isEqualTo(expected.activeSnapshot.version)

        val snapBinding = checkNotNull(
            MongoSnapshotQueryStorage(MongoLogFixture.client, dbName, CONTEXT).binding(ORDER_TYPE),
        )
        val snapSchema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(ORDER_TYPE, QueryModel.SNAPSHOT),
            emptyList(),
            snapBinding.storage,
        ).schema()
        val queried = snapBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    EqualFilter(
                        QueryField("aggregateId"),
                        WowJson.mapper.valueToTree(ORDER_REF.id),
                    ),
                ),
                snapSchema,
            ),
        ).toList().single()
        queried.path("state").path("item").asString().assert().isEqualTo("Widget")
        queried.path("operator").path("actedElsewhere").booleanValue().assert().isTrue()

        val eventBinding = checkNotNull(
            MongoEventQueryStorage(MongoLogFixture.client, dbName, CONTEXT).binding(ORDER_TYPE),
        )
        val eventSchema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(ORDER_TYPE, QueryModel.EVENTS),
            emptyList(),
            eventBinding.storage,
        ).schema()
        val queriedEvents = eventBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    EqualFilter(
                        QueryField("aggregateId"),
                        WowJson.mapper.valueToTree(ORDER_REF.id),
                    ),
                ),
                eventSchema,
            ),
        ).toList()
        queriedEvents.size.assert().isEqualTo(2)
    }

    private suspend fun verifyTimers(
        release: String,
        timers: MongoTimerStore,
        expected: MongoFrozenSamplesFixture.ExpectedMongoSample,
    ) {
        timers.find(ORDER_REF, expected.pendingTimer.key).assert()
            .describedAs("$release pending timer").isEqualTo(expected.pendingTimer)
        timers.find(ORDER_REF, expected.parkedTimer.key).assert()
            .describedAs("$release parked timer").isEqualTo(expected.parkedTimer)
        timers.due(setOf(ORDER_PARTITION), until = FIXED_TIME + 120_000L, perPartition = 10).assert()
            .containsExactly(expected.pendingTimer)
        timers.parked(ORDER_REF).assert().containsExactly(expected.parkedTimer)
    }

    private suspend fun verifyReservations(
        release: String,
        reservations: MongoReservationStore,
        expected: MongoFrozenSamplesFixture.ExpectedMongoSample,
    ) {
        reservations.read(ORDER_NO_SCOPE, ORDER_NO_DIGEST).assert()
            .describedAs("$release tenant reservation").isEqualTo(expected.tenantReservation)
        reservations.read(SYSTEM_LOCK_SCOPE, SYSTEM_LOCK_DIGEST).assert()
            .describedAs("$release system reservation").isEqualTo(expected.systemReservation)
    }

    private suspend fun verifyCheckpoints(
        release: String,
        checkpoints: MongoCheckpointStore,
        expected: MongoFrozenSamplesFixture.ExpectedMongoSample,
    ) {
        expected.checkpoints.forEach { cp ->
            checkpoints.loadCheckpoint(CHECKPOINT_GROUP, cp.subscription, cp.partition).assert()
                .describedAs("$release checkpoint ${cp.subscription}@${cp.partition}").isEqualTo(cp)
        }
        checkpoints.list(CHECKPOINT_GROUP).assert()
            .describedAs("$release checkpoint list").containsExactlyInAnyOrder(*expected.checkpoints.toTypedArray())
    }

    private suspend fun verifyLedger(
        release: String,
        ledger: MongoFailureLedger,
        expected: MongoFrozenSamplesFixture.ExpectedMongoSample,
    ) {
        ledger.parked(SUBSCRIPTION_ID, ORDER_REF).assert()
            .describedAs("$release active parked").isEqualTo(expected.parkedActive)
        ledger.parked(SUBSCRIPTION_ID, DELETED_REF).assert()
            .describedAs("$release skip-only parked").isEqualTo(expected.parkedSkipOnly)
        ledger.due(SUBSCRIPTION_ID, setOf(ORDER_PARTITION), now = FIXED_TIME + 60_000L, limit = 10).assert()
            .containsExactly(expected.parkedActive)
        ledger.list(SUBSCRIPTION_ID, tenantId = "t1", limit = 10).assert()
            .containsExactlyInAnyOrder(expected.parkedActive, expected.parkedSkipOnly)
    }

    private fun verifyOrUpdateReleaseDirectory(
        root: Path,
        release: FrozenRelease,
        captured: CapturedSample,
        update: Boolean,
    ) {
        val dir = root.resolve(release.minorDirectory)
        val indexesPath = dir.resolve(INDEXES_FILE)
        val recordsPath = dir.resolve(RECORDS_FILE)
        if (update) {
            if (!release.isPreReleaseOfMinor && indexesPath.exists() && recordsPath.exists()) {
                return
            }
            check(release.isPreReleaseOfMinor) {
                "Refusing to rewrite released frozen sample directory $dir under version ${release.raw}."
            }
            dir.createDirectories()
            indexesPath.writeText(captured.indexesJson)
            recordsPath.writeText(captured.recordsJson)
            return
        }
        check(indexesPath.exists() && recordsPath.exists()) {
            "Missing frozen MongoDB sample directory for ${release.minorDirectory} (version ${release.raw}): " +
                "expected $indexesPath and $recordsPath. Re-run with -D$UPDATE_PROP=true to record it."
        }
        if (release.isPreReleaseOfMinor) {
            captured.indexesJson.assert()
                .describedAs("Frozen MongoDB indexes ${release.minorDirectory}/$INDEXES_FILE drifted")
                .isEqualTo(indexesPath.readText())
            captured.recordsJson.assert()
                .describedAs("Frozen MongoDB records ${release.minorDirectory}/$RECORDS_FILE drifted")
                .isEqualTo(recordsPath.readText())
        }
    }

    private suspend fun <T> withIsolatedDatabase(prefix: String, block: suspend (String) -> T): T {
        val dbName = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        return try {
            block(dbName)
        } finally {
            MongoLogFixture.client.getDatabase(dbName).drop()
        }
    }

    private companion object {
        val GOLDEN_DIR: Path = Path.of("src/integrationTest/resources/frozen")
    }
}
