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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.snapshot.PostgresOperators
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource
import java.sql.Array as SqlArray

/**
 * Behavioural tests for the allocation-trimmed hot paths in [PostgresEventLog], [PostgresLogGroupAppender],
 * [PostgresEventLogTables], [PostgresLogRows], [PostgresTypeRefusals], [PostgresSnapshotStore], and [PostgresOperators].
 */
class PostgresHotPathAllocationsTest {
    private val digest = "a1".repeat(32)
    private val context = "shop"
    private val orderType = AggregateType(context, "order")
    private val cartType = AggregateType(context, "cart")

    private fun stream(
        type: AggregateType = orderType,
        id: String = "a-1",
        version: Int = 1,
        requestId: String = "req-$id-$version",
        withMetadata: Boolean = false,
    ): EventStreamRecord = EventStreamRecord(
        ref = type.ref("t1", id),
        version = version,
        commandId = "cmd-$id-$version",
        requestId = requestId,
        commandType = "$context.${type.name}.Cmd",
        commitTime = 1000L + version,
        events = listOf(EventRecord("$context.${type.name}.Done", 1, """{"v":$version}""")),
        scope = if (withMetadata) Scope("owner-1", "space-1") else Scope.NONE,
        causation = if (withMetadata) Causation("corr-1", "cause-1") else null,
        headers = if (withMetadata) mapOf("k" to "v") else emptyMap(),
        operator = if (withMetadata) Operator("op-1", "op-t", actedElsewhere = true) else null,
        access = if (withMetadata) mapOf("owner" to "owner-1", "space" to "space-1", "role" to "admin") else null,
        accessVersion = if (withMetadata) version else null,
        keyChanges = if (withMetadata) KeyChanges.of(released = listOf(ReservationKey("order-no", digest))) else null,
    )

    private fun snapshot(
        type: AggregateType = orderType,
        id: String = "s-1",
        version: Int = 1,
        withExtras: Boolean = false,
    ): SnapshotRecord = SnapshotRecord(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp",
        state = """{"id":"$id"}""",
        scope = if (withExtras) Scope("owner-1", "space-1") else Scope.NONE,
        deleted = false,
        firstEventTime = 100L,
        lastEventTime = 200L,
        access = if (withExtras) mapOf("dept" to "eng") else emptyMap(),
        operator = if (withExtras) Operator("u\"1", "t\\1", actedElsewhere = true) else null,
        firstOperator = if (withExtras) Operator("u0", "t0", actedElsewhere = false) else null,
        schedules = if (withExtras) mapOf("once" to ScheduleRule.At(5000L)) else emptyMap(),
        stateRevision = 1,
    )

    private fun groupResultSet(vararg rows: Pair<Int, Long?>): ResultSet {
        var idx = -1
        return mockk(relaxed = true) {
            every { next() } answers { ++idx < rows.size }
            every { getInt("version") } answers { rows[idx].first }
            every { getLong("sequence") } answers { rows[idx].second ?: 0L }
            every { wasNull() } answers { rows[idx].second == null }
        }
    }

    @Test
    fun `PostgresOperators encode and decode round-trip escaping and boolean flags`() {
        val op = Operator("""user"quoted\slash""", "tenant\n1", actedElsewhere = true)
        val encoded = PostgresOperators.encode(op)
        encoded.assert().contains(""""acted_elsewhere":true""")
        PostgresOperators.decode(encoded).assert().isEqualTo(op)

        val plain = Operator("u-1", "t-1", actedElsewhere = false)
        val plainJson = PostgresOperators.encode(plain)
        plainJson.assert().isEqualTo("""{"id":"u-1","tenant_id":"t-1","acted_elsewhere":false}""")
        PostgresOperators.decode(plainJson).assert().isEqualTo(plain)
    }

