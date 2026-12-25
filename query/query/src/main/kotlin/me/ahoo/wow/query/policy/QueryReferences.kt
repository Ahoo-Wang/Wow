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

import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SortCapable
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclaration

/**
 * The columns a query reads, each by its whole path: a field inside an expanded or matched element is written
 * relative to it.
 */
internal class QueryReferences(val dataset: QueryDataset) {
    /** Each column with the path the query wrote for it, an alias say. */
    private val written: MutableMap<String, String> = LinkedHashMap()

    /** Each column the query reads without naming one, with what of the query reads it. */
    private val implied: MutableMap<String, String> = LinkedHashMap()

    /** Those of [columns] whose value is read whole, the columns below them with it. */
    val values: MutableSet<String> = LinkedHashSet()
    var unqualifiedSearch: Boolean = false
    private val aliases: Map<String, String> = aliasMapOf(dataset)

    fun add(field: QueryField<*>, scope: String?): String = add(field.path, scope)

    fun add(path: String, scope: String?): String {
        val column = canonicalize(if (scope == null) path else "$scope.$path", aliases)
        written.putIfAbsent(column, if (scope == null) path else "${written[scope] ?: scope}.$path")
        return column
    }

    /** The column [field] the dataset keeps for what [reader] says of the query, which names no column: a system field's. */
    fun addImplied(field: QueryField<*>?, reader: String) {
        field?.let { implied.putIfAbsent(canonicalize(it.path, aliases), reader) }
    }

    fun addValue(field: QueryField<*>, scope: String?) {
        values += add(field, scope)
    }

    /**
     * The first of these that is one of [protected], below one, or, read whole, above one, as a refusal names it:
     * as the query wrote it, so that the refusal tells no name the caller did not bring; `null` for none.
     */
    fun named(protected: Set<String>): String? =
        written.entries.firstOrNull { matchesProtected(it.key, protected) != null }?.let { "Column [${it.value}]" }
            ?: implied.entries.firstOrNull { matchesProtected(it.key, protected) != null }
                ?.let { "The column ${it.value} reads" }
            ?: values.firstOrNull { value -> protected.any { it.startsWith("$value.") } }
                ?.let { "A column within [${written[it]}]" }
}

/** Every alias [dataset] declares, at any depth, and the column it names. */
internal fun aliasMapOf(dataset: QueryDataset): Map<String, String> = buildMap {
    dataset.declaration.fields.forEach { (field, declaration) -> putAliases(field.path, declaration) }
}

private fun MutableMap<String, String>.putAliases(path: String, declaration: QueryFieldDeclaration) {
    declaration.aliases.orNull().orEmpty().forEach { alias -> put(alias.path, path) }
    declaration.properties.orNull().orEmpty().forEach { (name, property) -> putAliases("$path.$name", property) }
    declaration.items.orNull()?.let { putAliases(path, it) }
    declaration.alternatives.orNull().orEmpty().forEach { putAliases(path, it) }
}

private fun <T> DeclarationValue<T>.orNull(): T? = (this as? DeclarationValue.Set)?.value

/** [path] with the alias it is, or starts with, replaced by the column it names: `addr.city` → `address.city`. */
internal fun canonicalize(path: String, aliases: Map<String, String>): String {
    if (aliases.isEmpty()) return path
    var end = path.length
    while (end > 0) {
        aliases[path.substring(0, end)]?.let { return it + path.substring(end) }
        end = path.lastIndexOf('.', end - 1)
    }
    return path
}

internal fun matchesProtected(path: String, protected: Set<String>): String? =
    protected.firstOrNull { col -> path == col || path.startsWith("$col.") }

internal fun referencedColumns(query: Any, dataset: QueryDataset): QueryReferences {
    val refs = QueryReferences(dataset)
    if (query is FilterCapable<*>) collectFilter(query.filter, refs, null)
    // AggregationQuery.sort names output aliases (groupBy/metric aliases), never raw dataset columns.
    if (query is SortCapable && query !is AggregationQuery) query.sort.forEach { refs.add(it.field, null) }
    if (query is AggregationQuery) collectAggregation(query, refs)
    return refs
}

