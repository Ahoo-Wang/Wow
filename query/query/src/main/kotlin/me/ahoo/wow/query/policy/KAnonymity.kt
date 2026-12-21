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

package me.ahoo.wow.query.policy

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.aggregation.windows
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelSchema
import tools.jackson.databind.node.ObjectNode

private const val K_COUNT_PREFIX = "_k_count"

/** Whether this decision hides the groups of an aggregation that hold few records; a minimum of 1 hides none. */
internal val DatasetPolicyDecision.hidesGroups: Boolean
    get() = minGroupCount != null && minGroupCount > 1

/**
 * Refuses [query] when it computes a window while [decision] hides small groups: a window is computed over every group
 * before HAVING drops one ([DerivedExpression.Window]), so a row that is left would hold a hidden group's value.
 */
internal fun refuseWindows(query: AggregationQuery, decision: DatasetPolicyDecision, dataset: QueryDataset) {
    if (!decision.hidesGroups || query.windows.isEmpty()) return
    throw ReadDeniedException(
        FrameworkCodes.AUTH_FORBIDDEN,
        "Dataset [${dataset.name}] computes no window metric while dataset policy hides small groups: " +
            "a window's value is computed from theirs too.",
    )
}

/** Whether this metric computes a window over the groups, which [refuseWindows] refuses. */
internal val AggregationMetric.windowed: Boolean
    get() = this is AggregationMetric.Derived && expression.windows().isNotEmpty()

/** Plan produced by [enforceKAnonymity] for an [AggregationQuery]. */
internal data class KAnonymityPlan(
    val query: AggregationQuery,
    /** Alias of the count of the group's records, which [hides] judges in every row, or `null`. */
    val countAlias: String? = null,
    /** Aliases of the counts of the records each metric is computed from ([computedFrom]), one per distinct set. */
    val filteredCountAliases: List<String> = emptyList(),
    /** Synthetic metric aliases added by enforcement that must be stripped from emitted buckets. */
    val stripAliases: List<String> = emptyList(),
) {
    /**
     * Whether [row] answers for fewer records than [minimum]: its count is below it, or a metric is computed from 1
     * to [minimum] less 1 of its records (none is no record's value).
     */
    fun hides(row: ObjectNode, minimum: Long): Boolean {
        val count = countAlias?.let { row.get(it)?.asLong() }
        if (count != null && count < minimum) return true
        return filteredCountAliases.any { alias -> row.get(alias)?.asLong()?.let { it in 1 until minimum } == true }
    }
}

/**
 * The records this metric is computed from: those its own filter holds ([AggregationMetric.filter]) and, for a value
 * of fields, whose every field that [mayBeEmpty] holds a value, since a record that leaves one empty adds nothing to a
 * numeric function (`SUM`, `AVG`, `MIN`, `MAX` and the others), a `PERCENTILE` or a `DISTINCT_COUNT`. A division by
 * zero, which is empty too, is not counted out.
 */
private fun AggregationMetric.computedFrom(mayBeEmpty: (QueryField<*>) -> Boolean): FilterExpression {
    val inputs = when (this) {
        is AggregationMetric.Numeric -> expression.fields()
        is AggregationMetric.Percentile -> expression.fields()
        is AggregationMetric.DistinctCount -> expression.fields()
        else -> emptyList()
    }.distinct().filter(mayBeEmpty)
    val operands = listOf(filter).filter { it !== MatchAllFilter } + inputs.map(IsNotNullFilter::of)
    return operands.singleOrNull() ?: if (operands.isEmpty()) filter else AndFilter.of(operands)
}

/**
 * Whether a record may leave the root [field] empty and a metric filter can say so: its storage grants presence (a
 * column proven to hold a value does not, and needs no count) and it holds one value. Three kinds of field are not
 * counted out, so a record that leaves one empty is still counted among those its metric is computed from: one with an
 * array alternative (`inMetricFilter` off), even where its storage could test it for presence, since a metric filter
 * names no array and the added count is validated as the caller's own metrics are; a field of an element; and one this
 * schema does not know.
 */
internal fun QueryModelSchema.mayBeEmpty(field: QueryField<*>): Boolean {
    val known = field(definition.canonical(field)) ?: return false
    return known.elementAncestors?.isEmpty() == true &&
        known.binding(QueryCapability.PRESENCE) != null &&
        known.effective.inMetricFilter
}

private fun AggregationExpression.fields(): List<QueryField<*>> = when (this) {
    is AggregationExpression.Field -> listOf(field)
    is AggregationExpression.Binary -> left.fields() + right.fields()
    is AggregationExpression.DateDiff -> listOf(from, to)
    else -> emptyList()
}

