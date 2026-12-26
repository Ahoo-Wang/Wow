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

package me.ahoo.wow.postgres

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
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
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.AGGREGATE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.CHECKPOINT_GROUP
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.CODEC
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.CONTEXT
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.DELETED_REF
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ExpectedPostgresSample
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.FIXED_CLOCK
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.FIXED_TIME
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.LEASE_GROUP
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.MINIMAL_REF
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_MANIFEST
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_MODEL
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_NO_DIGEST
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_NO_OLD_DIGEST
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_NO_SCOPE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_PARTITION
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_REF
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_TYPE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.OrderState
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.PARTITIONS
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.RECORDS_FILE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.REJECTION_REF
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.REMOVED_TYPE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SCHEMA_FILE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SERVICE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SNAPSHOT_SCHEMA_DECLARATION
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.STREAM_TRANSPORT
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SUBSCRIPTION_ID
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SYSTEM_LOCK_DIGEST
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SYSTEM_LOCK_SCOPE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.VOID_REQUEST_ID
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.expectedOf
import me.ahoo.wow.postgres.PostgresFrozenSamplesIo.DdlRecordingDataSource
import me.ahoo.wow.postgres.PostgresFrozenSamplesIo.dumpSchemaTables
import me.ahoo.wow.postgres.PostgresFrozenSamplesIo.restoreSchema
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.query.PostgresEventQueryStorage
import me.ahoo.wow.postgres.query.PostgresSnapshotQueryStorage
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerStore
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
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.tck.FrozenSamplesSupport
import me.ahoo.wow.tck.FrozenSamplesSupport.FrozenRelease
import me.ahoo.wow.tck.FrozenSamplesSupport.UPDATE_PROP
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import javax.sql.DataSource
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * Persisted sample regression tests for PostgreSQL (#10425):
 * 1. **Writer:** writes a record of every PostgreSQL store kind through the SPI ports with fixed ids and times, checks
 *    that the current minor's `frozen/<x.Y.0>/` directory exists, compares raw tables and DDL while the version is a
 *    pre-release of that minor, and stops comparing once `x.Y.0` ships (never rewriting older or released directories).
 * 2. **Reader:** for every `frozen/<x.Y.0>/` directory of the current major, loads its DDL and raw rows (including
 *    `wow_format`) into an empty schema, runs the running version's `auto` schema step over them as at an upgrade,
 *    reads every record kind through its SPI port (plus full snapshot/event access-restricted queries), compares all
 *    fields against release-pinned frozen literals, and replays the aggregate's log entries through [Kernel].
 */
class PostgresFrozenSamplesTest {
    @Test
    fun `current minor's frozen directory exists and matches raw PostgreSQL tables while pre-release`(): Unit =
        runBlocking {
            val release = FrozenSamplesSupport.currentProjectRelease()
            val update = System.getProperty(UPDATE_PROP) == "true"
            val captured = captureCurrentSchema(release.minorDirectory)
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                GOLDEN_DIR,
                release,
                mapOf(SCHEMA_FILE to captured.schemaSql, RECORDS_FILE to captured.recordsJson),
                update,
                "PostgreSQL",
            )
        }

    @Test
    fun `every frozen release directory loads into an empty schema, upgrades under auto, reads every port and replays state`(): Unit =
        runBlocking {
            val current = FrozenSamplesSupport.currentProjectRelease()
            val directories = FrozenSamplesSupport.versionedDirectories(GOLDEN_DIR, current.major)
            directories.assert().describedAs("Versioned frozen sample directories under $GOLDEN_DIR").isNotEmpty()
            directories.forEach { directory ->
                verifyFrozenDirectory(directory)
            }
        }

    @Test
    fun `DdlRecordingDataSource captures ALTER TABLE ADD COLUMN statements and restores them cleanly`(): Unit =
        runBlocking {
            withIsolatedSchema("frozen_alter_src") { src ->
                val recorded = DdlRecordingDataSource(src)
                recorded.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("CREATE TABLE IF NOT EXISTS alter_sample (id integer PRIMARY KEY, name text)")
                        stmt.execute("ALTER TABLE alter_sample ADD COLUMN IF NOT EXISTS note text")
                    }
                    conn.prepareStatement("INSERT INTO alter_sample (id, name, note) VALUES (1, 'a', 'added')").use {
                        it.executeUpdate()
                    }
                }
                val schemaSql = recorded.recorded().joinToString("\n\n") { "$it;" } + "\n"
                schemaSql.assert().contains("ALTER TABLE alter_sample ADD COLUMN IF NOT EXISTS note text")
                val dumped = src.connection.use {
                    dumpSchemaTables(it, expectedOf("10.0.0").expectedState)
                }

                withIsolatedSchema("frozen_alter_dst") { dst ->
                    dst.connection.use { conn ->
                        restoreSchema(conn, schemaSql, dumped)
                        conn.createStatement().use { stmt ->
                            stmt.executeQuery("SELECT id, name, note FROM alter_sample").use { rs ->
                                rs.next().assert().isTrue()
                                rs.getInt(1).assert().isEqualTo(1)
                                rs.getString(2).assert().isEqualTo("a")
                                rs.getString(3).assert().isEqualTo("added")
                            }
                        }
                    }
                }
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

        val nextMinor = FrozenRelease.parse("10.1.0")
        nextMinor.minorDirectory.assert().isEqualTo("10.1.0")
        nextMinor.isPreReleaseOfMinor.assert().isFalse()

        val dir10 = root.resolve("10.0.0").apply { createDirectories() }
        dir10.resolve(SCHEMA_FILE).writeText("-- released 10.0.0\n")
        dir10.resolve(RECORDS_FILE).writeText("{\"released\":true}\n")
        val changed = mapOf(SCHEMA_FILE to "-- changed\n", RECORDS_FILE to "{\"released\":false}\n")

        // Existing released 10.0.0 is never modified under GA or patch, even with update=true.
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, ga, changed, update = false, "PostgreSQL")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, ga, changed, update = true, "PostgreSQL")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, patch, changed, update = true, "PostgreSQL")
        dir10.resolve(SCHEMA_FILE).readText().assert().isEqualTo("-- released 10.0.0\n")
        dir10.resolve(RECORDS_FILE).readText().assert().isEqualTo("{\"released\":true}\n")

        // A brand-new stable minor (10.1.0 with no RC) may create a missing 10.1.0/ directory on update=true.
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, nextMinor, changed, update = true, "PostgreSQL")
        root.resolve("10.1.0/$SCHEMA_FILE").readText().assert().isEqualTo("-- changed\n")
        // Once 10.1.0/ exists, further update=true calls leave it untouched.
        val later = mapOf(SCHEMA_FILE to "-- later\n", RECORDS_FILE to "{\"later\":true}\n")
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(root, nextMinor, later, update = true, "PostgreSQL")
        root.resolve("10.1.0/$SCHEMA_FILE").readText().assert().isEqualTo("-- changed\n")

        // A patch release (10.2.1) with a missing minor directory is refused even on update=true.
        assertThrows<IllegalStateException> {
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                root,
                FrozenRelease.parse("10.2.1"),
                changed,
                update = true,
                "PostgreSQL",
            )
        }
        // Major filter keeps only directories matching the current major.
        root.resolve("9.9.0").createDirectories()
        FrozenSamplesSupport.versionedDirectories(root, major = 10).map { it.name }
            .assert().containsExactly("10.0.0", "10.1.0")
    }

    private data class CapturedSample(val schemaSql: String, val recordsJson: String)

    private suspend fun captureCurrentSchema(release: String): CapturedSample =
        withIsolatedSchema("frozen_write") { raw ->
            val recorded = DdlRecordingDataSource(raw)
            val expected = expectedOf(release)
            writeAllStores(recorded, expected)
            val schemaSql = recorded.recorded().joinToString("\n\n") { "$it;" } + "\n"
            val recordsJson = raw.connection.use { connection ->
                val dumped = dumpSchemaTables(connection, expected.expectedState)
                WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(dumped) + "\n"
            }
            CapturedSample(schemaSql, recordsJson)
        }

    private suspend fun writeAllStores(dataSource: DataSource, expected: ExpectedPostgresSample) {
        val log = PostgresEventLog(dataSource, CONTEXT, PARTITIONS).also {
            it.createSchema()
            it.createTable(AGGREGATE)
        }
        expected.orderStreams.forEach { stream ->
            (log.append(stream, STREAM_TRANSPORT) is AppendOutcome.Committed).assert().isTrue()
        }
        (log.append(expected.minimalStream) is AppendOutcome.Committed).assert().isTrue()
        (log.append(expected.rejectionStream) is AppendOutcome.Committed).assert().isTrue()
        log.voidRequest(ORDER_REF, VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)
        log.accessWalks.replace(ORDER_TYPE, null, expected.accessWalk).assert().isTrue()

        val snapshots = PostgresSnapshotStore(dataSource, CONTEXT).also {
            it.createSchema()
            it.createTable(AGGREGATE)
        }
        snapshots.save(expected.activeSnapshot).written.assert().isTrue()
        snapshots.markStale(ORDER_REF).assert().isTrue()
        snapshots.save(expected.deletedSnapshot).written.assert().isTrue()
        snapshots.save(expected.minimalSnapshot).written.assert().isTrue()
        snapshots.rebuilds.replace(ORDER_TYPE, null, expected.snapshotTable).assert().isTrue()
        snapshots.rebuilds.replace(REMOVED_TYPE, null, expected.removedSnapshotTable).assert().isTrue()

        val timers = PostgresTimerStore(dataSource, CONTEXT).also { it.createSchema() }
        writeTimer(timers, expected.pendingCronTimer)
        writeTimer(timers, expected.pendingAtTimer)
        writeTimer(timers, expected.firingTimer)
        writeTimer(timers, expected.parkedTimer)
        writeTimer(timers, expected.firedTimer)
        writeCancelledTimer(timers, expected.cancelledTimer)

        val reservations = PostgresReservationStore(dataSource).also { it.createSchema() }
        reservations.replace(ORDER_NO_SCOPE, ORDER_NO_DIGEST, null, expected.tenantReservation).assert().isTrue()
        reservations.replace(SYSTEM_LOCK_SCOPE, SYSTEM_LOCK_DIGEST, null, expected.systemReservation).assert().isTrue()

        val checkpoints = PostgresCheckpointStore(dataSource).also { it.createSchema() }
        checkpoints.saveAll(CHECKPOINT_GROUP, expected.checkpoints)

        PostgresLeaseStore(dataSource, clock = FIXED_CLOCK, wowVersion = expected.release).use { leases ->
            leases.createSchema()
            leases.acquire(LEASE_GROUP, ORDER_PARTITION, "node-1", 15.seconds).assert().isNotNull()
            leases.heartbeat(SERVICE, "node-1", "10.0.0.1:9090", 15.seconds, setOf(LEASE_GROUP.name), "")
        }

        val ledger = PostgresFailureLedger(dataSource, service = SERVICE).also { it.createSchema() }
        ledger.replace(null, expected.parkedActive).assert().isTrue()
        ledger.replace(null, expected.parkedSkipOnly).assert().isTrue()
        ledger.replace(null, expected.parkedUnknown).assert().isTrue()

        val life = PostgresDatabaseLife(dataSource).also { it.createSchema() }
        life.life().isNotBlank().assert().isTrue()
    }

    private suspend fun writeTimer(store: PostgresTimerStore, target: Timer) {
        val initial = target.copyWith(status = TimerStatus.PENDING, attempts = 0, outcome = null)
        store.put(initial).assert().isTrue()
        if (target.status != TimerStatus.PENDING || target.attempts != 0 || target.outcome != null) {
            val loaded = checkNotNull(store.find(target.owner, target.key))
            store.settle(listOf(TimerChange(loaded, target))).assert().containsExactly(true)
        }
    }

    private suspend fun writeCancelledTimer(store: PostgresTimerStore, target: Timer) {
        store.put(target.copyWith(status = TimerStatus.PENDING)).assert().isTrue()
        store.cancel(target.owner, target.key, target.version).assert().isTrue()
    }

    private suspend fun verifyFrozenDirectory(directory: Path) {
        val release = directory.name
        val expected = expectedOf(release)
        val schemaSql = directory.resolve(SCHEMA_FILE).readText()
        val records = WowJson.mapper.readTree(directory.resolve(RECORDS_FILE).readText())
        val sampleState = WowJson.mapper.treeToValue(records.get("expected_state"), OrderState::class.java)

        withIsolatedSchema("frozen_read") { dataSource ->
            dataSource.connection.use { connection ->
                restoreSchema(connection, schemaSql, records)
            }
            val log = PostgresEventLog(
                dataSource,
                CONTEXT,
                PARTITIONS,
                options = PostgresEventLogOptions(ddl = Ddl.AUTO),
            ).also {
                it.createSchema()
                it.createTable(AGGREGATE)
            }
            val snapshots = PostgresSnapshotStore(dataSource, CONTEXT, ddl = Ddl.AUTO).also {
                it.createSchema()
                it.createTable(AGGREGATE)
            }
            val timers = PostgresTimerStore(dataSource, CONTEXT, ddl = Ddl.AUTO).also { it.createSchema() }
            val reservations = PostgresReservationStore(dataSource, ddl = Ddl.AUTO).also { it.createSchema() }
            val checkpoints = PostgresCheckpointStore(dataSource, ddl = Ddl.AUTO).also { it.createSchema() }
            val ledger = PostgresFailureLedger(dataSource, service = SERVICE, ddl = Ddl.AUTO).also { it.createSchema() }
            val life = PostgresDatabaseLife(dataSource, ddl = Ddl.AUTO).also { it.createSchema() }

            verifyLogAndReplay(release, log, expected, sampleState)
            verifySnapshots(release, snapshots, expected)
            verifyQueries(release, dataSource, expected)
            verifyTimers(release, timers, expected)
            verifyReservations(release, reservations, expected)
            verifyCheckpoints(release, checkpoints, expected)
            PostgresLeaseStore(dataSource, clock = FIXED_CLOCK, ddl = Ddl.AUTO, wowVersion = release).use { leases ->
                leases.createSchema()
                leases.owners(LEASE_GROUP).assert().describedAs("$release leases").containsExactly(expected.lease)
                leases.members(SERVICE, "").assert().describedAs("$release members").containsExactly(expected.member)
            }
            verifyLedger(release, ledger, expected)
            dataSource.connection.use { connection ->
                life.isCurrent(connection, expected.databaseLife).assert()
                    .describedAs("$release database life").isTrue()
            }
            verifyPostReadWrites(release, log, expected)
        }
    }

    private suspend fun verifyLogAndReplay(
        release: String,
        log: PostgresEventLog,
        expected: ExpectedPostgresSample,
        sampleState: OrderState,
    ) {
        val readStreams = log.read(ORDER_REF).toList()
        assertStreamsEqual("$release log.read", readStreams, expected.orderStreams)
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

        val minimal = log.read(MINIMAL_REF).toList().single()
        assertStreamEquals("$release minimal stream", minimal, expected.minimalStream)
        val rejection = log.read(REJECTION_REF).toList().single()
        assertStreamEquals("$release rejection stream", rejection, expected.rejectionStream)
        rejection.rejection.assert().describedAs("$release rejection").isEqualTo(expected.expectedRejection)

        val found = log.findByRequestId(ORDER_TYPE, "t1", "req-1") as EventStreamRecord
        assertStreamEquals("$release findByRequestId", found, expected.orderStreams.first())
        log.findByRequestId(ORDER_TYPE, "t1", VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)
        log.head(ORDER_PARTITION).assert().isEqualTo(2L)
        log.frontier(ORDER_PARTITION).assert().isEqualTo(2L)

        val entries = log.readEntries(ORDER_REF).toList()
        assertStreamsEqual("$release readEntries streams", entries.map { it.stream }, expected.orderStreams)
        entries.map { it.position.sequence }.assert().containsExactly(1L, 2L)
        entries.forEach { it.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue() }

        val tailed = log.tail(ORDER_PARTITION, after = 0L).take(2).toList()
        assertStreamsEqual("$release tail streams", tailed.map { it.stream }, expected.orderStreams)
        tailed.forEach { it.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue() }

        log.accessWalks.holds(ORDER_TYPE).assert().isTrue()
        log.accessWalks.walk(ORDER_TYPE).assert().describedAs("$release accessWalk").isEqualTo(expected.accessWalk)
        log.accessWalks.aggregates(ORDER_TYPE, after = null, limit = 10).refs.assert()
            .containsExactlyInAnyOrder(ORDER_REF, MINIMAL_REF, REJECTION_REF)

        val replayed = checkNotNull(Kernel(log, CODEC).stateAt(ORDER_MODEL, ORDER_REF, version = 2))
        replayed.version.assert().isEqualTo(2)
        replayed.state.assert().describedAs("$release replayed state").isEqualTo(expected.expectedState)
        replayed.state.assert().describedAs("$release sample named state").isEqualTo(sampleState)
        replayed.schedules.assert().describedAs("$release replayed schedules")
            .isEqualTo(expected.expectedReplayedSchedules)
    }

    private suspend fun verifySnapshots(
        release: String,
        snapshots: PostgresSnapshotStore,
        expected: ExpectedPostgresSample,
    ) {
        assertSnapshotEquals(
            "$release active snapshot",
            checkNotNull(snapshots.load(ORDER_REF)),
            expected.activeSnapshot.copyWith(staleVersion = expected.activeSnapshot.version),
        )
        assertSnapshotEquals(
            "$release deleted snapshot",
            checkNotNull(snapshots.load(DELETED_REF)),
            expected.deletedSnapshot,
        )
        assertSnapshotEquals(
            "$release minimal snapshot",
            checkNotNull(snapshots.load(MINIMAL_REF)),
            expected.minimalSnapshot,
        )
        snapshots.rebuilds.table(ORDER_TYPE).assert()
            .describedAs("$release snapshot table").isEqualTo(expected.snapshotTable)
        snapshots.rebuilds.table(REMOVED_TYPE).assert()
            .describedAs("$release removed snapshot table").isEqualTo(expected.removedSnapshotTable)
        val pending = snapshots.rebuilds.pending(ORDER_TYPE, epoch = expected.snapshotTable.epoch, limit = 10)
        pending.map { it.ref }.assert().containsExactly(ORDER_REF, MINIMAL_REF)
        pending.first { it.ref == ORDER_REF }.tag.staleVersion.assert().isEqualTo(expected.activeSnapshot.version)
    }

    private suspend fun verifyQueries(
        release: String,
        dataSource: DataSource,
        expected: ExpectedPostgresSample,
    ) {
        val snapBinding = checkNotNull(PostgresSnapshotQueryStorage(dataSource, CONTEXT).binding(ORDER_TYPE))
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
        queriedSnap.assert().describedAs("$release full snapshot query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedActiveSnapshotQuery))

        val eventBinding = checkNotNull(PostgresEventQueryStorage(dataSource, CONTEXT).binding(ORDER_TYPE))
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
        queriedEvents.assert().describedAs("$release full event query records")
            .isEqualTo(expected.expectedOrderEventsQuery.map { WowJson.mapper.readTree(it) })
    }

    private suspend fun verifyTimers(
        release: String,
        timers: PostgresTimerStore,
        expected: ExpectedPostgresSample,
    ) {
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
        reservations: PostgresReservationStore,
        expected: ExpectedPostgresSample,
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
        checkpoints: PostgresCheckpointStore,
        expected: ExpectedPostgresSample,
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
        ledger: PostgresFailureLedger,
        expected: ExpectedPostgresSample,
    ) {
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
        log: PostgresEventLog,
        expected: ExpectedPostgresSample,
    ) {
        val voidedAttempt = expected.orderStreams.last().copyWith(
            version = 3,
            commandId = "cmd-void-retry",
            requestId = VOID_REQUEST_ID,
        )
        log.append(voidedAttempt).assert().describedAs("$release void refusal").isEqualTo(AppendOutcome.Voided)

        // Appending v3 continues the frozen partition counter at sequence 3 and is readable via tail and read.
        val v3 = expected.orderStreams.last().copyWith(
            version = 3,
            commandId = "cmd-3",
            requestId = "req-3",
        )
        val committed = log.append(v3) as AppendOutcome.Committed
        committed.position.sequence.assert().describedAs("$release v3 sequence").isEqualTo(3L)
        val next = withTimeout(10.seconds) { log.tail(ORDER_PARTITION, after = 2L).first() }
        next.position.sequence.assert().isEqualTo(3L)
        next.stream.version.assert().isEqualTo(3)
        log.read(ORDER_REF).toList().map { it.version }.assert().containsExactly(1, 2, 3)
    }

    private fun assertStreamsEqual(
        label: String,
        actual: List<EventStreamRecord>,
        expected: List<EventStreamRecord>,
    ) {
        actual.size.assert().describedAs("$label size").isEqualTo(expected.size)
        actual.zip(expected).forEachIndexed { idx, (act, exp) ->
            assertStreamEquals("$label[$idx]", act, exp)
        }
    }

    private fun assertStreamEquals(label: String, actual: EventStreamRecord, expected: EventStreamRecord) {
        actual.events.size.assert().describedAs("$label events size").isEqualTo(expected.events.size)
        actual.events.zip(expected.events).forEachIndexed { idx, (act, exp) ->
            act.name.assert().describedAs("$label event[$idx].name").isEqualTo(exp.name)
            act.revision.assert().describedAs("$label event[$idx].revision").isEqualTo(exp.revision)
            WowJson.mapper.readTree(act.body).assert()
                .describedAs("$label event[$idx].body")
                .isEqualTo(WowJson.mapper.readTree(exp.body))
        }
        actual.copyWith(events = expected.events).assert().describedAs(label).isEqualTo(expected)
    }

    private fun assertSnapshotEquals(label: String, actual: SnapshotRecord, expected: SnapshotRecord) {
        WowJson.mapper.readTree(actual.state).assert()
            .describedAs("$label state")
            .isEqualTo(WowJson.mapper.readTree(expected.state))
        actual.copyWith(state = expected.state).assert().describedAs(label).isEqualTo(expected)
    }

    private suspend fun <T> withIsolatedSchema(prefix: String, block: suspend (HikariDataSource) -> T): T {
        val ds = PostgresFixture.isolated(prefix)
        val schema = ds.connection.use { connection ->
            connection.createStatement().use { stmt ->
                stmt.executeQuery("SELECT current_schema()").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }
        return try {
            block(ds)
        } finally {
            ds.close()
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
            }
        }
    }

    private companion object {
        val GOLDEN_DIR: Path = Path.of("src/integrationTest/resources/frozen")
    }
}
