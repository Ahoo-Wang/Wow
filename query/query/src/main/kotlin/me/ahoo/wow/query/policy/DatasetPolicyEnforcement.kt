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

import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SortCapable
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.descriptor.FieldFilterDescriptor
import me.ahoo.wow.query.descriptor.FieldSortDescriptor
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.descriptor.SearchDescriptor
import me.ahoo.wow.query.descriptor.SensitivityDescriptor
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.versionOf
import tools.jackson.databind.node.ObjectNode
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Runtime enforcement of Layer 3 [DatasetPolicyResolver] decisions on a dataset gateway:
 *
 * - Intersects `rowFilter` strictly via `AND` inside query admission (never loosening source policies).
 * - Enforces the static `CONFIDENTIAL` lineage floor so Layer 3 never downgrades confidential columns to plaintext.
 * - Enforces per-column [ColumnAction] (`DENY`, `REDACT`, `MASK`, `ALLOW`) on query validation, row masking, and
 *   `DESCRIBE` responses, mixing a deterministic column-policy fingerprint into [QueryModelDescriptor.version] so
 *   HTTP `ETag` / `If-None-Match` never bleeds across roles.
 * - Enforces k-anonymity [DatasetPolicyDecision.minGroupCount] on `AGGREGATION` and `COUNT`.
 */
@InternalWowApi
@OptIn(WowSpi::class, ExperimentalWowApi::class)
internal object DatasetPolicyEnforcement {
    private const val MASKED_LITERAL = "***"
    private const val K_COUNT_PREFIX = "_k_count"

