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

package me.ahoo.wow.postgres.snapshot

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.UnknownStoredValues
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.postgres.readSnapshotTail
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.exc.InvalidFormatException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource
import java.sql.Array as SqlArray

/**
 * [PostgresSnapshotStore] isolates unreadable 10.1 schedule rules and misfire values per row: [load] returns null so
 * the aggregate falls back to event log replay, [loadAll] skips only the unreadable row without poisoning readable
 * 10.0 snapshots in the same batch, [readSnapshotTail] signals a full log replay when the joined snapshot row is
 * unreadable, and WARN logs never leak raw rule text.
 */
class PostgresSnapshotSchedulesTest {
    private val order = AggregateType("shop", "order")

    private data class SnapshotRow(
        val id: String,
        val version: Int,
        val schedules: String?,
        val part: Int = 2,
        val access: String? = "{}",
    )

    private fun resultSetOf(rows: List<SnapshotRow>, prefix: String = ""): ResultSet {
        var index = -1
        return mockk(relaxed = true) {
            every { next() } answers {
                index++
                index < rows.size
            }
            every { getInt("part") } answers { rows[index].part }
            every { getString(prefix + "tenant_id") } answers { "t" }
            every { getString(prefix + "aggregate_id") } answers { rows[index].id }
            every { getInt(prefix + "version") } answers { rows[index].version }
            every { getString(prefix + "schema_fingerprint") } answers { "fp" }
            every { getString(prefix + "state") } answers { """{"id":"${rows[index].id}"}""" }
            every { getString(prefix + "owner_id") } answers { null }
            every { getString(prefix + "space_id") } answers { null }
            every { getBoolean(prefix + "deleted") } answers { false }
            every { getLong(prefix + "first_event_time") } answers { 10L }
            every { getLong(prefix + "last_event_time") } answers { 20L }
            every { getString(prefix + "access") } answers { rows[index].access }
            every { getString(prefix + "operator") } answers { null }
            every { getString(prefix + "first_operator") } answers { null }
            every { getString(prefix + "schedules") } answers { rows[index].schedules }
            every { getInt(prefix + "state_revision") } answers { 1 }
            every { getInt(prefix + "claim_epoch") } answers { 0 }
            every { getInt(prefix + "stale_version") } answers { 0 }
            every { wasNull() } answers { true }
        }
    }

    private fun emptyResultSet(): ResultSet = mockk(relaxed = true) {
        every { next() } returns false
    }

