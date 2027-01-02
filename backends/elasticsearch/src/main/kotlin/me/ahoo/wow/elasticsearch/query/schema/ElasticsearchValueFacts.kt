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

package me.ahoo.wow.elasticsearch.query.schema

import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.query.ElasticsearchIndexMapping
import me.ahoo.wow.elasticsearch.query.ElasticsearchMappedField
import me.ahoo.wow.query.schema.IntegerWidth
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.operationValues

private val DOUBLE_PLAIN_ROUNDING: Map<AggregationFunction, NumericArithmetic> = mapOf(
    AggregationFunction.SUM to NumericArithmetic.DOUBLE,
    AggregationFunction.AVG to NumericArithmetic.DOUBLE,
    AggregationFunction.MIN to NumericArithmetic.DOUBLE,
    AggregationFunction.MAX to NumericArithmetic.DOUBLE,
)

/**
 * 32-bit integer fields keep exact `min`/`max` in IEEE-754 `double`, while `sum` and `avg` accumulate in `double`
 * (sums above 2^53 round silently, and averages divide in `double`).
 */
private val INT32_DOUBLE_ROUNDING: Map<AggregationFunction, NumericArithmetic> = mapOf(
    AggregationFunction.SUM to NumericArithmetic.DOUBLE,
    AggregationFunction.AVG to NumericArithmetic.DOUBLE,
)

/** Elasticsearch numeric field kinds whose stored values fit in 32 bits (exact in IEEE-754 double). */
private val INT32_STORAGE_TYPES: Set<String> = setOf("byte", "short", "integer", "token_count")

/** Capabilities whose queries read a keyword's indexed terms and therefore skip values past `ignore_above`. */
private val OVERLONG_CAPABILITIES: Set<QueryCapability> = setOf(
    QueryCapability.EXACT_MATCH,
    QueryCapability.LITERAL_MATCH,
    QueryCapability.RANGE,
    QueryCapability.SORT,
    QueryCapability.CURSOR_SORT,
    QueryCapability.AGGREGATE_TERMS,
)

/**
 * Plain-field numeric aggregation rounding on Elasticsearch: `sum`, `avg`, `min`, and `max` all compute in doubles,
 * so decimals and integers not proven 32-bit round on all four; 32-bit integer fields keep `min` and `max` exact
 * while `sum` and `avg` still accumulate and divide in doubles (#10333).
 */
internal fun elasticsearchRoundingOf(
    value: QueryValueSchema,
    bindings: Map<QueryCapability, QueryFieldBindingTemplate>,
): Map<AggregationFunction, NumericArithmetic> {
    val numeric = bindings[QueryCapability.AGGREGATE_NUMERIC] ?: return emptyMap()
    val scalars = value.operationValues().filter { it.kind == QueryValueKind.SCALAR }
    val allInteger = scalars.isNotEmpty() && scalars.all { it.valueTypes == setOf(QueryValueType.INTEGER) }
    if (allInteger) {
        val logicalInt32 = scalars.all { it.integerWidth == IntegerWidth.INT32 }
        val mappedInt32 = numeric.storageTypes?.let { types ->
            types.isNotEmpty() && types.all { it.value in INT32_STORAGE_TYPES }
        } == true
        if (logicalInt32 || mappedInt32) return INT32_DOUBLE_ROUNDING
    }
    return DOUBLE_PLAIN_ROUNDING
}

/**
 * Whether any bound keyword/string capability on this field reads a mapped field (including a `flattened` ancestor for
 * map keys and named descendants) with an `ignore_above` length cap that can omit stored values (an enum whose declared
 * values all fit within the cap is never skipped).
 */
internal fun ElasticsearchIndexMapping.skipsOverlong(
    value: QueryValueSchema,
    bindings: Map<QueryCapability, QueryFieldBindingTemplate>,
): Boolean {
    val caps = bindings.entries.filter { (capability, _) -> capability in OVERLONG_CAPABILITIES }
    if (caps.isEmpty()) return false
    return caps.any { (_, binding) ->
        val cap = mappedFieldOf(binding.physicalPath)?.ignoreAbove ?: return@any false
        !value.allEnumValuesFit(cap)
    }
}

private fun ElasticsearchIndexMapping.mappedFieldOf(path: QueryPathTemplate): ElasticsearchMappedField? {
    val physical = if (path.segments.any { it is QueryPathSegment.Key }) {
        path.segments.takeWhile { it !is QueryPathSegment.Key }
            .filterIsInstance<QueryPathSegment.Property>()
            .joinToString(".") { it.name }
            .takeIf(String::isNotEmpty) ?: return null
    } else {
        path.field(emptyList()).path
    }
    return find(physical)
}

private fun QueryValueSchema.allEnumValuesFit(limit: Int): Boolean {
    val scalars = operationValues().filter { it.kind != QueryValueKind.NULL }
    return scalars.isNotEmpty() && scalars.all { scalar ->
        scalar.kind == QueryValueKind.SCALAR &&
            scalar.valueTypes == setOf(QueryValueType.STRING) &&
            scalar.enumValues?.let { values ->
                values.isNotEmpty() && values.all { it.isNull || it.isString && it.asString().length <= limit }
            } == true
    }
}
