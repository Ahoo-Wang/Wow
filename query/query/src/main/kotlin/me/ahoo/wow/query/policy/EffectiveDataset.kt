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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagingMode
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.descriptor.AnalysisDescriptor
import me.ahoo.wow.query.descriptor.ConstraintDescriptor
import me.ahoo.wow.query.descriptor.FieldDescriptor
import me.ahoo.wow.query.descriptor.FieldFilterDescriptor
import me.ahoo.wow.query.descriptor.FieldSortDescriptor
import me.ahoo.wow.query.descriptor.NumericRoundingDescriptor
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.descriptor.RecordDescriptor
import me.ahoo.wow.query.descriptor.SearchDescriptor
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.descriptor.SensitivityDescriptor
import me.ahoo.wow.query.descriptor.StreamDescriptor
import me.ahoo.wow.query.mask.MaskedPaths
import me.ahoo.wow.query.schema.EXPRESSION_ROUNDING_FUNCTION
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.versionOf
import me.ahoo.wow.query.spec.MetricSpec
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/** Whether [DatasetPolicyDecision.columnActions] introduces any restriction beyond [ColumnAction.ALLOW]. */
@OptIn(WowSpi::class)
internal val DatasetPolicyDecision.restrictsColumns: Boolean
    get() = columnActions.values.any { it != ColumnAction.ALLOW }

/**
 * Caller-scoped projection of a governed [QueryDataset] under one Layer 3 [DatasetPolicyDecision].
 *
 * Precomputes the caller's resolved column [verdicts] against the merged [LogicalQuerySchema], [denied] columns,
 * static mask-shape preservation set, unique-key [protectsPosition] guard, and compiled [rowFilter] once per operation
 * so query validation, row masking, audit reporting, and `DESCRIBE` enforce one consistent caller view.
 */
