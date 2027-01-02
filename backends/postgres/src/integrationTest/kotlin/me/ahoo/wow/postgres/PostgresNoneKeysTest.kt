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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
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
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/**
 * Under `ddl: none`, a PostgreSQL log table without its version or request unique key is refused before its first
 * append or void in a process (#10335), naming the table and missing key(s), without caching the refusal so a restored
 * key (under any name or column order) is taken without a restart; reads and startup touch no key catalog; and every
 * other PostgreSQL store refuses writes with SQLSTATE `42P10` when its unique key is dropped.
 */
class PostgresNoneKeysTest {
    private val dataSource = PostgresFixture.dataSource

    private fun execute(sql: String, on: DataSource = dataSource) =
        on.connection.use { it.createStatement().use { s -> s.execute(sql) } }

    private fun dropPrimaryKey(tableSql: String, tableBase: String, on: DataSource) {
        val pk = primaryKeyOf(tableBase, on)
        execute("""ALTER TABLE $tableSql DROP CONSTRAINT "$pk"""", on)
    }

    private fun rowCount(table: String, on: DataSource = dataSource): Long = on.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT count(*) FROM $table").use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    private fun primaryKeyOf(tableBase: String, on: DataSource = dataSource): String = on.connection.use { connection ->
        connection.prepareStatement(
            "SELECT conname FROM pg_constraint WHERE conrelid = to_regclass(?) AND contype = 'p'",
        ).use { query ->
            query.setString(1, "\"$tableBase\"")
            query.executeQuery().use { rows ->
                check(rows.next()) { "$tableBase has no primary key." }
                rows.getString(1)
            }
        }
    }

