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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AfterNowFilter
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.BeforeNowFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.EarlierDaysFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.ExpiringSingleFlight
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant

/**
 * Verifies that PostgreSQL dataset filter compilation refuses temporal operands outside PostgreSQL/pgjdbc's bindable
 * finite range (`-4712-01-01T00:00:00Z` .. `+294276-12-31T23:59:59.999999Z`) with [QueryViolation.StorageUnsupported]
 * instead of letting pgjdbc silently send `-infinity` or failing inside PostgreSQL (#11169).
 */
class PostgresDatasetTemporalBoundsTest {
    private val table = PostgresDatasetTable(
        schema = "analytics",
        name = "events",
        columns = listOf(
            PostgresDatasetColumn("id", "text", NOT_NULL),
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("day", "date", NULLABLE),
            PostgresDatasetColumn("local_ts", "timestamp", NULLABLE),
            PostgresDatasetColumn("utc_ts", "timestamptz", NULLABLE),
        ),
    )

    private val dataset = QueryDataset.of(DatasetName.of("shop", "events")) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "analytics.events"))
        listOf("id", "tenant_id").forEach {
            field(it) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        TEMPORAL_FIELDS.forEach {
            field(it) {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
                nullable(true)
            }
        }
    }

    private val schema: QueryModelSchema = runBlocking {
        val adapter = PostgresDatasetSchemaAdapter(
            dataset,
            ExpiringSingleFlight(Duration.ofMinutes(1)) { table },
        )
        val compiler = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
        compiler.compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), adapter).schema()
    }

    private fun compileFilter(filter: FilterExpression): List<SqlParameter> {
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), schema)
        val params = SqlParameters()
        PostgresDatasetFilterCompiler(admitted, table, params).compile(admitted.query.filter)
        return params.values.toList()
    }

    private fun assertStorageUnsupported(field: QueryField<*>, block: () -> Unit) {
        val error = assertThrows<QuerySchemaValidationException>(block)
        val violation = error.violation
        violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
        val unsupported = violation as QueryViolation.StorageUnsupported
        unsupported.field.assert().isEqualTo(field)
        unsupported.feature.assert().contains(EARLIEST_TEXT, LATEST_TEXT)
    }

    @Test
    fun `refuses out-of-range temporal comparison operands across date, timestamp and timestamptz`() {
        val outOfRangeExact = listOf(
            "-4713-12-31T23:59:59.999999999Z",
            "-4713-12-31T23:59:59.999999Z",
            "-4713-12-01T00:00:00Z",
            "-9999-01-01T00:00:00Z",
            "+294277-01-01T00:00:00Z",
        )
        val outOfRangeNext = listOf(
            "-4713-12-31T23:59:58.999Z",
            "-4713-12-01T00:00:00Z",
            "-9999-01-01T00:00:00Z",
            "+294276-12-31T23:59:59.999Z",
            "+294276-12-31T23:59:59.999999Z",
            "+294276-12-31T23:59:59.999999999Z",
            "+294277-01-01T00:00:00Z",
        )
        TEMPORAL_FIELDS.forEach { name ->
            val field = QueryField(name)
            outOfRangeExact.forEach { value ->
                listOf(
                    EqualFilter(field, value),
                    NotEqualFilter(field, value),
                    GreaterThanOrEqualFilter(field, value),
                    LessThanFilter(field, value),
                ).forEach { filter ->
                    assertStorageUnsupported(field) { compileFilter(filter) }
                }
            }
            outOfRangeNext.forEach { value ->
                listOf(
                    GreaterThanFilter(field, value),
                    LessThanOrEqualFilter(field, value),
                ).forEach { filter ->
                    assertStorageUnsupported(field) { compileFilter(filter) }
                }
            }
        }
    }

    @Test
    fun `refuses out-of-range temporal membership, range, relative and metric filters`() {
        TEMPORAL_FIELDS.forEach { name ->
            val field = QueryField(name)
            listOf(
                InFilter(field, listOf("2025-01-01T00:00:00Z", "-4713-12-01T00:00:00Z")),
                InFilter(field, listOf("2025-01-01T00:00:00Z", "+294277-01-01T00:00:00Z")),
                NotInFilter(field, listOf("2025-01-01T00:00:00Z", "-4713-12-01T00:00:00Z")),
                NotInFilter(field, listOf("2025-01-01T00:00:00Z", "+294277-01-01T00:00:00Z")),
                BetweenFilter(field, "-4713-12-01T00:00:00Z", "2025-01-01T00:00:00Z"),
                BetweenFilter(field, "2025-01-01T00:00:00Z", "+294277-01-01T00:00:00Z"),
                RecentDaysFilter.of(field, 3_000_000),
                EarlierDaysFilter.of(field, 3_000_000),
                BeforeNowFilter.of(field, "-P3000000D"),
                BeforeNowFilter.of(field, "P110000000D"),
                AfterNowFilter.of(field, "-P3000000D"),
                AfterNowFilter.of(field, "P110000000D"),
            ).forEach { filter ->
                assertStorageUnsupported(field) { compileFilter(filter) }
            }
            val aggregate = AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Count(
                        alias = "count",
                        filter = GreaterThanOrEqualFilter(field, "-9999-01-01T00:00:00Z"),
                    ),
                ),
            )
            val admittedAgg = QueryAdmission.Trusted.aggregate(aggregate, schema)
            assertStorageUnsupported(field) {
                PostgresDatasetAggregationCompiler(dataset, table).compile(admittedAgg, GroupWindow.First(10))
            }
        }
    }

    @Test
    fun `accepts temporal filter operands at exact Postgres finite boundaries`() {
        TEMPORAL_FIELDS.forEach { name ->
            val field = QueryField(name)
            listOf(
                EqualFilter(field, EARLIEST_TEXT),
                NotEqualFilter(field, EARLIEST_TEXT),
                InFilter(field, listOf(EARLIEST_TEXT)),
                NotInFilter(field, listOf(EARLIEST_TEXT)),
                GreaterThanOrEqualFilter(field, EARLIEST_TEXT),
                LessThanFilter(field, EARLIEST_TEXT),
                GreaterThanFilter(field, EARLIEST_TEXT),
                LessThanOrEqualFilter(field, EARLIEST_TEXT),
                BetweenFilter(field, EARLIEST_TEXT, LATEST_TEXT),
                GreaterThanFilter(field, "-4713-12-31T23:59:59.999999Z"),
                LessThanOrEqualFilter(field, "-4713-12-31T23:59:59.999999Z"),
                GreaterThanFilter(field, "+294276-12-31T23:59:59.998Z"),
                LessThanOrEqualFilter(field, "+294276-12-31T23:59:59.998Z"),
            ).forEach { filter ->
                compileFilter(filter).assert().isNotEmpty()
            }
            listOf(
                "+294276-12-31T23:59:59.999Z",
                LATEST_TEXT,
                "+294276-12-31T23:59:59.999999999Z",
            ).forEach { upper ->
                listOf(
                    EqualFilter(field, upper),
                    NotEqualFilter(field, upper),
                    InFilter(field, listOf(upper)),
                    NotInFilter(field, listOf(upper)),
                    GreaterThanOrEqualFilter(field, upper),
                    LessThanFilter(field, upper),
                ).forEach { filter ->
                    compileFilter(filter).assert().isNotEmpty()
                }
            }
        }
    }

    @Test
    fun `bindScalar rejects extreme and sub-microsecond out-of-range instants without DateTimeException`() {
        val admitted = mockk<AdmittedQuery<*>>(relaxed = true) {
            every { physicalPath(any()) } answers { firstArg<QueryField<*>>().path }
        }
        val column = table.column("utc_ts")
        val field = QueryField("utc_ts")
        val compiler = PostgresDatasetFilterCompiler(admitted, table, SqlParameters())
        listOf<Any>(
            "-999999999-01-01T00:00:00+18:00",
            "+999999999-12-31T23:59:59-18:00",
            EARLIEST.minusNanos(1),
            LATEST.plusNanos(1_000),
        ).forEach { bad ->
            assertStorageUnsupported(field) { compiler.bindScalar(column, bad, field) }
        }
        // 999 nanoseconds past LATEST truncates down to LATEST and binds cleanly.
        val params = SqlParameters()
        val okCompiler = PostgresDatasetFilterCompiler(admitted, table, params)
        okCompiler.bindScalar(column, LATEST.plusNanos(999), field).assert().isEqualTo("?")
        (params.values.single() as SqlParameter.TimestampTz).value.toInstant().assert().isEqualTo(LATEST)
    }

    private companion object {
        val TEMPORAL_FIELDS = listOf("day", "local_ts", "utc_ts")
        const val EARLIEST_TEXT = "-4712-01-01T00:00:00Z"
        const val LATEST_TEXT = "+294276-12-31T23:59:59.999999Z"
        val EARLIEST: Instant = Instant.parse(EARLIEST_TEXT)
        val LATEST: Instant = Instant.parse(LATEST_TEXT)
    }
}
