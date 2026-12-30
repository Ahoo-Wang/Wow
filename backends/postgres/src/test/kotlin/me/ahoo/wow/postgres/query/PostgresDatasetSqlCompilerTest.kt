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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.PreparedStatement
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PostgresDatasetSqlCompilerTest {
    private val table = PostgresDatasetTable(
        schema = "analytics",
        name = "events",
        columns = listOf(
            PostgresDatasetColumn("id", "uuid", NOT_NULL),
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("owner_id", "varchar", NOT_NULL),
            PostgresDatasetColumn("space_id", "text", NOT_NULL),
            PostgresDatasetColumn("status", "status_enum", NOT_NULL, isEnum = true),
            PostgresDatasetColumn("active", "bool", NULLABLE),
            PostgresDatasetColumn("qty", "int8", NULLABLE),
            PostgresDatasetColumn("amount", "numeric", NULLABLE),
            PostgresDatasetColumn("score", "float8", NULLABLE),
            PostgresDatasetColumn("day", "date", NULLABLE),
            PostgresDatasetColumn("local_ts", "timestamp", NULLABLE),
            PostgresDatasetColumn("utc_ts", "timestamptz", NULLABLE),
            PostgresDatasetColumn("epoch_sec", "int8", NULLABLE),
            PostgresDatasetColumn("epoch_ms", "int8", NULLABLE),
            PostgresDatasetColumn("epoch_us", "int8", NULLABLE),
            PostgresDatasetColumn("tags", "_text", NULLABLE),
        ),
    )

    private val dataset = QueryDataset.of(DatasetName.of("shop", "events")) {
        tenant("tenant_id")
        owner("owner_id")
        space("space_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "analytics.events"))
        listOf("id", "tenant_id", "owner_id", "space_id", "status").forEach {
            field(it) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("active") {
            types(QueryValueType.BOOLEAN)
            nullable(true)
        }
        field("qty") {
            types(QueryValueType.INTEGER)
            nullable(true)
        }
        field("amount") {
            types(QueryValueType.DECIMAL)
            nullable(true)
        }
        field("score") {
            types(QueryValueType.DECIMAL)
            nullable(true)
        }
        listOf("day", "local_ts", "utc_ts").forEach {
            field(it) {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
                nullable(true)
            }
        }
        field("epoch_sec") {
            types(QueryValueType.INTEGER)
            temporalEpoch(TimeUnit.SECONDS)
            nullable(true)
        }
        field("epoch_ms") {
            types(QueryValueType.INTEGER)
            temporalEpoch(TimeUnit.MILLISECONDS)
            nullable(true)
        }
        field("epoch_us") {
            types(QueryValueType.INTEGER)
            temporalEpoch(TimeUnit.MICROSECONDS)
            nullable(true)
        }
        field("tags") {
            kind(QueryValueKind.ARRAY)
            nullable(true)
            items {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
    }

    private val schema: QueryModelSchema = runBlocking {
        val adapter = PostgresDatasetSchemaAdapter(
            dataset,
            PostgresDatasetTableMetadata(Duration.ofMinutes(1)) { table },
        )
        val compiler = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
        compiler.compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), adapter).schema()
    }

    private fun compileFilter(filter: FilterExpression): Pair<String, List<SqlParameter>> {
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), schema)
        val params = SqlParameters()
        val sql = PostgresDatasetFilterCompiler(admitted, table, params).compile(admitted.query.filter)
        return sql to params.values.toList()
    }

    @Test
    @Suppress("LongMethod")
    fun `compiles system, NUL, typed IN, array, temporal, and expression filters`() {
        compileFilter(MatchNoneFilter).first.assert().isEqualTo("FALSE")
        compileFilter(IdFilter("id-1")).first.assert().contains("\"id\"::text COLLATE \"C\"")
        compileFilter(IdFilter("a\u0000b")).first.assert().isEqualTo("FALSE")
        compileFilter(IdsFilter(listOf("a\u0000b"))).first.assert().isEqualTo("FALSE")
        compileFilter(OwnerIdFilter("owner-1")).first.assert().contains("\"owner_id\" COLLATE \"C\"")
        compileFilter(SpaceIdFilter("space-1")).first.assert().contains("\"space_id\" COLLATE \"C\"")

        // NUL operand short-circuits on STRING columns without binding NUL to PostgreSQL.
        val status = QueryField("status")
        compileFilter(EqualFilter(status, "a\u0000b")).first.assert().isEqualTo("FALSE")
        compileFilter(NotEqualFilter(status, "a\u0000b")).first.assert().isEqualTo("TRUE")
        compileFilter(InFilter(status, listOf("a\u0000b"))).first.assert().isEqualTo("FALSE")
        compileFilter(InFilter(status, listOf("ok", "a\u0000b"))).second.assert().hasSize(1)
        compileFilter(NotInFilter(status, listOf("a\u0000b"))).first.assert().isEqualTo("TRUE")
        compileFilter(NotInFilter(status, listOf("ok", "a\u0000b"))).first.assert().contains("IS NOT TRUE")
        compileFilter(GreaterThanFilter(status, "a\u0000b")).first.assert().contains(">")
        compileFilter(GreaterThanOrEqualFilter(status, "a\u0000b")).first.assert().contains(">")
        compileFilter(LessThanFilter(status, "a\u0000b")).first.assert().contains("<=")
        compileFilter(LessThanOrEqualFilter(status, "a\u0000b")).first.assert().contains("<=")
        compileFilter(BetweenFilter(status, "a\u0000b", "z")).first.assert().contains("AND")
        compileFilter(BetweenFilter(status, "a", "z\u0000x")).first.assert().contains("AND")
        compileFilter(ContainsFilter(status, "a\u0000b")).first.assert().isEqualTo("FALSE")
        compileFilter(StartsWithFilter(status, "a\u0000b")).first.assert().isEqualTo("FALSE")
        compileFilter(EndsWithFilter(status, "a\u0000b")).first.assert().isEqualTo("FALSE")

        // Case-insensitive literal match exceeding MAX_PATTERN_BYTES is refused before hitting PostgreSQL.
        val huge = "a".repeat(12_000)
        assertThrows<QuerySchemaValidationException> {
            compileFilter(ContainsFilter(status, huge, StringComparison.CASE_INSENSITIVE))
        }

        // Typed IN across boolean, integer (including BigInteger > Long), decimal, float, and date/timestamp.
        compileFilter(InFilter(QueryField("active"), listOf(true, false))).first.assert().contains("= ANY(?)")
        compileFilter(InFilter(QueryField("qty"), listOf(1L, BigInteger("99999999999999999999"))))
            .second.single().assert().isInstanceOf(SqlParameter.Array::class.java)
        compileFilter(InFilter(QueryField("amount"), listOf(BigDecimal("1.5"), BigDecimal("2.5"))))
            .first.assert().contains("= ANY(?)")
        compileFilter(InFilter(QueryField("score"), listOf(1.5, 2.5))).first.assert().contains("= ANY(?)")
        compileFilter(InFilter(QueryField("day"), listOf("2025-01-01"))).first.assert().contains("AT TIME ZONE 'UTC'")
        compileFilter(EqualFilter(QueryField("local_ts"), "2025-01-01T12:00:00Z")).first.assert()
            .contains("\"local_ts\" AT TIME ZONE 'UTC'")

        // Array filters including NUL, exact list equality, containment, emptiness, and presence.
        val tags = QueryField("tags")
        compileFilter(EqualFilter(tags, listOf("a", "b"))).first.assert().contains("::text[]")
        compileFilter(EqualFilter(tags, listOf("a\u0000b"))).first.assert().isEqualTo("FALSE")
        compileFilter(EqualFilter(tags, "a\u0000b")).first.assert().isEqualTo("FALSE")
        compileFilter(NotEqualFilter(tags, "a")).first.assert().contains("IS NOT TRUE")
        compileFilter(InFilter(tags, listOf("a\u0000b"))).first.assert().isEqualTo("FALSE")
        compileFilter(NotInFilter(tags, listOf("a\u0000b"))).first.assert().isEqualTo("TRUE")
        compileFilter(NotInFilter(tags, listOf("a"))).first.assert().contains("IS NOT TRUE")
        compileFilter(ContainsAllFilter(tags, listOf("a", "b"))).first.assert().contains("@>")
        compileFilter(ContainsAllFilter(tags, listOf("a\u0000b"))).first.assert().isEqualTo("FALSE")
        val absentArray = "(\"tags\" IS NULL OR cardinality(\"tags\") = 0)"
        val presentArray = "(\"tags\" IS NOT NULL AND cardinality(\"tags\") > 0)"
        compileFilter(IsEmptyFilter(tags)).first.assert().isEqualTo(absentArray)
        compileFilter(IsNullFilter(tags)).first.assert().isEqualTo(absentArray)
        compileFilter(IsNotNullFilter(tags)).first.assert().isEqualTo(presentArray)
        compileFilter(ExistsFilter(tags)).first.assert().isEqualTo(presentArray)
        compileFilter(NotExistsFilter(tags)).first.assert().isEqualTo(absentArray)

        // Expressions: DateDiff across epoch units + arithmetic operators.
        val diffSec = AggregationExpression.DateDiff(
            QueryField("epoch_sec"),
            QueryField("epoch_ms"),
            DateDiffUnit.SECOND
        )
        val diffUs = AggregationExpression.DateDiff(
            QueryField("epoch_us"),
            QueryField("utc_ts"),
            DateDiffUnit.MINUTE
        )
        val combo = AggregationExpression.Binary(
            AggregationExpressionOperator.ADD,
            AggregationExpression.Binary(AggregationExpressionOperator.SUBTRACT, diffSec, diffUs),
            AggregationExpression.Constant(1.0),
        )
        compileFilter(ExpressionFilter(combo, ComparisonOperator.GTE, 0.0)).first.assert()
            .contains("* 1000", "floor(", "extract(epoch from")
        compileFilter(OrFilter(listOf(EqualFilter(QueryField("qty"), 1L), EqualFilter(QueryField("qty"), 2L))))
            .first.assert().contains(" OR ")
    }

    @Test
    fun `parseInstant and scalar binding handle LocalDate, LocalDateTime, numbers, and error cases`() {
        val field = QueryField("utc_ts")
        PostgresDatasetFilterCompiler.parseInstant("2025-05-01", field)
            .assert().isEqualTo(Instant.parse("2025-05-01T00:00:00Z"))
        PostgresDatasetFilterCompiler.parseInstant("2025-05-01T03:04:05", field)
            .assert().isEqualTo(Instant.parse("2025-05-01T03:04:05Z"))
        PostgresDatasetFilterCompiler.parseInstant(1_000L, field).assert().isEqualTo(Instant.ofEpochMilli(1_000L))
        PostgresDatasetFilterCompiler.parseInstant(Instant.EPOCH, field).assert().isEqualTo(Instant.EPOCH)
        PostgresDatasetFilterCompiler.parseInstant(OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC), field)
            .assert().isEqualTo(Instant.EPOCH)
        assertThrows<QuerySchemaValidationException> {
            PostgresDatasetFilterCompiler.parseInstant("not-a-date", field)
        }
        assertThrows<QuerySchemaValidationException> {
            PostgresDatasetFilterCompiler.parseInstant(true, field)
        }
        PostgresDatasetFilterCompiler.toBigDecimalOrNull(1.25f).assert().isEqualTo(BigDecimal("1.25"))
        PostgresDatasetFilterCompiler.toBigDecimalOrNull(Double.NaN).assert().isNull()
        PostgresDatasetFilterCompiler.toBigDecimalOrNull(Float.POSITIVE_INFINITY).assert().isNull()

        val admitted = QueryAdmission.Trusted.list(
            ListQuery(AndFilter(listOf(EqualFilter(QueryField("qty"), 1L)))),
            schema
        )
        val compiler = PostgresDatasetFilterCompiler(admitted, table, SqlParameters())
        assertThrows<QueryExecutionException> { compiler.bindScalar(table.column("qty"), null) }
        assertThrows<QuerySchemaValidationException> { compiler.bindScalar(table.column("score"), Double.NaN) }
        assertThrows<QueryExecutionException> { compiler.bindScalar(table.column("tags"), "x") }
    }

    @Test
    @Suppress("LongMethod")
    fun `compiles float histograms, fixed-offset date histograms, derived expressions, and all having clauses`() {
        val aggQuery = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.Terms(QueryField("status"), "st", missingKey = "unknown"),
                AggregationGroup.Histogram(QueryField("score"), "bucket", 0.5),
                AggregationGroup.DateHistogram(QueryField("epoch_sec"), "day", AggregationDateUnit.DAY, "+08:00"),
            ),
            metrics = listOf(
                AggregationMetric.Count("n", EqualFilter(QueryField("active"), true)),
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("amount")),
                    "sum_amt",
                    EqualFilter(QueryField("active"), true),
                ),
                AggregationMetric.DistinctCount(
                    AggregationExpression.Binary(
                        AggregationExpressionOperator.MULTIPLY,
                        AggregationExpression.Field(QueryField("qty")),
                        AggregationExpression.Constant(2.0),
                    ),
                    "d_qty",
                ),
                AggregationMetric.Any(QueryField("status"), "any_st", EqualFilter(QueryField("active"), true)),
                AggregationMetric.Derived(
                    "d1",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.ADD,
                        DerivedExpression.MetricRef("sum_amt"),
                        DerivedExpression.Constant(1.0),
                    ),
                ),
                AggregationMetric.Derived(
                    "d2",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.SUBTRACT,
                        DerivedExpression.MetricRef("d1"),
                        DerivedExpression.Constant(0.5),
                    ),
                ),
            ),
            having = HavingExpression.And(
                listOf(
                    HavingExpression.Or(
                        listOf(
                            HavingExpression.IsNull("d2", negated = true),
                            HavingExpression.IsNull("d2", negated = false),
                        ),
                    ),
                    HavingExpression.Between.of("sum_amt", BigDecimal.ZERO, BigDecimal.TEN),
                    HavingExpression.In.of("n", listOf(BigDecimal.ONE)),
                ),
            ),
        )
        val admitted = QueryAdmission.Trusted.aggregate(aggQuery, schema)
        val stmt = PostgresDatasetAggregationCompiler(dataset, table).compile(admitted, GroupWindow.First(10))
        stmt.sql.assert()
            .contains(
                "coalesce(",
                "floor(",
                "AT TIME ZONE ?::interval",
                "FILTER (WHERE",
                "IS NOT NULL",
                "IS NULL",
                "= ANY("
            )
        stmt.sql.assert().contains("LIMIT ?")
    }

    @Test
    fun `table metadata caches within ttl, coalesces waiters, handles leader cancellation and rejects invalid identifiers`() {
        runBlocking {
            assertThrows<IllegalArgumentException> { quotePostgresIdentifier("") }
            assertThrows<IllegalArgumentException> { quotePostgresIdentifier("bad\u0000name") }
            quotePostgresIdentifier("a\"b").assert().isEqualTo("\"a\"\"b\"")
            assertThrows<QueryExecutionException> { table.column("nonexistent") }
            table.ownName("id").assert().isEqualTo("_id")
            table.toString().assert().contains("analytics.events")

            // TimestampTz binds finite instants in range (truncated to microseconds) and +/-infinity cleanly.
            val ps = mockk<PreparedStatement>(relaxed = true)
            val now = OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC)
            checkNotNull(SqlParameter.TimestampTz.ofOrNull(Instant.EPOCH)).bind(ps, 1)
            SqlParameter.TimestampTz.INFINITY.bind(ps, 2)
            SqlParameter.TimestampTz.NEGATIVE_INFINITY.bind(ps, 3)
            verify { ps.setObject(1, now) }
            verify { ps.setObject(2, OffsetDateTime.MAX) }
            verify { ps.setObject(3, OffsetDateTime.MIN) }
            SqlParameter.TimestampTz.ofOrNull(SqlParameter.TimestampTz.EARLIEST)
                .assert().isNotNull()
            SqlParameter.TimestampTz.ofOrNull(SqlParameter.TimestampTz.EARLIEST.minusNanos(1))
                .assert().isNull()
            SqlParameter.TimestampTz.ofOrNull(SqlParameter.TimestampTz.LATEST)
                .assert().isNotNull()
            SqlParameter.TimestampTz.ofOrNull(SqlParameter.TimestampTz.LATEST.plusNanos(999))?.value?.toInstant()
                .assert().isEqualTo(SqlParameter.TimestampTz.LATEST)
            SqlParameter.TimestampTz.ofOrNull(SqlParameter.TimestampTz.LATEST.plusNanos(1_000))
                .assert().isNull()

            // TTL cache + reload after expiry + failed load not cached.
            var clockNanos = 0L
            val loads = AtomicInteger(0)
            val meta = PostgresDatasetTableMetadata(Duration.ofSeconds(10), clock = { clockNanos }) {
                val n = loads.incrementAndGet()
                if (n == 2) error("transient failure")
                table
            }
            meta.table().assert().isSameAs(table)
            meta.table().assert().isSameAs(table)
            loads.get().assert().isEqualTo(1)
            clockNanos = Duration.ofSeconds(11).toNanos()
            assertThrows<IllegalStateException> { meta.table() }
            meta.table().assert().isSameAs(table)
            loads.get().assert().isEqualTo(3)

            // Coalescing & leader cancellation handoff.
            val gate = CompletableDeferred<Unit>()
            val leaderEntered = CompletableDeferred<Unit>()
            val attempts = AtomicInteger(0)
            val handoff = PostgresDatasetTableMetadata(Duration.ofMinutes(1)) {
                if (attempts.incrementAndGet() == 1) {
                    leaderEntered.complete(Unit)
                    gate.await()
                }
                table
            }
            val leader = launch { handoff.table() }
            leaderEntered.await()
            val waiter = async { handoff.table() }
            leader.cancel(CancellationException("leader cancelled"))
            waiter.await().assert().isSameAs(table)
            attempts.get().assert().isEqualTo(2)
        }
    }

    @Test
    fun `column expressions classify numeric and non-finite Postgres families`() {
        val cols = listOf(
            PostgresDatasetColumn("txt", "text", NOT_NULL),
            PostgresDatasetColumn("vch", "varchar", NOT_NULL),
            PostgresDatasetColumn("uid", "uuid", NOT_NULL),
            PostgresDatasetColumn("day", "date", NOT_NULL),
            PostgresDatasetColumn("ts_utc", "timestamptz", NOT_NULL),
            PostgresDatasetColumn("ts_local", "timestamp", NOT_NULL),
            PostgresDatasetColumn("cnt", "int8", NOT_NULL),
            PostgresDatasetColumn("flt", "float8", NOT_NULL),
            PostgresDatasetColumn("flt32", "float4", NOT_NULL),
            PostgresDatasetColumn("dec", "numeric", NOT_NULL),
            PostgresDatasetColumn("flg", "bool", NOT_NULL),
            PostgresDatasetColumn("arr", "_text", NOT_NULL),
        )
        cols[6].numeric.assert().isTrue()
        cols[7].numeric.assert().isTrue()
        cols[8].numeric.assert().isTrue()
        cols[9].numeric.assert().isTrue()
        cols[0].numeric.assert().isFalse()
        cols[7].mayHoldNonFinite.assert().isTrue()
        cols[8].mayHoldNonFinite.assert().isTrue()
        cols[9].mayHoldNonFinite.assert().isTrue()
        cols[0].mayHoldNonFinite.assert().isFalse()
        cols[3].mayHoldNonFinite.assert().isFalse()
        cols[6].mayHoldNonFinite.assert().isFalse()
        cols[10].mayHoldNonFinite.assert().isFalse()
        cols[11].mayHoldNonFinite.assert().isFalse()
        PostgresDatasetSchemaAdapter.storageSupport().paging.maxOffsetWindow
            .assert().isEqualTo(PostgresDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW)
    }

    @Test
    fun `strings are read and compared as text, cast from every type but text and varchar`() {
        fun textOf(typeName: String, isEnum: Boolean = false): String =
            PostgresDatasetColumn("c", typeName, NOT_NULL, isEnum).textExpression("\"c\"")

        listOf("bpchar", "citext", "name", "uuid").forEach { textOf(it).assert().isEqualTo("\"c\"::text") }
        textOf("status_enum", isEnum = true).assert().isEqualTo("\"c\"::text")
        listOf("_varchar", "_bpchar").forEach { textOf(it).assert().isEqualTo("\"c\"::text[]") }
        // Bare, for an index on the column; and a column of no strings is not text.
        listOf("text", "varchar", "_text", "int8", "numeric", "bool", "timestamptz").forEach {
            textOf(it).assert().isEqualTo("\"c\"")
        }
    }

    @Test
    fun `in-filter edge cases and numeric scalar conversions handle mismatched and non-finite operands`() {
        val admitted = mockk<AdmittedQuery<*>>(relaxed = true) {
            every { physicalPath(any()) } answers { firstArg<QueryField<*>>().path }
        }
        val parameters = SqlParameters()
        val compiler = PostgresDatasetFilterCompiler(admitted, table, parameters)
        compiler.compile(InFilter(QueryField("utc_ts"), listOf("2025-01-01T00:00:00Z"))).assert().contains("IN (")
        compiler.compile(InFilter(QueryField("status"), listOf(123))).assert().isEqualTo("FALSE")
        compiler.compile(InFilter(QueryField("active"), listOf("not-bool"))).assert().isEqualTo("FALSE")
        compiler.compile(InFilter(QueryField("qty"), listOf("not-int"))).assert().isEqualTo("FALSE")
        compiler.compile(InFilter(QueryField("amount"), listOf("not-dec"))).assert().isEqualTo("FALSE")
        compiler.compile(InFilter(QueryField("score"), listOf("not-float"))).assert().isEqualTo("FALSE")
        compiler.compile(InFilter(QueryField("tags"), listOf("a"))).assert().contains("&&")

        val unsupportedTable = PostgresDatasetTable(
            "analytics",
            "raw",
            listOf(PostgresDatasetColumn("raw_json", "jsonb", NOT_NULL)),
        )
        val unsupportedCompiler = PostgresDatasetFilterCompiler(admitted, unsupportedTable, SqlParameters())
        assertThrows<QuerySchemaValidationException> {
            unsupportedCompiler.compile(InFilter(QueryField("raw_json"), listOf("a")))
        }
        assertThrows<QuerySchemaValidationException> {
            unsupportedCompiler.compile(IsEmptyFilter(QueryField("raw_json")))
        }

        val big = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)
        compiler.bindScalar(PostgresDatasetColumn("cnt", "int8", NOT_NULL), big).assert().isEqualTo("?")
        val floatCol = PostgresDatasetColumn("flt", "float8", NOT_NULL)
        assertThrows<QuerySchemaValidationException> { compiler.bindScalar(floatCol, Double.NaN) }
        assertThrows<QuerySchemaValidationException> { compiler.bindScalar(floatCol, Double.POSITIVE_INFINITY) }

        // Float32 (real/float4) rounds numeric operands to IEEE-754 Float32 and refuses out-of-range/underflow values.
        val float4Col = PostgresDatasetColumn("flt32", "float4", NOT_NULL)
        val float4Params = SqlParameters()
        val float4Table = PostgresDatasetTable("analytics", "f4", listOf(float4Col))
        val float4Compiler = PostgresDatasetFilterCompiler(admitted, float4Table, float4Params)
        float4Compiler.bindScalar(float4Col, 0.1).assert().isEqualTo("?::float4")
        float4Params.values.last().assert().isEqualTo(SqlParameter.Float8(0.1f.toDouble()))
        float4Compiler.bindScalar(float4Col, Float.MIN_VALUE).assert().isEqualTo("?::float4")
        float4Compiler.compile(InFilter(QueryField("flt32"), listOf(0.1, 0.7))).assert().contains("= ANY(?)")
        float4Params.values.last().assert().isEqualTo(SqlParameter.Array("float4", listOf(0.1f, 0.7f)))
        assertThrows<QuerySchemaValidationException> { float4Compiler.bindScalar(float4Col, 1e39) }
        assertThrows<QuerySchemaValidationException> { float4Compiler.bindScalar(float4Col, BigDecimal("1e-50")) }
        assertThrows<QuerySchemaValidationException> {
            float4Compiler.compile(InFilter(QueryField("flt32"), listOf(0.1, 1e39)))
        }
        PostgresDatasetFilterCompiler.toBigDecimalOrNull(1.5f).assert().isEqualByComparingTo(BigDecimal("1.5"))
        PostgresDatasetFilterCompiler.toBigDecimalOrNull(Float.NaN).assert().isNull()
        PostgresDatasetFilterCompiler.toBigDecimalOrNull(Double.NaN).assert().isNull()
        PostgresDatasetFilterCompiler.toBigDecimalOrNull("abc").assert().isNull()
    }

    @Test
    fun `bindScalar refuses mismatched operand kinds instead of binding NULL`() {
        val admitted = mockk<AdmittedQuery<*>>(relaxed = true) {
            every { physicalPath(any()) } answers { firstArg<QueryField<*>>().path }
        }
        val compiler = PostgresDatasetFilterCompiler(admitted, table, SqlParameters())
        assertThrows<QueryExecutionException> {
            compiler.bindScalar(PostgresDatasetColumn("flt", "float8", NOT_NULL), "not-a-number")
        }
        assertThrows<QueryExecutionException> {
            compiler.bindScalar(PostgresDatasetColumn("txt", "text", NOT_NULL), 42)
        }
        assertThrows<QueryExecutionException> {
            compiler.bindScalar(PostgresDatasetColumn("flag", "bool", NOT_NULL), "true")
        }
        assertThrows<QueryExecutionException> {
            compiler.bindScalar(PostgresDatasetColumn("cnt", "int8", NOT_NULL), "42")
        }
        assertThrows<QueryExecutionException> {
            compiler.bindScalar(PostgresDatasetColumn("amt", "numeric", NOT_NULL), "42.5")
        }
    }

    @Test
    fun `integer system filters drop operands past int8 cleanly`() {
        val intTable = PostgresDatasetTable(
            "analytics",
            "int_keys",
            listOf(
                PostgresDatasetColumn("id", "int8", NOT_NULL),
                PostgresDatasetColumn("tenant_id", "int8", NOT_NULL),
            ),
        )
        val admitted = mockk<AdmittedQuery<*>>(relaxed = true) {
            every { systemPath(any()) } returns "id"
        }
        val params = SqlParameters()
        val compiler = PostgresDatasetFilterCompiler(admitted, intTable, params)
        val pastLong = "9223372036854775808"
        compiler.compile(me.ahoo.wow.api.query.IdFilter(pastLong)).assert().isEqualTo("FALSE")
        compiler.compile(me.ahoo.wow.api.query.IdsFilter(listOf(pastLong))).assert().isEqualTo("FALSE")
        compiler.compile(me.ahoo.wow.api.query.IdsFilter(listOf("7", pastLong))).assert().contains("= ANY(?)")
        params.values.single().assert().isEqualTo(SqlParameter.Array("int8", listOf(7L)))
    }

    @Test
    fun `ANY, FIRST and LAST tie order applies protocol NULL ordering`() {
        val query = AggregationQuery(
            metrics = listOf(
                AggregationMetric.Any(QueryField("status"), "any_status"),
                AggregationMetric.First(QueryField("status"), "first_status", orderBy = QueryField("qty")),
                AggregationMetric.Last(QueryField("status"), "last_status", orderBy = QueryField("qty")),
            ),
        )
        val admitted = QueryAdmission.Trusted.aggregate(query, schema)
        val sql = PostgresDatasetAggregationCompiler(dataset, table).compile(admitted, GroupWindow.First(10)).sql
        // The record's key: the identity, then the tenant it is unique in.
        val id = "(t.\"id\"::text COLLATE \"C\")"
        val tenant = "(t.\"tenant_id\" COLLATE \"C\")"
        sql.assert()
            .contains(
                "ORDER BY $id ASC NULLS FIRST, $tenant ASC NULLS FIRST)",
                "ORDER BY t.\"qty\" ASC NULLS FIRST, $id ASC NULLS FIRST, $tenant ASC NULLS FIRST)",
                "ORDER BY t.\"qty\" DESC NULLS LAST, $id DESC NULLS LAST, $tenant DESC NULLS LAST)",
            )
    }
}
