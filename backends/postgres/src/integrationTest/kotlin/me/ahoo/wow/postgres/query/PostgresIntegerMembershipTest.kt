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

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.util.UUID

/**
 * A membership of an integer column (`version`, an `integer`; `lastEventTime`, a `bigint`) binds `int8[]`, as an
 * equality binds `int8` (#7593): the column is compared as it is stored, so a declared index on it seeks to each value.
 * Bound `numeric[]`, the column was cast to `numeric`, which no index holds, and the index read the tenant's every row.
 * The evidence is the plan of the compiler's own statement under `enable_seqscan` off, as the other plan tests read it;
 * the answer is the backend's, the same rows as an array of `numeric` gives.
 */
class PostgresIntegerMembershipTest {
    @Test
    fun `a membership of an integer column is its declared index's condition, and answers as before`(): Unit =
        runBlocking {
            val type = AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")
            val storage = PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context).also {
                PostgresFixture.snapshotStore(type.context).createTable(type.name)
            }
            val schema = QueryFixtures.schema(type, PostgresSnapshotStorageAdapter)
            val declared = listOf(
                QueryIndexDeclaration("version", listOf("version")),
                QueryIndexDeclaration("latest", listOf("lastEventTime")),
            )
            val plan = QueryIndexPlan.of(schema, declared)
            storage.manageIndexes(type.name, PostgresQueryIndexes.plan(type.context, type.name, plan))
            val table = storage.table(type.name)
            seed(table)
            val compiler = PostgresSnapshotSqlCompiler(table)
            val backend = checkNotNull(storage.binding(type)).backend
            fun admitted(field: String, values: List<Any>) = QueryAdmission.Trusted.list(
                ListQuery(
                    AndFilter(
                        listOf(
                            TenantIdFilter("t1"),
                            DeletionFilter(DeletionState.ACTIVE),
                            InFilter(QueryField(field), values),
                        ),
                    ),
                    limit = 10,
                ),
                schema,
            )
            suspend fun ids(field: String, values: List<Any>): List<String> =
                backend.list(admitted(field, values)).toList().map { it.path("aggregateId").stringValue() }

            // Tenant t1 holds the rows i % 3 == 1, version and last event time i: 4 and 7 are its, 8 is t2's.
            listOf("version", "lastEventTime").forEach { field ->
                val explained = explain(compiler.list(admitted(field, listOf(4, 7, 8))))
                val column = PostgresSnapshotQueryExpressions.column(field)
                explained.lines().filter { "Index Cond" in it }.assert().anyMatch { "$column = ANY" in it }
                explained.assert().doesNotContain("::numeric")
                ids(field, listOf(4, 7, 8)).assert().containsExactly("id-000004", "id-000007")
                // An integer past a long keeps the array numeric, the column cast to it: the same rows.
                val past = Long.MAX_VALUE.toBigInteger() + BigInteger.ONE
                val numeric = compiler.list(admitted(field, listOf(4, 7, past)))
                numeric.parameters.assert().anyMatch { it is SqlParameter.Array && it.elementType == "numeric" }
                ids(field, listOf(4, 7, past)).assert().containsExactly("id-000004", "id-000007")
            }
        }

    /** [ROWS] snapshots of three tenants, `version` and `last_event_time` both `i`. */
    private fun seed(table: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    INSERT INTO $table (tenant_id, aggregate_id, version, schema_fingerprint, state, deleted,
                        first_event_time, last_event_time, append_id)
                    SELECT 't' || (i % 3), 'id-' || lpad(i::text, 6, '0'), i, 'it', '{}'::jsonb, false, 0, i, 'append-' || i
                    FROM generate_series(1, $ROWS) AS i
                    """.trimIndent(),
                )
                statement.execute("ANALYZE $table")
            }
        }
    }

    private fun explain(statement: SqlStatement): String = PostgresFixture.dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            connection.createStatement().use { it.execute("SET LOCAL enable_seqscan = off") }
            SqlStatement("EXPLAIN " + statement.sql, statement.parameters).prepare(connection).use { explain ->
                explain.executeQuery().use { rows -> buildString { while (rows.next()) appendLine(rows.getString(1)) } }
            }
        } finally {
            connection.rollback()
            connection.autoCommit = true
        }
    }

    private companion object {
        const val ROWS = 3_000
    }
}
