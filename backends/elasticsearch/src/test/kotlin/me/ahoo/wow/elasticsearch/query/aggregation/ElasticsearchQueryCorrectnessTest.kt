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

package me.ahoo.wow.elasticsearch.query.aggregation

import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch._types.mapping.RuntimeFieldType
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.dsl.aggregationQuery
import me.ahoo.wow.elasticsearch.query.ElasticsearchFilterCompiler
import me.ahoo.wow.elasticsearch.query.aggregationTestSchema
import me.ahoo.wow.elasticsearch.query.compile
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapterFixtures
import me.ahoo.wow.query.schema.IntegerWidth
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test

/**
 * Unit tests for Elasticsearch query correctness:
 * - unsigned_long sign-bit correction in RuntimeExpressionCompiler;
 * - internal metric sub-aggregation naming preventing _count/_key sort marker collisions;
 * - INT32 SUM/AVG double rounding honesty;
 * - signed zero -0.0/+0.0 canonicalization before Terms, Histogram, and DistinctCount bucketing.
 */
internal class ElasticsearchQueryCorrectnessTest : ElasticsearchAggregationCompilerFixtures() {
    @Test
    fun `unsigned_long expression fields apply sign-bit correction in filters, groups, and metrics`() {
        val unsignedSchema = ElasticsearchQuerySchemaAdapterFixtures.bind(
            ElasticsearchQuerySchemaAdapterFixtures.logical(
                "big" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.INTEGER)),
            ),
            TypeMapping.of { mapping -> mapping.properties("big") { field -> field.unsignedLong { it } } },
        )
        val filter = ElasticsearchFilterCompiler.compile(
            ExpressionFilter(AggregationExpression.Field(QueryField("big")), ComparisonOperator.GT, 0.0),
            unsignedSchema,
        )
        requireNotNull(filter.script().script().source()).scriptString().assert()
            .contains("< 0L ? (double) ((", ">>> 1) | (", "& 1L)) * 2.0")

        val plan = compiler.compile(
            aggregationQuery {
                terms(field("big") + constant(0.0), "bucket")
                sum(field("big") * constant(1.0), "total")
            },
            unsignedSchema,
        )
        plan.runtimeMappings.values.forEach { runtime ->
            requireNotNull(runtime.script()?.source()).scriptString().assert()
                .contains("< 0L ? (double) ((", ">>> 1) | (", "& 1L)) * 2.0")
        }
    }

    @Test
    fun `filtered COUNT and DISTINCT_COUNT aliased _count or _key never collide with ES sort markers`() {
        val topNSchema = aggregationTestSchema()
        listOf("_count", "_key").forEach { alias ->
            val filteredCountPlan = ElasticsearchAggregationCompiler.compile(
                aggregationQuery {
                    terms("state.product", "product")
                    count(alias) { "deleted" eq false }
                    sort { alias.desc() }
                    limit(3)
                },
                topNSchema,
            )
            filteredCountPlan.metricOrder.map { it.name() to it.value() }.assert().containsExactly(
                metricFilterAggregationName(alias) to SortOrder.Desc,
                "_key" to SortOrder.Asc,
            )

            val distinctPlan = ElasticsearchAggregationCompiler.compile(
                aggregationQuery {
                    terms("state.product", "product")
                    distinctCount("state.value", alias)
                    sort { alias.desc() }
                    limit(3)
                },
                topNSchema,
            )
            distinctPlan.metricOrder.map { it.name() to it.value() }.assert().containsExactly(
                metricAggregationName(alias) to SortOrder.Desc,
                "_key" to SortOrder.Asc,
            )
        }
    }

    @Test
    fun `INT32 fields declare SUM and AVG as DOUBLE rounding while keeping MIN and MAX exact`() {
        val bound = ElasticsearchQuerySchemaAdapterFixtures.bind(
            ElasticsearchQuerySchemaAdapterFixtures.logical(
                "i32" to QueryValueSchema(
                    QueryValueKind.SCALAR,
                    valueTypes = setOf(QueryValueType.INTEGER),
                    integerWidth = IntegerWidth.INT32,
                ),
                "mappedShort" to QueryValueSchema(
                    QueryValueKind.SCALAR,
                    valueTypes = setOf(QueryValueType.INTEGER),
                    integerWidth = IntegerWidth.INT64,
                ),
            ),
            TypeMapping.of { m ->
                m.properties("i32") { it.long_ { p -> p } }
                    .properties("mappedShort") { it.short_ { p -> p } }
            },
        )
        val expected = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DOUBLE,
            AggregationFunction.AVG to NumericArithmetic.DOUBLE,
        )
        bound.field(QueryField("i32"))!!.rounding.assert().isEqualTo(expected)
        bound.field(QueryField("mappedShort"))!!.rounding.assert().isEqualTo(expected)
    }

    @Test
    fun `plain double and float groups and distinctCount canonicalize negative zero while integers stay native`() {
        val bound = ElasticsearchQuerySchemaAdapterFixtures.bind(
            ElasticsearchQuerySchemaAdapterFixtures.logical(
                "rate" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
                "score" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
                "scaled" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
                "qty" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.INTEGER)),
            ),
            TypeMapping.of { m ->
                m.properties("rate") { it.double_ { p -> p } }
                    .properties("score") { it.float_ { p -> p } }
                    .properties("scaled") { it.scaledFloat { p -> p.scalingFactor(100.0) } }
                    .properties("qty") { it.long_ { p -> p } }
            },
        )

        val floatPlan = compiler.compile(
            aggregationQuery {
                terms("rate", "rateBucket")
                histogram("score", 1.0, "scoreHist")
                distinctCount("rate", "distinctRates")
            },
            bound,
        )
        floatPlan.groupSources[0].value().terms().field().assert().startsWith("__wow_group_float_")
        floatPlan.groupSources[1].value().histogram().field().assert().startsWith("__wow_group_float_")
        (floatPlan.metrics.single() as ElasticsearchAggregationMetric.DistinctCount).field.assert()
            .startsWith("__wow_metric_float_")
        floatPlan.runtimeMappings.values.forEach { runtime ->
            runtime.type().assert().isEqualTo(RuntimeFieldType.Double)
            requireNotNull(runtime.script()?.source()).scriptString().assert().contains("+ 0.0")
        }

        // Integer and scaled_float fields have no signed zero and stay native without runtime fields.
        val nativePlan = compiler.compile(
            aggregationQuery {
                terms("qty", "qtyBucket")
                histogram("scaled", 1.0, "scaledHist")
                distinctCount("qty", "distinctQtys")
            },
            bound,
        )
        nativePlan.groupSources[0].value().terms().field().assert().isEqualTo("qty")
        nativePlan.groupSources[1].value().histogram().field().assert().isEqualTo("scaled")
        (nativePlan.metrics.single() as ElasticsearchAggregationMetric.DistinctCount).field.assert().isEqualTo("qty")
        nativePlan.runtimeMappings.assert().isEmpty()
    }

    @Test
    fun `multi-valued float arrays stay on native doc values to avoid runtime-field emit caps`() {
        val arraySchema = ElasticsearchQuerySchemaAdapterFixtures.bind(
            ElasticsearchQuerySchemaAdapterFixtures.logical(
                "scores" to QueryValueSchema(
                    QueryValueKind.ARRAY,
                    items = QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.DECIMAL)),
                ),
            ),
            TypeMapping.of { mapping -> mapping.properties("scores") { field -> field.double_ { it } } },
        )
        val arrayPlan = compiler.compile(
            aggregationQuery {
                terms("scores", "score")
                distinctCount("scores", "uniqueScores")
            },
            arraySchema,
        )
        arrayPlan.runtimeMappings.assert().isEmpty()
        arrayPlan.groupSources.single().value().terms().field().assert().isEqualTo("scores")
        (arrayPlan.metrics.single() as ElasticsearchAggregationMetric.DistinctCount).field.assert().isEqualTo("scores")
    }
}
