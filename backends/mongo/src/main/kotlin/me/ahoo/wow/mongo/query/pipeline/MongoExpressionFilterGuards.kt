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

package me.ahoo.wow.mongo.query.pipeline

import com.mongodb.client.model.Filters
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.mongo.query.MongoQuerySchemaAdapter
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.schema.QueryCardinality
import org.bson.Document
import org.bson.conversions.Bson

/** Whether [filter] contains a root-level [ExpressionFilter] outside any [ElementMatchFilter]. */
internal fun hasRootExpressionFilter(filter: FilterExpression): Boolean = when (filter) {
    is ExpressionFilter -> true
    is AndFilter, is OrFilter, is NorFilter -> filter.childFilters().any(::hasRootExpressionFilter)
    else -> false
}

/**
 * Compiles a root-level filter containing [ExpressionFilter] with `InMemoryFilters.checkedConjuncts` order:
 * non-expression, non-decimal `AND` conjuncts (plus [scope]) stay as match predicates for index use and guard the
 * `$expr` via `$cond`, while remaining [ExpressionFilter] fields are validated before short-circuiting.
 */
internal fun compileWithExpressionGuard(
    filter: FilterExpression,
    admitted: AdmittedQuery<*>,
    useNullMarker: Boolean,
    scope: Bson?,
    compileRoot: (FilterExpression, Boolean) -> Bson,
): Bson {
    val conjuncts = buildList { flattenAnd(filter, this) }
    val (remaining, immediate) = conjuncts.partition {
        hasRootExpressionFilter(it) || hasDecimalComparison(it, admitted)
    }
    val immediateMatchDocs = buildList {
        scope?.let(::add)
        if (immediate.isNotEmpty()) {
            val doc = compileRoot(immediate.singleOrNull() ?: AndFilter(immediate), useNullMarker)
            if (!doc.toBsonDocument().isEmpty()) add(doc)
        }
    }
    val immediateGuard = immediateGuardDocs(immediate, admitted, scope, compileRoot)
        .map { it.toGuardCondition() }.combineAnd()
    val remainingDocs = remaining.map { compileRoot(it, false) }
    val (guardableRemaining, otherRemaining) = remainingDocs.partition { isGuardable(it.toBsonDocument()) }
    if (immediateMatchDocs.isEmpty() && otherRemaining.isEmpty() && remaining.singleOrNull() is ExpressionFilter) {
        return remainingDocs.single()
    }
    val fields = buildList { remaining.forEach { collectExpressionFields(it, this) } }.distinctBy { it.field.path }
    val fieldChecks = fields.map { Document("\$ne", listOf(it.toMongoExpression(admitted), OUT_OF_RANGE_SENTINEL)) }
    val checkedExpr = (fieldChecks + guardableRemaining.map { it.toGuardCondition() }).combineAnd()
        ?: Document("\$literal", true)
    val guardedExpr = Filters.expr(
        if (immediateGuard == null) checkedExpr else Document("\$cond", listOf(immediateGuard, checkedExpr, false)),
    )
    val allDocs = immediateMatchDocs + guardedExpr + otherRemaining
    return allDocs.singleOrNull() ?: Filters.and(allDocs)
}

private fun immediateGuardDocs(
    immediate: List<FilterExpression>,
    admitted: AdmittedQuery<*>,
    scope: Bson?,
    compileRoot: (FilterExpression, Boolean) -> Bson,
): List<Bson> = buildList {
    scope?.takeIf { isGuardable(it.toBsonDocument()) }?.let(::add)
    immediate.filter { isScalarGuardable(it, admitted) }.forEach { part ->
        val doc = compileRoot(part, false)
        if (!doc.toBsonDocument().isEmpty() && isGuardable(doc.toBsonDocument())) add(doc)
    }
}

private fun List<Any>.combineAnd(): Any? = when (size) {
    0 -> null
    1 -> single()
    else -> Document("\$and", this)
}

private fun flattenAnd(filter: FilterExpression, out: MutableList<FilterExpression>) {
    if (filter is AndFilter) filter.operands.forEach { flattenAnd(it, out) } else out += filter
}

private fun hasDecimalComparison(filter: FilterExpression, admitted: AdmittedQuery<*>): Boolean = when (filter) {
    is AndFilter, is OrFilter, is NorFilter -> filter.childFilters().any { hasDecimalComparison(it, admitted) }
    is EqualFilter, is NotEqualFilter, is InFilter, is NotInFilter, is ContainsAllFilter,
    is GreaterThanFilter, is GreaterThanOrEqualFilter, is LessThanFilter, is LessThanOrEqualFilter,
    is BetweenFilter,
    -> MongoQuerySchemaAdapter.DECIMAL_STORAGE_TYPE in admitted.field(filter.field).storageTypes.orEmpty()
    else -> false
}

private fun isScalarGuardable(filter: FilterExpression, admitted: AdmittedQuery<*>): Boolean = when (filter) {
    is AndFilter, is OrFilter, is NorFilter -> filter.childFilters().all { isScalarGuardable(it, admitted) }
    is ElementMatchFilter, is SearchFilter, is ContainsAllFilter, is IsEmptyFilter -> false
    is FieldPredicate -> admitted.field(filter.field).cardinality == QueryCardinality.SINGLE
    else -> true
}

private fun collectExpressionFields(filter: FilterExpression, out: MutableList<AggregationExpression.Field>) {
    when (filter) {
        is AndFilter, is OrFilter, is NorFilter -> filter.childFilters().forEach { collectExpressionFields(it, out) }
        is ExpressionFilter -> collectExpressionFields(filter.expression, out)
        else -> Unit
    }
}

private fun collectExpressionFields(expr: AggregationExpression, out: MutableList<AggregationExpression.Field>) {
    when (expr) {
        is AggregationExpression.Field -> out += expr
        is AggregationExpression.Binary -> {
            collectExpressionFields(expr.left, out)
            collectExpressionFields(expr.right, out)
        }
        is AggregationExpression.Constant, is AggregationExpression.DateDiff -> Unit
    }
}
