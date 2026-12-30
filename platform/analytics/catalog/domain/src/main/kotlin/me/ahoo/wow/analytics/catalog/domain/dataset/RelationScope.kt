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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/** A relation addressable by alias inside a dataset or subquery scope: a table, an unnest, or a rollup. */
internal sealed interface Relation {
    val source: BoundSource

    data class Table(override val source: BoundSource) : Relation

    data class Elements(val unnest: BoundUnnest, override val source: BoundSource) : Relation

    data class Totals(val rollup: BoundRollup) : Relation {
        override val source: BoundSource get() = rollup.source
    }
}

/** A value of [source] a reference gives; [exact] is false for what a rollup's metric computes from it. */
internal data class Origin(
    val source: BoundSource,
    val ref: DatasetExpression.Ref,
    val exact: Boolean,
)

/** A reference resolved against a [RelationScope], carrying its relation, origins, type, nullability, and lineage. */
internal class ResolvedRef(
    val ref: DatasetExpression.Ref,
    val relation: Relation,
    val origins: List<Origin>,
    val type: String,
    val nullable: Boolean,
    val sensitivity: DatasetSensitivity?,
    val reference: DatasetReference?,
)

/** The outcome of resolving a single [DatasetExpression.Ref] against a [RelationScope]. */
internal sealed interface Resolution {
    data object Value : Resolution

    data class Refused(val problem: String, val absent: Boolean) : Resolution

    /** The referenced relation did not bind and has already recorded its own problem. */
    data object Unbound : Resolution
}

/**
 * Single source of truth for alias -> [Relation] dispatch across binding, typing, lineage, and SQL compilation:
 * resolves table, unnest, and rollup aliases to their origins, ClickHouse types, nullability, sensitivity, and
 * aggregate references in one place.
 */
