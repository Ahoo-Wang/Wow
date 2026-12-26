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

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.json
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Array
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Types
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

class PostgresQueryPartsTest {
    private val nodes = PostgresFilterCompiler.nodes

    @Test
    fun `every parameter binds its value or a typed null`() {
        val array = mockk<Array>()
        val connection = mockk<Connection> { every { createArrayOf("text", any()) } returns array }
        val statement = mockk<PreparedStatement>(relaxed = true) { every { this@mockk.connection } returns connection }
        val parameters = listOf(
            SqlParameter.Text("a"),
            SqlParameter.Text(null),
            SqlParameter.Numeric(BigDecimal.ONE),
            SqlParameter.Numeric(null),
            SqlParameter.Int8(2),
            SqlParameter.Int8(null),
            SqlParameter.Bool(true),
            SqlParameter.Bool(null),
            SqlParameter.Json("{}"),
            SqlParameter.Array("text", listOf("x")),
        )
        val sql = parameters.joinToString(", ") { "?" }
        every { connection.prepareStatement(sql) } returns statement
        SqlStatement(sql, parameters).also { it.toString().assert().isEqualTo(sql) }.prepare(connection)
        verify {
            statement.setString(1, "a")
            statement.setNull(2, Types.VARCHAR)
            statement.setBigDecimal(3, BigDecimal.ONE)
            statement.setNull(4, Types.NUMERIC)
            statement.setLong(5, 2)
            statement.setNull(6, Types.BIGINT)
            statement.setBoolean(7, true)
            statement.setNull(8, Types.BOOLEAN)
            statement.setString(9, "{}")
            statement.setArray(10, array)
        }
    }

    @Test
    fun `SqlStatement prepare closes PreparedStatement on Throwable during parameter binding and suppresses close errors (#9304)`() {
        val failures = listOf<Throwable>(
            SQLException("failed to create SQL array", "0A000"),
            AssertionError("fatal bind error"),
            CancellationException("cancelled bind"),
        )
        failures.forEach { primary ->
            val closeError = SQLException("statement close failed", "08003")
            val closed = AtomicBoolean(false)
            val connection = mockk<Connection>()
            val statement = mockk<PreparedStatement>(relaxed = true) {
                every { this@mockk.connection } returns connection
                every { close() } answers {
                    closed.set(true)
                    throw closeError
                }
            }
            every { connection.prepareStatement("SELECT ?") } returns statement
            every { connection.createArrayOf("text", any()) } throws primary

            val thrown = assertThrows<Throwable> {
                SqlStatement("SELECT ?", listOf(SqlParameter.Array("text", listOf("a")))).prepare(connection)
            }

            thrown.assert().isSameAs(primary)
            thrown.suppressed.toList().assert().containsExactly(closeError)
            closed.get().assert()
                .describedAs("PreparedStatement must be closed when parameter binding fails")
                .isTrue()
        }
    }

    @Test
    fun `PostgresQueryBackend count closes PreparedStatement when SqlStatement parameter binding throws (#9304)`() {
        val bindError = SQLException("failed to create SQL array", "0A000")
        val statementClosed = AtomicBoolean(false)
        val connection = mockk<Connection>(relaxed = true)
        val prepared = mockk<PreparedStatement>(relaxed = true) {
            every { this@mockk.connection } returns connection
            every { close() } answers { statementClosed.set(true) }
        }
        every { connection.autoCommit } returns true
        every { connection.networkTimeout } returns 0
        every { connection.prepareStatement(any()) } returns prepared
        every { connection.createArrayOf(any(), any()) } throws bindError
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }

        val backend = PostgresQueryBackend(
            ref = QueryModelRef.Snapshot(QueryTestSchemas.TYPE),
            dataSource = dataSource,
            table = QueryTestSchemas.TABLE,
            options = PostgresQueryOptions(),
            dispatcher = Dispatchers.Unconfined,
        )
        val admitted = QueryAdmission.Trusted.count(
            CountQuery(filter = InFilter(QueryField.of<String>("aggregateId"), listOf("a", "b"))),
            QueryTestSchemas.SCHEMA,
        )

