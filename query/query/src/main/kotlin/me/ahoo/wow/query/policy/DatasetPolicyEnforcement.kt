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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagingMode
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.RewritableFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.SortCapable
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.descriptor.ConstraintDescriptor
import me.ahoo.wow.query.descriptor.FieldDescriptor
import me.ahoo.wow.query.descriptor.FieldFilterDescriptor
import me.ahoo.wow.query.descriptor.FieldSortDescriptor
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.descriptor.RecordDescriptor
import me.ahoo.wow.query.descriptor.SearchDescriptor
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.descriptor.SensitivityDescriptor
import me.ahoo.wow.query.descriptor.StreamDescriptor
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.versionOf
import me.ahoo.wow.spi.auth.Authorization
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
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
 * - Enforces k-anonymity [DatasetPolicyDecision.minGroupCount] on `AGGREGATION` and `COUNT`, and refuses the window
 *   metrics, whose values would hold those of the groups it hides.
 */
@InternalWowApi
@OptIn(WowSpi::class)
internal object DatasetPolicyEnforcement {
    private const val MASKED_LITERAL = "***"

    /**
     * One operation on [dataset] as Layer 3 restricts it: what [resolver] decides of its caller, asked once the caller
     * may read the model at all ([after]), and what the steps after it read of that decision. The query is what the
     * caller submitted, `null` where the operation submits none; its answer may carry positions: a cursor's token, a
     * streamed record's.
     */
    internal class Operation(
        private val resolver: DatasetPolicyResolver,
        private val dataset: QueryDataset,
        private val query: Any? = null,
        private val positions: Boolean = false,
    ) : AbstractCoroutineContextElement(Key) {
        /** What [resolver] decided; nothing restricted before it is asked, or when there is no caller to ask about. */
        @Volatile
        var decision: DatasetPolicyDecision = DatasetPolicyDecision.ALLOW
            private set

        @Volatile
        var rowFilter: FilterExpression = MatchAllFilter
            private set

        /** How the aggregation was rewritten for [DatasetPolicyDecision.minGroupCount]. */
        @Volatile
        var kAnonymity: KAnonymityPlan? = null

        suspend fun decide(caller: Caller, action: ReadAction) {
            val decided = evaluate(resolver, dataset, caller, action)
            query?.let { validateQuery(it, decided, dataset) }
            if (query is AggregationQuery) refuseWindows(query, decided, dataset)
            if (positions && protectsPosition(decided, dataset)) throw positionDenied(dataset)
            rowFilter = compileRowFilter(decided, dataset)
            decision = decided
        }

        fun applied(record: ObjectNode): ObjectNode = applyColumnActions(record, decision, dataset)

        fun applied(records: List<ObjectNode>): List<ObjectNode> =
            if (decision.columnActions.isEmpty()) records else records.map { applied(it) }

        companion object Key : CoroutineContext.Key<Operation>
    }

    /**
     * [authorizer], then the Layer 3 policy of the [Operation] under way: a caller [authorizer] refuses is told that
     * refusal and nothing of the policy, whose decision point is not asked.
     */
    internal fun after(authorizer: ReadAuthorizer): ReadAuthorizer = ReadAuthorizer { caller, read ->
        val verdict = authorizer.authorize(caller, read)
        if (verdict !is Authorization.Denied) {
            // Every read of the gateway sets its own: one that does not must not run without its policy.
            checkNotNull(coroutineContext[Operation]) { "A read of [${read.type}] runs outside its dataset policy." }
                .decide(caller, read)
        }
        verdict
    }

    /** Filter registered on a dataset gateway to rewrite an aggregation for the [Operation]'s `minGroupCount`. */
    internal val K_ANONYMITY_FILTER: QueryFilter = object : QueryFilter {
        override val order: Int = Int.MIN_VALUE

        @Suppress("UNCHECKED_CAST")
        override suspend fun <Q : RewritableFilter<Q>> prepare(context: QueryContext<Q>): Q {
            val query = context.query as? AggregationQuery ?: return context.query
            val operation = coroutineContext[Operation] ?: return context.query
            val plan = enforceKAnonymity(query, operation.decision.minGroupCount)
            operation.kAnonymity = plan
            return plan.query as Q
        }
    }

