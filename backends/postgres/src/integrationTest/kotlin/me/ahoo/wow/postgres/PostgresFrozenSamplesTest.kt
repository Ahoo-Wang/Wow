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
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.AGGREGATE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.CHECKPOINT_GROUP
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.CODEC
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.CONTEXT
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.DELETED_REF
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.DdlRecordingDataSource
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.FIXED_CLOCK
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.FIXED_TIME
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.FrozenRelease
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.LEASE_GROUP
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_MODEL
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_NO_DIGEST
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_NO_SCOPE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_PARTITION
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_REF
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.ORDER_TYPE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.OrderState
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.PARTITIONS
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.RECORDS_FILE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SCHEMA_FILE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SERVICE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.STREAM_TRANSPORT
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SUBSCRIPTION_ID
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SYSTEM_LOCK_DIGEST
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.SYSTEM_LOCK_SCOPE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.UPDATE_PROP
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.VOID_REQUEST_ID
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.currentProjectRelease
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.dumpSchemaTables
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.expectedOf
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.restoreSchema
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.versionedDirectories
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
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import javax.sql.DataSource
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * Persisted sample regression tests for PostgreSQL (#10425):
 * 1. **Writer:** writes a record of every PostgreSQL store kind through the SPI ports with fixed ids and times, checks
 *    that the current minor's `frozen/<x.Y.0>/` directory exists, compares raw tables and DDL while the version is a
 *    pre-release of that minor, and stops comparing once `x.Y.0` ships (never rewriting older or released directories).
 * 2. **Reader:** for every `frozen/<x.Y.0>/` directory, loads its DDL and raw rows (including `wow_format`) into an
 *    empty schema, runs the running version's `auto` schema step over them as at an upgrade, reads every record kind
 *    through its SPI port (plus snapshot/event queries), compares all fields, and replays the aggregate's log entries
 *    through [Kernel] to the state named in the sample.
 */
class PostgresFrozenSamplesTest {
    @Test
    fun `current minor's frozen directory exists and matches raw PostgreSQL tables while pre-release`(): Unit =
        runBlocking {
            val release = currentProjectRelease()
            val update = System.getProperty(UPDATE_PROP) == "true"
            val captured = captureCurrentSchema(release.minorDirectory)
            verifyOrUpdateReleaseDirectory(GOLDEN_DIR, release, captured, update)
        }

    @Test
    fun `every frozen release directory loads into an empty schema, upgrades under auto, reads every port and replays state`(): Unit =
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
        dir10.resolve(SCHEMA_FILE).writeText("-- released 10.0.0\n")
        dir10.resolve(RECORDS_FILE).writeText("{\"released\":true}\n")

        val changed = CapturedSample("-- changed\n", "{\"released\":false}\n")
        // Once 10.0.0 ships, neither normal runs nor -Dwow-test.snapshot.update=true touch frozen/10.0.0/.
        verifyOrUpdateReleaseDirectory(root, ga, changed, update = false)
        verifyOrUpdateReleaseDirectory(root, ga, changed, update = true)
        verifyOrUpdateReleaseDirectory(root, patch, changed, update = true)
        dir10.resolve(SCHEMA_FILE).readText().assert().isEqualTo("-- released 10.0.0\n")
        dir10.resolve(RECORDS_FILE).readText().assert().isEqualTo("{\"released\":true}\n")

        // Updating 10.1.0-alpha.1 rewrites ONLY frozen/10.1.0/ and leaves frozen/10.0.0/ untouched.
        verifyOrUpdateReleaseDirectory(root, nextAlpha, changed, update = true)
        root.resolve("10.1.0/$SCHEMA_FILE").readText().assert().isEqualTo("-- changed\n")
        root.resolve("10.1.0/$RECORDS_FILE").readText().assert().isEqualTo("{\"released\":false}\n")
        dir10.resolve(RECORDS_FILE).readText().assert().isEqualTo("{\"released\":true}\n")
    }

    private data class CapturedSample(val schemaSql: String, val recordsJson: String)

    private suspend fun captureCurrentSchema(release: String): CapturedSample =
        withIsolatedSchema("frozen_write") { raw ->
            val recorded = DdlRecordingDataSource(raw)
            writeAllStores(recorded, release)
            val schemaSql = recorded.recorded().joinToString("\n\n") { "$it;" } + "\n"
            val recordsJson = raw.connection.use { connection ->
                val dumped = dumpSchemaTables(connection)
                WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(dumped) + "\n"
            }
            CapturedSample(schemaSql, recordsJson)
        }

    private suspend fun writeAllStores(dataSource: DataSource, release: String) {
        val expected = expectedOf(release)

        // 1. Event log (counters, registry, streams v1 + v2 with transport, void placeholder, access walk).
        val log = PostgresEventLog(dataSource, CONTEXT, PARTITIONS).also {
            it.createSchema()
            it.createTable(AGGREGATE)
        }
        expected.streams.forEach { stream ->
            (log.append(stream, STREAM_TRANSPORT) is AppendOutcome.Committed).assert().isTrue()
        }
        log.voidRequest(ORDER_REF, VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)
        log.accessWalks.replace(ORDER_TYPE, null, expected.accessWalk).assert().isTrue()

        // 2. Snapshots (active + stale mark, deleted) & snapshot table registry.
        val snapshots = PostgresSnapshotStore(dataSource, CONTEXT).also {
            it.createSchema()
            it.createTable(AGGREGATE)
        }
        snapshots.save(expected.activeSnapshot).written.assert().isTrue()
        snapshots.markStale(ORDER_REF).assert().isTrue()
        snapshots.save(expected.deletedSnapshot).written.assert().isTrue()
        snapshots.rebuilds.replace(ORDER_TYPE, null, expected.snapshotTable).assert().isTrue()

        // 3. Timers (registry + pending with attempts/outcome/causation + parked).
        val timers = PostgresTimerStore(dataSource, CONTEXT).also { it.createSchema() }
        writeTimer(timers, expected.pendingTimer)
        writeTimer(timers, expected.parkedTimer)

        // 4. Reservations (tenant confirmed + system held).
        val reservations = PostgresReservationStore(dataSource).also { it.createSchema() }
        reservations.replace(ORDER_NO_SCOPE, ORDER_NO_DIGEST, null, expected.tenantReservation).assert().isTrue()
        reservations.replace(SYSTEM_LOCK_SCOPE, SYSTEM_LOCK_DIGEST, null, expected.systemReservation).assert().isTrue()

        // 5. Checkpoints (with leaderEpoch and without leaderEpoch).
        val checkpoints = PostgresCheckpointStore(dataSource).also { it.createSchema() }
        checkpoints.saveAll(CHECKPOINT_GROUP, expected.checkpoints)

        // 6. Leases & lease members (fixed clock and fixed wowVersion).
        PostgresLeaseStore(dataSource, clock = FIXED_CLOCK, wowVersion = "10.0.0").use { leases ->
            leases.createSchema()
            leases.acquire(LEASE_GROUP, ORDER_PARTITION, "node-1", 15.seconds).assert().isNotNull()
            leases.heartbeat(SERVICE, "node-1", "10.0.0.1:9090", 15.seconds, setOf(LEASE_GROUP.name), "")
        }

        // 7. Failure ledger (active retryable + skip-only permanent).
        val ledger = PostgresFailureLedger(dataSource, service = SERVICE).also { it.createSchema() }
        ledger.replace(null, expected.parkedActive).assert().isTrue()
        ledger.replace(null, expected.parkedSkipOnly).assert().isTrue()

        // 8. Database life (UNLOGGED crash-life table).
        val life = PostgresDatabaseLife(dataSource).also { it.createSchema() }
        life.life().isNotBlank().assert().isTrue()
    }

    private suspend fun writeTimer(store: PostgresTimerStore, target: me.ahoo.wow.spi.timer.Timer) {
        val initial = target.copyWith(status = TimerStatus.PENDING, attempts = 0, outcome = null)
        store.put(initial).assert().isTrue()
        val loaded = checkNotNull(store.find(target.owner, target.key))
        store.settle(listOf(TimerChange(loaded, target))).assert().containsExactly(true)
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

            // Run the running version's auto schema step over the loaded schema + wow_format + rows, as at an upgrade.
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
            verifySnapshots(release, dataSource, snapshots, expected)
            verifyTimers(release, timers, expected)
            verifyReservations(release, reservations, expected)
            verifyCheckpoints(release, checkpoints, expected)
            PostgresLeaseStore(dataSource, clock = FIXED_CLOCK, ddl = Ddl.AUTO, wowVersion = "10.0.0").use { leases ->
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

    private suspend fun verifyPostReadWrites(
        release: String,
        log: PostgresEventLog,
        expected: PostgresFrozenSamplesFixture.ExpectedPostgresSample,
    ) {
        // Frozen void placeholder refuses a later append carrying the voided request id.
        val voidedAttempt = expected.streams.last().copyWith(
            version = 3,
            commandId = "cmd-void-retry",
            requestId = VOID_REQUEST_ID,
        )
        log.append(voidedAttempt).assert().describedAs("$release void refusal").isEqualTo(AppendOutcome.Voided)
    }

    private suspend fun verifyLogAndReplay(
        release: String,
        log: PostgresEventLog,
        expected: PostgresFrozenSamplesFixture.ExpectedPostgresSample,
        sampleState: OrderState,
    ) {
        val readStreams = log.read(ORDER_REF).toList()
        assertStreamsEqual("$release log.read", readStreams, expected.streams)
        val found = log.findByRequestId(ORDER_TYPE, "t1", "req-1") as me.ahoo.wow.spi.log.EventStreamRecord
        assertStreamEquals("$release findByRequestId", found, expected.streams.first())
        log.findByRequestId(ORDER_TYPE, "t1", VOID_REQUEST_ID).assert().isEqualTo(RequestLookup.Voided)
        log.head(ORDER_PARTITION).assert().isEqualTo(2L)
        log.frontier(ORDER_PARTITION).assert().isEqualTo(2L)

        val entries = log.readEntries(ORDER_REF).toList()
        assertStreamsEqual("$release readEntries streams", entries.map { it.stream }, expected.streams)
        entries.map { it.position.sequence }.assert().containsExactly(1L, 2L)
        entries.forEach { entry ->
            entry.transport.assert().isNotNull()
            entry.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue()
        }

        val tailed = log.tail(ORDER_PARTITION, after = 0L).take(2).toList()
        assertStreamsEqual("$release tail streams", tailed.map { it.stream }, expected.streams)
        tailed.forEach { it.transport!!.contentEquals(STREAM_TRANSPORT).assert().isTrue() }

        log.accessWalks.holds(ORDER_TYPE).assert().isTrue()
        log.accessWalks.walk(ORDER_TYPE).assert().describedAs("$release accessWalk").isEqualTo(expected.accessWalk)
        log.accessWalks.aggregates(ORDER_TYPE, after = null, limit = 10).refs.assert().containsExactly(ORDER_REF)

        val replayed = checkNotNull(Kernel(log, CODEC).stateAt(ORDER_MODEL, ORDER_REF, version = 2))
        replayed.version.assert().isEqualTo(2)
        replayed.state.assert().describedAs("$release replayed state").isEqualTo(expected.expectedState)
        replayed.state.assert().describedAs("$release sample named state").isEqualTo(sampleState)
    }

    private suspend fun verifySnapshots(
        release: String,
        dataSource: DataSource,
        snapshots: PostgresSnapshotStore,
        expected: PostgresFrozenSamplesFixture.ExpectedPostgresSample,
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
        snapshots.rebuilds.table(ORDER_TYPE).assert()
            .describedAs("$release snapshot table").isEqualTo(expected.snapshotTable)
        val pending = snapshots.rebuilds.pending(ORDER_TYPE, epoch = expected.snapshotTable.epoch, limit = 10)
        pending.map { it.ref }.assert().containsExactly(ORDER_REF)
        pending.single().tag.staleVersion.assert().isEqualTo(expected.activeSnapshot.version)

        val snapBinding = checkNotNull(PostgresSnapshotQueryStorage(dataSource, CONTEXT).binding(ORDER_TYPE))
        val snapSchema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(ORDER_TYPE, QueryModel.SNAPSHOT),
            emptyList(),
            snapBinding.storage,
        ).schema()
        val queried = snapBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(ORDER_REF.id))),
                snapSchema,
            ),
        ).toList().single()
        queried.path("state").path("item").asString().assert().isEqualTo("Widget")
        queried.path("operator").path("actedElsewhere").booleanValue().assert().isTrue()

        val eventBinding = checkNotNull(PostgresEventQueryStorage(dataSource, CONTEXT).binding(ORDER_TYPE))
        val eventSchema = DefaultQueryModelSchemaProvider(
            QuerySchemaContext(ORDER_TYPE, QueryModel.EVENTS),
            emptyList(),
            eventBinding.storage,
        ).schema()
        val queriedEvents = eventBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(ORDER_REF.id))),
                eventSchema,
            ),
        ).toList()
        queriedEvents.size.assert().isEqualTo(2)
    }

    private suspend fun verifyTimers(
        release: String,
        timers: PostgresTimerStore,
        expected: PostgresFrozenSamplesFixture.ExpectedPostgresSample,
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
        reservations: PostgresReservationStore,
        expected: PostgresFrozenSamplesFixture.ExpectedPostgresSample,
    ) {
        reservations.read(ORDER_NO_SCOPE, ORDER_NO_DIGEST).assert()
            .describedAs("$release tenant reservation").isEqualTo(expected.tenantReservation)
        reservations.read(SYSTEM_LOCK_SCOPE, SYSTEM_LOCK_DIGEST).assert()
            .describedAs("$release system reservation").isEqualTo(expected.systemReservation)
    }

    private suspend fun verifyCheckpoints(
        release: String,
        checkpoints: PostgresCheckpointStore,
        expected: PostgresFrozenSamplesFixture.ExpectedPostgresSample,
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
        expected: PostgresFrozenSamplesFixture.ExpectedPostgresSample,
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
        val schemaPath = dir.resolve(SCHEMA_FILE)
        val recordsPath = dir.resolve(RECORDS_FILE)
        if (update) {
            if (!release.isPreReleaseOfMinor && schemaPath.exists() && recordsPath.exists()) {
                return
            }
            check(release.isPreReleaseOfMinor) {
                "Refusing to rewrite released frozen sample directory $dir under version ${release.raw}."
            }
            dir.createDirectories()
            schemaPath.writeText(captured.schemaSql)
            recordsPath.writeText(captured.recordsJson)
            return
        }
        check(schemaPath.exists() && recordsPath.exists()) {
            "Missing frozen PostgreSQL sample directory for ${release.minorDirectory} (version ${release.raw}): " +
                "expected $schemaPath and $recordsPath. Re-run with -D$UPDATE_PROP=true to record it."
        }
        if (release.isPreReleaseOfMinor) {
            captured.schemaSql.assert()
                .describedAs("Frozen PostgreSQL schema ${release.minorDirectory}/$SCHEMA_FILE drifted")
                .isEqualTo(schemaPath.readText())
            captured.recordsJson.assert()
                .describedAs("Frozen PostgreSQL records ${release.minorDirectory}/$RECORDS_FILE drifted")
                .isEqualTo(recordsPath.readText())
        }
    }

    private fun assertStreamsEqual(
        label: String,
        actual: List<me.ahoo.wow.spi.log.EventStreamRecord>,
        expected: List<me.ahoo.wow.spi.log.EventStreamRecord>,
    ) {
        actual.size.assert().describedAs("$label size").isEqualTo(expected.size)
        actual.zip(expected).forEachIndexed { idx, (act, exp) ->
            assertStreamEquals("$label[$idx]", act, exp)
        }
    }

    private fun assertStreamEquals(
        label: String,
        actual: me.ahoo.wow.spi.log.EventStreamRecord,
        expected: me.ahoo.wow.spi.log.EventStreamRecord,
    ) {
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

    private fun assertSnapshotEquals(
        label: String,
        actual: me.ahoo.wow.spi.snapshot.SnapshotRecord,
        expected: me.ahoo.wow.spi.snapshot.SnapshotRecord,
    ) {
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