        val thrown = assertThrows<SQLException> {
            runBlocking { backend.count(admitted) }
        }
        (thrown as Throwable).assert().isSameAs(bindError)
        statementClosed.get().assert()
            .describedAs(
                "PreparedStatement allocated by SqlStatement.prepare must be closed when parameter binding fails",
            )
            .isTrue()
    }

    @Test
    fun `types say whether they are numbers and are required of a binding`() {
        PostgresQueryType.entries.filter { it.numeric }.assert()
            .containsExactly(PostgresQueryType.NUMERIC, PostgresQueryType.INTEGER, PostgresQueryType.BIGINT)
        PostgresQueryType.require(setOf(PostgresQueryType.TEXT.storageType), QueryField("state.a")).assert()
            .isEqualTo(PostgresQueryType.TEXT)
        assertThrownBy<QueryExecutionException> { PostgresQueryType.require(null, QueryField("state.a")) }
        val nullable = QueryValueSchema(
            QueryValueKind.UNION,
            alternatives = listOf(
                QueryValueSchema(QueryValueKind.NULL),
                QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
            ),
        )
        PostgresQueryType.of(nullable).assert().isEqualTo(PostgresQueryType.NUMERIC)
        PostgresQueryType.of(QueryValueSchema(QueryValueKind.NULL)).assert().isEqualTo(PostgresQueryType.JSONB)
        PostgresQueryType.of(
            QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.BOOLEAN, QueryValueType.STRING)),
        ).assert().isEqualTo(PostgresQueryType.JSONB)
        PostgresSnapshotStorageAdapter.capabilitiesOf(nullable, PostgresQueryType.NUMERIC).assert()
            .contains(QueryCapability.RANGE, QueryCapability.AGGREGATE_NUMERIC)
    }

    @Test
    fun `date units and parts name their SQL fields`() {
        AggregationDateUnit.entries.map(PostgresAggregationCompiler::unit).assert()
            .containsExactly("year", "quarter", "month", "week", "day", "hour", "minute", "second")
        AggregationDatePart.entries.associateWith(PostgresAggregationCompiler::part).assert().isEqualTo(
            mapOf(
                AggregationDatePart.DAY_OF_WEEK to "isodow",
                AggregationDatePart.DAY_OF_MONTH to "day",
                AggregationDatePart.HOUR_OF_DAY to "hour",
                AggregationDatePart.MONTH_OF_YEAR to "month",
            ),
        )
        AggregationFunction.entries.map(PostgresAggregationCompiler::function).assert()
            .containsExactlyInAnyOrder("sum", "avg", "min", "max", "stddev_pop", "var_pop")
        // A region's offset changes, so its buckets are truncated in the zone as instants; a fixed offset's is not.
        PostgresAggregationCompiler.region("America/New_York").assert().isTrue()
        PostgresAggregationCompiler.region("+08:00").assert().isFalse()
        PostgresAggregationCompiler.region("UTC").assert().isFalse()
    }

    @Test
    fun `operands become the JSON a record stores`() {
        null.json().isNull.assert().isTrue()
        nodes.numberNode(1).json().assert().isEqualTo(nodes.numberNode(1))
        "a".json().stringValue().assert().isEqualTo("a")
        PostgresFilterCompiler.scalarParameter(
            PostgresQueryType.INTEGER,
            nodes.numberNode(BigInteger.TEN.pow(30))
        ).assert()
            .isEqualTo(SqlParameter.Numeric(BigDecimal(BigInteger.TEN.pow(30))))
    }

    @Test
    fun `positions of another type than the sort field are refused`() {
        listOf(
            PostgresQueryType.TEXT to BigDecimal.ONE,
            PostgresQueryType.BOOLEAN to "true",
            PostgresQueryType.NUMERIC to "1",
        ).forEach { (type, value) ->
            assertThrownBy<QueryRequestException> { PostgresSnapshotSqlCompiler.position(type, value) }
        }
    }

    @Test
    fun `a null position on a proven NOT NULL sort key is refused as invalid cursor`() {
        val sort = listOf(
            Sort(QueryField("aggregateId"), Sort.Direction.DESC),
            Sort(QueryField("tenantId"), Sort.Direction.DESC),
        )
        val admitted = QueryAdmission.Trusted.cursor(
            CursorQuery(MatchAllFilter, sort = sort, size = 1),
            QueryTestSchemas.SCHEMA,
        )
        org.junit.jupiter.api.assertThrows<me.ahoo.wow.query.error.QueryRequestException> {
            PostgresSnapshotSqlCompiler(QueryTestSchemas.TABLE)
                .keyset(admitted, PageWindow.Keyset(CursorPosition(listOf(null, null)), 2))
        }.violation.assert().isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)

        // A null position on a proven NOT NULL non-unique column (such as `version`) is also rejected as InvalidCursor.
        val byVersion = QueryAdmission.Trusted.cursor(
            CursorQuery(MatchAllFilter, sort = listOf(Sort(QueryField("version"), Sort.Direction.ASC)), size = 1),
            QueryTestSchemas.SCHEMA,
        )
        org.junit.jupiter.api.assertThrows<me.ahoo.wow.query.error.QueryRequestException> {
            PostgresSnapshotSqlCompiler(QueryTestSchemas.TABLE)
                .keyset(byVersion, PageWindow.Keyset(CursorPosition(listOf(null, "t1", "a1")), 2))
        }.violation.assert().isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)
    }

    @Test
    fun `a column of another type than this module creates proves only presence`() {
        val logical = QueryTestSchemas.SCHEMA.definition
        val columns = PostgresSnapshotStorageAdapter.COLUMNS + ("version" to "text") + ("state" to "json")
        val facts = PostgresSnapshotStorageAdapter.facts(logical, columns, provisional = true)
        fun capabilities(vararg path: String) =
            facts.bindings.getValue(QueryPathTemplate(path.map(QueryPathSegment::Property))).bindings.keys
        facts.provisional.assert().isTrue()
        capabilities("version").assert().containsExactly(QueryCapability.PRESENCE)
        capabilities("state", "name").assert().containsExactly(QueryCapability.PRESENCE)
        capabilities("ownerId").assert().contains(QueryCapability.EXACT_MATCH, QueryCapability.CURSOR_SORT)
        PostgresSnapshotStorageAdapter.COLUMNS.assert().containsEntry("version", "int4").containsEntry("state", "jsonb")
    }

    @Test
    fun `region date_trunc uses the sub-hour guard only for hours and minutes`() {
        val compiler = PostgresAggregationCompiler(QueryTestSchemas.TABLE)
        fun sql(unit: AggregationDateUnit, zone: String = "Australia/Lord_Howe"): String {
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.DateHistogram(QueryField("state.createdAt"), "bucket", unit, zone)),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            val admitted = QueryAdmission.Trusted.aggregate(query, QueryTestSchemas.SCHEMA)
            return compiler.compile(admitted, GroupWindow.All).sql
        }
        sql(AggregationDateUnit.HOUR).assert().contains("CASE WHEN (date_trunc('hour'").contains("<= to_timestamp(")
        sql(AggregationDateUnit.MINUTE).assert().contains("CASE WHEN (date_trunc('minute'").contains("<= to_timestamp(")
        sql(AggregationDateUnit.DAY).assert().contains("date_trunc('day'").doesNotContain("CASE WHEN")
        sql(AggregationDateUnit.SECOND).assert().contains("date_trunc('second'").doesNotContain("CASE WHEN")
        sql(AggregationDateUnit.HOUR, "+10:30").assert().doesNotContain("CASE WHEN")
    }
}
