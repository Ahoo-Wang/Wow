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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.ledger.PostgresFailureLedgerTables
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.StorageNames
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import javax.sql.DataSource

/**
 * #8641: every store-owned PostgreSQL index and constraint name derived from a table joins with `__` (including every
 * table's explicit `<table>__pkey` primary key), keeps `__<suffix>` whole when the base is cut and hashed, and
 * `PostgresSchema.exists` / `PostgresFormat` / `ensureRecord` refuse a name already held by a non-table relation
 * before any format or registry row is written.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDerivedNamesTest {
    private val dataSource = PostgresFixture.dataSource

    @ParameterizedTest(name = "{0}")
    @MethodSource("derivedNamePairs")
    fun `derived names never collide with another aggregate or context table in either creation order`(
        @Suppress("UNUSED_PARAMETER") label: String,
        check: () -> Unit,
    ) {
        check()
    }

    @Test
    fun `long bases keep every double-underscore suffix whole within 63 bytes in PostgreSQL`(): Unit = runBlocking {
        PostgresFixture.isolated("long_derived").use { pool ->
            val longContext = "ctx_" + "c".repeat(42)
            val longAggregate = "agg_" + "a".repeat(42)
            val ref = AggregateType(longContext, longAggregate).ref("t", "id-1")

            assertLongLogNames(pool, longContext, longAggregate, ref)
            assertLongTimerAndSnapshotNames(pool, longContext, longAggregate, ref)
            assertLongReservationAndLedgerNames(pool, longContext, longAggregate, ref)
        }
    }

    private suspend fun assertLongLogNames(
        pool: DataSource,
        longContext: String,
        longAggregate: String,
        ref: AggregateRef,
    ) {
        val log = PostgresEventLog(pool, longContext, PARTITIONS).also { it.createSchema() }
        val logTables = PostgresEventLogTables(longContext)
        val logTable = logTables.aggregate(longAggregate)
        assertDerivedSuffix(logTables.partitionsPrimaryKey, "__pkey")
        assertDerivedSuffix(logTable.primaryKey, "__pkey")
        assertDerivedSuffix(logTable.versionKey, "__version_key")
        assertDerivedSuffix(logTable.requestKey, "__request_key")
        assertDerivedSuffix(logTable.shape, "__shape")

        log.append(stream(ref, "r-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        PostgresEventLog(pool, longContext, PARTITIONS, options = PostgresEventLogOptions(ddl = Ddl.VALIDATE))
            .also { it.createSchema() }
            .createTable(longAggregate)
        constraintsOf(pool, logTables.partitionsBase).assert().contains(logTables.partitionsPrimaryKey)
        constraintsOf(pool, logTable.base).assert().contains(
            logTable.primaryKey,
            logTable.versionKey,
            logTable.requestKey,
            logTable.shape,
        )
    }

    private suspend fun assertLongTimerAndSnapshotNames(
        pool: DataSource,
        longContext: String,
        longAggregate: String,
        ref: AggregateRef,
    ) {
        val timers = PostgresTimerStore(pool, longContext).also { it.createSchema() }
        val timerTable = PostgresTimerTables(longContext).aggregate(longAggregate)
        timers.put(timer(ref, "k-1")).assert().isTrue()
        PostgresTimerStore(pool, longContext, ddl = Ddl.VALIDATE).createSchema()
        constraintsOf(pool, timerTable.base).assert().contains(timerTable.primaryKey)
        indexesOf(pool, timerTable.base).assert().contains(timerTable.due, timerTable.parked)
        assertDerivedSuffix(timerTable.primaryKey, "__pkey")
        assertDerivedSuffix(timerTable.due, "__due")
        assertDerivedSuffix(timerTable.parked, "__parked")

        val snapshots = PostgresSnapshotStore(pool, longContext)
        val snapshotTables = PostgresSnapshotTables(longContext, longAggregate)
        snapshots.save(snapshot(ref)).written.assert().isTrue()
        PostgresSnapshotStore(pool, longContext, ddl = Ddl.VALIDATE).createTable(longAggregate)
        constraintsOf(pool, snapshotTables.base).assert().contains(snapshotTables.primaryKey)
        indexesOf(pool, snapshotTables.base).assert().contains(snapshotTables.ownerIndex, snapshotTables.spaceIndex)
        assertDerivedSuffix(snapshotTables.primaryKey, "__pkey")
        assertDerivedSuffix(snapshotTables.ownerIndex, "__owner_ix")
        assertDerivedSuffix(snapshotTables.spaceIndex, "__space_ix")
    }

    private suspend fun assertLongReservationAndLedgerNames(
        pool: DataSource,
        longContext: String,
        longAggregate: String,
        ref: AggregateRef,
    ) {
        val reservations = PostgresReservationStore(pool)
        val reservationTables = PostgresReservationTables(longContext, longAggregate)
        val scope = ReservationScope.of(ref.type, "t", "ns")
        reservations.replace(scope, scope.digestOf("k-1"), null, "row").assert().isTrue()
        PostgresReservationStore(pool, ddl = Ddl.VALIDATE).read(scope, scope.digestOf("k-1")).assert().isEqualTo("row")
        constraintsOf(pool, reservationTables.name).assert().contains(reservationTables.primaryKey)
        assertDerivedSuffix(reservationTables.primaryKey, "__pkey")

        val longLedgerName = "wow_ledger_" + "l".repeat(PostgresIdentifiers.MAX_LENGTH - "wow_ledger_".length)
        val ledgerTables = PostgresFailureLedgerTables(longLedgerName)
        PostgresFailureLedger(pool, longLedgerName).createSchema()
        PostgresFailureLedger(pool, longLedgerName, ddl = Ddl.VALIDATE).createSchema()
        constraintsOf(pool, longLedgerName).assert().contains(ledgerTables.primaryKey)
        indexesOf(pool, longLedgerName).assert().contains(ledgerTables.dueIndex, ledgerTables.tenantIndex)
        assertDerivedSuffix(ledgerTables.primaryKey, "__pkey")
        assertDerivedSuffix(ledgerTables.dueIndex, "__due")
        assertDerivedSuffix(ledgerTables.tenantIndex, "__tenant")
    }

    private fun assertDerivedSuffix(name: String, suffix: String) {
        name.assert().endsWith(suffix)
        name.length.assert().isLessThanOrEqualTo(PostgresIdentifiers.MAX_LENGTH)
    }

    @Test
    fun `derived constraint or index hash collisions refuse the second table and keep the first intact`(): Unit =
        runBlocking {
            PostgresFixture.isolated("derived_hash_clash").use { pool ->
                val context = "shop"
                // Distinct shortened log tables whose derived pkey/version_key/request_key share one 32-bit hash.
                val firstLogAgg = "a".repeat(50) + "61471"
                val secondLogAgg = "a".repeat(50) + "65191"
                val logTables = PostgresEventLogTables(context)
                val firstLogTable = logTables.aggregate(firstLogAgg)
                val secondLogTable = logTables.aggregate(secondLogAgg)
                firstLogTable.base.assert().isNotEqualTo(secondLogTable.base)
                firstLogTable.primaryKey.assert().isEqualTo(secondLogTable.primaryKey)

                val log = PostgresEventLog(pool, context, PARTITIONS).also { it.createSchema() }
                val firstLogRef = AggregateType(context, firstLogAgg).ref("t", "id-1")
                log.append(stream(firstLogRef, "req-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                assertThrows<Exception> { log.createTable(secondLogAgg) }
                log.read(firstLogRef).toList().single().ref.assert().isEqualTo(firstLogRef)

                // Distinct unshortened snapshot tables and primary keys whose shortened __owner_ix collides.
                val firstSnapAgg = "a".repeat(24) + "0000058627"
                val secondSnapAgg = "a".repeat(24) + "0000075421"
                val firstSnapTable = PostgresSnapshotTables(context, firstSnapAgg)
                val secondSnapTable = PostgresSnapshotTables(context, secondSnapAgg)
                firstSnapTable.base.assert().isNotEqualTo(secondSnapTable.base)
                firstSnapTable.primaryKey.assert().isNotEqualTo(secondSnapTable.primaryKey)
                firstSnapTable.ownerIndex.assert().isEqualTo(secondSnapTable.ownerIndex)

                val snapshots = PostgresSnapshotStore(pool, context)
                val firstSnapRef = AggregateType(context, firstSnapAgg).ref("t", "s-1")
                snapshots.save(snapshot(firstSnapRef)).written.assert().isTrue()
                assertThrows<IllegalStateException> { snapshots.createTable(secondSnapAgg) }
                    .message.assert().contains(secondSnapTable.ownerIndex)
                checkNotNull(snapshots.load(firstSnapRef)).ref.assert().isEqualTo(firstSnapRef)
            }
        }

    @Test
    fun `a table name held by a non-table relation is refused before writing any format or registry row`(): Unit =
        runBlocking {
            val nonTables: List<Triple<String, String, (DataSource, String) -> Unit>> = listOf(
                Triple("index", "an index") { pool, name ->
                    execute(pool, "CREATE TABLE IF NOT EXISTS holder_for_idx (id integer)")
                    execute(pool, "CREATE INDEX \"$name\" ON holder_for_idx (id)")
                },
                Triple("view", "a view") { pool, name ->
                    execute(pool, "CREATE VIEW \"$name\" AS SELECT 1 AS id")
                },
                Triple("sequence", "a sequence") { pool, name ->
                    execute(pool, "CREATE SEQUENCE \"$name\"")
                },
            )
            nonTables.forEach { (kindTag, expectedLabel, createNonTable) ->
                PostgresFixture.isolated("nontable_$kindTag").use { pool ->
                    assertNonTableRefused(pool, "c_$kindTag", expectedLabel, createNonTable)
                }
            }
        }

    private suspend fun assertNonTableRefused(
        pool: DataSource,
        context: String,
        expectedLabel: String,
        createNonTable: (DataSource, String) -> Unit,
    ) {
        val cartRef = AggregateType(context, "cart").ref("t", "c-1")
        val orderRef = AggregateType(context, "order").ref("t", "o-1")

        // 1. Log table held by a non-table: AUTO, VALIDATE, and NONE all refuse without writing format or registry.
        val logSetup = PostgresEventLog(pool, context, PARTITIONS).also { it.createSchema() }
        val logBase = PostgresEventLogTables(context).aggregate("order").base
        createNonTable(pool, logBase)
        listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val options = PostgresEventLogOptions(ddl = ddl)
            val log = PostgresEventLog(pool, context, PARTITIONS, options = options)
            assertThrows<IllegalStateException> { log.createTable("order") }
                .message.assert().contains(logBase, expectedLabel, "not a table")
            formatRecorded(pool, logBase).assert().isFalse()
            registryEntries(pool, PostgresEventLogTables.REGISTRY, context).assert().doesNotContain("order")
        }
        logSetup.append(stream(cartRef, "r-cart")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val partition = Partitioner.partitionOf(cartRef, PARTITIONS)
        withTimeout(TAIL_TIMEOUT_MS) { logSetup.tail(partition).first() }.stream.ref.assert().isEqualTo(cartRef)

        // 2. Timer table held by a non-table: AUTO, VALIDATE, and NONE all refuse without writing format or registry.
        val timerSetup = PostgresTimerStore(pool, context).also { it.createSchema() }
        val timerBase = PostgresTimerTables(context).aggregate("order").base
        createNonTable(pool, timerBase)
        listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val timers = PostgresTimerStore(pool, context, ddl = ddl)
            assertThrows<IllegalStateException> { runBlocking { timers.find(orderRef, "k") } }
                .message.assert().contains(timerBase, expectedLabel, "not a table")
            formatRecorded(pool, timerBase).assert().isFalse()
            registryEntries(pool, PostgresTimerTables.REGISTRY, context).assert().doesNotContain("order")
        }
        timerSetup.put(timer(cartRef, "k-cart")).assert().isTrue()
        timerSetup.due(setOf(Partitioner.partitionOf(cartRef, PARTITIONS)), Long.MAX_VALUE, 10)
            .map { it.owner }.assert().containsExactly(cartRef)

        // 3. Snapshot table held by a non-table: AUTO and VALIDATE refuse without writing wow_format.
        val snapshotBase = PostgresSnapshotTables(context, "order").base
        createNonTable(pool, snapshotBase)
        listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            val snapshots = PostgresSnapshotStore(pool, context, ddl = ddl)
            assertThrows<IllegalStateException> { snapshots.createTable("order") }
                .message.assert().contains(snapshotBase, expectedLabel, "not a table")
            formatRecorded(pool, snapshotBase).assert().isFalse()
        }
    }

    @Test
    fun `a derived index name held by a table is refused under auto and validate without leaving stray records`() {
        PostgresFixture.isolated("index_held_by_table").use { pool ->
            val context = "c_ix"
            val snapshotTables = PostgresSnapshotTables(context, "order")
            execute(pool, "CREATE TABLE \"${snapshotTables.ownerIndex}\" (id integer)")

            assertThrows<IllegalStateException> {
                PostgresSnapshotStore(pool, context, ddl = Ddl.AUTO).createTable("order")
            }.message.assert().contains(snapshotTables.ownerIndex, "a table", "not an index")
            formatRecorded(pool, snapshotTables.base).assert().isFalse()

            // Create the snapshot table cleanly, then drop its owner index and occupy the index name with a table.
            execute(pool, "DROP TABLE \"${snapshotTables.ownerIndex}\"")
            PostgresSnapshotStore(pool, context, ddl = Ddl.AUTO).createTable("order")
            execute(pool, "DROP INDEX \"${snapshotTables.ownerIndex}\"")
            execute(pool, "CREATE TABLE \"${snapshotTables.ownerIndex}\" (id integer)")

            assertThrows<IllegalStateException> {
                PostgresSnapshotStore(pool, context, ddl = Ddl.VALIDATE).createTable("order")
            }.message.assert().contains(snapshotTables.ownerIndex, "a table", "not an index")
        }
    }

    @Test
    fun `every table Wow creates on PostgreSQL names its primary key and every constraint and index with __`(): Unit =
        runBlocking {
            PostgresFixture.isolated("all_tables_audit").use { pool ->
                val context = "audit"
                val type = AggregateType(context, "order")
                val ref = type.ref("t", "o-1")

                PostgresEventLog(pool, context, PARTITIONS).also {
                    it.createSchema()
                    it.createTable("order")
                }
                PostgresSnapshotStore(pool, context).createTable("order")
                PostgresTimerStore(pool, context).also { it.createSchema() }.put(timer(ref, "k"))
                val scope = ReservationScope.of(type, "t", "ns")
                PostgresReservationStore(pool).replace(scope, scope.digestOf("k"), null, "row")
                PostgresFailureLedger(pool).createSchema()
                PostgresCheckpointStore(pool).createSchema()
                PostgresLeaseStore(pool).use { it.createSchema() }
                PostgresDatabaseLife(pool).createSchema()

                val tables = tablesInCurrentSchema(pool)
                tables.assert().contains(
                    PostgresFormat.TABLE,
                    PostgresEventLogTables(context).partitionsBase,
                    PostgresEventLogTables.REGISTRY,
                    PostgresEventLogTables(context).aggregate("order").base,
                    PostgresSnapshotTables(context, "order").base,
                    PostgresSnapshotTables.TABLES,
                    PostgresTimerTables.REGISTRY,
                    PostgresTimerTables(context).aggregate("order").base,
                    PostgresReservationTables(context, "order").name,
                    PostgresFailureLedger.DEFAULT_TABLE,
                    PostgresCheckpointStore.TABLE,
                    PostgresLeaseStore.LEASES,
                    PostgresLeaseStore.MEMBERS_TABLE,
                    PostgresDatabaseLife.TABLE,
                )

                // A table named by a context is of a kind the start checks for names two aggregates would share.
                tables.filter { "__" in it }.map { it.substringBefore("__") }.toSet().assert()
                    .contains(PostgresEventLogTables.PREFIX)
                    .isSubsetOf(StorageNames.AGGREGATE_KINDS + StorageNames.CONTEXT_KINDS)

                tables.forEach { table ->
                    val pk = primaryKeyOf(pool, table)
                    pk.assert().describedAs("primary key of $table")
                        .isEqualTo(PostgresIdentifiers.limited(table, "pkey"))
                    constraintsOf(pool, table).forEach { constraint ->
                        constraint.assert().describedAs("constraint $constraint on $table").startsWith("${table}__")
                    }
                    indexesOf(pool, table).forEach { index ->
                        index.assert().describedAs("index $index on $table").startsWith("${table}__")
                    }
                }
            }
        }

    fun derivedNamePairs(): List<Arguments> = listOf(
        // Logs: __version_key, __request_key, __shape, __pkey in both orders
        logPair("log version_key: order then order_version_key", "order", "order_version_key"),
        logPair("log version_key: order_version_key then order", "order_version_key", "order"),
        logPair("log request_key: order then order_request_key", "order", "order_request_key"),
        logPair("log request_key: order_request_key then order", "order_request_key", "order"),
        logPair("log shape: order then order_shape", "order", "order_shape", voidFirst = true),
        logPair("log shape: order_shape then order", "order_shape", "order", voidFirst = true),
        logPair("log pkey: order then order_pkey", "order", "order_pkey"),
        logPair("log pkey: order_pkey then order", "order_pkey", "order"),
        // Log partition counters: context c vs c-pkey in both orders
        partitionPair("log partition pkey: c then c-pkey", "c", "c-pkey"),
        partitionPair("log partition pkey: c-pkey then c", "c-pkey", "c"),
        // Timers: __due, __parked, __pkey in both orders
        timerPair("timer due: order then order_due", "order", "order_due", park = false),
        timerPair("timer due: order_due then order", "order_due", "order", park = false),
        timerPair("timer parked: order then order_parked", "order", "order_parked", park = true),
        timerPair("timer parked: order_parked then order", "order_parked", "order", park = true),
        timerPair("timer pkey: order then order_pkey", "order", "order_pkey", park = false),
        timerPair("timer pkey: order_pkey then order", "order_pkey", "order", park = false),
        // Snapshots: __owner_ix, __space_ix, __pkey in both orders
        snapshotPair("snapshot owner_ix: order then order_owner_ix", "order", "order_owner_ix"),
        snapshotPair("snapshot owner_ix: order_owner_ix then order", "order_owner_ix", "order"),
        snapshotPair("snapshot space_ix: order then order_space_ix", "order", "order_space_ix"),
        snapshotPair("snapshot space_ix: order_space_ix then order", "order_space_ix", "order"),
        snapshotPair("snapshot pkey: order then order_pkey", "order", "order_pkey"),
        snapshotPair("snapshot pkey: order_pkey then order", "order_pkey", "order"),
        // Reservations: __pkey in both orders
        reservationPair("reservation pkey: order then order_pkey", "order", "order_pkey"),
        reservationPair("reservation pkey: order_pkey then order", "order_pkey", "order"),
        // Failure ledger: __due, __tenant, __pkey in both orders
        ledgerPair("ledger due: base then base_due", "ledger", "ledger_due"),
        ledgerPair("ledger due: base_due then base", "ledger_due", "ledger"),
        ledgerPair("ledger tenant: base then base_tenant", "ledger", "ledger_tenant"),
        ledgerPair("ledger tenant: base_tenant then base", "ledger_tenant", "ledger"),
        ledgerPair("ledger pkey: base then base_pkey", "ledger", "ledger_pkey"),
        ledgerPair("ledger pkey: base_pkey then base", "ledger_pkey", "ledger"),
    )

    private fun logPair(label: String, first: String, second: String, voidFirst: Boolean = false): Arguments =
        Arguments.of(
            label,
            {
                runBlocking {
                    val context = PostgresFixture.newContext("dn_log")
                    val log = PostgresEventLog(dataSource, context, PARTITIONS).also { it.createSchema() }
                    val firstRef = AggregateType(context, first).ref("t", "id-1")
                    val secondRef = AggregateType(context, second).ref("t", "id-2")
                    log.append(stream(firstRef, "req-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.append(stream(secondRef, "req-2")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    if (voidFirst) {
                        log.voidRequest(firstRef, "void-1", null)
                        log.voidRequest(secondRef, "void-2", null)
                    }
                    log.read(firstRef).toList().single().ref.assert().isEqualTo(firstRef)
                    log.read(secondRef).toList().single().ref.assert().isEqualTo(secondRef)
                    val validating = PostgresEventLog(
                        dataSource,
                        context,
                        PARTITIONS,
                        options = PostgresEventLogOptions(ddl = Ddl.VALIDATE),
                    )
                    validating.accessWalks.serve(mapOf(firstRef.type to "s", secondRef.type to "s"))
                    validating.createSchema()
                    val firstPart = Partitioner.partitionOf(firstRef, PARTITIONS)
                    val secondPart = Partitioner.partitionOf(secondRef, PARTITIONS)
                    withTimeout(TAIL_TIMEOUT_MS) { log.tail(firstPart).first { it.stream.ref == firstRef } }
                        .stream.ref.assert().isEqualTo(firstRef)
                    withTimeout(TAIL_TIMEOUT_MS) { log.tail(secondPart).first { it.stream.ref == secondRef } }
                        .stream.ref.assert().isEqualTo(secondRef)
                }
            },
        )

    private fun partitionPair(label: String, firstContext: String, secondContext: String): Arguments = Arguments.of(
        label,
        {
            runBlocking {
                PostgresFixture.isolated("dn_part").use { pool ->
                    val firstLog = PostgresEventLog(pool, firstContext, PARTITIONS).also { it.createSchema() }
                    val secondLog = PostgresEventLog(pool, secondContext, PARTITIONS).also { it.createSchema() }
                    val firstRef = AggregateType(firstContext, "order").ref("t", "id-1")
                    val secondRef = AggregateType(secondContext, "order").ref("t", "id-2")
                    val firstOutcome = firstLog.append(stream(firstRef, "req-1"))
                    val secondOutcome = secondLog.append(stream(secondRef, "req-2"))
                    firstOutcome.assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    secondOutcome.assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    val validate = PostgresEventLogOptions(ddl = Ddl.VALIDATE)
                    PostgresEventLog(pool, firstContext, PARTITIONS, options = validate).createSchema()
                    PostgresEventLog(pool, secondContext, PARTITIONS, options = validate).createSchema()
                }
            }
        },
    )

    private fun timerPair(label: String, first: String, second: String, park: Boolean): Arguments = Arguments.of(
        label,
        {
            runBlocking {
                val context = PostgresFixture.newContext("dn_timer")
                val timers = PostgresTimerStore(dataSource, context).also { it.createSchema() }
                val firstRef = AggregateType(context, first).ref("t", "id-1")
                val secondRef = AggregateType(context, second).ref("t", "id-2")
                timers.put(timer(firstRef, "k-1")).assert().isTrue()
                timers.put(timer(secondRef, "k-2")).assert().isTrue()
                if (park) {
                    val loadedFirst = checkNotNull(timers.find(firstRef, "k-1"))
                    val loadedSecond = checkNotNull(timers.find(secondRef, "k-2"))
                    timers.settle(
                        listOf(
                            TimerChange(loadedFirst, loadedFirst.copyWith(status = TimerStatus.PARKED)),
                            TimerChange(loadedSecond, loadedSecond.copyWith(status = TimerStatus.PARKED)),
                        ),
                    ).assert().containsExactly(true, true)
                    timers.parked(firstRef).map { it.owner }.assert().containsExactly(firstRef)
                    timers.parked(secondRef).map { it.owner }.assert().containsExactly(secondRef)
                } else {
                    val partitions = setOf(
                        Partitioner.partitionOf(firstRef, PARTITIONS),
                        Partitioner.partitionOf(secondRef, PARTITIONS),
                    )
                    timers.due(partitions, Long.MAX_VALUE, 10).map { it.owner }
                        .assert().containsExactlyInAnyOrder(firstRef, secondRef)
                }
                PostgresTimerStore(dataSource, context, ddl = Ddl.VALIDATE).createSchema()
            }
        },
    )

    private fun snapshotPair(label: String, first: String, second: String): Arguments = Arguments.of(
        label,
        {
            runBlocking {
                val context = PostgresFixture.newContext("dn_snap")
                val store = PostgresSnapshotStore(dataSource, context)
                val firstRef = AggregateType(context, first).ref("t", "id-1")
                val secondRef = AggregateType(context, second).ref("t", "id-2")
                store.save(snapshot(firstRef)).written.assert().isTrue()
                store.save(snapshot(secondRef)).written.assert().isTrue()
                checkNotNull(store.load(firstRef)).ref.assert().isEqualTo(firstRef)
                checkNotNull(store.load(secondRef)).ref.assert().isEqualTo(secondRef)
                val validating = PostgresSnapshotStore(dataSource, context, ddl = Ddl.VALIDATE)
                validating.createTable(first)
                validating.createTable(second)
            }
        },
    )

    private fun reservationPair(label: String, first: String, second: String): Arguments = Arguments.of(
        label,
        {
            runBlocking {
                val context = PostgresFixture.newContext("dn_res")
                val store = PostgresReservationStore(dataSource)
                val firstScope = ReservationScope.of(AggregateType(context, first), "t", "ns")
                val secondScope = ReservationScope.of(AggregateType(context, second), "t", "ns")
                store.replace(firstScope, firstScope.digestOf("k-1"), null, "row-1").assert().isTrue()
                store.replace(secondScope, secondScope.digestOf("k-2"), null, "row-2").assert().isTrue()
                val validating = PostgresReservationStore(dataSource, ddl = Ddl.VALIDATE)
                validating.read(firstScope, firstScope.digestOf("k-1")).assert().isEqualTo("row-1")
                validating.read(secondScope, secondScope.digestOf("k-2")).assert().isEqualTo("row-2")
            }
        },
    )

    private fun ledgerPair(label: String, firstTable: String, secondTable: String): Arguments = Arguments.of(
        label,
        {
            runBlocking {
                PostgresFixture.isolated("dn_ledger").use { pool ->
                    val first = PostgresFailureLedger(pool, firstTable).also { it.createSchema() }
                    val second = PostgresFailureLedger(pool, secondTable).also { it.createSchema() }
                    val ref = AggregateType("shop", "order").ref("t", "id-1")
                    val sub = SubscriptionId("shop", "proj")
                    first.replace(null, ParkedAggregate.of(sub, ref, 0, 1, "boom-1", 10)).assert().isTrue()
                    second.replace(null, ParkedAggregate.of(sub, ref, 0, 1, "boom-2", 20)).assert().isTrue()
                    first.list(sub).single().reason.assert().isEqualTo("boom-1")
                    second.list(sub).single().reason.assert().isEqualTo("boom-2")
                    PostgresFailureLedger(pool, firstTable, ddl = Ddl.VALIDATE).createSchema()
                    PostgresFailureLedger(pool, secondTable, ddl = Ddl.VALIDATE).createSchema()
                }
            }
        },
    )

    private fun execute(pool: DataSource, sql: String) =
        pool.connection.use { it.createStatement().use { s -> s.execute(sql) } }

    private fun formatRecorded(pool: DataSource, structure: String): Boolean = pool.connection.use { connection ->
        if (!PostgresFormat.tableExists(connection, PostgresFormat.TABLE)) return@use false
        connection.prepareStatement("SELECT 1 FROM ${PostgresFormat.TABLE} WHERE structure = ?").use { query ->
            query.setString(1, structure)
            query.executeQuery().use { it.next() }
        }
    }

    private fun registryEntries(pool: DataSource, registry: String, context: String): List<String> =
        pool.connection.use { connection ->
            connection.prepareStatement("SELECT aggregate FROM $registry WHERE context = ?").use { query ->
                query.setString(1, context)
                query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }

    private fun tablesInCurrentSchema(pool: DataSource): List<String> = pool.connection.use { connection ->
        connection.prepareStatement(
            "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p') ORDER BY c.relname",
        ).use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun primaryKeyOf(pool: DataSource, table: String): String = pool.connection.use { connection ->
        connection.prepareStatement(
            "SELECT conname FROM pg_constraint WHERE conrelid = to_regclass(?) AND contype = 'p'",
        ).use { query ->
            query.setString(1, "\"$table\"")
            query.executeQuery().use { rows ->
                check(rows.next()) { "$table has no primary key." }
                rows.getString(1)
            }
        }
    }

    private fun constraintsOf(pool: DataSource, table: String): List<String> = pool.connection.use { connection ->
        connection.prepareStatement(
            "SELECT conname FROM pg_constraint WHERE conrelid = to_regclass(?) ORDER BY conname",
        ).use { query ->
            query.setString(1, "\"$table\"")
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun indexesOf(pool: DataSource, table: String): List<String> = pool.connection.use { connection ->
        connection.prepareStatement(
            "SELECT c.relname FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid " +
                "WHERE i.indrelid = to_regclass(?) ORDER BY c.relname",
        ).use { query ->
            query.setString(1, "\"$table\"")
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun stream(ref: AggregateRef, requestId: String) = EventStreamRecord(
        ref = ref,
        version = 1,
        commandId = "cmd-$requestId",
        requestId = requestId,
        commandType = "${ref.type}.Act",
        commitTime = 1L,
        events = listOf(EventRecord("${ref.type}.Acted", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$requestId",
    )

    private fun timer(owner: AggregateRef, key: String) = Timer(
        id = "$owner#$key@1",
        owner = owner,
        key = key,
        version = 1,
        partition = Partitioner.partitionOf(owner, PARTITIONS),
        rule = ScheduleRule.At(5),
        dueAt = 5,
        target = owner,
        commandType = "${owner.type}.Fire",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    private fun snapshot(ref: AggregateRef) = SnapshotRecord(
        ref = ref,
        version = 1,
        schemaFingerprint = "fp",
        state = "{}",
        scope = Scope.NONE,
        deleted = false,
        firstEventTime = 1L,
        lastEventTime = 1L,
        appendId = "append-1",
    )

    private companion object {
        const val PARTITIONS = 4
        const val TAIL_TIMEOUT_MS = 30_000L
    }
}