internal class RelationScope private constructor(
    private val relations: Map<String, Relation>,
    private val declared: Set<String>,
    private val leftAliases: Set<String>,
    private val expanded: Map<String, UnnestStep>,
    private val extracted: Map<ExtractionKey, ProjectedExtraction> = emptyMap(),
) {
    /** The bound [Relation] for [alias], or null when [alias] is unknown or did not bind. */
    fun relationOf(alias: String): Relation? = relations[alias]

    /** The root source alias behind [alias] (unwrapping any unnest), or [alias] itself when unbound. */
    fun rootAlias(alias: String): String = relations[alias]?.source?.alias ?: alias

    /** Whether [sourceAlias] is brought in by a `LEFT JOIN`. */
    fun isLeftJoined(sourceAlias: String): Boolean = sourceAlias in leftAliases

    /**
     * The step by which a subquery of its source has expanded the unnest [alias], so that this scope reads the column it
     * is projected as, or null when this scope's own `ARRAY JOIN` names its elements.
     */
    fun expandedStep(alias: String): UnnestStep? = expanded[alias]

    /** Returns a copy of this scope reading each [ProjectedExtraction] from its projected scalar column. */
    fun withExtracted(extractions: Map<ExtractionKey, ProjectedExtraction>): RelationScope =
        if (extractions.isEmpty()) this else RelationScope(relations, declared, leftAliases, expanded, extractions)

    /** The projected scalar column for ([ref], [mode]) when an expanded source subquery extracted it, or null. */
    fun extractedColumn(ref: DatasetExpression.Ref, mode: ExtractionMode): ProjectedExtraction? =
        extracted[DatasetUnnestPlan.normalizeKey(ExtractionKey(ref, mode), this)]

    /** Physical ClickHouse type of [column] on [source]. */
    fun physicalType(source: BoundSource, column: String): String =
        source.state.columns.first { it.name == column }.type

    /** Physical ClickHouse type of [column] on the bound relation [alias]. */
    fun physicalType(alias: String, column: String): String =
        physicalType(relations.getValue(alias).source, column)

    /** Resolves [ref] when its alias is in [visible], returning a [Resolution] with exact problem text and absence. */
    fun resolve(ref: DatasetExpression.Ref, visible: Set<String>, what: String): Resolution {
        val relation = relations[ref.alias]
        if (relation == null) {
            return if (ref.alias !in declared) {
                Resolution.Refused("$what reads $ref: ${ref.alias} is not an alias of the sources.", absent = false)
            } else {
                Resolution.Unbound
            }
        }
        if (ref.alias !in visible) {
            return Resolution.Refused("$what reads $ref before ${ref.alias} is joined.", absent = false)
        }
        return when (relation) {
            is Relation.Elements -> if (!relation.unnest.complete) {
                Resolution.Unbound
            } else {
                checkOrigin(
                    relation.source,
                    relation.unnest.expand(ref),
                    relation.unnest.depth,
                    ref,
                    what,
                )
            }
            is Relation.Table -> checkOrigin(relation.source, ref, 0, ref, what)
            is Relation.Totals -> when {
                !relation.rollup.complete -> Resolution.Unbound
                ref.path.isNotEmpty() ->
                    Resolution.Refused("$what reads $ref: rollup column ${ref.column} has no sub-path.", absent = false)
                ref.column !in relation.rollup.outputNames -> Resolution.Refused(
                    "$what reads $ref: ${ref.column} is not an output of rollup ${relation.rollup.alias}.",
                    absent = false,
                )
                else -> Resolution.Value
            }
        }
    }

    /** Resolves every reference of [expression] against [visible], recording any problems into [problems]. */
    fun resolve(
        expression: DatasetExpression,
        visible: Set<String>,
        what: String,
        problems: DatasetProblems,
    ): DatasetExpression? {
        var resolved = true
        expression.refs().forEach { ref ->
            when (val outcome = resolve(ref, visible, what)) {
                Resolution.Value -> Unit
                is Resolution.Refused -> {
                    problems.record(outcome)
                    resolved = false
                }
                Resolution.Unbound -> resolved = false
            }
        }
        return expression.takeIf { resolved }
    }

    /** Parses [text] as a single reference and resolves it against [visible], recording problems into [problems]. */
    fun parseRef(
        text: String,
        visible: Set<String>,
        what: String,
        problems: DatasetProblems,
    ): DatasetExpression.Ref? {
        val expression = try {
            DatasetExpression.parse(text)
        } catch (error: DatasetExpressionException) {
            problems += "$what: ${error.message}"
            return null
        }
        if (expression !is DatasetExpression.Ref) {
            problems += "$what is $text: a reference <alias>.<column>."
            return null
        }
        return resolve(expression, visible, what, problems) as DatasetExpression.Ref?
    }

    /** The references that name a value which is there, whatever is missing beside them. */
    fun known(refs: Iterable<DatasetExpression.Ref>): List<ResolvedRef> = refs.mapNotNull(::resolveKnown)

    /** Resolves a known-valid [ref] in this scope. */
    operator fun get(ref: DatasetExpression.Ref): ResolvedRef =
        buildResolved(ref, relations.getValue(ref.alias))

    /** Highest sensitivity across [refs]; keeps a partial mask only when [keepMask] and every highest mark is exact. */
    fun sensitivityOf(refs: List<DatasetExpression.Ref>, keepMask: Boolean): DatasetSensitivity? =
        DatasetLineage.sensitivityOf(refs.flatMap(::originsOf), keepMask)

    /** Sensitive references among [refs] with their level, in encounter order. */
    fun sensitive(refs: Iterable<DatasetExpression.Ref>): List<DatasetSensitiveValue> =
        refs.distinct().mapNotNull { ref ->
            resolveKnown(ref)?.sensitivity?.level?.let { level -> DatasetSensitiveValue(ref.toString(), level) }
        }

    /** Underlying source inputs of [ref] as `<source id>/<column>[.<path>]` (or source wildcard for `COUNT`). */
    fun inputsOf(ref: DatasetExpression.Ref): List<String> {
        val relation = relations.getValue(ref.alias)
        val origins = originsOf(ref, relation)
        if (origins.isEmpty()) return listOf("${relation.source.id}/*")
        return origins.map { origin ->
            val path = (listOf(origin.ref.column) + origin.ref.path).joinToString(".")
            "${origin.source.id}/$path"
        }.distinct()
    }

    /** Underlying source origins of [ref] without resolving its warehouse column type. */
    fun originsOf(ref: DatasetExpression.Ref): List<Origin> = originsOf(ref, relations.getValue(ref.alias))

    private fun checkOrigin(
        source: BoundSource,
        target: DatasetExpression.Ref,
        depth: Int,
        shown: DatasetExpression.Ref,
        what: String,
    ): Resolution {
        DatasetLineage.refusal(source.state, target, "$what reads $shown")?.let { return it }
        DatasetPathTypes.refDepthProblem(source.state, target, depth, what, shown)?.let {
            return Resolution.Refused(it, absent = false)
        }
        return Resolution.Value
    }

    private fun resolveKnown(ref: DatasetExpression.Ref): ResolvedRef? {
        val relation = relations[ref.alias] ?: return null
        val valid = when (relation) {
            is Relation.Elements -> hasPhysicalColumn(relation.source.state, relation.unnest.expand(ref))
            is Relation.Table -> hasPhysicalColumn(relation.source.state, ref)
            is Relation.Totals -> ref.path.isEmpty() && ref.column in relation.rollup.outputNames
        }
        return if (valid) buildResolved(ref, relation) else null
    }

    /** Whether [ref]'s physical column exists on [source] (and is JSON when reading a sub-path), regardless of declaration. */
    private fun hasPhysicalColumn(source: SourceState, ref: DatasetExpression.Ref): Boolean {
        val col = source.columns.firstOrNull { it.name == ref.column } ?: return false
        return ref.path.isEmpty() || DatasetLineage.isJsonColumn(col.type)
    }

    private fun buildResolved(ref: DatasetExpression.Ref, relation: Relation): ResolvedRef {
        val origins = originsOf(ref, relation)
        val type = typeOf(ref, relation)
        val nullable = isNullable(ref, relation, type)
        val sensitivity = DatasetLineage.sensitivityOf(origins, keepMask = true)
        val reference = origins.singleOrNull { it.exact }
            ?.let { DatasetLineage.referenceOf(it.source.state, it.ref) }
        return ResolvedRef(
            ref = ref,
            relation = relation,
            origins = origins,
            type = type,
            nullable = nullable,
            sensitivity = sensitivity,
            reference = reference,
        )
    }

    private fun originsOf(ref: DatasetExpression.Ref, relation: Relation): List<Origin> = when (relation) {
        is Relation.Table -> listOf(Origin(relation.source, ref, exact = true))
        is Relation.Elements -> listOf(Origin(relation.source, relation.unnest.expand(ref), exact = true))
        is Relation.Totals -> {
            val rollup = relation.rollup
            val key = rollup.keyByName(ref.column)
            val metric = rollup.metricByName(ref.column)
            when {
                key != null -> listOf(Origin(rollup.source, key.expandedRef, exact = true))
                metric != null -> metric.expandedRefs.map { Origin(rollup.source, it, exact = false) }
                else -> emptyList()
            }
        }
    }

    private fun typeOf(ref: DatasetExpression.Ref, relation: Relation): String = when (relation) {
        is Relation.Elements -> DatasetPathTypes.clickHouseTypeOf(relation.source.state, relation.unnest.expand(ref))
        is Relation.Totals -> rollupTypeOf(ref, relation.rollup)
        is Relation.Table -> {
            val physical = physicalType(relation.source, ref.column)
            when {
                ref.path.isEmpty() -> physical
                DatasetValueTypes.isJson(physical) -> DatasetValueTypes.jsonPathType(physical, ref.path) ?: "JSON"
                else -> DatasetPathTypes.clickHouseTypeOf(relation.source.state, ref)
            }
        }
    }

    private fun rollupTypeOf(ref: DatasetExpression.Ref, rollup: BoundRollup): String {
        val inner = rollup.innerScope
        val key = rollup.keyByName(ref.column)
        if (key != null) return inner[key.ref].type
        val metric = rollup.metricByName(ref.column) ?: return DatasetPathTypes.CH_STRING
        val value = metric.expression ?: metric.ref
        if (metric.function == DatasetRollupFunction.COUNT || value == null) return "UInt64"
        return DatasetSums.typeOf(metric.function, value, inner)
            ?: metric.ref?.let { inner[it].type }
            ?: DatasetValueTypes.wideScale(value, inner)?.let { "Nullable(Decimal(76, $it))" }
            ?: DatasetPathTypes.CH_FLOAT64
    }

    private fun isNullable(ref: DatasetExpression.Ref, relation: Relation, type: String): Boolean {
        if (relation.source.alias in leftAliases) return true
        if (relation is Relation.Totals) {
            val metric = relation.rollup.metricByName(ref.column)
            if (metric != null) {
                if (metric.function == DatasetRollupFunction.COUNT) return false
                if (metric.expression != null) return true
            }
        }
        return DatasetValueTypes.isNullableType(type) || DatasetValueTypes.isJson(type)
    }

    companion object {
        /**
         * Builds a single-source scope (`source` + its [unnests]) for rollups and the subqueries that expand unnests,
         * reading those in [expanded] as the columns they are projected as.
         */
        fun of(
            source: BoundSource,
            unnests: List<BoundUnnest>,
            declared: Set<String> = emptySet(),
            expanded: List<UnnestStep> = emptyList(),
        ): RelationScope {
            val map = linkedMapOf<String, Relation>(source.alias to Relation.Table(source))
            unnests.forEach { map[it.alias] = Relation.Elements(it, source) }
            return RelationScope(
                relations = map,
                declared = declared + map.keys,
                leftAliases = emptySet(),
                expanded = expanded.associateBy { it.unnest.alias },
            )
        }

        /** Builds a dataset binding scope from [definition] and the bound sources, unnests, and rollups. */
        fun of(
            definition: DatasetDefinition,
            aliases: Map<String, BoundSource>,
            unnests: Map<String, BoundUnnest>,
            rollups: Map<String, BoundRollup>,
        ): RelationScope {
            val declaredRollups = definition.rollups.mapTo(HashSet()) { it.alias }
            val map = linkedMapOf<String, Relation>()
            aliases.forEach { (alias, source) ->
                if (alias !in declaredRollups) map[alias] = Relation.Table(source)
            }
            rollups.forEach { (alias, rollup) -> map[alias] = Relation.Totals(rollup) }
            unnests.forEach { (alias, unnest) ->
                map[alias] = Relation.Elements(unnest, aliases.getValue(unnest.rootSourceAlias))
            }
            val declared = buildSet {
                definition.sources.forEach { add(it.alias) }
                definition.rollups.forEach { add(it.alias) }
                definition.unnests.forEach { add(it.alias) }
            }
            val leftAliases = definition.joins.filter { it.kind == DatasetJoinKind.LEFT }.mapTo(HashSet()) { it.alias }
            return RelationScope(
                relations = map,
                declared = declared,
                leftAliases = leftAliases,
                expanded = emptyMap(),
            )
        }

        /** Builds the compiled scope of a fully bound [dataset]. */
        fun of(dataset: BoundDataset): RelationScope {
            val rollupsByAlias = dataset.rollupsByAlias
            val sourcesByAlias = dataset.sources.associateBy { it.alias }
            val map = linkedMapOf<String, Relation>()
            dataset.sources.forEach { source ->
                if (source.alias !in rollupsByAlias) map[source.alias] = Relation.Table(source)
            }
            dataset.rollups.forEach { rollup -> map[rollup.alias] = Relation.Totals(rollup) }
            dataset.unnests.forEach { unnest ->
                map[unnest.alias] = Relation.Elements(unnest, sourcesByAlias.getValue(unnest.rootSourceAlias))
            }
            val leftAliases = dataset.joins.filter { it.kind == DatasetJoinKind.LEFT }
                .mapTo(HashSet()) { it.source.alias }
            return RelationScope(
                relations = map,
                declared = map.keys,
                leftAliases = leftAliases,
                expanded = dataset.expansions.values.flatten().associateBy { it.unnest.alias },
            )
        }
    }
}
