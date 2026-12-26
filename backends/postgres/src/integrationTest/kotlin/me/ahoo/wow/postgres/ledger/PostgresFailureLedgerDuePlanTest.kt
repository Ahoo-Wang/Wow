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

package me.ahoo.wow.postgres.ledger

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * [PostgresFailureLedger.due] reads only due entries of the requested partitions through the due index
 * `(service, subscription_context, subscription, partition, next_attempt_at, context, aggregate, tenant_id, aggregate_id)`
 * with no sort, even when most parked entries are `NEVER` or in other partitions (#8867, PG-8).
 */
class PostgresFailureLedgerDuePlanTest {
    private val table = "wow_failure_ledger_due_plan_${tables.incrementAndGet()}_${System.nanoTime() % 100_000}"
    private val statements = PostgresFailureLedgerTables(table)

    private fun <T> connection(block: (Connection) -> T): T = PostgresFixture.dataSource.connection.use(block)

    @Test
    fun `due index covers partition, next_attempt_at, and aggregate key, and due scans use it with no sort`(): Unit =
        runBlocking {
            val ledger = PostgresFailureLedger(PostgresFixture.dataSource, table).also { it.createSchema() }
            seedTable()
            indexDefinition().assert().endsWith(DUE_INDEX)

            val owned = (0 until PARTITIONS / 4).toList()
            val seen = buildList {
                var after: DueCursor? = null
                do {
                    val page = ledger.due(SUBSCRIPTION, owned, NOW, after)
                    addAll(page)
                    after = page.lastOrNull()?.let(DueCursor::of)
                } while (page.size == FailureLedger.DEFAULT_PAGE)
            }
            val expectedCount = countDue(owned)
            seen.size.assert().isEqualTo(expectedCount)
            seen.map { it.ref }.distinct().size.assert().isEqualTo(expectedCount)

            assertIndexOnlyDuePlan(explainFirst(owned))
            assertIndexOnlyDuePlan(explainAfterUnscheduled(owned, seen.first { it.nextAttemptAt == null }))
            assertIndexOnlyDuePlan(explainAfterScheduled(owned, seen.first { it.nextAttemptAt != null }))
        }

    private fun indexDefinition(): String = connection { connection ->
        connection.prepareStatement("SELECT pg_get_indexdef(to_regclass(?))").use { query ->
            query.setString(1, "\"${table}__due\"")
            query.executeQuery().use { rows ->
                rows.next()
                rows.getString(1)
            }
        }
    }

    private fun countDue(owned: List<Int>): Int = connection { connection ->
        connection.prepareStatement(
            "SELECT count(*) FROM \"$table\" WHERE partition = ANY(?) " +
                "AND (next_attempt_at IS NULL OR next_attempt_at <= ?)",
        ).use { query ->
            query.setArray(1, connection.createArrayOf("integer", owned.toTypedArray()))
            query.setLong(2, NOW)
            query.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    private fun assertIndexOnlyDuePlan(plan: String) {
        plan.assert()
            .contains("Index Scan using ${table}__due on")
            .doesNotContain("Sort")
            .doesNotContain("Seq Scan")
            .doesNotContain("Filter")
    }

    private fun explainFirst(owned: List<Int>): String = explain(statements.dueFirst) {
        setArray(1, connection.createArrayOf("integer", owned.toTypedArray()))
        setSubscription(2)
        setInt(5, PAGE)
        setSubscription(6)
        setLong(9, NOW)
        setInt(10, PAGE)
        setInt(11, PAGE)
    }

    private fun explainAfterUnscheduled(owned: List<Int>, entry: ParkedAggregate): String =
        explain(statements.dueAfterUnscheduled) {
            val later = owned.filter { it > entry.partition }.toTypedArray()
            setSubscription(1)
            setInt(4, entry.partition)
            setRef(5, entry)
            setInt(9, PAGE)
            setSubscription(10)
            setInt(13, entry.partition)
            setLong(14, NOW)
            setInt(15, PAGE)
            setArray(16, connection.createArrayOf("integer", later))
            setSubscription(17)
            setInt(20, PAGE)
            setSubscription(21)
            setLong(24, NOW)
            setInt(25, PAGE)
            setInt(26, PAGE)
            setInt(27, PAGE)
        }

    private fun explainAfterScheduled(owned: List<Int>, entry: ParkedAggregate): String =
        explain(statements.dueAfterScheduled) {
            val later = owned.filter { it > entry.partition }.toTypedArray()
            setSubscription(1)
            setInt(4, entry.partition)
            setLong(5, NOW)
            setLong(6, checkNotNull(entry.nextAttemptAt))
            setRef(7, entry)
            setInt(11, PAGE)
            setArray(12, connection.createArrayOf("integer", later))
            setSubscription(13)
            setInt(16, PAGE)
            setSubscription(17)
            setLong(20, NOW)
            setInt(21, PAGE)
            setInt(22, PAGE)
            setInt(23, PAGE)
        }

    private fun seedTable() = connection { connection ->
        val sql = "INSERT INTO \"$table\" (service, subscription_context, subscription, context, aggregate, " +
            "tenant_id, aggregate_id, parking_id, partition, from_version, reason, failed_at, next_attempt_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 'failed', 1, ?)"
        connection.autoCommit = false
        try {
            connection.prepareStatement(sql).use { insert ->
                for (index in 1..PARKED) {
                    val id = UUID.nameUUIDFromBytes("$index".toByteArray()).toString()
                    val nextAttemptAt: Long? = when {
                        index % DUE_EVERY == 0 && index % (DUE_EVERY * 2) == 0 -> null
                        index % DUE_EVERY == 0 -> NOW - (index % 50)
                        else -> ParkedAggregate.NEVER
                    }
                    insert.setString(1, PostgresFailureLedger.DEFAULT_SERVICE)
                    insert.setString(2, SUBSCRIPTION.context)
                    insert.setString(3, SUBSCRIPTION.name)
                    insert.setString(4, TYPE.context)
                    insert.setString(5, TYPE.name)
                    insert.setString(6, "tenant-${index % TENANTS}")
                    insert.setString(7, id)
                    insert.setString(8, "park-$index")
                    insert.setInt(9, Math.floorMod(id.hashCode(), PARTITIONS))
                    if (nextAttemptAt == null) {
                        insert.setNull(10, java.sql.Types.BIGINT)
                    } else {
                        insert.setLong(10, nextAttemptAt)
                    }
                    insert.addBatch()
                }
                insert.executeBatch()
            }
            connection.commit()
            connection.createStatement().use { it.execute("ANALYZE \"$table\"") }
        } finally {
            connection.autoCommit = true
        }
    }

    private fun explain(sql: String, bind: PreparedStatement.() -> Unit): String = connection { connection ->
        connection.prepareStatement("EXPLAIN (ANALYZE) $sql").use { explain ->
            explain.bind()
            explain.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }.joinToString("\n")
            }
        }
    }

    private fun PreparedStatement.setSubscription(first: Int) {
        setString(first, PostgresFailureLedger.DEFAULT_SERVICE)
        setString(first + 1, SUBSCRIPTION.context)
        setString(first + 2, SUBSCRIPTION.name)
    }

    private fun PreparedStatement.setRef(first: Int, entry: ParkedAggregate) {
        setString(first, entry.ref.type.context)
        setString(first + 1, entry.ref.type.name)
        setString(first + 2, entry.ref.tenantId)
        setString(first + 3, entry.ref.id)
    }

    private companion object {
        val SUBSCRIPTION = SubscriptionId("shop", "projector")
        val TYPE = AggregateType("shop", "order")
        const val PARKED = 10_000
        const val TENANTS = 20
        const val PARTITIONS = 64
        const val DUE_EVERY = 10
        const val NOW = 1_770_000_000_000L
        const val PAGE = FailureLedger.DEFAULT_PAGE
        const val DUE_INDEX = "USING btree (service, subscription_context, subscription, partition, next_attempt_at, " +
            "context, aggregate, tenant_id, aggregate_id)"
        val tables = AtomicInteger()
    }
}
