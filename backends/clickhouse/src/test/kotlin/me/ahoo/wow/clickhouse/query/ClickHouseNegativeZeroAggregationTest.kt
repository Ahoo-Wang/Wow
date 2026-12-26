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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Verifies that [ClickHouseAggregationCompiler] normalizes `-0.0` to `+0.0` across `TERMS`, `HISTOGRAM`, and
 * `DISTINCT_COUNT` inputs for computed float expressions and `Float64`/`Float32` columns while leaving non-float
 * columns untouched (#11281).
 */
class ClickHouseNegativeZeroAggregationTest {
    @Test
    fun `normalizes float64 and float32 expressions and columns across terms and histogram`() {
        val termsExprSql = compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(alias = "k", expression = PRODUCT)),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        termsExprSql.assert().contains(
            "ifNotFinite((toFloat64(`amount`) * toFloat64(`quantity`)), NULL) + toFloat64(0)) AS __g0",
        )

        val histExprSql = compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Histogram(alias = "b", interval = 1.0, expression = PRODUCT)),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        histExprSql.assert().contains(
            "ifNotFinite(floor(ifNotFinite((toFloat64(`amount`) * toFloat64(`quantity`)), NULL) / toFloat64(1.0)) " +
                "* toFloat64(1.0), NULL) + toFloat64(0)) AS __g0",
        )

        val histFloat64Sql = compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Histogram(field = RATE64, alias = "b", interval = 1.0)),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        histFloat64Sql.assert().contains(
            "ifNotFinite(floor(toFloat64(`rate64`) / toFloat64(1.0)) * toFloat64(1.0), NULL) + toFloat64(0)) AS __g0",
        )

        val histFloat32Sql = compile(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Histogram(field = RATE32, alias = "b", interval = 1.0)),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        histFloat32Sql.assert().contains(
            "ifNotFinite(floor(toFloat64(`rate32`) / toFloat64(1.0)) * toFloat64(1.0), NULL) + toFloat64(0)) AS __g0",
        )
    }

    @Test
    fun `normalizes float64 and float32 expressions and columns in distinct count`() {
        val distinctSql = compile(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.DistinctCount(PRODUCT, "d_expr"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(RATE64), "d_f64"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(NULLABLE_RATE64), "d_nf64"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(RATE32), "d_f32"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(NULLABLE_RATE32), "d_nf32"),
                    AggregationMetric.DistinctCount(
                        AggregationExpression.Field(RATE64),
                        "d_filtered",
                        filter = NotEqualFilter(CITY, "skip"),
                    ),
                ),
            ),
        )
        distinctSql.assert()
            .contains(
                "uniqExact((ifNotFinite((toFloat64(`amount`) * toFloat64(`quantity`)), NULL) + toFloat64(0))) AS __m0",
            )
            .contains("uniqExact((`rate64` + toFloat64(0))) AS __m1")
            .contains("uniqExact((`nullable_rate64` + toFloat64(0))) AS __m2")
            .contains("uniqExact(if(`rate32` = 0, toFloat32(0), `rate32`)) AS __m3")
            .contains("uniqExact(if(`nullable_rate32` = 0, toFloat32(0), `nullable_rate32`)) AS __m4")
            .contains("uniqExactIf((`rate64` + toFloat64(0)),")
    }

    @Test
    fun `leaves non-float terms, decimal histograms and non-float distinct counts untouched`() {
        val sql = compile(
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.Terms(CITY, "city"),
                    AggregationGroup.Histogram(field = AMOUNT, alias = "band", interval = 10.0),
                ),
                metrics = listOf(
                    AggregationMetric.DistinctCount(AggregationExpression.Field(CITY), "cities"),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(QUANTITY), "quantities"),
                ),
            ),
        )
        sql.assert()
            .contains("SELECT `city` AS __g0")
            .contains("uniqExact(`city`) AS __m0")
            .contains("uniqExact(`quantity`) AS __m1")
            .doesNotContain("+ toFloat64(0)")
            .doesNotContain("toFloat32(0)")
    }

    @Test
    fun `binds both positive and negative zero bit patterns for float IN and NOT_IN filters`() {
        fun where(filter: FilterExpression): Pair<String, Map<String, Any>> {
            val admitted = QueryAdmission.Trusted.count(CountQuery(filter), SCHEMA)
            val params = SqlParameters()
            val sql = ClickHouseFilterCompiler(admitted, TABLE, params).compile(admitted.query.filter)
            return sql to params.statement(sql).parameters
        }

        val (in64Sql, in64Params) = where(InFilter(RATE64, listOf(0.0, 1.5)))
        in64Sql.assert().isEqualTo(
            "`rate64` IN (reinterpretAsFloat64({p0:UInt64}), reinterpretAsFloat64({p1:UInt64}), " +
                "reinterpretAsFloat64({p2:UInt64}))",
        )
        in64Params.values.toList().assert().containsExactly(
            0.0.toRawBits().toULong().toString(),
            (-0.0).toRawBits().toULong().toString(),
            1.5.toRawBits().toULong().toString(),
        )

        val (notIn32Sql, notIn32Params) = where(NotInFilter(NULLABLE_RATE32, listOf(-0.0)))
        notIn32Sql.assert().isEqualTo(
            "(`nullable_rate32` NOT IN (reinterpretAsFloat32({p0:UInt32}), reinterpretAsFloat32({p1:UInt32})) " +
                "OR isNull(`nullable_rate32`))",
        )
        notIn32Params.values.toList().assert().containsExactly(
            0.0f.toRawBits().toUInt().toString(),
            (-0.0f).toRawBits().toUInt().toString(),
        )

        val (nonZero32Sql, nonZero32Params) = where(InFilter(RATE32, listOf(1.5)))
        nonZero32Sql.assert().isEqualTo("`rate32` IN (reinterpretAsFloat32({p0:UInt32}))")
        nonZero32Params.values.toList().assert().containsExactly(1.5f.toRawBits().toUInt().toString())
    }

    @Test
    fun `binds both positive and negative zero bit patterns for float EQ and NE zero filters (#11291)`() {
        fun where(filter: FilterExpression): Pair<String, Map<String, Any>> {
            val admitted = QueryAdmission.Trusted.count(CountQuery(filter), SCHEMA)
            val params = SqlParameters()
            val sql = ClickHouseFilterCompiler(admitted, TABLE, params).compile(admitted.query.filter)
            return sql to params.statement(sql).parameters
        }

        val zeroBits64 = listOf(
            0.0.toRawBits().toULong().toString(),
            (-0.0).toRawBits().toULong().toString(),
        )
        val zeroBits32 = listOf(
            0.0f.toRawBits().toUInt().toString(),
            (-0.0f).toRawBits().toUInt().toString(),
        )

        listOf<Any>(0, 0L, 0.0, -0.0, BigDecimal.ZERO, BigDecimal("0.00")).forEach { zero ->
            val (eq64Sql, eq64Params) = where(EqualFilter(RATE64, zero))
            eq64Sql.assert().describedAs("EQ64 $zero")
                .isEqualTo("`rate64` IN (reinterpretAsFloat64({p0:UInt64}), reinterpretAsFloat64({p1:UInt64}))")
            eq64Params.values.toList().assert().containsExactlyElementsOf(zeroBits64)

            val (ne64Sql, ne64Params) = where(NotEqualFilter(RATE64, zero))
            ne64Sql.assert().describedAs("NE64 $zero")
                .isEqualTo("`rate64` NOT IN (reinterpretAsFloat64({p0:UInt64}), reinterpretAsFloat64({p1:UInt64}))")
            ne64Params.values.toList().assert().containsExactlyElementsOf(zeroBits64)
        }

        val (neNullable64Sql, neNullable64Params) = where(NotEqualFilter(NULLABLE_RATE64, 0.0))
        neNullable64Sql.assert().isEqualTo(
            "(`nullable_rate64` NOT IN (reinterpretAsFloat64({p0:UInt64}), reinterpretAsFloat64({p1:UInt64})) " +
                "OR isNull(`nullable_rate64`))",
        )
        neNullable64Params.values.toList().assert().containsExactlyElementsOf(zeroBits64)

        val (eq32Sql, eq32Params) = where(EqualFilter(RATE32, -0.0f))
        eq32Sql.assert()
            .isEqualTo("`rate32` IN (reinterpretAsFloat32({p0:UInt32}), reinterpretAsFloat32({p1:UInt32}))")
        eq32Params.values.toList().assert().containsExactlyElementsOf(zeroBits32)

        val (neNullable32Sql, neNullable32Params) = where(NotEqualFilter(NULLABLE_RATE32, BigDecimal.ZERO))
        neNullable32Sql.assert().isEqualTo(
            "(`nullable_rate32` NOT IN (reinterpretAsFloat32({p0:UInt32}), reinterpretAsFloat32({p1:UInt32})) " +
                "OR isNull(`nullable_rate32`))",
        )
        neNullable32Params.values.toList().assert().containsExactlyElementsOf(zeroBits32)

        val (eqLcSql, eqLcParams) = where(EqualFilter(LC_RATE64, 0.0))
        eqLcSql.assert()
            .isEqualTo("`lc_rate64` IN (reinterpretAsFloat64({p0:UInt64}), reinterpretAsFloat64({p1:UInt64}))")
        eqLcParams.values.toList().assert().containsExactlyElementsOf(zeroBits64)

        val (neLcNullableSql, neLcNullableParams) = where(NotEqualFilter(LC_NULLABLE_RATE64, -0.0))
        neLcNullableSql.assert().isEqualTo(
            "(`lc_nullable_rate64` NOT IN (reinterpretAsFloat64({p0:UInt64}), reinterpretAsFloat64({p1:UInt64})) " +
                "OR isNull(`lc_nullable_rate64`))",
        )
        neLcNullableParams.values.toList().assert().containsExactlyElementsOf(zeroBits64)

        // Non-zero EQ/NE and ordering comparisons keep a single bound parameter.
        val (eqNonZeroSql, eqNonZeroParams) = where(EqualFilter(RATE64, 1.5))
        eqNonZeroSql.assert().isEqualTo("`rate64` = reinterpretAsFloat64({p0:UInt64})")
        eqNonZeroParams.values.toList().assert().containsExactly(1.5.toRawBits().toULong().toString())

        val (neNonZeroSql, neNonZeroParams) = where(NotEqualFilter(NULLABLE_RATE32, 1.5))
        neNonZeroSql.assert()
            .isEqualTo("(`nullable_rate32` != reinterpretAsFloat32({p0:UInt32}) OR isNull(`nullable_rate32`))")
        neNonZeroParams.values.toList().assert().containsExactly(1.5f.toRawBits().toUInt().toString())

        val (gtZeroSql, gtZeroParams) = where(GreaterThanFilter(RATE64, 0.0))
        gtZeroSql.assert().isEqualTo("`rate64` > reinterpretAsFloat64({p0:UInt64})")
        gtZeroParams.values.toList().assert().containsExactly(0.0.toRawBits().toULong().toString())
    }

    private fun compile(query: AggregationQuery): String {
        val admitted = QueryAdmission.Trusted.aggregate(query, SCHEMA)
        return ClickHouseAggregationCompiler(admitted, TABLE, TABLE.qualifiedName).compile(GroupWindow.All).sql
    }

    private companion object {
        val CITY = QueryField("city")
        val AMOUNT = QueryField("amount")
        val QUANTITY = QueryField("quantity")
        val PRODUCT = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Field(QUANTITY),
        )
        val RATE64 = QueryField("rate64")
        val NULLABLE_RATE64 = QueryField("nullable_rate64")
        val RATE32 = QueryField("rate32")
        val NULLABLE_RATE32 = QueryField("nullable_rate32")
        val LC_RATE64 = QueryField("lc_rate64")
        val LC_NULLABLE_RATE64 = QueryField("lc_nullable_rate64")

        val TABLE = ClickHouseTable(
            "bi",
            "signed_zero_sql",
            "MergeTree",
            listOf(
                ClickHouseColumn("id", "String"),
                ClickHouseColumn("tenant_id", "String"),
                ClickHouseColumn("city", "String"),
                ClickHouseColumn("amount", "Decimal(18, 2)"),
                ClickHouseColumn("quantity", "Int64"),
                ClickHouseColumn("rate64", "Float64"),
                ClickHouseColumn("nullable_rate64", "Nullable(Float64)"),
                ClickHouseColumn("rate32", "Float32"),
                ClickHouseColumn("nullable_rate32", "Nullable(Float32)"),
                ClickHouseColumn("lc_rate64", "LowCardinality(Float64)"),
                ClickHouseColumn("lc_nullable_rate64", "LowCardinality(Nullable(Float64))"),
            ),
        )

        val DATASET = QueryDataset.of(AggregateType("bi", "signed_zero_sql")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.signed_zero_sql"))
            listOf("id", "tenant_id", "city").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            listOf("amount", "rate64", "rate32", "lc_rate64").forEach {
                field(it) {
                    types(QueryValueType.DECIMAL)
                    nullable(false)
                }
            }
            listOf("nullable_rate64", "nullable_rate32", "lc_nullable_rate64").forEach {
                field(it) {
                    types(QueryValueType.DECIMAL)
                    nullable(true)
                }
            }
            field("quantity") {
                types(QueryValueType.INTEGER)
                nullable(false)
            }
        }

        val SCHEMA = ClickHouseQueryFixtures.schema(
            ClickHouseQueryFixtures.adapter(DATASET, ClickHouseDatasetStorage("bi", "signed_zero_sql")) { TABLE },
            DATASET,
        )
    }
}