@InternalWowApi
@OptIn(WowSpi::class)
class EffectiveDataset private constructor(
    val dataset: QueryDataset,
    val decision: DatasetPolicyDecision,
    private val definition: LogicalQuerySchema?,
    private val verdicts: Map<String, ColumnVerdict>,
    private val wholeShaped: Set<String>,
    private val stringShaped: Set<String>,
    private val deniedKeys: Set<String>,
    val denied: DeniedColumns,
    val protectsPosition: Boolean,
    val rowFilter: FilterExpression,
) {
    /** Every dynamically restricted column is non-comparable (`MASK`, `REDACT`, `DENY`). */
    private val nonComparable: Set<String>
        get() = verdicts.keys

    private fun canonicalPath(path: String): String = definition?.canonicalPath(path) ?: path

    /** Whether k-anonymity hides small groups for this caller. */
    val hidesGroups: Boolean
        get() = decision.hidesGroups

    /**
     * Validates [query] against denied/protected columns, fail-closed k-anonymity (refusing row-level reads, window
     * metrics, and counts whose [budget] cannot count up to `minGroupCount` when [hidesGroups]), and position-bearing
     * cursors/streams.
     */
    fun admitQuery(query: Any, positions: Boolean = false, budget: QueryBudget? = null) {
        validateQuery(query)
        if (decision.hidesGroups) {
            when (query) {
                is AggregationQuery -> refuseWindows(query, decision, dataset)
                is CountQuery -> refuseCountBudgetBelowMinimum(decision, dataset, budget)
                else -> throw ReadDeniedException(
                    FrameworkCodes.AUTH_FORBIDDEN,
                    "Dataset [${dataset.name}] refuses row-level reads while dataset policy enforces " +
                        "k-anonymity (minGroupCount=${decision.minGroupCount}). Query it with count or aggregate.",
                )
            }
        }
        if (positions) {
            requirePositionAllowed()
        }
    }

    /** Refuses cursor or resumable-stream reads when the caller's policy protects a column of the unique key. */
    fun requirePositionAllowed() {
        if (protectsPosition) {
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "Dataset [${dataset.name}] cannot be read by cursor while dataset policy protects a column of its " +
                    "unique key: a position holds its value. Read it by page.",
            )
        }
    }

    /**
     * Rejects client queries referencing `DENY` columns (anywhere, including projection) or comparing/sorting/
     * aggregating/searching `REDACT` or `MASK` columns, resolving declared field aliases and nested sub-paths before
     * matching.
     */
    @Suppress("ThrowsCount")
    fun validateQuery(query: Any) {
        if (verdicts.isEmpty()) return
        if (query is Queryable<*>) {
            projectionPaths(query.projection)
                .firstOrNull { matchesProtected(canonicalPath(it), deniedKeys) != null }
                ?.let { col ->
                    throw ReadDeniedException(
                        FrameworkCodes.AUTH_FORBIDDEN,
                        "Column [$col] of dataset [${dataset.name}] is denied by dataset policy.",
                    )
                }
        }
        val refs = referencedColumns(query, dataset, ::canonicalPath)
        refs.named(deniedKeys)?.let { column ->
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "$column of dataset [${dataset.name}] is denied by dataset policy.",
            )
        }
        refs.named(nonComparable)?.let { column ->
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "$column of dataset [${dataset.name}] is protected by dataset policy and cannot be filtered, " +
                    "sorted, searched, or aggregated.",
            )
        }
        if (refs.unqualifiedSearch) {
            throw ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "Unqualified search on dataset [${dataset.name}] is refused while columns are protected by " +
                    "dataset policy.",
            )
        }
    }

    /** Applies each column's [ColumnVerdict] to a response row after static schema masking. */
    fun applyRecord(record: ObjectNode): ObjectNode {
        if (verdicts.isEmpty()) return record
        verdicts.forEach { (column, verdict) ->
            when (verdict.shown) {
                ColumnVerdict.Shown.ABSENT -> record.at(column) { holder, name -> holder.remove(name) }
                ColumnVerdict.Shown.NULLED -> record.at(column) { holder, name -> holder.putNull(name) }
                ColumnVerdict.Shown.MASKED -> if (column !in wholeShaped) {
                    record.at(column) { holder, name ->
                        val current = holder[name]
                        if (!current.isNull) {
                            if (current.isString) {
                                if (column !in stringShaped) holder.put(name, MASKED_LITERAL)
                            } else {
                                holder.putNull(name)
                            }
                        }
                    }
                }
                ColumnVerdict.Shown.PLAIN -> Unit
            }
        }
        return record
    }

    /**
     * The masked fields of a response to this caller, as its audit names them: [schema]'s own, and each column whose
     * value [applyRecord] keeps back, masked, redacted or denied. Every entry in [nonComparable] is already resolved
     * against the model's logical definition.
     */
    internal fun maskedPaths(schema: QueryModelSchema): MaskedPaths =
        MaskedPaths.of(schema) + MaskedPaths(nonComparable.toList(), emptyList())

    /** Applies [decision]'s `columnActions` to every response row in [records]. */
    fun applyRecords(records: List<ObjectNode>): List<ObjectNode> =
        if (verdicts.isEmpty()) records else records.map(::applyRecord)

    /**
     * Applies [decision]'s `columnActions` and `minGroupCount` to [descriptor] and recomputes
     * [QueryModelDescriptor.version] mixing the caller's canonical column-policy fingerprint so HTTP `ETag`s
     * never collide across roles. An `ALLOW`-only decision leaves the descriptor and its `ETag` unchanged.
     */
    fun applyDescriptor(descriptor: QueryModelDescriptor): QueryModelDescriptor {
        if (verdicts.isEmpty() && decision.minGroupCount == null) return descriptor
        fun String.isHidden() = matchesProtected(this, nonComparable) != null
        fun searchable(search: SearchDescriptor, modes: List<SearchMode>): SearchDescriptor? =
            search.fields.filterNot { it.isHidden() }.takeIf { it.isNotEmpty() }?.let { SearchDescriptor(modes, it) }
        // A search that names no field is refused as soon as one column is protected.
        val modes = descriptor.record.search?.modes.orEmpty().takeIf { nonComparable.isEmpty() }.orEmpty()
        val record = recordUnder(descriptor.record)
        val limits = if (decision.hidesGroups) {
            descriptor.limits.copy(
                aggregation = descriptor.limits.aggregation.copy(
                    maxMetrics = (descriptor.limits.aggregation.maxMetrics - 1).coerceAtLeast(0),
                    maxExpressionDepth = (descriptor.limits.aggregation.maxExpressionDepth - 1).coerceAtLeast(0),
                ),
            )
        } else {
            descriptor.limits
        }
        val updated = descriptor.copy(
            version = "",
            record = record.copy(search = record.search?.let { searchable(it, modes) }),
            limits = limits,
            analysis = descriptor.analysis.copy(
                firstLastOrderBy = descriptor.analysis.firstLastOrderBy?.takeUnless { it.isHidden() },
                windows = descriptor.analysis.windows.takeUnless { decision.hidesGroups }.orEmpty(),
                hidesGroups = decision.hidesGroups,
                rounding = filterRounding(descriptor.analysis.rounding, descriptor.analysis),
            ),
            fields = descriptor.fields.mapNotNull { fieldUnder(it, it.path.isHidden()) }
                .map { it.copy(semantic = it.semantic?.without(denied, it.path)) },
            elements = descriptor.elements.filterNot { it.path.isHidden() }
                .map { element -> element.copy(search = element.search?.let { searchable(it, it.modes) }) },
            // A field under a dynamic key has no masked form of its own: one of a protected column is left out.
            dynamic = descriptor.dynamic.filterNot { it.pattern.isHidden() }
                .map { it.copy(semantic = it.semantic?.without(denied, it.pattern)) },
            constraints = filterConstraints(descriptor.constraints, PagingMode.CURSOR in record.paging),
            metrics = descriptor.metrics?.let(::metricsUnder),
            access = descriptor.access?.let { access ->
                access.copy(maskedColumns = access.maskedColumns?.filterNot { it in denied })
            },
        )
        return updated.copy(version = versionOf(updated, policyFingerprint(verdicts, decision)))
    }

    private fun isHiddenPath(path: String): Boolean = matchesProtected(path, nonComparable) != null

    private fun filterRounding(
        rounding: List<NumericRoundingDescriptor>?,
        analysis: AnalysisDescriptor,
    ): List<NumericRoundingDescriptor>? = rounding?.mapNotNull { entry ->
        if (entry.fields.isEmpty()) {
            val offered = entry.functions.filter { fn ->
                when (fn) {
                    EXPRESSION_ROUNDING_FUNCTION -> analysis.expressions
                    WireNames.of(MetricSpec.DERIVED) -> fn in analysis.metrics
                    else -> true
                }
            }
            offered.takeIf { it.isNotEmpty() }?.let { entry.copy(functions = it) }
        } else {
            entry.fields.filterNot(::isHiddenPath).takeIf { it.isNotEmpty() }?.let { entry.copy(fields = it) }
        }
    }?.takeIf { it.isNotEmpty() }

    private fun filterConstraints(
        constraints: List<ConstraintDescriptor>,
        hasCursor: Boolean,
    ): List<ConstraintDescriptor> = constraints.filterNot {
        it.type == ConstraintDescriptor.CURSOR_UNIQUE_SORT && !hasCursor
    }.mapNotNull { constraint ->
        val visible = if (constraint.type == ConstraintDescriptor.OVERLONG_KEYWORD_SKIPPED) {
            constraint.fields?.filterNot(::isHiddenPath)
        } else {
            constraint.fields?.filterNot { it in denied }
        }
        if (constraint.type == ConstraintDescriptor.OVERLONG_KEYWORD_SKIPPED && visible.isNullOrEmpty()) {
            null
        } else {
            constraint.copy(fields = visible)
        }
    }

    /**
     * The declared [metrics] this caller may ask for, with no denied column in what they mean: none that reads a
     * non-comparable column or computes a window that is refused, itself or through a metric it is computed from.
     */
    private fun metricsUnder(metrics: List<SemanticMetricDescriptor>): List<SemanticMetricDescriptor> {
        val byAlias = metrics.map { it.metric }.associateBy { it.alias }
        return metrics.mapNotNull { declared ->
            val refs = QueryReferences(dataset, ::canonicalPath)
            val parts = declared.metric.parts(byAlias).onEach { collectMetric(it, refs, null) }
            if (refs.named(nonComparable) != null || decision.hidesGroups && parts.any { it.windowed }) {
                return@mapNotNull null
            }
            // A sibling its meaning names is beside the value it is computed from; a count's is the dataset's own.
            val columns = refs.values.ifEmpty { setOf("") }
            val semantic = columns.fold(declared.semantic) { meaning, column -> meaning?.without(denied, column) }
            if (semantic == declared.semantic) declared else declared.meaning(semantic)
        }
    }

    private fun SemanticMetricDescriptor.meaning(semantic: QuerySemanticType?) =
        SemanticMetricDescriptor(name, metric, title, description, semantic, group)

    /**
     * [field] as this caller sees it, or `null` when denied: a column's verdict is the join of every verdict at or
     * above its path. [hidden] says whether no query may compare it.
     */
    private fun fieldUnder(field: FieldDescriptor, hidden: Boolean): FieldDescriptor? {
        if (!hidden) return field
        val verdict = verdicts.entries
            .filter { (key, _) -> matchesProtected(field.path, setOf(key)) != null }
            .map { it.value }
            .fold(ColumnVerdict.PLAIN, ColumnVerdict::join)
        if (!verdict.projectable) return null
        val level = if (verdict.shown == ColumnVerdict.Shown.NULLED) {
            SensitivityLevel.CONFIDENTIAL
        } else {
            field.sensitivity?.level ?: SensitivityLevel.DISPLAY
        }
        val mask = field.sensitivity?.mask?.takeIf { verdict.shown == ColumnVerdict.Shown.MASKED }
        return field.copy(
            enum = null,
            sensitivity = SensitivityDescriptor(level, comparable = false, aggregationFilterable = false, mask = mask),
            filter = FieldFilterDescriptor(emptyList()),
            sort = FieldSortDescriptor(paged = false, cursor = false),
            aggregate = null,
        )
    }

    /** [record] without what this caller is refused: row-level reads under k-anonymity, protected positions, system filters. */
    private fun recordUnder(record: RecordDescriptor): RecordDescriptor {
        val refused = SYSTEM_OPERATORS.filterValues { column ->
            column(dataset)?.let { matchesProtected(it.path, nonComparable) } != null
        }.keys
        val offered = record.copy(rootOperators = record.rootOperators - refused)
        return when {
            decision.hidesGroups -> offered.copy(
                paging = emptyList(),
                stream = StreamDescriptor(resumable = false),
            )
            protectsPosition -> offered.copy(
                paging = record.paging - PagingMode.CURSOR,
                stream = StreamDescriptor(resumable = false),
            )
            else -> offered
        }
    }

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

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}
        private const val MASKED_LITERAL = "***"

        private val SYSTEM_OPERATORS: Map<FilterOperator, (QueryDataset) -> QueryField<*>?> = mapOf(
            FilterOperator.ID to { it.identity },
            FilterOperator.IDS to { it.identity },
            FilterOperator.TENANT_ID to { it.scope.tenant },
            FilterOperator.OWNER_ID to { it.scope.owner },
            FilterOperator.SPACE_ID to { it.scope.space },
        )

        /** An unrestricted caller view of [dataset] (no column denials, no row filter, no k-anonymity floor). */
        fun unrestricted(dataset: QueryDataset, definition: LogicalQuerySchema? = null): EffectiveDataset =
            EffectiveDataset(
                dataset = dataset,
                decision = DatasetPolicyDecision.ALLOW,
                definition = definition,
                verdicts = emptyMap(),
                wholeShaped = emptySet(),
                stringShaped = emptySet(),
                deniedKeys = emptySet(),
                denied = DeniedColumns.NONE,
                protectsPosition = false,
                rowFilter = MatchAllFilter,
            )

        /**
         * Builds the single caller-scoped projection of [dataset] under [decision], resolving column actions against
         * the merged [definition]. A decision that restricts no column needs no [definition]; any non-`ALLOW` column
         * action that cannot be resolved against [definition] refuses the read.
         */
        fun of(
            dataset: QueryDataset,
            decision: DatasetPolicyDecision,
            definition: LogicalQuerySchema? = null,
        ): EffectiveDataset {
            if (decision === DatasetPolicyDecision.ALLOW) return unrestricted(dataset, definition)
            val rowFilter = compileRowFilter(decision, dataset)
            if (!decision.restrictsColumns) {
                return EffectiveDataset(
                    dataset = dataset,
                    decision = decision,
                    definition = definition,
                    verdicts = emptyMap(),
                    wholeShaped = emptySet(),
                    stringShaped = emptySet(),
                    deniedKeys = emptySet(),
                    denied = DeniedColumns.NONE,
                    protectsPosition = false,
                    rowFilter = rowFilter,
                )
            }
            val active = definition ?: throw unresolved(
                dataset,
                decision.columnActions.entries.first { it.value != ColumnAction.ALLOW }.key,
            )
            val verdicts = linkedMapOf<String, ColumnVerdict>()
            val wholeShaped = linkedSetOf<String>()
            val stringShaped = linkedSetOf<String>()
            decision.columnActions.forEach { (column, action) ->
                if (action == ColumnAction.ALLOW) return@forEach
                val path = active.columnOf(column) ?: throw unresolved(dataset, column)
                val value = active.valueAt(path)
                val static = active.staticVerdict(path)
                val textValued = value?.textValued == true || static.shown == ColumnVerdict.Shown.MASKED
                val joined = static join ColumnVerdict.fromDynamic(action, textValued)
                verdicts[path] = verdicts[path]?.join(joined) ?: joined
                if (value?.maskRule != null) wholeShaped += path
                if (value?.hasStaticMask() == true) stringShaped += path
            }
            val deniedKeys = verdicts.filterValues { !it.projectable }.keys
            val nonComparable = verdicts.keys
            val denied = if (deniedKeys.isEmpty()) {
                DeniedColumns.NONE
            } else {
                DeniedColumns { matchesProtected(active.canonicalPath(it), deniedKeys) != null }
            }
            val protectsPosition = listOfNotNull(dataset.scope.tenant, dataset.identity)
                .any { matchesProtected(it.path, nonComparable) != null }
            return EffectiveDataset(
                dataset = dataset,
                decision = decision,
                definition = active,
                verdicts = verdicts,
                wholeShaped = wholeShaped,
                stringShaped = stringShaped,
                deniedKeys = deniedKeys,
                denied = denied,
                protectsPosition = protectsPosition,
                rowFilter = rowFilter,
            )
        }

        private fun unresolved(dataset: QueryDataset, column: String): ReadDeniedException {
            logger.warn {
                "Dataset [${dataset.name}] policy restricts unresolved column [$column]; refusing read."
            }
            return ReadDeniedException(
                FrameworkCodes.AUTH_FORBIDDEN,
                "Dataset [${dataset.name}] refuses the read: its dataset policy restricts a column the dataset " +
                    "does not have.",
            )
        }

        private fun compileRowFilter(decision: DatasetPolicyDecision, dataset: QueryDataset): FilterExpression {
            if (decision.rowFilter === AccessPredicate.Allowed) return MatchAllFilter
            val declared = dataset.declaration.fields.keys
            return AccessFilters.compile(decision.rowFilter) { attribute ->
                QueryField(attribute.name).takeIf { it in declared }
            }
        }

        private fun policyFingerprint(
            verdicts: Map<String, ColumnVerdict>,
            decision: DatasetPolicyDecision,
        ): String = buildString {
            append("policy:")
            verdicts.entries.sortedBy { it.key }.forEach { (col, verdict) ->
                append(col).append('=')
                    .append(if (verdict.comparable) 'C' else 'N')
                    .append(':')
                    .append(verdict.shown.name)
                    .append(';')
            }
            decision.minGroupCount?.let { append("minGroupCount=").append(it) }
        }

        private fun projectionPaths(projection: Projection): Set<String> =
            projection.include.mapTo(LinkedHashSet()) { it.path }
    }
}
