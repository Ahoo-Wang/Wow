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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.PostgresFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger

/**
 * The failure ledger's tenant index names the tenant once, as MongoDB's `ledger_tenant` does: (service, subscription,
 * tenant, then the key's context, aggregate and id). With the tenant fixed, it answers a tenant's listing in the
 * listing's order, its first page and the next, with no sort, the next seeking to the key read last.
 */
class PostgresFailureLedgerTenantIndexTest {
    private val table = "wow_failure_ledger_tenant_ix_${tables.incrementAndGet()}_${System.nanoTime() % 100_000}"
    private val statements = PostgresFailureLedgerTables(table)

    private fun <T> connection(block: (Connection) -> T): T = PostgresFixture.dataSource.connection.use(block)

    private fun execute(sql: String) = connection { it.createStatement().use { statement -> statement.execute(sql) } }

    /** The tenant index's definition, as the catalog gives it. */
    private fun definition(): String = connection { connection ->
        connection.prepareStatement("SELECT pg_get_indexdef(to_regclass(?))").use { query ->
            query.setString(1, "\"${table}__tenant\"")
            query.executeQuery().use { rows ->
                rows.next()
                rows.getString(1)
            }
        }
    }

    @Test
    fun `the tenant index lists the tenant once, before the rest of the key`() {
        PostgresFailureLedger(PostgresFixture.dataSource, table).createSchema()
        definition().assert().endsWith(TENANT_INDEX)
    }

    @Test
    fun `a pre-release's tenant index is refused until it is dropped, and ddl auto creates it again`() {
        val ledger = PostgresFailureLedger(PostgresFixture.dataSource, table)
        ledger.createSchema()
        val index = "${table}__tenant"
        execute("DROP INDEX \"$index\"")
        execute(
            "CREATE INDEX \"$index\" ON \"$table\" (service, subscription_context, subscription, tenant_id, context, " +
                "aggregate, tenant_id, aggregate_id)",
        )
        checkNotNull(assertThrows<IllegalStateException> { ledger.createSchema() }.message).assert()
            .contains("$index is CREATE INDEX", "tenant_id, context, aggregate, tenant_id, aggregate_id)", TENANT_INDEX)
        // The upgrade: drop it before the start, which creates it again.
        execute("DROP INDEX \"$index\"")
        ledger.createSchema()
        definition().assert().endsWith(TENANT_INDEX)
    }

    @Test
    fun `a tenant's first and next pages read the tenant index in its order, with no sort`() {
        PostgresFailureLedger(PostgresFixture.dataSource, table).createSchema()
        val first = plan(statements.listTenantFirst, listOf("svc", "ctx", "sub", "t-1"))
        val after = plan(statements.listTenantAfter, listOf("svc", "ctx", "sub", "shop", "cart", "t-1", "c-1", "t-1"))
        listOf(first, after).forEach { plan ->
            plan.assert().contains("Index Scan using ${table}__tenant on").doesNotContain("Sort")
        }
        // The next page seeks to the key read last: its comparison is an index condition; `parked` is a filter.
        after.assert().contains("ROW(context, aggregate, tenant_id, aggregate_id) > ROW(")
        after.lines().map { it.trim() }.filter { "Filter" in it }.assert().containsExactly("Filter: parked")
    }

    /** The plan of [sql], its text parameters [values] then a limit, when neither a sequential scan nor a sort may answer it. */
    private fun plan(sql: String, values: List<String>): String = connection { connection ->
        connection.autoCommit = false
        try {
            connection.createStatement().use { settings ->
                listOf("enable_seqscan", "enable_bitmapscan", "enable_sort").forEach {
                    settings.execute("SET LOCAL $it = off")
                }
            }
            connection.prepareStatement("EXPLAIN $sql").use { explain ->
                values.forEachIndexed { index, value -> explain.setString(index + 1, value) }
                explain.setInt(values.size + 1, PAGE)
                explain.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }.joinToString("\n")
                }
            }
        } finally {
            connection.rollback()
            connection.autoCommit = true
        }
    }

    private companion object {
        const val PAGE = 10
        const val TENANT_INDEX =
            "USING btree (service, subscription_context, subscription, tenant_id, context, aggregate, aggregate_id)"
        val tables = AtomicInteger()
    }
}
