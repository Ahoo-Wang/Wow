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
import me.ahoo.wow.query.mask.MaskedPaths
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySemanticType
import me.ahoo.wow.query.schema.mayHold
import me.ahoo.wow.query.schema.versionOf
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Caller-scoped projection of a governed [QueryDataset] under one Layer 3 [DatasetPolicyDecision].
 *
 * Precomputes the caller's canonical aliases, [denied] columns, non-comparable columns, unique-key [protectsPosition]
 * guard, and compiled [rowFilter] once per operation so query validation, row masking and `DESCRIBE` enforce one
 * consistent caller view.
 */
@InternalWowApi
@OptIn(WowSpi::class)
class EffectiveDataset private constructor(
    val dataset: QueryDataset,
    val decision: DatasetPolicyDecision,
    private val aliases: Map<String, String>,
    private val verdicts: Map<String, ColumnVerdict>,
    private val deniedKeys: Set<String>,
    private val nonComparable: Set<String>,
    val denied: DeniedColumns,
    val protectsPosition: Boolean,
    val rowFilter: FilterExpression,
) {
    /** The effective [ColumnVerdict] for [column] (canonicalized across aliases and enclosing ancestors). */
    fun verdictOf(column: String): ColumnVerdict {
        if (verdicts.isEmpty()) return ColumnVerdict.PLAIN
        val canonical = canonicalize(column, aliases)
        return verdicts.entries
            .filter { (key, _) -> canonical == key || canonical.startsWith("$key.") }
            .map { it.value }
            .fold(ColumnVerdict.PLAIN, ColumnVerdict::join)
    }

    /** Whether k-anonymity hides small groups for this caller. */
    val hidesGroups: Boolean
        get() = decision.hidesGroups

    /**
     * Validates [query] against denied/protected columns, fail-closed k-anonymity (refusing row-level reads and window
     * metrics when [hidesGroups]), and position-bearing cursors/streams.
     */
    fun admitQuery(query: Any, positions: Boolean = false) {
        validateQuery(query)
        if (decision.hidesGroups) {
            when (query) {
                is AggregationQuery -> refuseWindows(query, decision, dataset)
                is CountQuery -> Unit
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
     * aggregating/searching `REDACT` columns (or newly `MASK`ed columns that are not statically declared as
     * comparable), resolving declared field aliases and nested sub-paths before matching.
     */
    @Suppress("ThrowsCount")
    fun validateQuery(query: Any) {
        if (verdicts.isEmpty() || nonComparable.isEmpty()) return
        if (query is Queryable<*>) {
            projectionPaths(query.projection)
                .firstOrNull { matchesProtected(canonicalize(it, aliases), deniedKeys) != null }
                ?.let { col ->
                    throw ReadDeniedException(
                        FrameworkCodes.AUTH_FORBIDDEN,
                        "Column [$col] of dataset [${dataset.name}] is denied by dataset policy.",
                    )
                }
        }
        val refs = referencedColumns(query, dataset)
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
                ColumnVerdict.Shown.MASKED -> if (!dataset.masksStatically(column)) {
                    record.at(column) { holder, name ->
                        val current = holder[name]
                        if (!current.isNull) {
                            if (current.isString) holder.put(name, MASKED_LITERAL) else holder.putNull(name)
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
     * value [applyRecord] keeps back, masked, redacted or denied. One that no query can name, below an object that does
     * not declare it, is named too, since the response may hold it ([mayHold]). One the dataset declares nothing at or
     * above is no column of it.
     */
    internal fun maskedPaths(schema: QueryModelSchema): MaskedPaths {
        val kept = nonComparable.filter {
            val path = it.split('.')
            schema.root.properties[path.first()]?.mayHold(path.drop(1)) == true
        }
        return MaskedPaths.of(schema) + MaskedPaths(kept, emptyList())
    }

    /** Applies [decision]'s `columnActions` to every response row in [records]. */
    fun applyRecords(records: List<ObjectNode>): List<ObjectNode> =
        if (verdicts.isEmpty()) records else records.map(::applyRecord)

    /**
     * Applies [decision]'s `columnActions` and `minGroupCount` to [descriptor] and recomputes
     * [QueryModelDescriptor.version] mixing the caller's canonical column-policy fingerprint so HTTP `ETag`s
     * never collide across roles.
     */
    fun applyDescriptor(descriptor: QueryModelDescriptor): QueryModelDescriptor {
        if (decision.columnActions.isEmpty() && decision.minGroupCount == null) return descriptor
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
            ),
            fields = descriptor.fields.mapNotNull { fieldUnder(it, it.path.isHidden()) }
                .map { it.copy(semantic = it.semantic?.without(denied, it.path)) },
            elements = descriptor.elements.filterNot { it.path.isHidden() }
                .map { element -> element.copy(search = element.search?.let { searchable(it, it.modes) }) },
            // A field under a dynamic key has no masked form of its own: one of a protected column is left out.
            dynamic = descriptor.dynamic.filterNot { it.pattern.isHidden() }
                .map { it.copy(semantic = it.semantic?.without(denied, it.pattern)) },
            constraints = descriptor.constraints.filterNot {
                it.type == ConstraintDescriptor.CURSOR_UNIQUE_SORT && PagingMode.CURSOR !in record.paging
            }.map { constraint -> constraint.copy(fields = constraint.fields?.filterNot { it in denied }) },
            metrics = descriptor.metrics?.let(::metricsUnder),
            access = descriptor.access?.let { access ->
                access.copy(maskedColumns = access.maskedColumns?.filterNot { it in denied })
            },
        )
        return updated.copy(version = versionOf(updated, policyFingerprint(verdicts, decision)))
    }

    /**
     * The declared [metrics] this caller may ask for, with no denied column in what they mean: none that reads a
     * non-comparable column or computes a window that is refused, itself or through a metric it is computed from.
     */
    private fun metricsUnder(metrics: List<SemanticMetricDescriptor>): List<SemanticMetricDescriptor> {
        val byAlias = metrics.map { it.metric }.associateBy { it.alias }
        return metrics.mapNotNull { declared ->
            val refs = QueryReferences(dataset)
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
        val verdict = verdicts.entries
            .filter { (key, _) -> matchesProtected(field.path, setOf(key)) != null }
            .map { it.value }
            .fold(ColumnVerdict.PLAIN, ColumnVerdict::join)
        if (!verdict.projectable) return null
        if (!hidden && verdict.comparable) return field
        val level = if (verdict.shown == ColumnVerdict.Shown.NULLED) {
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
        private const val MASKED_LITERAL = "***"

        private val SYSTEM_OPERATORS: Map<FilterOperator, (QueryDataset) -> QueryField<*>?> = mapOf(
            FilterOperator.ID to { it.identity },
            FilterOperator.IDS to { it.identity },
            FilterOperator.TENANT_ID to { it.scope.tenant },
            FilterOperator.OWNER_ID to { it.scope.owner },
            FilterOperator.SPACE_ID to { it.scope.space },
        )

        /** An unrestricted caller view of [dataset] (no column denials, no row filter, no k-anonymity floor). */
        fun unrestricted(dataset: QueryDataset): EffectiveDataset = EffectiveDataset(
            dataset = dataset,
            decision = DatasetPolicyDecision.ALLOW,
            aliases = emptyMap(),
            verdicts = emptyMap(),
            deniedKeys = emptySet(),
            nonComparable = emptySet(),
            denied = DeniedColumns.NONE,
            protectsPosition = false,
            rowFilter = MatchAllFilter,
        )

        /** Builds the single caller-scoped projection of [dataset] under [decision]. */
        fun of(dataset: QueryDataset, decision: DatasetPolicyDecision): EffectiveDataset {
            if (decision === DatasetPolicyDecision.ALLOW) return unrestricted(dataset)
            val aliases = aliasMapOf(dataset)
            val verdicts = linkedMapOf<String, ColumnVerdict>()
            decision.columnActions.forEach { (column, action) ->
                val canonical = canonicalize(column, aliases)
                val declaration = fieldDeclarationOf(dataset, canonical)
                val staticRule = (declaration?.maskRule as? DeclarationValue.Set)?.value
                val staticFloor = ColumnVerdict.fromStatic(
                    level = staticRule?.level,
                    displayComparable = staticRule?.level == SensitivityLevel.DISPLAY,
                    redacted = staticRule?.mask == QueryMask.REDACT,
                )
                val dynamic = ColumnVerdict.fromDynamic(
                    action = action,
                    textValued = isTextValued(declaration),
                    staticallyMasked = staticRule != null,
                )
                val joined = staticFloor join dynamic
                verdicts[canonical] = verdicts[canonical]?.join(joined) ?: joined
            }
            val deniedKeys = verdicts.filterValues { !it.projectable }.keys
            val nonComparable = verdicts.filterValues { !it.comparable }.keys
            val denied = if (deniedKeys.isEmpty()) {
                DeniedColumns.NONE
            } else {
                DeniedColumns { matchesProtected(canonicalize(it, aliases), deniedKeys) != null }
            }
            val protectsPosition = listOfNotNull(dataset.scope.tenant, dataset.identity)
                .any { matchesProtected(it.path, nonComparable) != null }
            val rowFilter = compileRowFilter(decision, dataset)
            return EffectiveDataset(
                dataset = dataset,
                decision = decision,
                aliases = aliases,
                verdicts = verdicts,
                deniedKeys = deniedKeys,
                nonComparable = nonComparable,
                denied = denied,
                protectsPosition = protectsPosition,
                rowFilter = rowFilter,
            )
        }

        private fun compileRowFilter(decision: DatasetPolicyDecision, dataset: QueryDataset): FilterExpression {
            if (decision.rowFilter === AccessPredicate.Allowed) return MatchAllFilter
            val declared = dataset.declaration.fields.keys
            return AccessFilters.compile(decision.rowFilter) { attribute ->
                QueryField(attribute.name).takeIf { it in declared }
            }
        }

        private fun QueryDataset.masksStatically(column: String): Boolean =
            fieldDeclarationOf(this, column)?.maskRule is DeclarationValue.Set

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