    private fun currentSchema(on: DataSource): String = on.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT current_schema()").use { rows ->
                check(rows.next())
                rows.getString(1)
            }
        }
    }

    private fun stream(type: AggregateType, id: String, version: Int = 1, requestId: String = "req-$id-$version") =
        EventStreamRecord(
            ref = type.ref("t", id),
            version = version,
            commandId = "cmd-$requestId",
            requestId = requestId,
            commandType = "$type.Act",
            commitTime = version.toLong(),
            events = listOf(EventRecord("$type.Acted", 1, "{}")),
            scope = Scope.NONE,
            appendId = "append-$requestId",
        )

    private fun idOnPartition(type: AggregateType, partition: Int, partitions: Int): String =
        (1..10_000).asSequence().map { "id-$it" }.first {
            Partitioner.partitionOf(type.ref("t", it), partitions) == partition
        }

    @Test
    fun `dropping version key under none refuses appends and passes once restored under custom name`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("nonekey")
            val order = AggregateType(ctx, "order")
            val cart = AggregateType(ctx, "cart")
            val orderTable = PostgresEventLogTables(ctx).aggregate("order")
            PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order", "cart"))
            execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.versionKey}"""")

            val counted = CountedDataSource(dataSource)
            val log = PostgresEventLog(
                counted.dataSource,
                ctx,
                PARTITIONS,
                options = PostgresEventLogOptions(ddl = Ddl.NONE),
            ).also { it.createSchema() }

            // Single append refused naming table, key name, and columns; zero rows committed.
            val single = log.append(stream(order, "o-1"))
            val cause = (single as AppendOutcome.Unwritable).cause
            cause.assert().isInstanceOf(IllegalStateException::class.java)
            cause.message.assert().contains(orderTable.base, orderTable.versionKey, VERSION_COLUMNS)
            rowCount(orderTable.log).assert().isEqualTo(0L)

            // Same-partition group append refuses keyless order and commits sibling cart.
            val p0Order = idOnPartition(order, 0, PARTITIONS)
            val p0Cart = idOnPartition(cart, 0, PARTITIONS)
            val samePartition = log.appendAll(
                listOf(Append.of(stream(order, p0Order)), Append.of(stream(cart, p0Cart))),
            )
            (samePartition[0] as AppendOutcome.Unwritable).cause.message.assert()
                .contains(orderTable.base, orderTable.versionKey, VERSION_COLUMNS)
            samePartition[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            rowCount(orderTable.log).assert().isEqualTo(0L)

            // Cross-partition group append refuses keyless order across partitions and commits cart.
            val p1Order = idOnPartition(order, 1, PARTITIONS)
            val p1Cart = idOnPartition(cart, 1, PARTITIONS)
            val crossPartition = log.appendAll(
                listOf(
                    Append.of(stream(order, p0Order, requestId = "req-x0")),
                    Append.of(stream(order, p1Order, requestId = "req-x1")),
                    Append.of(stream(cart, p1Cart, requestId = "req-c1")),
                ),
            )
            crossPartition[0].assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
            crossPartition[1].assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
            crossPartition[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            rowCount(orderTable.log).assert().isEqualTo(0L)

            // Refusal is not cached: restoring under a custom unique index name and reversed column order passes
            // on the same PostgresEventLog instance without restart.
            execute(
                """CREATE UNIQUE INDEX "${orderTable.base}_custom_ver" ON ${orderTable.log} """ +
                    "(version, aggregate_id, tenant_id)",
            )
            val restoredMark = counted.begin()
            log.append(stream(order, "o-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            counted.since(restoredMark).count { "pg_index" in it }.assert().isEqualTo(1)

            // Once verified, steady-state appends query no pg_index.
            val steadyMark = counted.begin()
            log.append(stream(order, "o-1", version = 2, requestId = "req-o1-2"))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            counted.since(steadyMark).count { "pg_index" in it }.assert().isZero()
        }

    @Test
    fun `dropping request key under none refuses append, appendAll and voidRequest, and passes once restored`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("nonekey")
            val order = AggregateType(ctx, "order")
            val cart = AggregateType(ctx, "cart")
            val orderTable = PostgresEventLogTables(ctx).aggregate("order")
            PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order", "cart"))
            execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.requestKey}"""")

            val log = PostgresEventLog(
                dataSource,
                ctx,
                PARTITIONS,
                options = PostgresEventLogOptions(ddl = Ddl.NONE),
            ).also { it.createSchema() }

            val single = log.append(stream(order, "o-1"))
            (single as AppendOutcome.Unwritable).cause.message.assert()
                .contains(orderTable.base, orderTable.requestKey, REQUEST_COLUMNS)
            rowCount(orderTable.log).assert().isEqualTo(0L)

            val grouped = log.appendAll(listOf(Append.of(stream(order, "o-1")), Append.of(stream(cart, "c-1"))))
            (grouped[0] as AppendOutcome.Unwritable).cause.message.assert()
                .contains(orderTable.base, orderTable.requestKey, REQUEST_COLUMNS)
            grouped[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)

            assertThrows<IllegalStateException> {
                log.voidRequest(order.ref("t", "o-1"), "req-void", null)
            }.message.assert().contains(orderTable.base, orderTable.requestKey, REQUEST_COLUMNS)
            rowCount(orderTable.log).assert().isEqualTo(0L)

            // Restore under a custom standalone unique index with reversed column order: passes without restart.
            execute(
                """CREATE UNIQUE INDEX "${orderTable.base}_custom_req" ON ${orderTable.log} (request_id, tenant_id)""",
            )
            log.append(stream(order, "o-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.voidRequest(order.ref("t", "o-2"), "req-void-2", null).assert().isEqualTo(RequestLookup.Voided.of(null))
        }

    @Test
    fun `partial, expression and invalid unique indexes are refused under none, and INCLUDE columns pass`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("nonekey")
            val order = AggregateType(ctx, "order")
            val orderTable = PostgresEventLogTables(ctx).aggregate("order")
            PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
            execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.versionKey}"""")
            execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.requestKey}"""")
            execute(
                """CREATE UNIQUE INDEX "${orderTable.base}_part_ver" ON ${orderTable.log} """ +
                    "(tenant_id, aggregate_id, version) WHERE version > 0",
            )
            execute(
                """CREATE UNIQUE INDEX "${orderTable.base}_expr_req" ON ${orderTable.log} """ +
                    "(tenant_id, lower(request_id))",
            )

            val log = PostgresEventLog(
                dataSource,
                ctx,
                PARTITIONS,
                options = PostgresEventLogOptions(ddl = Ddl.NONE),
            ).also { it.createSchema() }

            val bothBad = (log.append(stream(order, "o-1")) as AppendOutcome.Unwritable).cause
            bothBad.message.assert().contains(
                orderTable.base,
                orderTable.versionKey,
                VERSION_COLUMNS,
                orderTable.requestKey,
                REQUEST_COLUMNS,
            )

            // Replace version key with a valid unique index that carries an INCLUDE column.
            execute("""DROP INDEX "${orderTable.base}_part_ver"""")
            execute(
                """CREATE UNIQUE INDEX "${orderTable.base}_inc_ver" ON ${orderTable.log} """ +
                    "(tenant_id, aggregate_id, version) INCLUDE (command_id)",
            )
            // Build a genuinely invalid unique index on (tenant_id, request_id) via CONCURRENTLY against duplicates.
            execute("""DROP INDEX "${orderTable.base}_expr_req"""")
            execute(
                """
                INSERT INTO ${orderTable.log} (partition, sequence, tenant_id, request_id)
                VALUES (-1, -1, 't', 'dup-req'),
                       (-1, -2, 't', 'dup-req')
                """.trimIndent(),
            )
            assertThrows<SQLException> {
                execute(
                    """CREATE UNIQUE INDEX CONCURRENTLY "${orderTable.base}_inv_req" """ +
                        "ON ${orderTable.log} (tenant_id, request_id)",
                )
            }
            execute("""DELETE FROM ${orderTable.log}""")

            // Only the invalid request key is refused; the INCLUDE version key is accepted.
            val invalidReq = (log.append(stream(order, "o-1")) as AppendOutcome.Unwritable).cause
            invalidReq.message.assert()
                .contains(orderTable.base, orderTable.requestKey, REQUEST_COLUMNS)
                .doesNotContain(orderTable.versionKey)

            execute("""DROP INDEX "${orderTable.base}_inv_req"""")
            execute("""CREATE UNIQUE INDEX "${orderTable.base}_ok_req" ON ${orderTable.log} (tenant_id, request_id)""")
            log.append(stream(order, "o-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `reads and createSchema under none touch no pg_index on a keyless table`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("nonekey")
        val order = AggregateType(ctx, "order")
        val orderTable = PostgresEventLogTables(ctx).aggregate("order")
        val auto = PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
        auto.append(stream(order, "o-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.versionKey}"""")
        execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.requestKey}"""")

        val counted = CountedDataSource(dataSource)
        val mark = counted.begin()
        val log = PostgresEventLog(
            counted.dataSource,
            ctx,
            PARTITIONS,
            options = PostgresEventLogOptions(ddl = Ddl.NONE),
        ).also { it.createSchema() }

        log.read(order.ref("t", "o-1")).toList().assert().hasSize(1)
        log.readTail(order.ref("t", "o-1"), fromVersion = 1, earlier = 1).streams.assert().hasSize(1)
        log.findByRequestId(order, "t", "req-o-1-1").assert().isNotNull()
        log.head(0)
        counted.since(mark).count { "pg_index" in it }.assert().isZero()

        val refused = log.append(stream(order, "o-1", version = 2))
        refused.assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
    }

    @Test
    fun `a log table in a later search_path schema under none is checked once and refused when keyless`(): Unit =
        runBlocking {
            val back: HikariDataSource = PostgresFixture.isolated("noneback")
            val front: HikariDataSource = PostgresFixture.isolated("nonefront", behind = currentSchema(back))
            try {
                val ctx = PostgresFixture.newContext("nonepath")
                val order = AggregateType(ctx, "order")
                val cart = AggregateType(ctx, "cart")
                val cartTable = PostgresEventLogTables(ctx).aggregate("cart")
                PostgresEventLog(back, ctx, 1).also {
                    it.createSchema()
                    it.createTable("order")
                    it.createTable("cart")
                }
                execute("""ALTER TABLE ${cartTable.log} DROP CONSTRAINT "${cartTable.versionKey}"""", on = back)

                val counted = CountedDataSource(front)
                val log = PostgresEventLog(
                    counted.dataSource,
                    ctx,
                    1,
                    options = PostgresEventLogOptions(ddl = Ddl.NONE),
                ).also { it.createSchema() }

                val refused = (log.append(stream(cart, "c-1")) as AppendOutcome.Unwritable).cause
                refused.message.assert().contains(cartTable.base, cartTable.versionKey, VERSION_COLUMNS)

                val firstMark = counted.begin()
                log.append(stream(order, "o-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                counted.since(firstMark).count { "pg_index" in it }.assert().isEqualTo(1)

                val secondMark = counted.begin()
                log.append(stream(order, "o-1", version = 2)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                counted.since(secondMark).count { "pg_index" in it }.assert().isZero()
            } finally {
                front.close()
                back.close()
            }
        }

    @Test
    fun `a table dropped and recreated keyless after 42P01 is re-checked and refused under none`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("nonekey")
        val order = AggregateType(ctx, "order")
        val orderTable = PostgresEventLogTables(ctx).aggregate("order")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))

        val log = PostgresEventLog(
            dataSource,
            ctx,
            PARTITIONS,
            options = PostgresEventLogOptions(ddl = Ddl.NONE),
        ).also { it.createSchema() }

        // First append verifies and caches the table's keys.
        log.append(stream(order, "o-1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        // Drop the table: next append hits 42P01, calls forget (clearing keysVerified), and refuses as missing.
        execute("""DROP TABLE ${orderTable.log}""")
        val missing = (log.append(stream(order, "o-2")) as AppendOutcome.Unwritable).cause
        missing.message.assert().contains(orderTable.base, "does not exist")

        // Recreate the table without its version key: next append must re-check keys and refuse.
        orderTable.ddl().forEach { execute(it) }
        execute("""ALTER TABLE ${orderTable.log} DROP CONSTRAINT "${orderTable.versionKey}"""")
        val keyless = (log.append(stream(order, "o-2")) as AppendOutcome.Unwritable).cause
        keyless.message.assert().contains(orderTable.base, orderTable.versionKey, VERSION_COLUMNS)
        rowCount(orderTable.log).assert().isEqualTo(0L)
    }

    @Test
    fun `every other PostgreSQL store under none refuses writes when its unique key is dropped`(): Unit = runBlocking {
        val isolated: HikariDataSource = PostgresFixture.isolated("nonestores")
        try {
            val ctx = PostgresFixture.newContext("noneother")
            val type = AggregateType(ctx, "order")
            val ref = type.ref("t", "o-1")
            assertAggregateStoresRefuseKeylessWrites(isolated, ctx, type, ref)
            assertOperationalStoresRefuseKeylessWrites(isolated, ctx, ref)
        } finally {
            isolated.close()
        }
    }

    private suspend fun assertAggregateStoresRefuseKeylessWrites(
        isolated: DataSource,
        ctx: String,
        type: AggregateType,
        ref: AggregateRef,
    ) {
        val snapTables = PostgresSnapshotTables(ctx, "order")
        PostgresSnapshotStore(isolated, ctx).also {
            it.createSchema()
            it.createTable("order")
        }
        dropPrimaryKey(snapTables.snapshot, snapTables.base, isolated)
        val snapNone = PostgresSnapshotStore(isolated, ctx, ddl = Ddl.NONE).also { it.createSchema() }
        assertRefusedNoMatchingKey {
            snapNone.save(
                SnapshotRecord.of(
                    ref,
                    1,
                    "fp",
                    """{"id":"o-1"}""",
                    Scope.NONE,
                    firstEventTime = 1L,
                    lastEventTime = 1L,
                    appendId = "append-1",
                ),
            )
        }
        rowCount(snapTables.snapshot, isolated).assert().isEqualTo(0L)

        val timerTable = PostgresTimerTables(ctx).aggregate("order")
        val timerAuto = PostgresTimerStore(isolated, ctx).also { it.createSchema() }
        timerAuto.find(ref, "k")
        dropPrimaryKey(timerTable.table, timerTable.base, isolated)
        val timerNone = PostgresTimerStore(isolated, ctx, ddl = Ddl.NONE).also { it.createSchema() }
        assertRefusedNoMatchingKey {
            timerNone.put(
                Timer(
                    id = "$ref#k@1",
                    owner = ref,
                    key = "k",
                    version = 1,
                    partition = 0,
                    rule = ScheduleRule.At(5),
                    dueAt = 5,
                    target = ref,
                    commandType = "$type.Cancel",
                    body = "{}",
                    sourceRequestId = "req-1",
                    sourceAppendId = "append-1",
                ),
            )
        }
        rowCount(timerTable.table, isolated).assert().isEqualTo(0L)

        val resTables = PostgresReservationTables(ctx, "order")
        val scope = ReservationScope.of(type, "t", "email")
        val digest = scope.digestOf("a@example.com")
        PostgresReservationStore(isolated).read(scope, digest)
        dropPrimaryKey(resTables.table, resTables.name, isolated)
        val resNone = PostgresReservationStore(isolated, ddl = Ddl.NONE)
        assertRefusedNoMatchingKey { resNone.replace(scope, digest, null, "o-1") }
        rowCount(resTables.table, isolated).assert().isEqualTo(0L)
    }

    private suspend fun assertOperationalStoresRefuseKeylessWrites(
        isolated: DataSource,
        ctx: String,
        ref: AggregateRef,
    ) {
        val ledgerTable = PostgresFailureLedgerTables("wow_failure_ledger")
        PostgresFailureLedger(isolated).createSchema()
        dropPrimaryKey(ledgerTable.table, ledgerTable.name, isolated)
        val ledgerNone = PostgresFailureLedger(isolated, ddl = Ddl.NONE).also { it.createSchema() }
        assertRefusedNoMatchingKey {
            ledgerNone.replace(null, ParkedAggregate.of(SubscriptionId(ctx, "sub"), ref, 0, 1, "boom", 1L))
        }
        rowCount(ledgerTable.table, isolated).assert().isEqualTo(0L)

        PostgresCheckpointStore(isolated).createSchema()
        dropPrimaryKey(PostgresCheckpointStore.TABLE, PostgresCheckpointStore.TABLE, isolated)
        val cpNone = PostgresCheckpointStore(isolated, ddl = Ddl.NONE).also { it.createSchema() }
        assertRefusedNoMatchingKey {
            cpNone.saveAll(
                CheckpointGroup(LeaseGroup("svc", "grp")),
                listOf(Checkpoint.of("sub", 0, 1L, 1)),
            )
        }
        rowCount(PostgresCheckpointStore.TABLE, isolated).assert().isEqualTo(0L)

        PostgresLeaseStore(isolated).also {
            it.createSchema()
            it.close()
        }
        dropPrimaryKey("wow_lease", "wow_lease", isolated)
        dropPrimaryKey("wow_lease_member", "wow_lease_member", isolated)
        val leaseNone = PostgresLeaseStore(isolated, ddl = Ddl.NONE).also { it.createSchema() }
        try {
            assertRefusedNoMatchingKey { leaseNone.acquire(LeaseGroup("svc", "grp"), 0, "n-1", 10.seconds) }
            assertRefusedNoMatchingKey { leaseNone.heartbeat("svc", "n-1", "127.0.0.1:8080", 10.seconds) }
        } finally {
            leaseNone.close()
        }
        rowCount("wow_lease", isolated).assert().isEqualTo(0L)
        rowCount("wow_lease_member", isolated).assert().isEqualTo(0L)
    }

    private suspend fun assertRefusedNoMatchingKey(write: suspend () -> Any?) {
        val failure = assertThrows<Throwable> { write() }
        causesOf(failure).any { it is SQLException && it.sqlState == INVALID_COLUMN_REFERENCE }
            .assert().isTrue()
    }

    private companion object {
        const val PARTITIONS = 2
        const val INVALID_COLUMN_REFERENCE = "42P10"
        const val VERSION_COLUMNS = "tenant_id, aggregate_id, version"
        const val REQUEST_COLUMNS = "tenant_id, request_id"
    }
}