    /** Coroutine-scoped trusted row filter emitted by the active Layer 3 decision for the current dataset operation. */
    internal class ActiveRowFilter(val filter: FilterExpression) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ActiveRowFilter>
    }

    /** Policy registered on a dataset gateway to inject the active Layer 3 row filter as a trusted AND conjunct. */
    internal val ROW_FILTER_POLICY: QueryPolicy = object : QueryPolicy {
        override val order: Int = ScopeQueryPolicy.ORDER + 2

        override suspend fun evaluate(caller: QueryCaller, context: QueryContext<*>): FilterExpression =
            coroutineContext[ActiveRowFilter]?.filter ?: MatchAllFilter
    }

    /** Evaluates [resolver] for [caller] on [dataset], enforces the static confidential floor, and fails on denial. */
    suspend fun evaluate(
        resolver: DatasetPolicyResolver,
        dataset: QueryDataset,
        operation: QueryType,
        caller: QueryCaller,
    ): DatasetPolicyDecision {
        if (resolver === DatasetPolicyResolver.ALLOW_ALL) return DatasetPolicyDecision.ALLOW
        val acting = caller.caller ?: return DatasetPolicyDecision.ALLOW
        if (acting.service) return DatasetPolicyDecision.ALLOW
        val action = ReadAction(dataset.name, QueryModel.DATASET, operation, caller.entry, caller.vouched)
        val enforced = DatasetPolicyDecisions.enforceConfidentialFloor(
            resolver.resolve(acting, dataset, action),
            dataset
        )
        if (!enforced.authorized) {
            throw ReadDeniedException(
                enforced.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN,
                "Dataset policy denied $operation on [${dataset.name}].",
            )
        }
        return enforced
    }

    /** Compiles [decision]'s `rowFilter` onto declared dataset logical fields (fail-closed on unknown attributes). */
    fun compileRowFilter(decision: DatasetPolicyDecision, dataset: QueryDataset): FilterExpression {
        if (decision.rowFilter === AccessPredicate.Allowed) return MatchAllFilter
        val declared = dataset.declaration.fields.keys
        return AccessFilters.compile(decision.rowFilter) { attribute ->
            QueryField(attribute.name).takeIf { it in declared }
        }
    }

    /** Plan produced by [enforceKAnonymity] for an [AggregationQuery]. */
    @InternalWowApi
    data class KAnonymityPlan(
        val query: AggregationQuery,
        /** Alias holding the bucket row count for post-query suppression when ungrouped, or `null`. */
        val countAlias: String? = null,
        /** Synthetic metric alias added by enforcement that must be stripped from emitted buckets, or `null`. */
        val stripAlias: String? = null,
    )

    private class QueryReferences {
        val columns: MutableSet<String> = LinkedHashSet()
        var unqualifiedSearch: Boolean = false
    }

    /**
     * Rejects client queries referencing `DENY` columns (anywhere, including projection) or comparing/sorting/
     * aggregating/searching `REDACT` columns (or newly `MASK`ed columns that are not statically declared as
     * comparable), resolving declared field aliases and nested sub-paths before matching.
     */
    @Suppress("ThrowsCount")
    fun validateQuery(query: Any, decision: DatasetPolicyDecision, dataset: QueryDataset) {
        if (decision.columnActions.isEmpty()) return
        val denied = decision.columnActions.filterValues { it == ColumnAction.DENY }.keys
        val nonComparable = decision.columnActions.filterValues { action ->
            action == ColumnAction.DENY || action == ColumnAction.REDACT
        }.keys + decision.columnActions.filter { (col, action) ->
            action == ColumnAction.MASK && dataset.declaration.fields[QueryField(col)]?.maskRule !is DeclarationValue.Set
        }.keys

        if (denied.isEmpty() && nonComparable.isEmpty()) return
        val aliases = aliasMapOf(dataset)

        if (query is Queryable<*>) {
            projectionPaths(query.projection)
                .map { canonicalize(it, aliases) }
                .firstNotNullOfOrNull { matchesProtected(it, denied) }
                ?.let { col ->
                    throw ReadDeniedException(
                        FrameworkCodes.AUTH_FORBIDDEN,
                        "Column [$col] of dataset [${dataset.name}] is denied by dataset policy.",
                    )
                }
        }
        val refs = referencedColumns(query)
        val canonicalRefs = refs.columns.map { canonicalize(it, aliases) }
        canonicalRefs.firstNotNullOfOrNull { matchesProtected(it, denied) }?.let { col ->
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "Column [$col] of dataset [${dataset.name}] is denied by dataset policy.",
            )
        }
        canonicalRefs.firstNotNullOfOrNull { matchesProtected(it, nonComparable) }?.let { col ->
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "Column [$col] of dataset [${dataset.name}] is protected by dataset policy and cannot be filtered, sorted, searched, or aggregated.",
            )
        }
        if (refs.unqualifiedSearch) {
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "Unqualified search on dataset [${dataset.name}] is refused while columns are protected by dataset policy.",
            )
        }
    }

    /** Applies [decision]'s `columnActions` to a response row after static schema masking. */
    fun applyColumnActions(record: ObjectNode, decision: DatasetPolicyDecision, dataset: QueryDataset): ObjectNode {
        if (decision.columnActions.isEmpty()) return record
        decision.columnActions.forEach { (column, action) ->
            when (action) {
                ColumnAction.DENY -> record.remove(column)
                ColumnAction.REDACT -> if (record.has(column)) record.putNull(column)
                ColumnAction.MASK -> {
                    val staticallySensitive =
                        dataset.declaration.fields[QueryField(column)]?.maskRule is DeclarationValue.Set
                    if (!staticallySensitive && record.has(column) && !record[column].isNull) {
                        record.put(column, MASKED_LITERAL)
                    }
                }
                ColumnAction.ALLOW -> Unit
            }
        }
        return record
    }

    /**
     * Applies [decision]'s `columnActions` and `minGroupCount` to [descriptor] and recomputes
     * [QueryModelDescriptor.version] mixing the caller's canonical column-policy fingerprint so HTTP `ETag`s
     * never collide across roles.
     */
    fun applyDescriptor(descriptor: QueryModelDescriptor, decision: DatasetPolicyDecision): QueryModelDescriptor {
        if (decision.columnActions.isEmpty() && decision.minGroupCount == null) return descriptor
        val actions = decision.columnActions
        val denied = actions.filterValues { it == ColumnAction.DENY }.keys
        val fields = descriptor.fields.mapNotNull { field ->
            when (actions[field.path]) {
                ColumnAction.DENY -> null
                ColumnAction.REDACT -> field.copy(
                    enum = null,
                    sensitivity = SensitivityDescriptor(SensitivityLevel.CONFIDENTIAL, comparable = false),
                    filter = FieldFilterDescriptor(emptyList()),
                    sort = FieldSortDescriptor(paged = false, cursor = false),
                    aggregate = null,
                )
                ColumnAction.MASK -> if (field.sensitivity == null) {
                    field.copy(
                        enum = null,
                        sensitivity = SensitivityDescriptor(SensitivityLevel.DISPLAY, comparable = false),
                        filter = FieldFilterDescriptor(emptyList()),
                        sort = FieldSortDescriptor(paged = false, cursor = false),
                        aggregate = null,
                    )
                } else {
                    field
                }
                ColumnAction.ALLOW, null -> field
            }
        }
        val unsearchable = LinkedHashSet<String>(denied)
        descriptor.fields.forEach { field ->
            val action = actions[field.path]
            if (action == ColumnAction.REDACT || (action == ColumnAction.MASK && field.sensitivity == null)) {
                unsearchable += field.path
            }
        }
        val search = descriptor.record.search?.let { existing ->
            val kept = existing.fields.filterNot { it in unsearchable }
            if (kept.isEmpty()) null else SearchDescriptor(existing.modes, kept)
        }
        val elements = descriptor.elements.filterNot { it.path in denied }
        val updated = descriptor.copy(
            version = "",
            record = descriptor.record.copy(search = search),
            fields = fields,
            elements = elements,
        )
        return updated.copy(version = versionOf(updated, policyFingerprint(decision)))
    }

    /**
     * Enforces k-anonymity (`minGroupCount > 1`) on [query]: reuses an existing unfiltered `COUNT` metric when
     * present (avoiding extra work and `MAX_METRICS` overflow, and keeping the user's metric intact), otherwise
     * appends a synthetic non-colliding count metric to strip from emitted buckets (or rejects cleanly with 400 when
     * already at [AggregationQuery.MAX_METRICS]).
     */
    fun enforceKAnonymity(query: AggregationQuery, minGroupCount: Int?): KAnonymityPlan {
        if (minGroupCount == null || minGroupCount <= 1) return KAnonymityPlan(query)
        val existingCount = query.metrics.firstOrNull {
            it is AggregationMetric.Count && it.filter === MatchAllFilter
        }
        val countAlias: String
        val stripAlias: String?
        val metrics: List<AggregationMetric>
        if (existingCount != null) {
            countAlias = existingCount.alias
            stripAlias = null
            metrics = query.metrics
        } else {
            if (query.metrics.size >= AggregationQuery.MAX_METRICS) {
                throw QueryRequestException(
                    message = "Aggregation query already declares ${query.metrics.size} metrics " +
                        "(limit ${AggregationQuery.MAX_METRICS}); include an unfiltered count metric or fewer metrics.",
                    code = QueryErrorCodes.INVALID_REQUEST,
                    name = "metrics",
                    problem = QueryErrors.INVALID,
                )
            }
            val existingAliases = query.metrics.mapTo(HashSet()) { it.alias } + query.groupBy.map { it.alias }
            countAlias = generateSequence(0) { it + 1 }
                .map { idx -> if (idx == 0) K_COUNT_PREFIX else "${K_COUNT_PREFIX}_$idx" }
                .first { it !in existingAliases }
            stripAlias = countAlias
            metrics = query.metrics + AggregationMetric.Count.of(countAlias)
        }
        val combinedHaving = if (query.groupBy.isNotEmpty()) {
            val kHaving = HavingExpression.gte(countAlias, minGroupCount.toLong())
            query.having?.let { it and kHaving } ?: kHaving
        } else {
            query.having
        }
        val rewritten = AggregationQuery(
            filter = query.filter,
            elements = query.elements,
            groupBy = query.groupBy,
            metrics = metrics,
            sort = query.sort,
            limit = query.limit,
            having = combinedHaving,
        )
        return KAnonymityPlan(rewritten, countAlias = countAlias, stripAlias = stripAlias)
    }

    private fun policyFingerprint(decision: DatasetPolicyDecision): String = buildString {
        append("policy:")
        decision.columnActions.entries.sortedBy { it.key }.forEach { (col, action) ->
            append(col).append('=').append(action.name).append(';')
        }
        decision.minGroupCount?.let { append("minGroupCount=").append(it) }
    }

    private fun aliasMapOf(dataset: QueryDataset): Map<String, String> = buildMap {
        dataset.declaration.fields.forEach { (field, decl) ->
            val aliases = (decl.aliases as? DeclarationValue.Set<Set<QueryField<*>>>)?.value.orEmpty()
            aliases.forEach { alias -> put(alias.path, field.path) }
        }
    }

    private fun canonicalize(path: String, aliases: Map<String, String>): String = aliases[path] ?: path

    private fun matchesProtected(path: String, protected: Set<String>): String? =
        protected.firstOrNull { col -> path == col || path.startsWith("$col.") }

    private fun projectionPaths(projection: Projection): Set<String> =
        projection.include.mapTo(LinkedHashSet()) { it.path }

    @Suppress("CyclomaticComplexMethod")
    private fun referencedColumns(query: Any): QueryReferences {
        val refs = QueryReferences()
        if (query is FilterCapable<*>) collectFilter(query.filter, refs)
        // AggregationQuery.sort names output aliases (groupBy/metric aliases), never raw dataset columns.
        if (query is SortCapable && query !is AggregationQuery) query.sort.forEach { refs.columns += it.field.path }
        if (query is AggregationQuery) {
            collectAggregation(query, refs)
        }
        return refs
    }

    @Suppress("CyclomaticComplexMethod")
    private fun collectAggregation(query: AggregationQuery, refs: QueryReferences) {
        query.elements.forEach { element ->
            refs.columns += element.path.path
            collectFilter(element.filter, refs, prefix = element.path.path)
        }
        query.groupBy.forEach { group ->
            when (group) {
                is AggregationGroup.Terms -> {
                    group.field?.let { refs.columns += it.path }
                    group.expression?.let { collectExpression(it, refs.columns) }
                }
                is AggregationGroup.Histogram -> {
                    group.field?.let { refs.columns += it.path }
                    group.expression?.let { collectExpression(it, refs.columns) }
                }
                is AggregationGroup.DateHistogram -> refs.columns += group.field.path
                is AggregationGroup.DatePart -> refs.columns += group.field.path
            }
        }
        query.metrics.forEach { metric ->
            collectFilter(metric.filter, refs)
            when (metric) {
                is AggregationMetric.Numeric -> collectExpression(metric.expression, refs.columns)
                is AggregationMetric.DistinctCount -> collectExpression(metric.expression, refs.columns)
                is AggregationMetric.Percentile -> collectExpression(metric.expression, refs.columns)
                is AggregationMetric.Any -> refs.columns += metric.field.path
                is AggregationMetric.Edge -> {
                    refs.columns += metric.field.path
                    metric.orderBy?.let { refs.columns += it.path }
                }
                is AggregationMetric.Count, is AggregationMetric.Derived -> Unit
            }
        }
    }

    private fun collectFilter(filter: FilterExpression, refs: QueryReferences, prefix: String? = null) {
        when (filter) {
            is AndFilter -> filter.operands.forEach { collectFilter(it, refs, prefix) }
            is OrFilter -> filter.operands.forEach { collectFilter(it, refs, prefix) }
            is NorFilter -> filter.operands.forEach { collectFilter(it, refs, prefix) }
            is ElementMatchFilter -> {
                val elemPath = qualify(prefix, filter.field.path)
                refs.columns += elemPath
                collectFilter(filter.predicate, refs, elemPath)
            }
            is SearchFilter -> {
                if (filter.fields.isEmpty()) {
                    refs.unqualifiedSearch = true
                } else {
                    filter.fields.forEach { refs.columns += qualify(prefix, it.path) }
                }
            }
            is ExpressionFilter -> collectExpression(filter.expression, refs.columns)
            is FieldPredicate -> refs.columns += qualify(prefix, filter.field.path)
            else -> Unit
        }
    }

    private fun qualify(prefix: String?, path: String): String =
        if (prefix == null || path == prefix || path.startsWith("$prefix.")) path else "$prefix.$path"

    private fun collectExpression(expr: AggregationExpression, out: MutableSet<String>) {
        when (expr) {
            is AggregationExpression.Field -> out += expr.field.path
            is AggregationExpression.Binary -> {
                collectExpression(expr.left, out)
                collectExpression(expr.right, out)
            }
            is AggregationExpression.DateDiff -> {
                out += expr.from.path
                out += expr.to.path
            }
            is AggregationExpression.Constant -> Unit
        }
    }
}