    /** Policy registered on a dataset gateway to inject the active Layer 3 row filter as a trusted AND conjunct. */
    internal val ROW_FILTER_POLICY: QueryPolicy = object : QueryPolicy {
        override val order: Int = ScopeQueryPolicy.ORDER + 2

        override suspend fun evaluate(caller: QueryCaller, context: QueryContext<*>): FilterExpression =
            coroutineContext[Operation]?.rowFilter ?: MatchAllFilter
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
        val action = ReadAction(dataset.name, QueryModel.DATASET, operation, caller.entry, caller.vouched)
        return evaluate(resolver, dataset, acting, action)
    }

    private suspend fun evaluate(
        resolver: DatasetPolicyResolver,
        dataset: QueryDataset,
        caller: Caller,
        action: ReadAction,
    ): DatasetPolicyDecision {
        if (caller.service) return DatasetPolicyDecision.ALLOW
        val enforced = DatasetPolicyDecisions.enforceConfidentialFloor(
            canonical(resolver.resolve(caller, dataset, action), dataset),
            dataset
        )
        if (!enforced.authorized) {
            throw ReadDeniedException(
                enforced.denyCode ?: FrameworkCodes.AUTH_FORBIDDEN,
                "Dataset policy denied ${action.operation} on [${dataset.name}].",
            )
        }
        return enforced
    }

    /** [decision] with each column under its own name, the strictest action of those it was given under its aliases. */
    private fun canonical(decision: DatasetPolicyDecision, dataset: QueryDataset): DatasetPolicyDecision {
        val aliases = aliasMapOf(dataset)
        if (aliases.isEmpty() || decision.columnActions.keys.all { canonicalize(it, aliases) == it }) return decision
        val actions = LinkedHashMap<String, ColumnAction>()
        decision.columnActions.forEach { (column, action) ->
            actions.merge(canonicalize(column, aliases), action, ColumnAction::stricterOf)
        }
        return DatasetPolicyDecision(
            authorized = decision.authorized,
            denyCode = decision.denyCode,
            rowFilter = decision.rowFilter,
            columnActions = actions,
            minGroupCount = decision.minGroupCount,
        )
    }

    /**
     * Whether [decision] protects a column of [dataset]'s unique key: a cursor's token and a streamed record's
     * position hold the last row's tenant and identity as they are stored, readable by whoever holds them.
     */
    fun protectsPosition(decision: DatasetPolicyDecision, dataset: QueryDataset): Boolean {
        val protected = nonComparable(decision, dataset)
        return listOfNotNull(dataset.scope.tenant, dataset.identity)
            .any { matchesProtected(it.path, protected) != null }
    }

    private fun positionDenied(dataset: QueryDataset) = ReadDeniedException(
        FrameworkCodes.AUTH_FORBIDDEN,
        "Dataset [${dataset.name}] cannot be read by cursor while dataset policy protects a column of its unique key: " +
            "a position holds its value. Read it by page.",
    )

    /** The columns a query may not compare, sort, search or aggregate under [decision]. */
    private fun nonComparable(decision: DatasetPolicyDecision, dataset: QueryDataset): Set<String> =
        decision.columnActions.filter { (column, action) ->
            when (action) {
                ColumnAction.DENY, ColumnAction.REDACT -> true
                ColumnAction.MASK -> !dataset.masksStatically(column)
                ColumnAction.ALLOW -> false
            }
        }.keys

    private fun QueryDataset.masksStatically(column: String): Boolean =
        declaration.fields[QueryField(column)]?.maskRule is DeclarationValue.Set

    /** The columns [decision] denies, each with those below it, by the column's name or an alias of it. */
    fun deniedColumns(decision: DatasetPolicyDecision, dataset: QueryDataset): DeniedColumns {
        val denied = decision.columnActions.filterValues { it == ColumnAction.DENY }.keys
        if (denied.isEmpty()) return DeniedColumns.NONE
        val aliases = aliasMapOf(dataset)
        return DeniedColumns { matchesProtected(canonicalize(it, aliases), denied) != null }
    }