    @Test
    fun `PostgresLogRows bindStreamArrays binds one array per column in one pass`() {
        val logRows = PostgresLogRows(context)
        val captured = mutableListOf<Pair<String, Array<out Any?>>>()
        val connection = mockk<Connection>(relaxed = true) {
            every { createArrayOf(any(), any()) } answers {
                val type = firstArg<String>()
                val values = secondArg<Array<out Any?>>()
                captured += type to values
                mockk<SqlArray>(relaxed = true)
            }
        }
        val statement = mockk<PreparedStatement>(relaxed = true)
        val group = listOf(
            Append(stream(id = "a-1", version = 1, withMetadata = true), byteArrayOf(0x0a, 0x1b)),
            Append(stream(id = "a-2", version = 2, withMetadata = false), null),
        )
        logRows.bindStreamArrays(statement, connection, first = 3, group = group)

        captured.size.assert().isEqualTo(AggregateLogTable.STREAM_PARAMETERS)
        captured[0].second.toList().assert().containsExactly("t1", "t1")
        captured[1].second.toList().assert().containsExactly("a-1", "a-2")
        captured[2].second.toList().assert().containsExactly(1, 2)
        captured[10].second.toList().assert().containsExactly("corr-1", null)
        captured[11].second.toList().assert().containsExactly("cause-1", null)
        captured[13].second.toList().assert()
            .containsExactly("""{"released":[{"namespace":"order-no","digest":"$digest"}]}""", null)
        captured[14].second.toList().assert().containsExactly("0a1b", null)
        captured[15].second.toList().assert().containsExactly("op-1", null)
        captured[16].second.toList().assert().containsExactly("op-t", null)
        captured[17].second.toList().assert().containsExactly(true, null)
        captured[19].second.toList().assert().containsExactly(1, null)
    }

    @Test
    fun `PostgresEventLog appendAll handles empty, single, small-partition bitmask, and large-partition array paths`() {
        fun logWith(partitions: Int): Pair<PostgresEventLog, List<String>> {
            val sqls = mutableListOf<String>()
            val connection = mockk<Connection>(relaxed = true) {
                every { autoCommit } returns true
                every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
                every { prepareStatement(any<String>()) } answers {
                    val sql = firstArg<String>()
                    sqls += sql
                    mockk<PreparedStatement>(relaxed = true) {
                        every { execute() } returns false
                        every { moreResults } returns true
                        every { executeQuery() } returns mockk(relaxed = true) {
                            every { next() } returns false
                        }
                        every { resultSet } answers {
                            if ("RETURNING sequence" in sql && "current.ord" !in sql) {
                                mockk(relaxed = true) {
                                    every { next() } returnsMany listOf(true, false)
                                    every { getLong(1) } returns 7L
                                }
                            } else {
                                groupResultSet(0 to 1L, 0 to 2L, 0 to null)
                            }
                        }
                    }
                }
            }
            val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
            val log = PostgresEventLog(
                dataSource = dataSource,
                context = context,
                partitions = partitions,
                dispatcher = Dispatchers.Unconfined,
                options = PostgresEventLogOptions(ddl = Ddl.NONE),
            )
            return log to sqls
        }

        // Empty list returns immediately without borrowing a connection.
        val (log16, sqls16) = logWith(partitions = 16)
        runBlocking { log16.appendAll(emptyList()) }.assert().isEmpty()
        sqls16.assert().isEmpty()

        // Size 1 delegates to single append path.
        val singleOutcomes = runBlocking { log16.appendAll(listOf(Append(stream(id = "s-1", version = 1)))) }
        singleOutcomes.size.assert().isEqualTo(1)
        (singleOutcomes[0] is AppendOutcome.Committed).assert().isTrue()

        // Size > 1 on <= 64 partitions (bitmask deduplication + mixed committed/conflict outcomes).
        val batch16 = listOf(
            Append(stream(id = "a-1", version = 1)),
            Append(stream(id = "a-1", version = 2)),
            Append(stream(id = "a-2", version = 1)),
        )
        val outcomes16 = runBlocking { log16.appendAll(batch16) }
        outcomes16.size.assert().isEqualTo(3)
        (outcomes16[0] is AppendOutcome.Committed).assert().isTrue()
        (outcomes16[1] is AppendOutcome.Committed).assert().isTrue()
        (outcomes16[2] is AppendOutcome.Conflict).assert().isTrue()

        // Size > 1 on > 64 partitions exercises the BooleanArray pacer wakeup path.
        val (log128, _) = logWith(partitions = 128)
        val outcomes128 = runBlocking { log128.appendAll(batch16) }
        outcomes128.size.assert().isEqualTo(3)
        (outcomes128[0] is AppendOutcome.Committed).assert().isTrue()
        (outcomes128[1] is AppendOutcome.Committed).assert().isTrue()
        (outcomes128[2] is AppendOutcome.Conflict).assert().isTrue()

        // Wrong context is refused.
        assertThrownBy<IllegalArgumentException> {
            runBlocking {
                log16.appendAll(
                    listOf(
                        Append(stream(id = "a-1", version = 1)),
                        Append(stream(type = AggregateType("other", "order"), id = "a-2", version = 1)),
                    ),
                )
            }
        }
    }

