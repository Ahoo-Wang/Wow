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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/**
 * Unit SQL and schema-adapter tests for ClickHouse query correctness:
 * - TERMS over UUID/Enum columns using string comparison order and nullable missingKey type alignment;
 * - 256-bit integer SUM overflow guards vs AVG Float64 promotion;
 * - ungrouped constant Derived metric non-empty inner SELECT;
 * - honest Float64 AVG rounding across all integer widths;
 * - epoch date-function range guards across time units and timezones.
 */
class ClickHouseQueryCorrectnessTest {
    @Test
    fun `TERMS on UUID and Enum uses toString for string ordering and aligns nullable missingKey`() {
        compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("uid"), "uid")),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(Sort(QueryField("uid"), Sort.Direction.ASC)),
            ),
            GroupWindow.First(5),
        ).assert().contains("SELECT toString(`uid`) AS __g0, count() AS __m0")

        compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("status8"), "status8")),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        ).assert().contains("SELECT toString(`status8`) AS __g0, count() AS __m0")

        compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("nullable_uid"), "uid", missingKey = "missing")),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        ).assert().contains("ifNull(toString(`nullable_uid`), {p0:String}) AS __g0")

        compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("nullable_enum8"), "e8", missingKey = "none")),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        ).assert().contains("ifNull(toString(`nullable_enum8`), {p0:String}) AS __g0")

        compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("nullable_enum16"), "e16", missingKey = "none")),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        ).assert().contains("ifNull(toString(`nullable_enum16`), {p0:String}) AS __g0")
    }

    @Test
    fun `256-bit integer SUM emits exact limb overflow guards while AVG widens to Float64 and MIN MAX stay exact`() {
        listOf("i256", "u256").forEach { col ->
            val sumSql = compile(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField(col)),
                            "total",
                        ),
                    ),
                ),
            )
            sumSql.assert().describedAs(col)
                .contains("sumOrNull(`$col`) AS __m0", "HAVING throwIf(", "overflowed 256-bit integer SUM")

            val filteredSumSql = compile(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField(col)),
                            "filteredTotal",
                            me.ahoo.wow.api.query.EqualFilter(QueryField("tenant_id"), "t1"),
                        ),
                    ),
                ),
            )
            filteredSumSql.assert().describedAs("$col filtered")
                .contains("sumIfOrNull(`$col`", "if(ifNull(", "overflowed 256-bit integer SUM")

            compile(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.AVG,
                            AggregationExpression.Field(QueryField(col)),
                            "mean",
                        ),
                    ),
                ),
            ).assert().describedAs(col).contains("avgOrNull(toFloat64(`$col`)) AS __m0")

            compile(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.MIN,
                            AggregationExpression.Field(QueryField(col)),
                            "low",
                        ),
                        AggregationMetric.Numeric(
                            AggregationFunction.MAX,
                            AggregationExpression.Field(QueryField(col)),
                            "high",
                        ),
                    ),
                ),
            ).assert().describedAs(col).contains("minOrNull(`$col`) AS __m0", "maxOrNull(`$col`) AS __m1")
        }
    }

    @Test
    fun `ungrouped constant Derived metric emits non-empty aggregating inner SELECT`() {
        val sql = compile(
            AggregationQuery(
                metrics = listOf(AggregationMetric.Derived("seven", DerivedExpression.Constant(7.0))),
            ),
            GroupWindow.First(1),
        )
        sql.assert()
            .contains("SELECT toFloat64(7.0) AS `seven` FROM (SELECT count() AS __rows FROM")
            .doesNotContain("FROM (SELECT  FROM")
    }

    @Test
    fun `every integer width declares AVG DOUBLE rounding while keeping SUM exact`() {
        val expected = mapOf(AggregationFunction.AVG to NumericArithmetic.DOUBLE)
        listOf("i8", "u8", "i16", "u16", "i32", "u32", "i64", "u64", "i128", "u128", "i256", "u256").forEach { col ->
            SCHEMA.field(QueryField(col))!!.rounding.assert().describedAs(col).isEqualTo(expected)
        }
        SCHEMA.field(QueryField("f32"))!!.rounding.assert().isEqualTo(
            mapOf(
                AggregationFunction.SUM to NumericArithmetic.DOUBLE,
                AggregationFunction.AVG to NumericArithmetic.DOUBLE,
            ),
        )
    }

    @Test
    fun `date-bucketing epoch columns emit timezone-aware range guards`() {
        val utcSql = compile(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(QueryField("epoch_s"), "day", AggregationDateUnit.DAY, "UTC")
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        utcSql.assert()
            .contains("toInt256(`epoch_s`) < toInt256('-2208988800')")
            .contains("toInt256(`epoch_s`) > toInt256('10413791999')")
            .contains("throwIf(")

        val nySql = compile(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DatePart(
                        QueryField("epoch_s"),
                        "hr",
                        AggregationDatePart.HOUR_OF_DAY,
                        "America/New_York"
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        // 1900-01-01 00:00:00 America/New_York is 1900-01-01T05:00:00Z = -2208970800 s.
        nySql.assert()
            .contains("toInt256(`epoch_s`) < toInt256('-2208970800')")
            .contains("toInt256(`epoch_s`) > toInt256('10413791999')")

        val shSql = compile(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(
                        QueryField("epoch_s"),
                        "day",
                        AggregationDateUnit.DAY,
                        "Asia/Shanghai"
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        // 2299-12-31 23:59:59 Asia/Shanghai (+08:00) is 2299-12-31T15:59:59Z = 10413763199 s.
        shSql.assert()
            .contains("toInt256(`epoch_s`) < toInt256('-2208988800')")
            .contains("toInt256(`epoch_s`) > toInt256('10413763199')")
    }

    @Test
    fun `date-bucketing epoch guards handle unsigned wide integers and keep representable fractional-DST buckets`() {
        // UInt256 epoch compares in UInt256; UInt64 nanoseconds widens to Int128; Lord Howe keeps 1900-01-01T00:00Z.
        val u256Sql = compile(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(QueryField("u256_s"), "day", AggregationDateUnit.DAY, "UTC"),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        u256Sql.assert().contains("toUInt256(`u256_s`) > toUInt256('10413791999')")

        val u64NsSql = compile(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(
                        QueryField("u64_ns"),
                        "hr",
                        AggregationDateUnit.HOUR,
                        "Australia/Lord_Howe",
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        u64NsSql.assert()
            .contains("toInt64(intDiv(toInt128(`u64_ns`), 1000000)")
            .contains("toInt256(`u64_ns`) < toInt256('-2208988800000000000')")
    }

    private fun compile(query: AggregationQuery, window: GroupWindow = GroupWindow.All): String {
        val admitted = QueryAdmission.Trusted.aggregate(query, SCHEMA)
        return ClickHouseAggregationCompiler(admitted, TABLE, TABLE.qualifiedName).compile(window).sql
    }

    private companion object {
        val TABLE = ClickHouseTable(
            "bi",
            "correctness",
            "MergeTree",
            listOf(
                ClickHouseColumn("id", "String"),
                ClickHouseColumn("tenant_id", "String"),
                ClickHouseColumn("uid", "UUID"),
                ClickHouseColumn("nullable_uid", "Nullable(UUID)"),
                ClickHouseColumn("status8", "Enum8('z' = 1, 'a' = 2)"),
                ClickHouseColumn("nullable_enum8", "Nullable(Enum8('z' = 1, 'a' = 2))"),
                ClickHouseColumn("nullable_enum16", "Nullable(Enum16('z' = 1, 'a' = 2))"),
                ClickHouseColumn("i8", "Int8"),
                ClickHouseColumn("u8", "UInt8"),
                ClickHouseColumn("i16", "Int16"),
                ClickHouseColumn("u16", "UInt16"),
                ClickHouseColumn("i32", "Int32"),
                ClickHouseColumn("u32", "UInt32"),
                ClickHouseColumn("i64", "Int64"),
                ClickHouseColumn("u64", "UInt64"),
                ClickHouseColumn("i128", "Int128"),
                ClickHouseColumn("u128", "UInt128"),
                ClickHouseColumn("i256", "Int256"),
                ClickHouseColumn("u256", "UInt256"),
                ClickHouseColumn("f32", "Float32"),
                ClickHouseColumn("epoch_s", "Int64"),
                ClickHouseColumn("u256_s", "UInt256"),
                ClickHouseColumn("u64_ns", "UInt64"),
            ),
        )

        val DATASET: QueryDataset = QueryDataset.of(DatasetName.of("bi", "correctness")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.correctness"))
            listOf("id", "tenant_id", "uid", "status8").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            listOf("nullable_uid", "nullable_enum8", "nullable_enum16").forEach {
                field(it) { types(QueryValueType.STRING) }
            }
            listOf("i8", "u8", "i16", "u16", "i32", "u32", "i64", "u64", "i128", "u128", "i256", "u256").forEach {
                field(it) {
                    types(QueryValueType.INTEGER)
                    nullable(false)
                }
            }
            field("f32") {
                types(QueryValueType.DECIMAL)
                nullable(false)
            }
            field("epoch_s") {
                types(QueryValueType.INTEGER)
                nullable(false)
                temporalEpoch(TimeUnit.SECONDS)
            }
            field("u256_s") {
                types(QueryValueType.INTEGER)
                nullable(false)
                temporalEpoch(TimeUnit.SECONDS)
            }
            field("u64_ns") {
                types(QueryValueType.INTEGER)
                nullable(false)
                temporalEpoch(TimeUnit.NANOSECONDS)
            }
        }

        val SCHEMA by lazy {
            ClickHouseQueryFixtures.schema(
                ClickHouseQueryFixtures.adapter(DATASET, ClickHouseDatasetStorage("bi", "correctness")) { TABLE },
                DATASET,
            )
        }
    }
}