    /** Compiles [decision]'s `rowFilter` onto declared dataset logical fields (fail-closed on unknown attributes). */
    fun compileRowFilter(decision: DatasetPolicyDecision, dataset: QueryDataset): FilterExpression {
        if (decision.rowFilter === AccessPredicate.Allowed) return MatchAllFilter
        val declared = dataset.declaration.fields.keys
        return AccessFilters.compile(decision.rowFilter) { attribute ->
            QueryField(attribute.name).takeIf { it in declared }
        }
    }

    /**
     * The columns a query reads, each by its whole path: a field inside an expanded or matched element is written
     * relative to it.
     */
    private class QueryReferences(val dataset: QueryDataset) {
        /** Each column with the path the query wrote for it, an alias say, or `null` when the query names none. */
        private val written: MutableMap<String, String?> = LinkedHashMap()
        val columns: Set<String> get() = written.keys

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

        /** The column the dataset reads for something the query states without naming a column: a system field, say. */
        fun addImplied(field: QueryField<*>?) {
            field?.let { written.putIfAbsent(canonicalize(it.path, aliases), null) }
        }

        fun addValue(field: QueryField<*>, scope: String?) {
            values += add(field, scope)
        }

        /**
         * The first of these that is one of [protected], below one, or, read whole, above one, as a refusal names it:
         * as the query wrote it, so that the refusal tells no name the caller did not bring; `null` for none.
         */
        fun named(protected: Set<String>): String? {
            val column = columns.firstOrNull { matchesProtected(it, protected) != null }
                ?: values.firstOrNull { value -> protected.any { it.startsWith("$value.") } }
                ?: return null
            return written[column]?.let { "Column [$it]" } ?: "A column this query reads without naming it"
        }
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
        val nonComparable = nonComparable(decision, dataset)
        if (nonComparable.isEmpty()) return
        val aliases = aliasMapOf(dataset)