    private class GroupAppenderFixture(
        val catalog: PostgresLogCatalog,
        val groups: PostgresLogGroupAppender,
        val boundArrays: MutableList<Pair<String, Array<out Any?>>>,
        val boundInts: MutableList<Pair<Int, Int>>,
        val preparedSql: MutableList<String>,
        var rowsToReturn: () -> ResultSet,
    )

    private fun groupAppenderFixture(): GroupAppenderFixture {
        val tables = PostgresEventLogTables(context)
        val logRows = PostgresLogRows(context)
        val lookups = PostgresLogLookups(logRows)
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(any(), orderType) } returns tables.aggregate("order")
            every { tableOf(any(), cartType) } returns tables.aggregate("cart")
        }
        val boundArrays = mutableListOf<Pair<String, Array<out Any?>>>()
        val boundInts = mutableListOf<Pair<Int, Int>>()
        val preparedSql = mutableListOf<String>()
        var holder: GroupAppenderFixture? = null
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
            every { createArrayOf(any(), any()) } answers {
                boundArrays += firstArg<String>() to secondArg<Array<out Any?>>()
                mockk<SqlArray>(relaxed = true)
            }
            every { prepareStatement(any<String>()) } answers {
                preparedSql += firstArg<String>()
                mockk<PreparedStatement>(relaxed = true) {
                    every { setInt(any(), any()) } answers {
                        boundInts += firstArg<Int>() to secondArg<Int>()
                    }
                    every { execute() } returns false
                    every { moreResults } returns true
                    every { resultSet } answers { holder!!.rowsToReturn() }
                    every { executeQuery() } answers { mockk(relaxed = true) { every { next() } returns false } }
                }
            }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val refusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, lookups, catalog, refusals)
        val groups = PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, refusals, arraysAbove = 2)
        return GroupAppenderFixture(catalog, groups, boundArrays, boundInts, preparedSql) {
            groupResultSet(0 to 1L, 0 to 2L)
        }.also { holder = it }
    }

    @Test
    fun `PostgresLogGroupAppender covers single-type and multi-type array and non-array across-partition paths`() {
        val f = groupAppenderFixture()
        val deadline = PostgresAppendDeadline(10_000L)

        f.rowsToReturn = { groupResultSet(0 to 10L, 0 to 11L, 0 to 12L) }
        val singleArrOut = f.groups.appendAll(
            intArrayOf(0, 1, 2),
            listOf(
                Append(stream(orderType, "o-1", 1)),
                Append(stream(orderType, "o-2", 1)),
                Append(stream(orderType, "o-3", 1)),
            ),
            null,
            deadline,
        )
        singleArrOut.all { it is AppendOutcome.Committed }.assert().isTrue()
        f.boundArrays[0].second.toList().assert().containsExactly(0, 0, 0)
        f.boundArrays[1].second.toList().assert().containsExactly(0, 1, 2)

        f.boundArrays.clear()
        f.rowsToReturn = { groupResultSet(0 to 20L, 0 to 21L, 0 to 22L) }
        val multiArrOut = f.groups.appendAll(
            intArrayOf(0, 1, 0),
            listOf(
                Append(stream(orderType, "o-1", 1)),
                Append(stream(cartType, "c-1", 1)),
                Append(stream(orderType, "o-2", 1)),
            ),
            null,
            deadline,
        )
        multiArrOut.all { it is AppendOutcome.Committed }.assert().isTrue()
        f.boundArrays[0].second.toList().assert().containsExactly(1, 0, 1)

        f.rowsToReturn = { groupResultSet(0 to 30L, 0 to 31L) }
        val multiPlainOut = f.groups.appendAll(
            intArrayOf(0, 1),
            listOf(Append(stream(orderType, "o-1", 1)), Append(stream(cartType, "c-1", 1))),
            null,
            deadline,
        )
        multiPlainOut.all { it is AppendOutcome.Committed }.assert().isTrue()
    }

    @Test
    fun `PostgresLogGroupAppender covers single-partition array and VALUES paths`() {
        val f = groupAppenderFixture()
        val deadline = PostgresAppendDeadline(10_000L)

        // Single-partition array path (> arraysAbove): single-table binds branches + one array per column + scalar partition.
        f.rowsToReturn = { groupResultSet(0 to 40L, 0 to 41L, 0 to 42L) }
        val singlePartArrOut = f.groups.appendAll(
            intArrayOf(5, 5, 5),
            listOf(
                Append(stream(orderType, "o-1", 1)),
                Append(stream(orderType, "o-2", 1)),
                Append(stream(orderType, "o-3", 1)),
            ),
            null,
            deadline,
        )
        singlePartArrOut.all { it is AppendOutcome.Committed }.assert().isTrue()
        f.preparedSql.single().assert().contains("unnest(").contains("WHERE partition = ?::integer")
        f.boundArrays.size.assert().isEqualTo(AggregateLogTable.STREAM_PARAMETERS + 1)
        f.boundArrays[0].second.toList().assert().containsExactly(0, 0, 0)
        f.boundInts.assert().contains(PostgresEventLogTables.GROUP_ARRAYS to 5)

        // Single-partition multi-table VALUES path (<= arraysAbove).
        f.boundArrays.clear()
        f.preparedSql.clear()
        f.rowsToReturn = { groupResultSet(0 to 50L, 0 to 51L) }
        val singlePartMultiPlain = f.groups.appendAll(
            intArrayOf(3, 3),
            listOf(Append(stream(orderType, "o-1", 1)), Append(stream(cartType, "c-1", 1))),
            null,
            deadline,
        )
        singlePartMultiPlain.all { it is AppendOutcome.Committed }.assert().isTrue()
        f.boundArrays.assert().isEmpty()
        f.preparedSql.single().assert().contains("VALUES").contains("WHERE partition = 3")
    }

    @Test
    fun `PostgresLogGroupAppender covers partial conflicts and type refusals`() {
        val f = groupAppenderFixture()
        val deadline = PostgresAppendDeadline(10_000L)

        f.rowsToReturn = { groupResultSet(1 to null, 1 to null, 0 to 5L) }
        val multiSameOut = f.groups.appendAll(
            intArrayOf(0, 0, 0),
            listOf(
                Append(stream(orderType, "o-1", 1)),
                Append(stream(orderType, "o-1", 2)),
                Append(stream(cartType, "c-1", 1)),
            ),
            null,
            deadline,
        )
        (multiSameOut[0] is AppendOutcome.Conflict).assert().isTrue()
        (multiSameOut[1] is AppendOutcome.Conflict).assert().isTrue()
        (multiSameOut[2] is AppendOutcome.Committed).assert().isTrue()

        every { f.catalog.tableOf(any(), cartType) } throws IllegalStateException("cart refused")
        f.rowsToReturn = { groupResultSet(0 to 40L) }
        val mixedOut = f.groups.appendAll(
            intArrayOf(0, 1),
            listOf(Append(stream(orderType, "o-1", 1)), Append(stream(cartType, "c-1", 1))),
            null,
            deadline,
        )
        (mixedOut[0] is AppendOutcome.Committed).assert().isTrue()
        (mixedOut[1] is AppendOutcome.Unwritable).assert().isTrue()
    }

    @Test
    fun `PostgresLogAppender constructs AppendOne lazily only on PSQLException retry`() {
        val tables = PostgresEventLogTables(context)
        val logRows = PostgresLogRows(context)
        val lookups = PostgresLogLookups(logRows)
        val orderTable = tables.aggregate("order")
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(any(), orderType) } returns orderTable
        }
        var calls = 0
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                mockk<PreparedStatement>(relaxed = true) {
                    every { execute() } answers {
                        if (++calls == 1) throw PSQLException("missing", PSQLState.UNDEFINED_TABLE)
                        false
                    }
                    every { moreResults } returns true
                    every { executeQuery() } answers {
                        if ("to_regclass" in sql) {
                            mockk(relaxed = true) {
                                every { next() } returnsMany listOf(true, false)
                                every { getString(1) } returns "r"
                            }
                        } else {
                            mockk(relaxed = true) { every { next() } returns false }
                        }
                    }
                    every { resultSet } answers {
                        mockk(relaxed = true) {
                            every { next() } returnsMany listOf(true, false)
                            every { getLong(1) } returns 99L
                        }
                    }
                }
            }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val refusals = PostgresTypeRefusals(tables, catalog)
        val appender = PostgresLogAppender(dataSource, logRows, lookups, catalog, refusals)

        val outcome = appender.append(0, stream(orderType, "o-1", 1), null, null, PostgresAppendDeadline(10_000L))
        (outcome as AppendOutcome.Committed).position.sequence.assert().isEqualTo(99L)
        calls.assert().isEqualTo(2)
    }

    private class SnapshotFixture(
        val store: PostgresSnapshotStore,
        val boundArrays: MutableList<Pair<String, Array<out Any?>>>,
        var returnedKeys: List<Pair<String, String>> = emptyList(),
        var markedRefused: Int = 0,
    )

    private fun snapshotFixture(): SnapshotFixture {
        val boundArrays = mutableListOf<Pair<String, Array<out Any?>>>()
        var holder: SnapshotFixture? = null
        val connection = mockk<Connection>(relaxed = true) {
            var auto = true
            every { autoCommit } answers { auto }
            every { autoCommit = any() } answers { auto = firstArg() }
            every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
            every { createArrayOf(any(), any()) } answers {
                boundArrays += firstArg<String>() to secondArg<Array<out Any?>>()
                mockk<SqlArray>(relaxed = true)
            }
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                fun returningRows(): ResultSet {
                    val rows = holder!!.returnedKeys
                    var idx = -1
                    return mockk(relaxed = true) {
                        every { next() } answers { ++idx < rows.size }
                        every { getString(1) } answers { rows[idx].first }
                        every { getString(2) } answers { rows[idx].second }
                    }
                }
                mockk<PreparedStatement>(relaxed = true) {
                    every { execute() } returns false
                    every { moreResults } returns true
                    every { resultSet } answers {
                        if ("RETURNING tenant_id, aggregate_id" in sql) {
                            returningRows()
                        } else {
                            mockk(relaxed = true) { every { next() } returns false }
                        }
                    }
                    every { executeUpdate() } answers {
                        if ("SET stale_version" in sql) holder!!.markedRefused++
                        1
                    }
                    every { executeQuery() } answers {
                        if ("RETURNING tenant_id, aggregate_id" in sql) {
                            returningRows()
                        } else {
                            mockk(relaxed = true) { every { next() } returns false }
                        }
                    }
                }
            }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val store = PostgresSnapshotStore(
            dataSource = dataSource,
            context = context,
            dispatcher = Dispatchers.Unconfined,
            ddl = Ddl.NONE,
            arraysAbove = 2,
        )
        return SnapshotFixture(store, boundArrays).also { holder = it }
    }

    @Test
    fun `PostgresSnapshotStore saveAll covers in-order fast path, partial refusal, out-of-order fallback, arrays, and multi-type`() {
        val f = snapshotFixture()

        f.returnedKeys = listOf("t1" to "a-1", "t1" to "a-2")
        runBlocking { f.store.saveAll(listOf(snapshot(orderType, "a-1", 1), snapshot(orderType, "a-2", 1))) }
            .assert().containsExactly(SnapshotSaveOutcome.of(true), SnapshotSaveOutcome.of(true))
        f.markedRefused.assert().isEqualTo(0)

        f.returnedKeys = listOf("t1" to "a-1")
        runBlocking { f.store.saveAll(listOf(snapshot(orderType, "a-1", 1), snapshot(orderType, "a-2", 1))) }
            .assert().containsExactly(SnapshotSaveOutcome.of(true), SnapshotSaveOutcome.of(false))
        f.markedRefused.assert().isEqualTo(1)

        f.returnedKeys = listOf("t1" to "a-2")
        runBlocking { f.store.saveAll(listOf(snapshot(orderType, "a-1", 1), snapshot(orderType, "a-2", 1))) }
            .assert().containsExactly(SnapshotSaveOutcome.of(false), SnapshotSaveOutcome.of(true))
        f.markedRefused.assert().isEqualTo(2)

        f.returnedKeys = listOf("t1" to "a-1", "t1" to "a-3")
        f.boundArrays.clear()
        val arrayBatch = runBlocking {
            f.store.saveAll(
                listOf(
                    snapshot(orderType, "a-1", 1, withExtras = true),
                    snapshot(orderType, "a-2", 1),
                    snapshot(orderType, "a-3", 1),
                ),
            )
        }
        arrayBatch.assert().containsExactly(
            SnapshotSaveOutcome.of(true),
            SnapshotSaveOutcome.of(false),
            SnapshotSaveOutcome.of(true),
        )
        f.boundArrays.size.assert().isEqualTo(PostgresSnapshotTables.ROW_PARAMETERS)
        f.boundArrays[1].second.toList().assert().containsExactly("a-1", "a-2", "a-3")
        (f.boundArrays[11].second[0] as String).assert().contains("acted_elsewhere")
        (f.boundArrays[13].second[0] as String).assert().contains("once")

        f.returnedKeys = listOf("t1" to "c-1")
        runBlocking {
            f.store.saveAll(
                listOf(snapshot(orderType, "a-1", 1), snapshot(cartType, "c-1", 1), snapshot(cartType, "c-1", 2)),
            )
        }.size.assert().isEqualTo(3)
    }

    @Test
    fun `PostgresEventLogTables single-table and IntArray overloads match List overloads`() {
        val tables = PostgresEventLogTables(context)
        val order = tables.aggregate("order")
        val cart = tables.aggregate("cart")

        tables.appendGroup(0, order, 3).assert().isSameAs(tables.appendGroup(0, listOf(order), listOf(0, 0, 0)))
        tables.appendGroupAcross(order, 3).assert().isSameAs(tables.appendGroupAcross(listOf(order), listOf(0, 0, 0)))
        tables.appendGroupAcross(order, 70).assert()
            .isSameAs(tables.appendGroupAcross(listOf(order), List(70) { 0 }))

        val multiGroup = tables.appendGroup(0, listOf(cart, order), intArrayOf(0, 1))
        tables.appendGroup(0, listOf(cart, order), listOf(0, 1)).assert().isSameAs(multiGroup)
        val multiAcross = tables.appendGroupAcross(listOf(cart, order), intArrayOf(1, 0))
        tables.appendGroupAcross(listOf(cart, order), listOf(1, 0)).assert().isSameAs(multiAcross)
    }
}