/**
 * Enforces k-anonymity (`minGroupCount > 1`) on [query]: a count of the group's records, and one of the records each
 * metric is computed from ([computedFrom], over the fields [mayBeEmpty] judges) per distinct set of them. A count the
 * query declares for such a set is reused (keeping the caller's metric intact); the others are appended under
 * non-colliding aliases stripped from emitted buckets, or the query is refused with 400 when they do not fit
 * [AggregationQuery.MAX_METRICS]. A group is kept by `HAVING` only when its count reaches the minimum and each other
 * count is 0 or reaches it; the caller's own `HAVING`, when an `AND`, keeps its depth, while a non-`AND` `HAVING`
 * already at [AggregationQuery.MAX_EXPRESSION_DEPTH] is refused with 400. [KAnonymityPlan.hides] checks each row again.
 */
internal fun enforceKAnonymity(
    query: AggregationQuery,
    minGroupCount: Int?,
    mayBeEmpty: (QueryField<*>) -> Boolean,
): KAnonymityPlan {
    if (minGroupCount == null || minGroupCount <= 1) return KAnonymityPlan(query)
    // With elements a metric's inputs are an element's: their counts would be of elements, as the group's is.
    val empty: (QueryField<*>) -> Boolean = if (query.elements.isEmpty()) mayBeEmpty else { _ -> false }
    val filters = LinkedHashSet<FilterExpression>().apply {
        add(MatchAllFilter)
        query.metrics.mapTo(this) { it.computedFrom(empty) }
    }
    val declared = filters.associateWith { filter ->
        query.metrics.firstOrNull { it is AggregationMetric.Count && it.filter == filter }?.alias
    }
    val missing = declared.count { it.value == null }
    if (query.metrics.size + missing > AggregationQuery.MAX_METRICS) {
        throw QueryRequestException(
            message = "Aggregation query declares ${query.metrics.size} metrics " +
                "(limit ${AggregationQuery.MAX_METRICS}), and a minimum group count needs $missing more to count " +
                "the records each metric is computed from: use fewer metrics, or fewer distinct metric filters " +
                "and inputs.",
            code = QueryErrorCodes.INVALID_REQUEST,
            name = "metrics",
            problem = QueryErrors.INVALID,
        )
    }
    val taken = query.metrics.mapTo(HashSet()) { it.alias } + query.groupBy.map { it.alias }
    val fresh = generateSequence(0) { it + 1 }
        .map { idx -> if (idx == 0) K_COUNT_PREFIX else "${K_COUNT_PREFIX}_$idx" }
        .filter { it !in taken }
        .iterator()
    val added = mutableListOf<AggregationMetric>()
    val aliases = declared.map { (filter, alias) ->
        alias ?: fresh.next().also { added += AggregationMetric.Count.of(it, filter) }
    }
    val countAlias = aliases.first()
    val filteredCountAliases = aliases.drop(1)
    val combinedHaving = if (query.groupBy.isNotEmpty()) {
        combineHaving(query.having, countAlias, filteredCountAliases, minGroupCount.toLong())
    } else {
        query.having
    }
    val rewritten = AggregationQuery(
        filter = query.filter,
        elements = query.elements,
        groupBy = query.groupBy,
        metrics = query.metrics + added,
        sort = query.sort,
        limit = query.limit,
        having = combinedHaving,
    )
    return KAnonymityPlan(rewritten, countAlias, filteredCountAliases, added.map { it.alias })
}

private fun combineHaving(
    having: HavingExpression?,
    countAlias: String,
    filteredCountAliases: List<String>,
    minimum: Long,
): HavingExpression {
    val noneOrEnough = filteredCountAliases.map {
        HavingExpression.or(HavingExpression.eq(it, 0L), HavingExpression.gte(it, minimum))
    }
    val own = (having as? HavingExpression.And)?.operands ?: listOfNotNull(having)
    val bounds = own + HavingExpression.gte(countAlias, minimum) + noneOrEnough
    val combined = bounds.singleOrNull() ?: HavingExpression.and(*bounds.toTypedArray())
    if (combined.depth() > AggregationQuery.MAX_EXPRESSION_DEPTH) {
        throw QueryRequestException(
            message = "Aggregation query having expression reaches depth " +
                "${AggregationQuery.MAX_EXPRESSION_DEPTH} and cannot be wrapped with a minimum group count " +
                "predicate: flatten the having expression or use a top-level AND.",
            code = QueryErrorCodes.INVALID_REQUEST,
            name = "having",
            problem = QueryErrors.INVALID,
        )
    }
    return combined
}

private fun HavingExpression.depth(): Int = when (this) {
    is HavingExpression.And -> 1 + (operands.maxOfOrNull { it.depth() } ?: 0)
    is HavingExpression.Or -> 1 + (operands.maxOfOrNull { it.depth() } ?: 0)
    is HavingExpression.Condition,
    is HavingExpression.Between,
    is HavingExpression.In,
    is HavingExpression.IsNull,
    -> 1
}
