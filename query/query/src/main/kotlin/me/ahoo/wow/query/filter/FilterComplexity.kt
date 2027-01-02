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

package me.ahoo.wow.query.filter

import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.ElementMatchFilter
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
import me.ahoo.wow.api.query.IsEmptyStringFilter
import me.ahoo.wow.api.query.IsNotEmptyStringFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.query.resolve.jsonValueOrNull
import me.ahoo.wow.query.spec.OperatorCost
import me.ahoo.wow.query.spec.spec
import tools.jackson.databind.JsonNode
import java.util.ArrayDeque

/*
 * Pure structural analysis of filter, having and metric trees.
 *
 * Every function below uses an exhaustive `when` over the sealed hierarchy (no `else` branch), so adding a new
 * filter operator, having node or metric type fails compilation here until its complexity is classified.
 */

/**
 * Whether this single filter node (children are not inspected) is costly for a backend to evaluate, as the
 * operator's [me.ahoo.wow.query.spec.FilterOperatorSpec] states.
 */
internal fun FilterExpression.isExpensive(): Boolean = spec.cost(this) == OperatorCost.EXPENSIVE

/**
 * Whether this filter provably matches every document, as its operator's
 * [me.ahoo.wow.query.spec.FilterOperatorSpec.matchesAll] states: [MatchAllFilter], a [DeletionFilter] for
 * [DeletionState.ALL], an [AndFilter] whose operands all match everything, or an [OrFilter] with at least one
 * operand that matches everything. Any other filter is treated as restrictive.
 */
internal fun FilterExpression.isMatchAll(): Boolean = spec.matchesAll(this)

/**
 * The number of literal values carried by a multi-value filter node (`IN`, `NOT_IN`, `CONTAINS_ALL`, `IDS`,
 * `AGGREGATE_IDS`), as the operator's [me.ahoo.wow.query.spec.FilterOperatorSpec.valueCount] states, or `null` for
 * nodes that do not carry a value list.
 */
internal fun FilterExpression.valueCount(): Int? = spec.valueCount(this)

/**
 * The number of values [maxFilterValues][me.ahoo.wow.query.admission.QueryBudget.maxFilterValues] bounds in this
 * node: a multi-value node's [valueCount], or each element of an `EQ` or `NE` array operand; `null` for any other node.
 */
internal fun FilterExpression.budgetedValueCount(): Int? = valueCount() ?: when (this) {
    is EqualFilter -> value.elementCount()
    is NotEqualFilter -> value.elementCount()
    else -> null
}

/**
 * The number of values this node keeps in memory: each element of a value list or an array operand
 * ([budgetedValueCount]), both bounds of a `BETWEEN`, the text of a `SEARCH` and each field it names, the value an
 * `EXPRESSION` compares and each constant in its expression tree, one for any other node comparing a value, and none
 * for a node that compares no value of its own. Child filters are not counted.
 */
internal fun FilterExpression.carriedValueCount(): Int = when (this) {
    is InFilter, is NotInFilter, is ContainsAllFilter, is IdsFilter, is AggregateIdsFilter, is EqualFilter,
    is NotEqualFilter,
    -> budgetedValueCount() ?: 1
    is BetweenFilter -> 2
    is SearchFilter -> 1 + fields.size
    is ExpressionFilter -> 1 + expression.constantCount()
    is IdFilter, is AggregateIdFilter, is TenantIdFilter, is OwnerIdFilter, is SpaceIdFilter, is GreaterThanFilter,
    is GreaterThanOrEqualFilter, is LessThanFilter, is LessThanOrEqualFilter, is ContainsFilter, is StartsWithFilter,
    is EndsWithFilter,
    -> 1
    MatchAllFilter, MatchNoneFilter, is AndFilter, is OrFilter, is NorFilter, is ElementMatchFilter, is DeletionFilter,
    is IsEmptyFilter, is IsEmptyStringFilter, is IsNotEmptyStringFilter, is IsNullFilter, is IsNotNullFilter,
    is ExistsFilter, is NotExistsFilter, is RelativeTimeFilter,
    -> 0
}

/** The number of constants in this expression tree, whose depth [ExpressionFilter] bounds. */
private fun AggregationExpression.constantCount(): Int = when (this) {
    is AggregationExpression.Constant -> 1
    is AggregationExpression.Binary -> left.constantCount() + right.constantCount()
    is AggregationExpression.Field, is AggregationExpression.DateDiff -> 0
}

/**
 * The element count of an array operand: a list, or a runtime value that writes as a JSON array (a [JsonNode] array,
 * an `Iterable`), as the backends read it ([me.ahoo.wow.query.resolve.operandValue]); `null` for any other value.
 */
private fun Any?.elementCount(): Int? = when (this) {
    null, is String, is Number, is Boolean -> null
    is List<*> -> size
    is JsonNode -> takeIf { it.isArray }?.size()
    else -> jsonValueOrNull()?.takeIf { it.isArray }?.size()
}

/**
 * Lazily walks every node of these filter trees (roots included) depth-first without recursion, so arbitrarily
 * deep trees cannot overflow the stack. Nodes are visited last-in-first-out: the last root first, and each node
 * before its children. Consumers can stop early, e.g. once a node budget is exceeded.
 */
internal fun List<FilterExpression>.walkFilterNodes(): Sequence<FilterExpression> =
    walkTree(this, FilterExpression::childFilters)

/**
 * The number of literal values carried by this having node: one for `CONDITION`, two for `BETWEEN`, the list
 * size for `IN`, and zero for `IS_NULL` and the logical `AND` / `OR` nodes.
 */
internal fun HavingExpression.valueCount(): Int = when (this) {
    is HavingExpression.Condition -> 1
    is HavingExpression.Between -> 2
    is HavingExpression.In -> values.size
    is HavingExpression.IsNull -> 0
    is HavingExpression.And -> 0
    is HavingExpression.Or -> 0
}

/** The direct child expressions of this having node: the operands of `AND` / `OR`, otherwise empty. */
internal fun HavingExpression.childExpressions(): List<HavingExpression> = when (this) {
    is HavingExpression.And -> operands
    is HavingExpression.Or -> operands
    is HavingExpression.Condition,
    is HavingExpression.Between,
    is HavingExpression.In,
    is HavingExpression.IsNull,
    -> emptyList()
}

/** Lazily walks every node of this having tree, the root included, in the same order as [walkFilterNodes]. */
internal fun HavingExpression.walkHavingNodes(): Sequence<HavingExpression> =
    walkTree(listOf(this), HavingExpression::childExpressions)

/**
 * Whether this metric evaluates anything other than a bare field: a non-field [AggregationExpression]
 * (arithmetic or a constant) on `NUMERIC` / `DISTINCT_COUNT` / `PERCENTILE`, or any `DERIVED` metric.
 * `COUNT`, `ANY`, `FIRST` and `LAST` never carry an expression.
 */
internal fun AggregationMetric.hasArithmeticExpression(): Boolean = when (this) {
    is AggregationMetric.Numeric -> expression !is AggregationExpression.Field
    is AggregationMetric.DistinctCount -> expression !is AggregationExpression.Field
    is AggregationMetric.Percentile -> expression !is AggregationExpression.Field
    is AggregationMetric.Derived -> true
    is AggregationMetric.Count, is AggregationMetric.AnyValue, is AggregationMetric.Edge -> false
}

private fun <T : Any> walkTree(roots: List<T>, children: (T) -> List<T>): Sequence<T> = sequence {
    val pending = ArrayDeque<T>(roots)
    while (pending.isNotEmpty()) {
        val current = pending.removeLast()
        yield(current)
        pending.addAll(children(current))
    }
}