    private fun dataSourceFor(queryResult: ResultSet): DataSource {
        val formatQuery = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns emptyResultSet()
        }
        val snapshotQuery = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns queryResult
        }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { createArrayOf(any(), any()) } returns mockk<SqlArray>(relaxed = true)
            every { prepareStatement(any()) } answers {
                val sql = firstArg<String>()
                if ("pg_class" in sql || "wow_format" in sql) formatQuery else snapshotQuery
            }
        }
        return mockk {
            every { getConnection() } returns connection
        }
    }

    @Test
    fun `load returns null on unknown schedule rule subtype and unknown misfire without leaking rule text`(): Unit =
        runBlocking {
            val secret = "pg-snap-secret-991"
            val unknownType = """{"remind":{"type":"pg_future_rule_101","secret":"$secret"}}"""
            val unknownMisfire =
                """{"remind":{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"pg_future_misfire_101"}}"""
            val malformed = """{"remind":{"type":"at","epochMillis":"$secret"}}"""

            val logger = LoggerFactory.getLogger(UnknownStoredValues::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val typeStore = PostgresSnapshotStore(
                    dataSourceFor(resultSetOf(listOf(SnapshotRow("o-1", 2, unknownType)))),
                    context = "shop",
                    ddl = Ddl.NONE,
                )
                typeStore.load(order.ref("t", "o-1")).assert().isNull()
                PostgresSnapshotStore.unknown.seen.assert().contains("schedules.type=pg_future_rule_101")

                val misfireStore = PostgresSnapshotStore(
                    dataSourceFor(resultSetOf(listOf(SnapshotRow("o-2", 2, unknownMisfire)))),
                    context = "shop",
                    ddl = Ddl.NONE,
                )
                misfireStore.load(order.ref("t", "o-2")).assert().isNull()
                PostgresSnapshotStore.unknown.seen.assert().contains("schedules.misfire=pg_future_misfire_101")

                val malformedStore = PostgresSnapshotStore(
                    dataSourceFor(resultSetOf(listOf(SnapshotRow("o-3", 2, malformed)))),
                    context = "shop",
                    ddl = Ddl.NONE,
                )
                malformedStore.load(order.ref("t", "o-3")).assert().isNull()

                appender.list.forEach { event ->
                    event.formattedMessage.contains(secret).assert().isFalse()
                }
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `loadAll isolates a single unreadable 10_1 snapshot row and returns all readable 10_0 snapshots`(): Unit =
        runBlocking {
            val readableSchedule = """{"pay":{"type":"at","epochMillis":5000}}"""
            val unreadableSchedule = """{"pay":{"type":"at","epochMillis":5000},"later":{"type":"pg_batch_future_101"}}"""
            val rows = resultSetOf(
                listOf(
                    SnapshotRow("o-1", 1, readableSchedule),
                    SnapshotRow("o-bad", 2, unreadableSchedule),
                    SnapshotRow("o-2", 3, null, access = null),
                ),
            )
            val store = PostgresSnapshotStore(dataSourceFor(rows), context = "shop", ddl = Ddl.NONE)
            val refs = listOf(order.ref("t", "o-1"), order.ref("t", "o-bad"), order.ref("t", "o-2"))

            val loaded = store.loadAll(refs)

            loaded.keys.assert().containsExactly(order.ref("t", "o-1"), order.ref("t", "o-2"))
            loaded.getValue(order.ref("t", "o-1")).schedules.assert().isEqualTo(mapOf("pay" to ScheduleRule.At(5000)))
            loaded.getValue(order.ref("t", "o-2")).schedules.assert().isEmpty()
            loaded.getValue(order.ref("t", "o-2")).access.assert().isEmpty()
            PostgresSnapshotStore.unknown.seen.assert().contains("schedules.type=pg_batch_future_101")
        }

    @Test
    fun `unreadableSchedule handles empty, named, and indexed paths for enum, non-enum, and null targets`() {
        val emptyPathEnum = InvalidFormatException.from(null, "bad enum", "FUTURE_POLICY", Misfire::class.java)
        PostgresSnapshotStore.unreadableSchedule(emptyPathEnum).assert().isEqualTo("schedules" to "FUTURE_POLICY")

        val namedPathNonEnum = InvalidFormatException.from(null, "bad long", "secret-val", Long::class.java).apply {
            prependPath(Any(), "epochMillis")
        }
        PostgresSnapshotStore.unreadableSchedule(namedPathNonEnum).assert()
            .isEqualTo("schedules.epochMillis" to "InvalidFormatException")

        val indexedPathNullTarget = InvalidFormatException.from(null, "bad item", "secret-item", null).apply {
            prependPath(listOf<Any>(), 0)
        }
        PostgresSnapshotStore.unreadableSchedule(indexedPathNullTarget).assert()
            .isEqualTo("schedules.0" to "InvalidFormatException")
    }

    @Test
    fun `readSnapshotTail returns null when the joined snapshot row has an unreadable schedule so caller replays from v1`() {
        val unreadable = """{"remind":{"type":"pg_tail_future_101"}}"""
        val rows = resultSetOf(
            listOf(
                SnapshotRow("o-1", 5, null, part = 0),
                SnapshotRow("o-1", 5, unreadable, part = 2),
            ),
            prefix = "s_",
        )
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns rows
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { prepareStatement(any()) } returns statement
        }
        val store = PostgresSnapshotStore(mockk(relaxed = true), context = "shop", ddl = Ddl.NONE)
        val ref = order.ref("t", "o-1")

        val tail = connection.readSnapshotTail("SELECT 1", store, ref, earlier = 2) {
            EventStreamRecord(
                ref = ref,
                version = 5,
                commandId = "c-5",
                requestId = "r-5",
                commandType = "shop.order.Cmd",
                commitTime = 50L,
                events = listOf(EventRecord("shop.order.Ev", 1, "{}")),
                scope = Scope.NONE,
            )
        }

        tail.assert().isNull()
        PostgresSnapshotStore.unknown.seen.assert().contains("schedules.type=pg_tail_future_101")
    }
}
