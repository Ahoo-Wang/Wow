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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Red-before-fix unit tests for filtered position-only tail reads in [PostgresTailReads] (#11619):
 * - non-subscribed aggregate tables project NULL payload columns (`events`, `headers`, `access`, `transport`)
 * - subscribed aggregate tables select full stream facts and transport
 * - `through` advances past non-subscribed rows, missing sequences set `behind = true`, and [TailStall] treats
 *   position-only advancement (`through > last`) as progress rather than a stall
 */
class PostgresFilteredTailReadsTest {
    private val context = "shop"
    private val tables = PostgresEventLogTables(context)
    private val logRows = PostgresLogRows(context)

    @Test
    fun `filtered readTail projects NULL payload columns for non-subscribed tables and advances through cleanly`() {
        val orderTable = tables.aggregate("order")
        val cartTable = tables.aggregate("cart")
        val catalog = mockk<PostgresLogCatalog> {
            every { known(any()) } returns listOf(orderTable, cartTable)
            every { register(any()) } returns listOf(orderTable, cartTable)
        }
        val executedSql = ArrayList<String>()
        // Rows: seq 1 (cart - skipped), seq 2 (order - delivered), seq 3 (cart - skipped).
        val rows = mockResultSet(
            listOf(
                row(head = 3L, branch = 1, sequence = 1L, subscribed = false),
                row(head = 3L, branch = 0, sequence = 2L, subscribed = true, id = "o-2"),
                row(head = 3L, branch = 1, sequence = 3L, subscribed = false),
            ),
        )
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns rows
        }
        val connection = mockk<Connection> {
            every { prepareStatement(any()) } answers {
                executedSql += firstArg<String>()
                statement
            }
        }
        val reads = PostgresTailReads(
            dataSource = mockk<DataSource>(relaxed = true),
            dispatcher = Dispatchers.Unconfined,
            context = context,
            partitions = 4,
            tailBatch = 100,
            catalog = catalog,
            tables = tables,
            logRows = logRows,
        )

        val batch = reads.readTail(connection, partition = 0, last = 0L, aggregates = setOf("order"))

        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(2L to "o-2")
        batch.through.assert().isEqualTo(3L)
        batch.behind.assert().isFalse()
        batch.again.assert().isFalse()

        val sql = executedSql.single()
        // Subscribed branch 0 (order) selects full FACTS and transport.
        sql.assert().contains(
            "SELECT 0 AS branch, sequence, ${AggregateLogTable.FACTS}, transport FROM ${orderTable.log}"
        )
        // Non-subscribed branch 1 (cart) selects NULL payload columns instead of reading events/headers/access/transport.
        sql.assert().contains("SELECT 1 AS branch, sequence, NULL::text AS tenant_id")
        sql.assert().contains("NULL::jsonb AS events")
        sql.assert().contains("NULL::bytea AS transport FROM ${cartTable.log}")
    }

    @Test
    fun `filtered readTail stops at a missing sequence even when non-subscribed rows lie past it`() {
        val orderTable = tables.aggregate("order")
        val cartTable = tables.aggregate("cart")
        val catalog = mockk<PostgresLogCatalog> {
            every { known(any()) } returns listOf(orderTable, cartTable)
            every { register(any()) } returns listOf(orderTable, cartTable)
        }
        // seq 1 (cart), seq 2 MISSING, seq 3 (cart).
        val rows = mockResultSet(
            listOf(
                row(head = 3L, branch = 1, sequence = 1L, subscribed = false),
                row(head = 3L, branch = 1, sequence = 3L, subscribed = false),
            ),
        )
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns rows
        }
        val connection = mockk<Connection> {
            every { prepareStatement(any()) } returns statement
        }
        val reads = PostgresTailReads(
            dataSource = mockk<DataSource>(relaxed = true),
            dispatcher = Dispatchers.Unconfined,
            context = context,
            partitions = 4,
            tailBatch = 100,
            catalog = catalog,
            tables = tables,
            logRows = logRows,
        )

        val batch = reads.readTail(connection, partition = 0, last = 0L, aggregates = setOf("order"))
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(1L)
        batch.behind.assert().isTrue()
    }

    @Test
    fun `a filtered statement is built once per shape, column for column the unfiltered one, which a tail of every table runs`() {
        val knownTables = listOf(tables.aggregate("order"), tables.aggregate("cart"))
        val catalog = mockk<PostgresLogCatalog> {
            every { known(any()) } returns knownTables
        }
        val executedSql = ArrayList<String>()
        val connection = mockk<Connection> {
            every { prepareStatement(any()) } answers {
                executedSql += firstArg<String>()
                mockk<PreparedStatement>(relaxed = true) {
                    // An empty partition: its counter alone, no entry beside it.
                    every { executeQuery() } returns mockResultSet(listOf(mapOf("head" to 0L, "branch" to null)))
                }
            }
        }
        val reads = PostgresTailReads(
            dataSource = mockk<DataSource>(relaxed = true),
            dispatcher = Dispatchers.Unconfined,
            context = context,
            partitions = 4,
            tailBatch = 100,
            catalog = catalog,
            tables = tables,
            logRows = logRows,
        )

        reads.readTail(connection, partition = 0, last = 0L, aggregates = setOf("cart", "order", "unknown"))
        reads.readTail(connection, partition = 0, last = 0L, aggregates = setOf("order")).through.assert().isEqualTo(0L)
        reads.readTail(connection, partition = 0, last = 0L, aggregates = setOf("order", "unknown"))

        val (whole, filtered, again) = executedSql
        whole.assert().isEqualTo(tables.tail(knownTables))
        again.assert().isSameAs(filtered)
        filtered.count { it == '?' }.assert().isEqualTo(whole.count { it == '?' })
        filtered.substringAfter("(SELECT 1 AS branch, sequence, ").substringBefore(", NULL::bytea AS transport")
            .split(", ").map { it.substringAfter(" AS ") }
            .assert().isEqualTo(AggregateLogTable.FACTS.split(", "))
    }

    @Test
    fun `TailStall treats non-subscribed sequence advancement as progress rather than a stall`() {
        val time = TestTimeSource()
        val stall = TailStall(context, 0, 30.seconds, time)
        val logger = LoggerFactory.getLogger(PostgresEventLog::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            stall.observe(
                PostgresTailReads.TailBatch(emptyList(), again = false, behind = true, head = 10, through = 5),
                5
            )
            time += 20.seconds
            // Advancing through non-subscribed entries (entries empty, but through moved 5 -> 7) resets stall timer.
            stall.observe(
                PostgresTailReads.TailBatch(emptyList(), again = false, behind = true, head = 10, through = 7),
                5
            )
            time += 20.seconds
            stall.observe(
                PostgresTailReads.TailBatch(emptyList(), again = false, behind = true, head = 10, through = 7),
                7
            )
            appender.list.assert().isEmpty()
        } finally {
            logger.detachAppender(appender)
        }
    }

    private fun row(
        head: Long,
        branch: Int,
        sequence: Long,
        subscribed: Boolean,
        id: String = "a-$sequence",
    ): Map<String, Any?> = buildMap {
        put("head", head)
        put("branch", branch)
        put("sequence", sequence)
        if (subscribed) {
            put("tenant_id", "tenant")
            put("aggregate_id", id)
            put("version", 1)
            put("command_id", "cmd-$sequence")
            put("request_id", "req-$sequence")
            put("command_type", "shop.order.Act")
            put("commit_time", 1_700_000_000_000L)
            put("events", """[{"name":"shop.order.Acted","revision":1,"body":"{}"}]""")
            put("owner_id", null)
            put("space_id", null)
            put("correlation_id", null)
            put("causation_id", null)
            put("headers", "{}")
            put("key_changes", null)
            put("transport", null)
            put("operator_id", null)
            put("operator_tenant_id", null)
            put("operator_acted_elsewhere", false)
            put("access", null)
            put("access_version", null)
            put("access_as_of_epoch", 0)
            put("append_id", "append-$sequence")
            put("source_append_id", null)
        }
    }

    private fun mockResultSet(data: List<Map<String, Any?>>): ResultSet {
        var idx = -1
        var lastNull = false
        return mockk(relaxed = true) {
            every { next() } answers {
                idx++
                idx < data.size
            }
            every { wasNull() } answers { lastNull }
            every { getLong(any<String>()) } answers {
                val v = data[idx][firstArg<String>()]
                lastNull = v == null
                (v as? Number)?.toLong() ?: 0L
            }
            every { getInt(any<String>()) } answers {
                val v = data[idx][firstArg<String>()]
                lastNull = v == null
                (v as? Number)?.toInt() ?: 0
            }
            every { getString(any<String>()) } answers {
                val col = firstArg<String>()
                check(data[idx].containsKey(col)) { "Non-subscribed row must never read payload column '$col'." }
                val v = data[idx][col]
                lastNull = v == null
                v as? String
            }
            every { getBytes(any<String>()) } answers {
                val col = firstArg<String>()
                check(data[idx].containsKey(col)) { "Non-subscribed row must never read payload column '$col'." }
                val v = data[idx][col]
                lastNull = v == null
                v as? ByteArray
            }
            every { getBoolean(any<String>()) } answers {
                val v = data[idx][firstArg<String>()]
                lastNull = v == null
                (v as? Boolean) ?: false
            }
        }
    }
}
