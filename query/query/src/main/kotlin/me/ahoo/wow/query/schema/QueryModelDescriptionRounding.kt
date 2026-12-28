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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.descriptor.DynamicFieldDescriptor
import me.ahoo.wow.query.descriptor.FieldAggregateDescriptor
import me.ahoo.wow.query.descriptor.FieldDescriptor
import me.ahoo.wow.query.descriptor.NumericRoundingDescriptor
import me.ahoo.wow.query.spec.MetricSpec

/** Per-field numeric aggregation functions computed in binary64 (`double`) on every backend. */
private val ALWAYS_DOUBLE_FUNCTIONS: Set<AggregationFunction> = setOf(
    AggregationFunction.STDDEV,
    AggregationFunction.VARIANCE,
)

internal const val EXPRESSION_ROUNDING_FUNCTION: String = "expression"

/**
 * Derives `analysis.rounding` from the storage's per-field [QueryFieldSchema.rounding] facts together with the
 * aggregations computed in binary64 (`double`) on every backend (`stddev`, `variance`, `percentile` per offered field
 * or dynamic pattern, plus model-level `expression` and `derived` with an empty `fields` list). Groups fields and
 * dynamic patterns with equal arithmetic and rounded function lists in descriptor order. Returns `null` when nothing
 * rounds.
 */
internal fun roundingDescriptorOf(
    schema: QueryModelSchema,
    fields: List<FieldDescriptor>,
    dynamic: List<DynamicFieldDescriptor>,
    dynamicFields: Map<String, QueryFieldSchema>,
    expressions: Boolean,
    derived: Boolean,
): List<NumericRoundingDescriptor>? {
    val grouped = LinkedHashMap<Pair<String, List<String>>, MutableList<String>>()
    fields.forEach { descriptor ->
        val aggregate = descriptor.aggregate ?: return@forEach
        val resolved = schema.field(QueryField(descriptor.path)) ?: return@forEach
        collectFieldRounding(descriptor.path, aggregate, resolved.rounding, grouped)
    }
    dynamic.forEach { descriptor ->
        val aggregate = descriptor.aggregate ?: return@forEach
        val resolved = dynamicFields[descriptor.pattern] ?: return@forEach
        collectFieldRounding(descriptor.pattern, aggregate, resolved.rounding, grouped)
    }
    val entries = grouped.entries.mapTo(mutableListOf()) { (key, paths) ->
        NumericRoundingDescriptor(arithmetic = key.first, functions = key.second, fields = paths.toList())
    }
    val modelFunctions = buildList {
        if (expressions) add(EXPRESSION_ROUNDING_FUNCTION)
        if (derived) add(WireNames.of(MetricSpec.DERIVED))
    }
    if (modelFunctions.isNotEmpty()) {
        entries.add(
            NumericRoundingDescriptor(
                arithmetic = WireNames.of(NumericArithmetic.DOUBLE),
                functions = modelFunctions,
                fields = emptyList(),
            ),
        )
    }
    return entries.takeIf { it.isNotEmpty() }
}

private fun collectFieldRounding(
    path: String,
    aggregate: FieldAggregateDescriptor,
    storageRounding: Map<AggregationFunction, NumericArithmetic>,
    grouped: MutableMap<Pair<String, List<String>>, MutableList<String>>,
) {
    val offered = aggregate.functions.toSet()
    val byArithmetic = LinkedHashMap<NumericArithmetic, MutableList<String>>()
    AggregationFunction.entries.forEach { function ->
        val wire = WireNames.of(function)
        if (wire !in offered) return@forEach
        val arithmetic = storageRounding[function]
            ?: NumericArithmetic.DOUBLE.takeIf { function in ALWAYS_DOUBLE_FUNCTIONS }
            ?: return@forEach
        byArithmetic.getOrPut(arithmetic, ::mutableListOf).add(wire)
    }
    if (aggregate.percentile) {
        byArithmetic.getOrPut(NumericArithmetic.DOUBLE, ::mutableListOf).add(WireNames.of(MetricSpec.PERCENTILE))
    }
    byArithmetic.forEach { (arithmetic, functions) ->
        grouped.getOrPut(WireNames.of(arithmetic) to functions.toList(), ::mutableListOf).add(path)
    }
}

/** The sorted logical paths whose storage index leaves out strings past its length limit. */
internal fun overlongKeywordFieldsOf(
    schema: QueryModelSchema,
    fields: List<FieldDescriptor>,
    dynamic: List<DynamicFieldDescriptor>,
    dynamicFields: Map<String, QueryFieldSchema>,
): List<String> = buildList {
    fields.forEach { descriptor ->
        val queryable = descriptor.filter.operators.isNotEmpty() ||
            descriptor.sort.paged ||
            descriptor.aggregate != null
        if (queryable && schema.field(QueryField(descriptor.path))?.skipsOverlong == true) add(descriptor.path)
    }
    dynamic.forEach { descriptor ->
        val queryable = descriptor.filter.operators.isNotEmpty() ||
            descriptor.sort.paged ||
            descriptor.aggregate != null
        if (queryable && dynamicFields[descriptor.pattern]?.skipsOverlong == true) add(descriptor.pattern)
    }
}.sorted()

/**
 * Whether any listed sortable field or dynamic pattern is known unindexed (`sort.indexed == false`), so an entry with
 * `allowExpensiveOperators = false` and `unindexedSortExpensive = true` can refuse a sort that leads with it (#10439).
 */
internal fun hasUnindexedSort(
    fields: List<FieldDescriptor>,
    dynamic: List<DynamicFieldDescriptor>,
): Boolean = fields.any { it.sort.indexed == false } || dynamic.any { it.sort.indexed == false }
