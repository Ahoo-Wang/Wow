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

import com.mongodb.MongoException
import com.mongodb.client.model.Filters
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.AGGREGATE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CHECKPOINT_GROUP
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CLAIM_REQUEST_ID
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CODEC
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.CONTEXT
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.DELETED_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.EXTRA_PARTITION
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ExpectedMongoSample
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.FIXED_CLOCK
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.FIXED_TIME
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.INDEXES_FILE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.LEASE_GROUP
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.MINIMAL_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.OPEN_BLOCK_PARTITION
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.OPEN_BLOCK_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_MANIFEST
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_MODEL
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_NO_DIGEST
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_NO_OLD_DIGEST
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_NO_SCOPE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_PARTITION
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.ORDER_TYPE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.OrderState
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.PARTITIONS
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.RECORDS_FILE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.REJECTION_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.REMOVED_TYPE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SEALED_PARTITION
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SEALED_REF
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SERVICE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SNAPSHOT_SCHEMA_DECLARATION
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.STREAM_TRANSPORT
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SUBSCRIPTION_ID
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SYSTEM_LOCK_DIGEST
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.SYSTEM_LOCK_SCOPE
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.VOID_REQUEST_ID
import me.ahoo.wow.mongo.MongoFrozenSamplesFixture.expectedOf
import me.ahoo.wow.mongo.MongoFrozenSamplesIo.dumpCollections
import me.ahoo.wow.mongo.MongoFrozenSamplesIo.dumpIndexes
import me.ahoo.wow.mongo.MongoFrozenSamplesIo.restoreDatabase
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.log.faulty
import me.ahoo.wow.mongo.query.MongoEventQueryStorage
import me.ahoo.wow.mongo.query.MongoSnapshotQueryStorage
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.tck.FrozenSamplesSupport
import me.ahoo.wow.tck.FrozenSamplesSupport.FrozenRelease
import me.ahoo.wow.tck.FrozenSamplesSupport.UPDATE_PROP
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * Persisted sample regression tests for MongoDB (#10425):
 * 1. **Writer:** writes a record of every MongoDB store kind through the SPI ports with fixed ids and times (log
 *    streams, `failed`/`unknown`/`closed`/`sealed` placeholders, open foreign counter block, void, creation claim,
 *    access walk, active/deleted/minimal snapshots and active/removed table registry, all 5 timer statuses + `At`/
 *    `CATCH_UP`, reservations, checkpoints, leases/members, failure ledger), checks that `frozen/<x.Y.0>/` exists,
 *    compares normalized raw BSON documents and index definitions while pre-release, and stops comparing at `x.Y.0`.
 * 2. **Reader:** for every `frozen/<x.Y.0>/` directory of the current major, restores collections, indexes, and raw
 *    BSON documents (including `wow_format`) into an empty database, runs the running version's `auto` schema step,
 *    reads every port and full access-restricted snapshot/event queries (`access_key` + `access_null`), replays
 *    aggregate state through [Kernel], and proves frozen open blocks and `gap_to` closing placeholders are read.
 */
class MongoFrozenSamplesTest {
    @Test
    fun `current minor's frozen directory exists and matches raw MongoDB collections while pre-release`(): Unit =
        runBlocking {
            val release = FrozenSamplesSupport.currentProjectRelease()
            val update = System.getProperty(UPDATE_PROP) == "true"
            val captured = captureCurrentDatabase(release.minorDirectory)
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                GOLDEN_DIR,
                release,
                mapOf(INDEXES_FILE to captured.indexesJson, RECORDS_FILE to captured.recordsJson),
                update,
                "MongoDB",
            )
        }

    @Test
    fun `every frozen release directory loads into an empty database, upgrades under auto, reads every port and replays state`(): Unit =
        runBlocking {
            val current = FrozenSamplesSupport.currentProjectRelease()
            val directories = FrozenSamplesSupport.versionedDirectories(GOLDEN_DIR, current.major)
            directories.assert().describedAs("Versioned frozen sample directories under $GOLDEN_DIR").isNotEmpty()
            directories.forEach { directory ->
                verifyFrozenDirectory(directory)
            }
        }

    @Test
    fun `release version rules distinguish pre-releases from released minors and protect released directories on update`(
        @TempDir root: Path,
    ) {
        val ga = FrozenRelease.parse("10.0.0")
        val patch = FrozenRelease.parse("10.0.1")
        val nextMinor = FrozenRelease.parse("10.1.0")
        val dir10 = root.resolve("10.0.0").apply { createDirectories() }
        dir10.resolve(INDEXES_FILE).writeText("{\"released\":true}\n")
        dir10.resolve(RECORDS_FILE).writeText("{\"released\":true}\n")
        val changed = mapOf(INDEXES_FILE to "{\"released\":false}\n", RECORDS_FILE to "{\"released\":false}\n")

        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, ga, changed, update = false, "MongoDB")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, ga, changed, update = true, "MongoDB")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, patch, changed, update = true, "MongoDB")
        dir10.resolve(INDEXES_FILE).readText().assert().isEqualTo("{\"released\":true}\n")

        // A brand-new stable minor with no RC creates its missing directory, then stays locked.
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, nextMinor, changed, update = true, "MongoDB")
        root.resolve("10.1.0/$RECORDS_FILE").readText().assert().isEqualTo("{\"released\":false}\n")
        val later = mapOf(INDEXES_FILE to "{\"later\":true}\n", RECORDS_FILE to "{\"later\":true}\n")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, nextMinor, later, update = true, "MongoDB")
        root.resolve("10.1.0/$RECORDS_FILE").readText().assert().isEqualTo("{\"released\":false}\n")

        assertThrows<IllegalStateException> {
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                root,
                FrozenRelease.parse("10.2.1"),
                changed,
                update = true,
                "MongoDB",
            )
        }
        root.resolve("9.9.0").createDirectories()
        FrozenSamplesSupport.versionedDirectories(root, major = 10).map { it.name }
            .assert().containsExactly("10.0.0", "10.1.0")
    }

    private data class CapturedSample(val indexesJson: String, val recordsJson: String)

    private suspend fun captureCurrentDatabase(release: String): CapturedSample =
        withIsolatedDatabase("frozen_write") { dbName ->
            val expected = expectedOf(release)
            writeAllStores(dbName, expected)
            val database = MongoLogFixture.client.getDatabase(dbName)
            val indexesJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpIndexes(database)) + "\n"
            val recordsJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpCollections(database, expected.expectedState)) + "\n"
            CapturedSample(indexesJson, recordsJson)
        }

    private suspend fun writeAllStores(dbName: String, expected: ExpectedMongoSample) {
        val client = MongoLogFixture.client
        writeLogAndPlaceholders(dbName, expected)

        val snapshots = MongoSnapshotStore(client, dbName, CONTEXT, sharding = MongoSharding.NONE).also {
            it.createSchema()
            it.createCollection(AGGREGATE)
        }
        snapshots.save(expected.activeSnapshot).written.assert().isTrue()
        snapshots.markStale(ORDER_REF).assert().isTrue()
        snapshots.save(expected.deletedSnapshot).written.assert().isTrue()
        snapshots.save(expected.minimalSnapshot).written.assert().isTrue()
        snapshots.rebuilds.replace(ORDER_TYPE, null, expected.snapshotTable).assert().isTrue()
        snapshots.rebuilds.replace(REMOVED_TYPE, null, expected.removedSnapshotTable).assert().isTrue()

        val timers = MongoTimerStore(client, dbName, CONTEXT, PARTITIONS, sharding = MongoSharding.NONE)
            .also { it.createSchema() }
        writeTimer(timers, expected.pendingCronTimer)
        writeTimer(timers, expected.pendingAtTimer)
        writeTimer(timers, expected.firingTimer)
        writeTimer(timers, expected.parkedTimer)
        writeTimer(timers, expected.firedTimer)
        writeCancelledTimer(timers, expected.cancelledTimer)

        val reservations = MongoReservationStore(client, dbName, sharding = MongoSharding.NONE)
            .also { it.createSchema() }
        reservations.replace(ORDER_NO_SCOPE, ORDER_NO_DIGEST, null, expected.tenantReservation).assert().isTrue()
        reservations.replace(SYSTEM_LOCK_SCOPE, SYSTEM_LOCK_DIGEST, null, expected.systemReservation).assert().isTrue()

        val checkpoints = MongoCheckpointStore(client, dbName).also { it.createSchema() }
        checkpoints.saveAll(CHECKPOINT_GROUP, expected.checkpoints)

        val leases = MongoLeaseStore(client, dbName, clock = FIXED_CLOCK, wowVersion = expected.release)
            .also { it.createSchema() }
        leases.acquire(LEASE_GROUP, ORDER_PARTITION, "node-1", 15.seconds).assert().isNotNull()
        leases.heartbeat(SERVICE, "node-1", "10.0.0.1:9090", 15.seconds, setOf(LEASE_GROUP.name), "")

        val ledger = MongoFailureLedger(client, dbName, service = SERVICE).also { it.createSchema() }
        ledger.replace(null, expected.parkedActive).assert().isTrue()
        ledger.replace(null, expected.parkedSkipOnly).assert().isTrue()
        ledger.replace(null, expected.parkedUnknown).assert().isTrue()
    }

    private suspend fun writeLogAndPlaceholders(dbName: String, expected: ExpectedMongoSample) {
        val client = MongoLogFixture.client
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
        // Partition 1: v1, v2, gap=failed (seq 3), gap=closed (4..256), gap=unknown (257), void.
        expected.orderStreams.forEach { stream ->
            (log.append(stream, STREAM_TRANSPORT) is AppendOutcome.Committed).assert().isTrue()
        }
        val conflict = expected.orderStreams.first().copyWith(commandId = "cmd-conflict", requestId = "req-conflict")
        (log.append(conflict) is AppendOutcome.Conflict).assert().isTrue()
        log.handedOff(ORDER_PARTITION)

        val hidingClient = faulty(
            majority = { filter -> Filters.and(filter, Filters.ne(MongoEventLog.REQUEST_ID, "req-2")) },
            real = client,
        )
        val hidingLog = MongoEventLog(
            hidingClient,
            dbName,
            CONTEXT,
            PARTITIONS,
            options = MongoEventLogOptions(sharding = MongoSharding.NONE),
        ).also { it.createSchema() }
        withContext(ExecutionLease.NOT_HELD) {
            hidingLog.append(expected.orderStreams.last()).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        }
        log.voidRequest(ORDER_REF, VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)

        // Partition 0: open foreign counter block (1..256) intentionally NOT handed off (tested by F2).
        (log.append(expected.openBlockStream, STREAM_TRANSPORT) is AppendOutcome.Committed).assert().isTrue()

        writeSealedAndExtraPartitions(dbName, log, expected)
    }

    private suspend fun writeSealedAndExtraPartitions(
        dbName: String,
        log: MongoEventLog,
        expected: ExpectedMongoSample,
    ) {
        // Partition 2: 1-sequence abandoned exact block sealed by a second log -> exact 1 gap=sealed doc (seq 1).
        val abort = AtomicBoolean(false)
        val abortingClient = faulty(
            insert = { _, write -> if (abort.get()) throw MongoException("simulated-abort") else write() },
            real = MongoLogFixture.client,
        )
        val abortingLog = MongoEventLog(
            abortingClient,
            dbName,
            CONTEXT,
            PARTITIONS,
            options = MongoEventLogOptions(sharding = MongoSharding.NONE),
        ).also { it.createSchema() }
        abort.set(true)
        runCatching {
            withContext(ExecutionLease.NOT_HELD) { abortingLog.append(expected.sealedStream) }
        }
        (log.append(expected.sealedStream) is AppendOutcome.Committed).assert().isTrue()
        withTimeout(10.seconds) { log.tail(SEALED_PARTITION, after = 0L).first() }
            .stream.ref.assert().isEqualTo(SEALED_REF)
        log.handedOff(SEALED_PARTITION)

        // Partition 3: minimal stream (F11) + rejection stream (F6), cleanly handed off.
        (log.append(expected.minimalStream) is AppendOutcome.Committed).assert().isTrue()
        (log.append(expected.rejectionStream) is AppendOutcome.Committed).assert().isTrue()
        log.handedOff(EXTRA_PARTITION)

        log.claimCreation(ORDER_TYPE, "t1", CLAIM_REQUEST_ID, expected.creationClaim).assert()
            .isEqualTo(expected.creationClaim)
        log.accessWalks.replace(ORDER_TYPE, null, expected.accessWalk).assert().isTrue()
    }

    private suspend fun writeTimer(store: MongoTimerStore, target: Timer) {
        val initial = target.copyWith(status = TimerStatus.PENDING, attempts = 0, outcome = null)
        store.put(initial).assert().isTrue()
        if (target.status != TimerStatus.PENDING || target.attempts != 0 || target.outcome != null) {
            val loaded = checkNotNull(store.find(target.owner, target.key))
            store.settle(listOf(TimerChange(loaded, target))).assert().containsExactly(true)
        }
    }

    private suspend fun writeCancelledTimer(store: MongoTimerStore, target: Timer) {
        store.put(target.copyWith(status = TimerStatus.PENDING)).assert().isTrue()
        store.cancel(target.owner, target.key, target.version).assert().isTrue()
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

    private fun openAndUpgradeStores(dbName: String, release: String): UpgradedMongoStores {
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
            wowVersion = release,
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
            val stores = openAndUpgradeStores(dbName, release)

            verifyLogAndReplay(release, stores.log, expected, sampleState)
            verifySnapshots(release, stores.snapshots, expected)
            verifyQueries(release, dbName, expected)
            verifyTimers(release, stores.timers, expected)
            verifyReservations(release, stores.reservations, expected)
            verifyCheckpoints(release, stores.checkpoints, expected)
            stores.leases.owners(LEASE_GROUP).assert().describedAs("$release leases").containsExactly(expected.lease)
            stores.leases.members(SERVICE, "").assert().describedAs("$release members")
                .containsExactly(expected.member)
            verifyLedger(release, stores.ledger, expected)
            verifyPostReadWrites(release, dbName, stores.log, expected)
        }
    }

    private suspend fun verifyLogAndReplay(
        release: String,
        log: MongoEventLog,
        expected: ExpectedMongoSample,
        sampleState: OrderState,
    ) {
        val readStreams = log.read(ORDER_REF).toList()
        readStreams.assert().describedAs("$release log.read").isEqualTo(expected.orderStreams)
        readStreams.first().writtenAt.assert().describedAs("$release v1 writtenAt")
            .isEqualTo(expected.expectedV1WrittenAt)
        val v1Keys = checkNotNull(readStreams.first().keyChanges)
        v1Keys.hold.assert().isEqualTo("hold-1")
        v1Keys.reserved.assert().containsExactly(
            ReservationKey("order-no", ORDER_NO_DIGEST),
            ReservationKey("sys-lock", SYSTEM_LOCK_DIGEST, system = true),
        )
        val v2Keys = checkNotNull(readStreams[1].keyChanges)
        v2Keys.released.assert().containsExactly(ReservationKey("order-no", ORDER_NO_OLD_DIGEST))

        log.read(OPEN_BLOCK_REF).toList().assert().containsExactly(expected.openBlockStream)
        log.read(SEALED_REF).toList().assert().containsExactly(expected.sealedStream)
        log.read(MINIMAL_REF).toList().assert().containsExactly(expected.minimalStream)
        val rejection = log.read(REJECTION_REF).toList().single()
        rejection.assert().isEqualTo(expected.rejectionStream)
        rejection.rejection.assert().describedAs("$release rejection").isEqualTo(expected.expectedRejection)

        log.findByRequestId(ORDER_TYPE, "t1", "req-1").assert().isEqualTo(expected.orderStreams.first())
        log.findByRequestId(ORDER_TYPE, "t1", VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)
        log.claimCreation(ORDER_TYPE, "t1", CLAIM_REQUEST_ID, CreationClaim.of("different-id", Scope.NONE)).assert()
            .describedAs("$release creationClaim").isEqualTo(expected.creationClaim)

        log.head(ORDER_PARTITION).assert().isEqualTo(2L)
        log.head(OPEN_BLOCK_PARTITION).assert().isEqualTo(1L)
        // Frozen gap=sealed placeholder at seq 1 is stepped over directly to deliver SEALED_REF at seq 2.
        val sealedEntry = withTimeout(5.seconds) { log.tail(SEALED_PARTITION, after = 0L).first() }
        sealedEntry.position.sequence.assert().isEqualTo(2L)
        sealedEntry.stream.assert().isEqualTo(expected.sealedStream)

        val entries = log.readEntries(ORDER_REF).toList()
        entries.map { it.stream }.assert().isEqualTo(expected.orderStreams)
        entries.map { it.position.sequence }.assert().containsExactly(1L, 2L)
        entries.forEach { it.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue() }

        val tailed = log.tail(ORDER_PARTITION, after = 0L).take(2).toList()
        tailed.map { it.stream }.assert().isEqualTo(expected.orderStreams)
        tailed.forEach { it.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue() }

        log.accessWalks.holds(ORDER_TYPE).assert().isTrue()
        log.accessWalks.walk(ORDER_TYPE).assert().describedAs("$release accessWalk").isEqualTo(expected.accessWalk)
        log.accessWalks.aggregates(ORDER_TYPE, after = null, limit = 10).refs.assert()
            .containsExactlyInAnyOrder(ORDER_REF, OPEN_BLOCK_REF, SEALED_REF, MINIMAL_REF, REJECTION_REF)

        val replayed = checkNotNull(Kernel(log, CODEC).stateAt(ORDER_MODEL, ORDER_REF, version = 2))
        replayed.version.assert().isEqualTo(2)
        replayed.state.assert().describedAs("$release replayed state").isEqualTo(expected.expectedState)
        replayed.state.assert().describedAs("$release sample named state").isEqualTo(sampleState)
        replayed.schedules.assert().describedAs("$release replayed schedules")
            .isEqualTo(expected.expectedReplayedSchedules)
    }

    private suspend fun verifySnapshots(
        release: String,
        snapshots: MongoSnapshotStore,
        expected: ExpectedMongoSample,
    ) {
        snapshots.load(ORDER_REF).assert().describedAs("$release active snapshot")
            .isEqualTo(expected.activeSnapshot.copyWith(staleVersion = expected.activeSnapshot.version))
        snapshots.load(DELETED_REF).assert().describedAs("$release deleted snapshot")
            .isEqualTo(expected.deletedSnapshot)
        snapshots.load(MINIMAL_REF).assert().describedAs("$release minimal snapshot")
            .isEqualTo(expected.minimalSnapshot)
        snapshots.rebuilds.table(ORDER_TYPE).assert()
            .describedAs("$release snapshot table").isEqualTo(expected.snapshotTable)
        snapshots.rebuilds.table(REMOVED_TYPE).assert()
            .describedAs("$release removed snapshot table").isEqualTo(expected.removedSnapshotTable)
        val pending = snapshots.rebuilds.pending(ORDER_TYPE, epoch = expected.snapshotTable.epoch, limit = 10)
        pending.map { it.ref }.assert().containsExactly(ORDER_REF, MINIMAL_REF)
        pending.first { it.ref == ORDER_REF }.tag.staleVersion.assert().isEqualTo(expected.activeSnapshot.version)
    }

    private suspend fun verifyQueries(release: String, dbName: String, expected: ExpectedMongoSample) {
        val snapBinding = checkNotNull(
            MongoSnapshotQueryStorage(MongoLogFixture.client, dbName, CONTEXT).binding(ORDER_TYPE),
        )
        val snapContext = QuerySchemaContext(ORDER_TYPE, QueryModel.SNAPSHOT)
        val snapSchema = DefaultQueryModelSchemaProvider(
            snapContext,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(snapContext, SNAPSHOT_SCHEMA_DECLARATION)))),
            snapBinding.storage,
        ).schema()
        val snapFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                ExistsFilter(QueryField("access.nullableAttr")),
                IsNullFilter(QueryField("access.nullableAttr")),
                EqualFilter(QueryField("access.rank"), WowJson.mapper.valueToTree(4_200_000_000L)),
                EqualFilter(QueryField("access.vip"), WowJson.mapper.valueToTree(true)),
            ),
        )
        val queriedSnap = snapBinding.backend.list(
            QueryAdmission.Trusted.list(ListQuery(snapFilter), snapSchema),
        ).toList().single()
        WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(queriedSnap)).assert()
            .describedAs("$release full snapshot query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedActiveSnapshotQuery))

        val eventBinding = checkNotNull(
            MongoEventQueryStorage(MongoLogFixture.client, dbName, CONTEXT).binding(ORDER_TYPE),
        )
        val eventSchema = QueryModelCompiler.of(events = EventsQuerySchemas(ORDER_MANIFEST))
            .compile(QuerySchemaContext(ORDER_TYPE, QueryModel.EVENTS), eventBinding.storage)
            .schema()
        val eventFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                EqualFilter(QueryField("access.owner"), WowJson.mapper.valueToTree("u-owner")),
                EqualFilter(QueryField("access.region"), WowJson.mapper.valueToTree("eu")),
                ContainsAllFilter(QueryField("access.tags"), listOf(WowJson.mapper.valueToTree("vip"))),
                StartsWithFilter(QueryField("access.region"), "e"),
                EqualFilter(QueryField("access.rank"), WowJson.mapper.valueToTree(4_200_000_000L)),
                EqualFilter(QueryField("access.vip"), WowJson.mapper.valueToTree(true)),
            ),
        )
        val queriedEvents = eventBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(eventFilter, sort = listOf(Sort(QueryField("version"), Sort.Direction.ASC))),
                eventSchema,
            ),
        ).toList()
        queriedEvents.map { WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(it)) }.assert()
            .describedAs("$release full event query records")
            .isEqualTo(expected.expectedOrderEventsQuery.map { WowJson.mapper.readTree(it) })
    }

    private suspend fun verifyTimers(release: String, timers: MongoTimerStore, expected: ExpectedMongoSample) {
        listOf(
            expected.pendingCronTimer,
            expected.pendingAtTimer,
            expected.firingTimer,
            expected.parkedTimer,
            expected.firedTimer,
            expected.cancelledTimer,
        ).forEach { timer ->
            timers.find(ORDER_REF, timer.key).assert()
                .describedAs("$release timer ${timer.key}").isEqualTo(timer)
        }
        timers.due(setOf(ORDER_PARTITION), until = FIXED_TIME + 44_000L, perPartition = 10).assert().isEmpty()
        timers.due(setOf(ORDER_PARTITION), until = FIXED_TIME + 50_000L, perPartition = 10).assert()
            .containsExactly(expected.firingTimer)
        timers.due(setOf(ORDER_PARTITION), until = FIXED_TIME + 120_000L, perPartition = 10).assert()
            .containsExactly(expected.firingTimer, expected.pendingCronTimer, expected.pendingAtTimer)
        timers.parked(ORDER_REF).assert().containsExactly(expected.parkedTimer)
    }

    private suspend fun verifyReservations(
        release: String,
        reservations: MongoReservationStore,
        expected: ExpectedMongoSample,
    ) {
        val tenantRaw = checkNotNull(reservations.read(ORDER_NO_SCOPE, ORDER_NO_DIGEST))
        tenantRaw.assert().describedAs("$release tenant reservation").isEqualTo(expected.tenantReservation)
        val tenantDecoded = ReservationRow.of(ORDER_NO_SCOPE, tenantRaw)
        tenantDecoded.conf.assert().isNotNull()
        tenantDecoded.conf!!.owner.assert().isEqualTo(ORDER_REF)
        tenantDecoded.conf!!.version.assert().isEqualTo(1)

        val sysRaw = checkNotNull(reservations.read(SYSTEM_LOCK_SCOPE, SYSTEM_LOCK_DIGEST))
        sysRaw.assert().describedAs("$release system reservation").isEqualTo(expected.systemReservation)
        val sysDecoded = ReservationRow.of(SYSTEM_LOCK_SCOPE, sysRaw)
        sysDecoded.conf.assert().isNull()
        sysDecoded.holds.single().id.assert().isEqualTo("hold-sys")
        sysDecoded.holds.single().owner.assert().isEqualTo(ORDER_REF)
        sysDecoded.holds.single().expiresAt.assert().isEqualTo(FIXED_TIME + 30_000L)
    }

    private suspend fun verifyCheckpoints(
        release: String,
        checkpoints: MongoCheckpointStore,
        expected: ExpectedMongoSample,
    ) {
        expected.checkpoints.forEach { cp ->
            checkpoints.loadCheckpoint(CHECKPOINT_GROUP, cp.subscription, cp.partition).assert()
                .describedAs("$release checkpoint ${cp.subscription}@${cp.partition}").isEqualTo(cp)
        }
        checkpoints.list(CHECKPOINT_GROUP).assert()
            .describedAs("$release checkpoint list").containsExactlyInAnyOrder(*expected.checkpoints.toTypedArray())
    }

    private suspend fun verifyLedger(release: String, ledger: MongoFailureLedger, expected: ExpectedMongoSample) {
        ledger.parked(SUBSCRIPTION_ID, ORDER_REF).assert()
            .describedAs("$release active parked").isEqualTo(expected.parkedActive)
        ledger.parked(SUBSCRIPTION_ID, DELETED_REF).assert()
            .describedAs("$release skip-only parked").isEqualTo(expected.parkedSkipOnly)
        ledger.parked(SUBSCRIPTION_ID, MINIMAL_REF).assert()
            .describedAs("$release unknown-recoverable parked").isEqualTo(expected.parkedUnknown)
        ledger.due(SUBSCRIPTION_ID, setOf(ORDER_PARTITION), now = FIXED_TIME + 60_000L, limit = 10).assert()
            .containsExactly(expected.parkedActive)
        ledger.list(SUBSCRIPTION_ID, tenantId = "t1", limit = 10).assert()
            .containsExactlyInAnyOrder(expected.parkedActive, expected.parkedSkipOnly, expected.parkedUnknown)
    }

    private suspend fun verifyPostReadWrites(
        release: String,
        dbName: String,
        log: MongoEventLog,
        expected: ExpectedMongoSample,
    ) {
        // F7: frontier and tail read gap_to=256 (closed) and gap=unknown (257) directly without sealing anything.
        val afterPlaceholders = expected.orderStreams.last().copyWith(
            version = 3,
            commandId = "cmd-after-gap",
            requestId = "req-after-gap",
        )
        val committed = log.append(afterPlaceholders) as AppendOutcome.Committed
        committed.position.sequence.assert().isEqualTo(258L)
        log.frontier(ORDER_PARTITION).assert()
            .describedAs("$release frontier stepped directly over gap_to=256 and unknown=257")
            .isEqualTo(committed.position.sequence)
        val next = withTimeout(5.seconds) { log.tail(ORDER_PARTITION, after = 2L).first() }
        next.position.assert().isEqualTo(committed.position)
        next.stream.version.assert().isEqualTo(3)
        val database = MongoLogFixture.client.getDatabase(dbName)
        val sealedOnOrder = database.getCollection(MongoNames.of(MongoEventLog.PREFIX, CONTEXT, AGGREGATE))
            .countDocuments(
                Filters.and(
                    Filters.eq(MongoEventLog.PARTITION, ORDER_PARTITION),
                    Filters.eq(MongoEventLog.GAP, MongoEventLog.GAP_SEALED),
                ),
            )
        sealedOnOrder.assert().describedAs("$release ORDER_PARTITION must not be sealed when gap_to is read")
            .isEqualTo(0L)

        val voidedAttempt = expected.orderStreams.last().copyWith(
            version = 4,
            commandId = "cmd-void-retry",
            requestId = VOID_REQUEST_ID,
        )
        log.append(voidedAttempt).assert().describedAs("$release void refusal").isEqualTo(AppendOutcome.Voided)

        // F2: open foreign counter block on OPEN_BLOCK_PARTITION (1..256) is read, sealed, and removed from blocks.
        val openV2 = expected.openBlockStream.copyWith(
            version = 2,
            commandId = "cmd-open-2",
            requestId = "req-open-2",
        )
        val openCommitted = log.append(openV2) as AppendOutcome.Committed
        openCommitted.position.sequence.assert().isEqualTo(257L)
        val openDelivered = withTimeout(10.seconds) { log.tail(OPEN_BLOCK_PARTITION, after = 1L).first() }
        openDelivered.position.assert().isEqualTo(openCommitted.position)
        openDelivered.stream.version.assert().isEqualTo(2)
        val counterDoc = database.getCollection(MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, CONTEXT))
            .find(Filters.eq("_id", OPEN_BLOCK_PARTITION))
            .first()!!
        val remainingForeign = counterDoc.getList("blocks", Document::class.java).orEmpty()
            .filter { it.getString("node") == "node-1" }
        remainingForeign.assert().describedAs("$release frozen foreign block must be removed after sealing")
            .isEmpty()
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
