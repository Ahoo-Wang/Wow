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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.postgres.ledger.PostgresAwaitedReceipts
import me.ahoo.wow.postgres.ledger.PostgresFailureLedgerTables
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresOperators
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import javax.sql.DataSource
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Golden fail-on-change guard for every frozen PostgreSQL storage shape (#8631):
 * - Complete DDL statements (tables, columns, types, collations, nullability, defaults, PK/UNIQUE/CHECK constraints,
 *   and partial/secondary indexes) for every store table.
 * - Write-side raw row bindings and JSON payloads (log events/headers/access/operator/causation, `access_walk`,
 *   reservation holds, snapshot `schedules`/operators, timer `rule`/`body`/`headers`/`status`/`outcome`, the failure
 *   ledger's `awaited`).
 * - Stored wire names for enum columns (`TimerStatus`, `Recoverable`, `LedgerRequest`, `SnapshotFill`).
 * - Identifier truncation and hashing (`PostgresIdentifiers.limited`).
 *
 * Run with `-Dwow-test.snapshot.update=true` to intentionally rewrite the golden files after a deliberate format change.
 */
class PostgresFrozenShapeGuardTest {
    @Test
    fun `every PostgreSQL store DDL should match the frozen golden schema`() {
        val logTables = PostgresEventLogTables(CONTEXT)
        val aggregateLog = logTables.aggregate(AGGREGATE)
        val snapshotTables = PostgresSnapshotTables(CONTEXT, AGGREGATE)
        val timerTables = PostgresTimerTables(CONTEXT)
        val aggregateTimer = timerTables.aggregate(AGGREGATE)
        val reservationTables = PostgresReservationTables(CONTEXT, AGGREGATE)
        val ledgerTables = PostgresFailureLedgerTables("wow_failure_ledger")

        val sections = linkedMapOf(
            "wow_format" to listOf(captureFormatTableDdl()),
            "event_log_registry_and_partitions" to logTables.ddl(),
            "event_log_aggregate" to listOf(aggregateLog.ddl()),
            "snapshot_and_registry" to snapshotTables.ddl(),
            "timer_registry" to timerTables.ddl(),
            "timer_aggregate" to aggregateTimer.ddl(),
            "reservation_aggregate" to reservationTables.ddl,
            "failure_ledger" to ledgerTables.ddls,
            "checkpoint" to PostgresCheckpointStore.DDL,
            "lease_and_member" to PostgresLeaseStore.DDL,
            "database_life" to listOf(PostgresDatabaseLife.DDL),
        )

        val rendered = buildString {
            sections.forEach { (section, statements) ->
                append("-- == ").append(section).append(" ==\n")
                statements.forEach { sql ->
                    append(sql.trim()).append(";\n\n")
                }
            }
        }
        assertGolden(rendered, GOLDEN_DIR.resolve("postgres-ddl.sql"))
    }

    @Test
    fun `write-side raw column values, JSON payloads, wire enums, and limited identifiers should match golden shapes`() {
        val payload = linkedMapOf<String, Any?>(
            "log_stream_write" to captureLogStreamWrite(),
            "log_source_write" to captureLogStreamWrite(SOURCE)["source_append_id"],
            "access_walk_write" to sampleAccessWalkWrite(),
            "reservation_write" to captureReservationWrites(),
            "snapshot_json_write" to sampleSnapshotJsonWrite(),
            "timer_write" to captureTimerWrite(),
            "failure_ledger_awaited" to sampleAwaitedReceipts(),
            "wire_enum_values" to linkedMapOf(
                "timer_status" to TimerStatus.entries.associate { it.name to WireNames.of(it) },
                "recoverable" to Recoverable.entries.associate { it.name to WireNames.of(it) },
                "ledger_request" to LedgerRequest.entries.associate { it.name to WireNames.of(it) },
                "snapshot_fill" to SnapshotFill.entries.associate { it.name to WireNames.of(it) },
            ),
            "limited_identifiers" to sampleLimitedIdentifiers(),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("postgres-rows.json"))
    }

    private fun sampleAccessWalkWrite(): Map<String, Any?> = linkedMapOf(
        "full" to WowJson.mapper.readTree(
            PostgresAccessWalks.textOf(
                AccessWalk(
                    schema = "v2-schema",
                    epoch = 2,
                    heads = mapOf(2 to 19L, 0 to 41L),
                    cursor = "t1/ord-5",
                    walked = 1200L,
                    completed = false,
                    crossings = 1,
                ),
            ),
        ),
    )

    private fun sampleSnapshotJsonWrite(): Map<String, Any?> = linkedMapOf(
        "schedules" to WowJson.mapper.readTree(
            PostgresSnapshotStore.encodeSchedules(
                linkedMapOf(
                    "expire" to ScheduleRule.After(60_000L),
                    "daily" to ScheduleRule.Cron("0 0 9 * * *", timeZone = "UTC"),
                ),
            ),
        ),
        "operator" to WowJson.mapper.readTree(
            PostgresOperators.encode(Operator("u-42", "t1", actedElsewhere = true)),
        ),
    )

    private fun sampleAwaitedReceipts(): Map<String, Any?> = linkedMapOf(
        "pending" to PostgresAwaitedReceipts.textOf(
            AwaitedReceipts(version = 3, retries = 2, automatic = true, commands = linkedSetOf("cmd-2", "cmd-1")),
        ),
        "answered" to PostgresAwaitedReceipts.textOf(
            AwaitedReceipts(
                version = 3,
                retries = 2,
                automatic = true,
                commands = emptySet(),
                receipt = ReceiptMark(partition = 4, position = 41, incarnation = "topic-1"),
            ),
        ),
        "skipped" to PostgresAwaitedReceipts.textOf(
            AwaitedReceipts(
                version = 1,
                retries = 0,
                automatic = false,
                commands = emptySet(),
                skippedVersions = linkedSetOf(3, 1),
            ),
        ),
        "covered" to PostgresAwaitedReceipts.textOf(
            AwaitedReceipts(
                version = 1,
                retries = 0,
                automatic = false,
                commands = emptySet(),
                coveredVersions = linkedSetOf(5, 2),
            ),
        ),
    )

    private fun sampleLimitedIdentifiers(): Map<String, Any?> {
        val longContext = "very-long-bounded-context-name"
        val longAggregate = "extremely_long_aggregate_root_identifier_name"
        val longLogTable = PostgresIdentifiers.of(PostgresEventLogTables.PREFIX, longContext, longAggregate)
        val longSnapshotTable = PostgresIdentifiers.of(PostgresSnapshotTables.PREFIX, longContext, longAggregate)
        return linkedMapOf(
            "short_log_table" to PostgresIdentifiers.of(PostgresEventLogTables.PREFIX, CONTEXT, AGGREGATE),
            "long_log_table" to longLogTable,
            "long_version_key" to PostgresIdentifiers.limited(longLogTable, "version_key"),
            "long_request_key" to PostgresIdentifiers.limited(longLogTable, "request_key"),
            "long_shape_check" to PostgresIdentifiers.limited(longLogTable, "shape"),
            "long_owner_ix" to PostgresIdentifiers.limited(longSnapshotTable, "owner_ix"),
            "long_space_ix" to PostgresIdentifiers.limited(longSnapshotTable, "space_ix"),
        )
    }

    private fun captureFormatTableDdl(): String {
        val executed = mutableListOf<String>()
        val statement = mockk<Statement>(relaxed = true) {
            every { execute(any<String>()) } answers {
                executed += firstArg<String>()
                false
            }
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { createStatement() } returns statement
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                mockk<PreparedStatement>(relaxed = true) {
                    every { executeQuery() } answers {
                        if (sql.startsWith("SELECT version FROM ${PostgresFormat.TABLE}")) {
                            singleIntResultSet(1)
                        } else {
                            emptyResultSet()
                        }
                    }
                }
            }
        }
        PostgresFormat.claimStructure(connection, "wow_log__shop__order", 1)
        return executed.single()
    }

    private fun captureLogStreamWrite(sourceAppendId: String? = null): Map<String, Any?> {
        val columns = AggregateLogTable.COLUMNS.split(", ")
        val captured = linkedMapOf<String, Any?>()
        val statement = recordingPreparedStatement { index, value ->
            val column = columns[index - 1]
            captured[column] = when {
                column in setOf("events", "headers", "access") && value is String -> WowJson.mapper.readTree(value)
                value is ByteArray -> value.toString(Charsets.UTF_8)
                else -> value
            }
        }
        val stream = EventStreamRecord(
            ref = ORDER_TYPE.ref("t1", "ord-1"),
            version = 2,
            commandId = "cmd-2",
            requestId = "req-2",
            commandType = "shop.order.Pay",
            commitTime = 1_760_950_800_000L,
            events = listOf(
                EventRecord("shop.order.Paid", 1, """{"amount":19.50,"currency":"USD"}"""),
            ),
            scope = Scope("u-owner", "sp-1"),
            causation = Causation("corr-1", "shop.cart/t1/c-1@1"),
            headers = linkedMapOf("app_id" to "checkout-web"),
            operator = Operator("u-op", "t1", actedElsewhere = true),
            access = linkedMapOf(
                "owner" to "u-owner",
                "space" to "sp-1",
                "region" to "eu",
                "tags" to listOf("vip", "gold"),
                "empty" to null,
            ),
            accessVersion = 2,
            accessEpoch = 1,
            keyChanges = KeyChanges.of(
                reserved = listOf(
                    ReservationKey("order-no", ORDER_NO.digestOf("ORD-1")),
                    ReservationKey("sys-lock", SYSTEM_LOCK.digestOf("L-1"), system = true)
                ),
                released = listOf(ReservationKey("order-no", ORDER_NO.digestOf("ORD-0"))),
                hold = "hold-1",
            ),
            appendId = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07",
            sourceAppendId = sourceAppendId,
        )
        PostgresLogRows(
            CONTEXT
        ).bindStream(statement, 1, stream, """{"trace":{"traceparent":"00-abc-01"}}""".toByteArray())
        return captured
    }

    private fun captureReservationWrites(): Map<String, Any?> {
        val bound = mutableListOf<Map<Int, Any?>>()
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                if ("pg_class" in sql || "FROM ${PostgresFormat.TABLE}" in sql) {
                    mockk<PreparedStatement>(relaxed = true) {
                        every { executeQuery() } returns emptyResultSet()
                    }
                } else {
                    val parameters = linkedMapOf<Int, Any?>().also(bound::add)
                    recordingPreparedStatement(updateCount = 1) { index, value -> parameters[index] = value }
                }
            }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val store = PostgresReservationStore(dataSource, dispatcher = Dispatchers.Unconfined, ddl = Ddl.NONE)
        val digest = ORDER_NO.digestOf("ORD-2026-001")
        val owner = ORDER_TYPE.ref("t1", "ord-1")
        fun heldBy(sourceAppendId: String?) = ReservationRow.first(
            ReservationHold("hold-1", owner, "req-1", version = 1, sourceAppendId, expiresAt = 1_760_950_830_000L),
        )
        val held = heldBy(sourceAppendId = null)
        runBlocking {
            store.replace(ORDER_NO, digest, null, held)
            store.replace(ORDER_NO, digest, held, ReservationRow.of(ORDER_NO, held).confirmed(owner, 1))
        }
        val (insert, update) = bound
        return linkedMapOf(
            "tenant_id" to insert[1],
            "namespace" to insert[2],
            "key_digest" to insert[3],
            "held" to insert[4],
            "held_sourced" to heldBy(SOURCE),
            "confirmed" to update[1],
        )
    }

    private fun captureTimerWrite(): Map<String, Any?> {
        val putBound = linkedMapOf<Int, Any?>()
        val settleBound = linkedMapOf<Int, Any?>()
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                when {
                    sql.startsWith("INSERT INTO") -> recordingPreparedStatement(updateCount = 1) { idx, value ->
                        putBound[idx] = value
                    }

                    sql.startsWith("UPDATE") -> recordingPreparedStatement(batchCounts = intArrayOf(1)) { idx, value ->
                        settleBound[idx] = value
                    }

                    else -> mockk<PreparedStatement>(relaxed = true) {
                        every { executeQuery() } returns emptyResultSet()
                    }
                }
            }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val store = PostgresTimerStore(dataSource, CONTEXT, dispatcher = Dispatchers.Unconfined, ddl = Ddl.NONE)
        val timer = sampleTimer()
        runBlocking {
            store.put(timer)
            store.settle(
                listOf(
                    TimerChange(
                        loaded = timer,
                        next = timer.copyWith(
                            status = TimerStatus.PARKED,
                            attempts = 3,
                            outcome = "shop.payment.rejected",
                            expireFrom = 1_760_950_860_000L,
                        ),
                    ),
                ),
            )
        }
        return linkedMapOf(
            "put" to timerPutValues(putBound),
            "settle" to timerSettleValues(settleBound),
        )
    }

    private fun sampleTimer(): Timer = Timer(
        id = "tm-1",
        owner = ORDER_TYPE.ref("t1", "ord-1"),
        key = "expire",
        version = 3,
        partition = 2,
        rule = ScheduleRule.After(60_000L),
        slot = 1L,
        dueAt = 1_760_950_860_000L,
        target = AggregateType("shop", "payment").ref("t1", "pay-1"),
        commandType = "shop.payment.Expire",
        body = """{"reason":"timeout","fee":2.50}""",
        sourceRequestId = "req-tm-1",
        sourceAppendId = "append-1",
        causation = Causation("corr-1", "shop.order/t1/ord-1@3"),
        headers = linkedMapOf("app_id" to "scheduler"),
        status = TimerStatus.PENDING,
        attempts = 0,
        outcome = null,
        operator = Operator("u-op", "t1", actedElsewhere = false),
        scope = Scope("u-owner", "sp-1"),
        slotDueAt = 1_760_950_860_000L,
        skipped = 0L,
    )

    private fun timerPutValues(putBound: Map<Int, Any?>): Map<String, Any?> = linkedMapOf(
        "aggregate_tenant_id" to putBound[1],
        "aggregate_id" to putBound[2],
        "key" to putBound[3],
        "timer_id" to putBound[4],
        "version" to putBound[5],
        "partition" to putBound[6],
        "rule" to WowJson.mapper.readTree(putBound[7] as String),
        "slot" to putBound[8],
        "due_at" to putBound[9],
        "target_context" to putBound[10],
        "target_aggregate" to putBound[11],
        "target_tenant_id" to putBound[12],
        "target_id" to putBound[13],
        "command_type" to putBound[14],
        "body" to putBound[15],
        "source_request_id" to putBound[16],
        "source_append_id" to putBound[17],
        "correlation_id" to putBound[18],
        "causation_id" to putBound[19],
        "headers" to WowJson.mapper.readTree(putBound[20] as String),
        "operator_id" to putBound[21],
        "operator_tenant_id" to putBound[22],
        "operator_acted_elsewhere" to putBound[23],
        "owner_id" to putBound[24],
        "space_id" to putBound[25],
        "slot_due_at" to putBound[26],
        "skipped" to putBound[27],
        "expire_from" to putBound[28],
    )

    private fun timerSettleValues(settleBound: Map<Int, Any?>): Map<String, Any?> = linkedMapOf(
        "next_status" to settleBound[1],
        "next_slot" to settleBound[2],
        "next_slot_due_at" to settleBound[3],
        "next_skipped" to settleBound[4],
        "next_due_at" to settleBound[5],
        "next_attempts" to settleBound[6],
        "next_outcome" to settleBound[7],
        "next_expire_from" to settleBound[8],
        "expected_status" to settleBound[13],
    )

    private fun recordingPreparedStatement(
        resultSet: ResultSet = emptyResultSet(),
        updateCount: Int = 0,
        batchCounts: IntArray = intArrayOf(),
        onBind: (Int, Any?) -> Unit,
    ): PreparedStatement = mockk(relaxed = true) {
        every { setString(any(), any()) } answers { onBind(firstArg(), secondArg<String?>()) }
        every { setInt(any(), any()) } answers { onBind(firstArg(), secondArg<Int>()) }
        every { setLong(any(), any()) } answers { onBind(firstArg(), secondArg<Long>()) }
        every { setBoolean(any(), any()) } answers { onBind(firstArg(), secondArg<Boolean>()) }
        every { setBytes(any(), any()) } answers { onBind(firstArg(), secondArg<ByteArray?>()) }
        every { setNull(any(), any()) } answers { onBind(firstArg(), null) }
        every { executeQuery() } returns resultSet
        every { executeUpdate() } returns updateCount
        every { executeBatch() } returns batchCounts
    }

    private fun emptyResultSet(): ResultSet = mockk(relaxed = true) {
        every { next() } returns false
    }

    private fun singleIntResultSet(value: Int): ResultSet = mockk(relaxed = true) {
        var read = false
        every { next() } answers { !read.also { read = true } }
        every { getInt(1) } returns value
    }

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen PostgreSQL guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    private companion object {
        const val CONTEXT = "shop"
        const val AGGREGATE = "order"
        const val SOURCE = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        val ORDER_TYPE = AggregateType(CONTEXT, AGGREGATE)
        val ORDER_NO = ReservationScope(ORDER_TYPE, "t1", "order-no")
        val SYSTEM_LOCK = ReservationScope(ORDER_TYPE, ReservationScope.SYSTEM_TENANT, "sys-lock")
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
    }
}