private fun collectAggregation(query: AggregationQuery, refs: QueryReferences) {
    val scope = query.elements.fold(null as String?) { outer, element ->
        refs.add(element.path, outer).also { collectFilter(element.filter, refs, it) }
    }
    query.groupBy.forEach { group ->
        // A ROOT group reads its field on the record the elements belong to.
        val read = if (group.scope == AggregationGroupScope.ROOT) null else scope
        group.field?.let { refs.addValue(it, read) }
        when (group) {
            is AggregationGroup.Terms -> group.expression?.let { collectExpression(it, refs, read) }
            is AggregationGroup.Histogram -> group.expression?.let { collectExpression(it, refs, read) }
            is AggregationGroup.DateHistogram, is AggregationGroup.DatePart -> Unit
        }
    }
    query.metrics.forEach { collectMetric(it, refs, scope) }
}

internal fun collectMetric(metric: AggregationMetric, refs: QueryReferences, scope: String?) {
    collectFilter(metric.filter, refs, scope)
    when (metric) {
        is AggregationMetric.Numeric -> collectExpression(metric.expression, refs, scope)
        is AggregationMetric.DistinctCount -> collectExpression(metric.expression, refs, scope)
        is AggregationMetric.Percentile -> collectExpression(metric.expression, refs, scope)
        is AggregationMetric.Any -> refs.addValue(metric.field, scope)
        is AggregationMetric.Edge -> {
            refs.addValue(metric.field, scope)
            // At the record level one that names no order takes the dataset's event time.
            metric.orderBy?.let { refs.addValue(it, scope) }
                ?: refs.addImplied(refs.dataset.eventTime.takeIf { scope == null }, "the default order of FIRST and LAST")
        }
        is AggregationMetric.Count, is AggregationMetric.Derived -> Unit
    }
}

@Suppress("CyclomaticComplexMethod")
private fun collectFilter(filter: FilterExpression, refs: QueryReferences, scope: String?) {
    val dataset = refs.dataset
    when (filter) {
        MatchAllFilter, MatchNoneFilter -> Unit
        is AndFilter -> filter.operands.forEach { collectFilter(it, refs, scope) }
        is OrFilter -> filter.operands.forEach { collectFilter(it, refs, scope) }
        is NorFilter -> filter.operands.forEach { collectFilter(it, refs, scope) }
        is ElementMatchFilter -> collectFilter(filter.predicate, refs, refs.add(filter.field, scope))
        is SearchFilter -> {
            if (filter.fields.isEmpty()) refs.unqualifiedSearch = true
            filter.fields.forEach { refs.add(it, scope) }
        }
        is ExpressionFilter -> collectExpression(filter.expression, refs, scope)
        is FieldPredicate -> refs.add(filter.field, scope)
        // A system field's filter names no column: it compares the one the dataset keeps that field in.
        is IdFilter, is IdsFilter -> refs.addImplied(dataset.identity, "the identity filter")
        is TenantIdFilter -> refs.addImplied(dataset.scope.tenant, "the tenant filter")
        is OwnerIdFilter -> refs.addImplied(dataset.scope.owner, "the owner filter")
        is SpaceIdFilter -> refs.addImplied(dataset.scope.space, "the space filter")
        // Datasets carry no aggregate id or deletion column (DatasetQueryModelProfile.systemField returns null).
        is AggregateIdFilter, is AggregateIdsFilter, is DeletionFilter -> Unit
    }
}

private fun collectExpression(expression: AggregationExpression, refs: QueryReferences, scope: String?) {
    when (expression) {
        is AggregationExpression.Field -> refs.addValue(expression.field, scope)
        is AggregationExpression.Binary -> {
            collectExpression(expression.left, refs, scope)
            collectExpression(expression.right, refs, scope)
        }
        is AggregationExpression.DateDiff -> {
            refs.addValue(expression.from, scope)
            refs.addValue(expression.to, scope)
        }
        is AggregationExpression.Constant -> Unit
    }
}

/** This metric and those it is computed from, by their alias among [metrics], whatever lies between. */
internal fun AggregationMetric.parts(metrics: Map<String, AggregationMetric>): Set<AggregationMetric> {
    val parts = linkedSetOf(this)
    val open = ArrayDeque(parts)
    while (open.isNotEmpty()) {
        val metric = open.removeFirst() as? AggregationMetric.Derived ?: continue
        metric.expression.metrics().mapNotNull(metrics::get).filterTo(open, parts::add)
    }
    return parts
}

/** The aliases of the metrics this expression reads, the one a window runs along among them. */
private fun DerivedExpression.metrics(): List<String> = when (this) {
    is DerivedExpression.MetricRef -> listOf(metric)
    is DerivedExpression.Running -> listOf(metric, order.field.path)
    is DerivedExpression.Window -> listOf(metric)
    is DerivedExpression.Binary -> left.metrics() + right.metrics()
    is DerivedExpression.Constant -> emptyList()
}
