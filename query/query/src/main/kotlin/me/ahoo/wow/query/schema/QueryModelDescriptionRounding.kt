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
import me.ahoo.wow.query.descriptor.FieldDescriptor
import me.ahoo.wow.query.descriptor.NumericRoundingDescriptor

/**
 * Derives `analysis.rounding` from the storage's per-field [QueryFieldSchema.rounding] facts, grouping fields and
 * dynamic patterns with equal arithmetic and rounded function lists in descriptor order. Returns `null` when nothing
 * rounds.
 */
internal fun roundingDescriptorOf(
    schema: QueryModelSchema,
    fields: List<FieldDescriptor>,
    dynamic: List<DynamicFieldDescriptor>,
    dynamicFields: Map<String, QueryFieldSchema>,
): List<NumericRoundingDescriptor>? {
    val grouped = LinkedHashMap<Pair<String, List<String>>, MutableList<String>>()
    fun collect(path: String, offeredFunctions: List<String>?, resolved: QueryFieldSchema?) {
        if (offeredFunctions.isNullOrEmpty() || resolved == null || resolved.rounding.isEmpty()) return
        val offered = offeredFunctions.toSet()
        val byArithmetic = LinkedHashMap<NumericArithmetic, MutableList<String>>()
        AggregationFunction.entries.forEach { function ->
            val arithmetic = resolved.rounding[function] ?: return@forEach
            val wire = WireNames.of(function)
            if (wire in offered) {
                byArithmetic.getOrPut(arithmetic, ::mutableListOf).add(wire)
            }
        }
        byArithmetic.forEach { (arithmetic, functions) ->
            grouped.getOrPut(WireNames.of(arithmetic) to functions.toList(), ::mutableListOf).add(path)
        }
    }
    fields.forEach { descriptor ->
        collect(descriptor.path, descriptor.aggregate?.functions, schema.field(QueryField(descriptor.path)))
    }
    dynamic.forEach { descriptor ->
        collect(descriptor.pattern, descriptor.aggregate?.functions, dynamicFields[descriptor.pattern])
    }
    return grouped.entries.map { (key, paths) ->
        NumericRoundingDescriptor(arithmetic = key.first, functions = key.second, fields = paths.toList())
    }.takeIf { it.isNotEmpty() }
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