        if (query is Queryable<*>) {
            projectionPaths(query.projection)
                .firstOrNull { matchesProtected(canonicalize(it, aliases), denied) != null }
                ?.let { col ->
                    throw ReadDeniedException(
                        FrameworkCodes.AUTH_FORBIDDEN,
                        "Column [$col] of dataset [${dataset.name}] is denied by dataset policy.",
                    )
                }
        }
        val refs = referencedColumns(query, dataset)
        refs.named(denied)?.let { column ->
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "$column of dataset [${dataset.name}] is denied by dataset policy.",
            )
        }
        refs.named(nonComparable)?.let { column ->
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "$column of dataset [${dataset.name}] is protected by dataset policy and cannot be filtered, sorted, searched, or aggregated.",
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
                ColumnAction.DENY -> record.at(column) { holder, name -> holder.remove(name) }
                ColumnAction.REDACT -> record.at(column) { holder, name -> holder.putNull(name) }
                ColumnAction.MASK -> if (!dataset.masksStatically(column)) {
                    record.at(column) { holder, name -> if (!holder[name].isNull) holder.put(name, MASKED_LITERAL) }
                }
                ColumnAction.ALLOW -> Unit
            }
        }
        return record
    }

    /**
     * Runs [action] on each object of this value that holds the last property of [path], with that property's name:
     * below an array in each of its elements. A property whose own name has dots is found under it too.
     */
    private fun JsonNode.at(path: String, action: (ObjectNode, String) -> Unit) {
        when (this) {
            is ArrayNode -> forEach { it.at(path, action) }
            is ObjectNode -> {
                var dot = path.indexOf('.')
                while (dot > 0) {
                    get(path.substring(0, dot))?.at(path.substring(dot + 1), action)
                    dot = path.indexOf('.', dot + 1)
                }
                if (has(path)) action(this, path)
            }
            else -> Unit
        }
    }

    /**
     * Applies [decision]'s `columnActions` and `minGroupCount` to [descriptor] and recomputes
     * [QueryModelDescriptor.version] mixing the caller's canonical column-policy fingerprint so HTTP `ETag`s
     * never collide across roles.
     */
    fun applyDescriptor(
        descriptor: QueryModelDescriptor,
        decision: DatasetPolicyDecision,
        dataset: QueryDataset,
    ): QueryModelDescriptor {
        if (decision.columnActions.isEmpty() && decision.minGroupCount == null) return descriptor
        val denied = deniedColumns(decision, dataset)
        val hidden = nonComparable(decision, dataset)
        fun String.among(columns: Set<String>) = matchesProtected(this, columns) != null
        fun searchable(search: SearchDescriptor, modes: List<SearchMode>): SearchDescriptor? =
            search.fields.filterNot { it.among(hidden) }.takeIf { it.isNotEmpty() }?.let { SearchDescriptor(modes, it) }
        // A search that names no field is refused as soon as one column is protected.
        val modes = descriptor.record.search?.modes.orEmpty().takeIf { hidden.isEmpty() }.orEmpty()
        val record = recordUnder(decision, dataset, descriptor.record)
        val updated = descriptor.copy(
            version = "",
            record = record.copy(search = record.search?.let { searchable(it, modes) }),
            analysis = descriptor.analysis.copy(
                firstLastOrderBy = descriptor.analysis.firstLastOrderBy?.takeUnless { it.among(hidden) },
                windows = descriptor.analysis.windows.takeUnless { decision.hidesGroups }.orEmpty(),
            ),
            fields = descriptor.fields.mapNotNull { fieldUnder(decision, it, it.path.among(hidden)) }
                .map { it.copy(semantic = it.semantic?.without(denied, it.path)) },
            elements = descriptor.elements.filterNot { it.path.among(hidden) }
                .map { element -> element.copy(search = element.search?.let { searchable(it, it.modes) }) },
            // A field under a dynamic key has no masked form of its own: one of a protected column is left out.
            dynamic = descriptor.dynamic.filterNot { it.pattern.among(hidden) }
                .map { it.copy(semantic = it.semantic?.without(denied, it.pattern)) },
            constraints = descriptor.constraints.filterNot {
                it.type == ConstraintDescriptor.CURSOR_UNIQUE_SORT && PagingMode.CURSOR !in record.paging
            }.map { constraint -> constraint.copy(fields = constraint.fields?.filterNot { it in denied }) },
            metrics = descriptor.metrics?.let { metricsUnder(decision, dataset, it, hidden, denied) },
            access = descriptor.access?.let { access ->
                access.copy(maskedColumns = access.maskedColumns?.filterNot { it in denied })
            },
        )
        return updated.copy(version = versionOf(updated, policyFingerprint(decision)))
    }

    /**
     * The declared [metrics] a caller under [decision] may ask for, with no column of [denied] in what they mean: none
     * that reads a column of [hidden] or computes a window that is refused, nor one computed from such a metric.
     */
    private fun metricsUnder(
        decision: DatasetPolicyDecision,
        dataset: QueryDataset,
        metrics: List<SemanticMetricDescriptor>,
        hidden: Set<String>,
        denied: DeniedColumns,
    ): List<SemanticMetricDescriptor> {
        val references = metrics.associateWith {
            QueryReferences(
                dataset
            ).also { refs -> collectMetric(it.metric, refs, null) }
        }
        val withheld = HashSet<String>()
        var offered = metrics
        do {
            val before = offered
            offered = before.filterNot { declared ->
                val metric = declared.metric
                val refused = references.getValue(declared).named(hidden) != null ||
                    decision.hidesGroups && metric.windowed ||
                    metric is AggregationMetric.Derived && metric.expression.reads(withheld)
                refused.also { if (it) withheld += listOf(declared.name, metric.alias) }
            }
        } while (offered.size < before.size)
        return offered.map { declared ->
            // A metric's meaning names a column of the dataset, or one beside the column it reads.
            val columns = references.getValue(declared).columns + ""
            val semantic = columns.fold(declared.semantic) { meaning, column -> meaning?.without(denied, column) }
            if (semantic == declared.semantic) declared else declared.meaning(semantic)
        }
    }

    /** Whether this expression reads one of [metrics], as it is or over a window. */
    private fun DerivedExpression.reads(metrics: Set<String>): Boolean = when (this) {
        is DerivedExpression.MetricRef -> metric in metrics
        is DerivedExpression.Window -> metric in metrics
        is DerivedExpression.Binary -> left.reads(metrics) || right.reads(metrics)
        is DerivedExpression.Constant -> false
    }

    private fun SemanticMetricDescriptor.meaning(semantic: QuerySemanticType?) =
        SemanticMetricDescriptor(name, metric, title, description, semantic, group)

    /**
     * [field] as a caller under [decision] sees it, or `null` when the caller does not: a column's action is that of
     * every column below it, the strictest where several hold. [hidden] says whether no query may compare it.
     */
    private fun fieldUnder(
        decision: DatasetPolicyDecision,
        field: FieldDescriptor,
        hidden: Boolean,
    ): FieldDescriptor? {
        val action = decision.columnActions.filterKeys { matchesProtected(field.path, setOf(it)) != null }.values
            .reduceOrNull(ColumnAction::stricterOf)
        if (action == ColumnAction.DENY) return null
        if (!hidden) return field
        val level = if (action == ColumnAction.REDACT) {
            SensitivityLevel.CONFIDENTIAL
        } else {
            field.sensitivity?.level ?: SensitivityLevel.DISPLAY
        }
        return field.copy(
            enum = null,
            sensitivity = SensitivityDescriptor(level, comparable = false),
            filter = FieldFilterDescriptor(emptyList()),
            sort = FieldSortDescriptor(paged = false, cursor = false),
            aggregate = null,
        )
    }

    /** [record] without what its caller is refused: positions that would hold a protected value, system filters on one. */
    private fun recordUnder(
        decision: DatasetPolicyDecision,
        dataset: QueryDataset,
        record: RecordDescriptor,
    ): RecordDescriptor {
        val hidden = nonComparable(decision, dataset)
        val refused = SYSTEM_OPERATORS.filterValues { column ->
            column(dataset)?.let { matchesProtected(it.path, hidden) } != null
        }.keys
        val offered = record.copy(rootOperators = record.rootOperators - refused)
        return if (protectsPosition(decision, dataset)) {
            offered.copy(paging = record.paging - PagingMode.CURSOR, stream = StreamDescriptor(resumable = false))
        } else {
            offered
        }
    }

    /** The column each system field's filter compares. */
    private val SYSTEM_OPERATORS: Map<FilterOperator, (QueryDataset) -> QueryField<*>?> = mapOf(
        FilterOperator.ID to { it.identity },
        FilterOperator.IDS to { it.identity },
        FilterOperator.TENANT_ID to { it.scope.tenant },
        FilterOperator.OWNER_ID to { it.scope.owner },
        FilterOperator.SPACE_ID to { it.scope.space },
    )

    private fun policyFingerprint(decision: DatasetPolicyDecision): String = buildString {
        append("policy:")
        decision.columnActions.entries.sortedBy { it.key }.forEach { (col, action) ->
            append(col).append('=').append(action.name).append(';')
        }
        decision.minGroupCount?.let { append("minGroupCount=").append(it) }
    }

    /** Every alias [dataset] declares, at any depth, and the column it names. */
    private fun aliasMapOf(dataset: QueryDataset): Map<String, String> = buildMap {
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
    private fun canonicalize(path: String, aliases: Map<String, String>): String {
        if (aliases.isEmpty()) return path
        var end = path.length
        while (end > 0) {
            aliases[path.substring(0, end)]?.let { return it + path.substring(end) }
            end = path.lastIndexOf('.', end - 1)
        }
        return path
    }

    private fun matchesProtected(path: String, protected: Set<String>): String? =
        protected.firstOrNull { col -> path == col || path.startsWith("$col.") }

    private fun projectionPaths(projection: Projection): Set<String> =
        projection.include.mapTo(LinkedHashSet()) { it.path }

    private fun referencedColumns(query: Any, dataset: QueryDataset): QueryReferences {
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

    private fun collectMetric(metric: AggregationMetric, refs: QueryReferences, scope: String?) {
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
                    ?: refs.addImplied(refs.dataset.eventTime.takeIf { scope == null })
            }
            is AggregationMetric.Count, is AggregationMetric.Derived -> Unit
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun collectFilter(filter: FilterExpression, refs: QueryReferences, scope: String?) {
        val dataset = refs.dataset
        when (filter) {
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
            is IdFilter, is IdsFilter -> refs.addImplied(dataset.identity)
            is TenantIdFilter -> refs.addImplied(dataset.scope.tenant)
            is OwnerIdFilter -> refs.addImplied(dataset.scope.owner)
            is SpaceIdFilter -> refs.addImplied(dataset.scope.space)
            else -> Unit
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
}
