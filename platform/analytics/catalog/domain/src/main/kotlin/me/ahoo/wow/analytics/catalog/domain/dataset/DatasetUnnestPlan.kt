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

/**
 * An [unnest] that a subquery of its source expands: by a `LEFT ARRAY JOIN` when it [keepsEmpty], so a row whose array
 * is empty stays, else by an `ARRAY JOIN`, which drops it. Its element is projected as [BoundUnnest.projectedName] only
 * while something further out still reads it raw ([SourceExpansionPlan]).
 */
internal data class UnnestStep(val unnest: BoundUnnest, val keepsEmpty: Boolean)

/** How an outer expression reads a value inside an expanded source's JSON column or unnest element. */
internal enum class ExtractionMode {
    /** Typed value extraction (`DatasetJsonExtraction.refSql(..., forceText = false)`). */
    VALUE,

    /** Text extraction (`DatasetJsonExtraction.refSql(..., forceText = true)`), e.g. non-integer join keys. */
    TEXT,

    /** JSON array length (`DatasetJsonExtraction.jsonLengthSql(...)`). */
    LENGTH,
}

/** Key identifying one outer JSON extraction from an expanded source. */
internal data class ExtractionKey(
    val ref: DatasetExpression.Ref,
    val mode: ExtractionMode,
)

/**
 * One extracted leaf value projected out of an expanded source's subquery so the raw JSON column or parent unnest
 * element can be dropped before any later unnest or `GLOBAL JOIN`.
 *
 * [stepIndex] is the step of [UnnestStep]s at which the extraction runs (`0` for a physical JSON column of the source,
 * or the index of the step that expands `ref.alias`); [keepsEmpty] is true when [ref] reads an unnest expanded with
 * `LEFT ARRAY JOIN`, so a `LEFT JOIN` without a match wraps the outputs that are not nullable, a key's text and an
 * array's length, in `ifNull`.
 */
internal data class ProjectedExtraction(
    val key: ExtractionKey,
    val rootSourceAlias: String,
    val columnName: String,
    val stepIndex: Int,
    val keepsEmpty: Boolean,
)

/**
 * What an expanded source's subqueries project to the outer `SELECT`: extracted scalar leaf columns ([extractions]),
 * physical columns still read whole or by an outer unnest ([rawColumns]), and raw unnest elements still read by an
 * outer unnest ([rawUnnests]). Of a source that expands one join key alone, all that is read outside is raw.
 */
internal data class SourceExpansionPlan(
    val extractions: List<ProjectedExtraction> = emptyList(),
    val rawColumns: Set<String> = emptySet(),
    val rawUnnests: Set<String> = emptySet(),
)

/**
 * Which unnests a subquery of their source expands, one `ARRAY JOIN` to each `SELECT` of it: ClickHouse's former
 * analyzer (`enable_analyzer = 0`) refuses a `SELECT` with two (#11664). An unnest that is the only one of its `SELECT`
 * stays there, so the text of a view that never had two is what it was.
 */
internal object DatasetUnnestPlan {
    /**
     * The steps of each source of a dataset, by its alias, a parent before its children. A joined source always expands
     * the unnests its `ON` reads ([BoundJoin.preUnnested]), dropping empty arrays. Once the view's own `SELECT` would
     * expand two, both the subject and each joined source expand their remaining unnests in subqueries, keeping empty
     * arrays whatever the join's kind: a row that matched stays, and join keys on a subject unnest read a plain column.
     */
    fun of(subject: String, joins: List<BoundJoin>, unnests: Collection<BoundUnnest>): Map<String, List<UnnestStep>> {
        val byAlias = unnests.associateBy { it.alias }
        val joinKeys = joins.flatMapTo(HashSet()) { it.preUnnested }
        val others = unnests.filter { it.alias !in joinKeys }
        fun othersOf(source: String): List<UnnestStep> =
            others.filter { it.rootSourceAlias == source }.map { UnnestStep(it, keepsEmpty = true) }
        return buildMap {
            othersOf(subject).takeIf { others.size > 1 && it.isNotEmpty() }?.let { put(subject, it) }
            joins.forEach { join ->
                val keys = join.preUnnested.map { UnnestStep(byAlias.getValue(it), keepsEmpty = false) }
                val steps = if (others.size > 1) keys + othersOf(join.source.alias) else keys
                if (steps.isNotEmpty()) put(join.source.alias, steps)
            }
        }
    }

    /** The steps of a rollup's source, which drop empty arrays; none when the rollup's own `SELECT` expands its only one. */
    fun ofRollup(unnests: Collection<BoundUnnest>): List<UnnestStep> =
        if (unnests.size > 1) unnests.map { UnnestStep(it, keepsEmpty = false) } else emptyList()

    /**
     * Plans leaf scalar extractions for every source in [expansions], so raw JSON-text columns and parent unnest
     * elements are dropped as soon as their last child unnest finishes instead of being duplicated onto every element
     * row or into a `GLOBAL JOIN` hash table.
     *
     * A joined source that expands only the one unnest its `ON` reads extracts nothing: its subquery never had two
     * `ARRAY JOIN`s, and another text would have [DatasetExposure] find that a view published before reads its sources
     * otherwise, though its rows are the same.
     */
    @Suppress("LongParameterList")
    fun planExtractions(
        sources: Map<String, BoundSource>,
        expansions: Map<String, List<UnnestStep>>,
        scope: RelationScope,
        expressions: List<DatasetExpression>,
        joinKeys: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
        ownUnnests: List<BoundUnnest>,
    ): Map<String, SourceExpansionPlan> {
        if (expansions.isEmpty()) return emptyMap()
        val outerKeys = collectOuterKeys(expressions, joinKeys, scope)
        return expansions.mapValues { (sourceAlias, steps) ->
            if (steps.isEmpty()) {
                SourceExpansionPlan()
            } else {
                planSource(sources.getValue(sourceAlias), steps, outerKeys, ownUnnests, scope)
            }
        }
    }

    private fun planSource(
        source: BoundSource,
        steps: List<UnnestStep>,
        outerKeys: List<ExtractionKey>,
        ownUnnests: List<BoundUnnest>,
        scope: RelationScope,
    ): SourceExpansionPlan {
        val sourceAlias = source.alias
        val stepIndexByAlias = steps.withIndex().associate { (index, step) -> step.unnest.alias to index }
        val ownParents = ownUnnests.filter { it.rootSourceAlias == sourceAlias }.map { it.parentRef }
        val onlyKey = steps.singleOrNull()?.takeUnless { it.keepsEmpty }
        if (onlyKey != null) {
            val read = outerKeys.map { it.ref } + ownParents
            return SourceExpansionPlan(
                rawColumns = read.filter { it.alias == sourceAlias }.mapTo(LinkedHashSet()) { it.column },
                rawUnnests = setOf(onlyKey.unnest.alias),
            )
        }
        val rawColumns = rawColumnsOf(source, outerKeys, ownParents, scope)
        val rawUnnests = ownParents.filter { it.alias in stepIndexByAlias }.mapTo(LinkedHashSet()) { it.alias }
        val reserved = (source.state.columns.map { it.name } + steps.map { it.unnest.projectedName }).toMutableSet()
        var nextIndex = 0
        fun nextName(): String {
            while (true) {
                val candidate = "${DatasetBinder.HIDDEN_UNNEST_PREFIX}v_${nextIndex++}"
                if (reserved.add(candidate)) return candidate
            }
        }
        val extractions = outerKeys.mapNotNull { key ->
            extractionFor(key, sourceAlias, steps, stepIndexByAlias, rawColumns, rawUnnests, scope, ::nextName)
        }
        return SourceExpansionPlan(extractions, rawColumns, rawUnnests)
    }

    private fun rawColumnsOf(
        source: BoundSource,
        outerKeys: List<ExtractionKey>,
        ownParents: List<DatasetExpression.Ref>,
        scope: RelationScope,
    ): Set<String> = buildSet {
        ownParents.filter { it.alias == source.alias }.forEach { add(it.column) }
        outerKeys.filter { it.ref.alias == source.alias }.forEach { key ->
            if (key.ref.path.isEmpty() || DatasetValueTypes.isJson(scope.physicalType(source, key.ref.column))) {
                add(key.ref.column)
            }
        }
    }

    @Suppress("LongParameterList")
    private fun extractionFor(
        key: ExtractionKey,
        sourceAlias: String,
        steps: List<UnnestStep>,
        stepIndexByAlias: Map<String, Int>,
        rawColumns: Set<String>,
        rawUnnests: Set<String>,
        scope: RelationScope,
        nextName: () -> String,
    ): ProjectedExtraction? = when (scope.relationOf(key.ref.alias)) {
        is Relation.Table -> if (
            key.ref.alias == sourceAlias &&
            key.ref.path.isNotEmpty() &&
            key.ref.column !in rawColumns
        ) {
            ProjectedExtraction(
                key = key,
                rootSourceAlias = sourceAlias,
                columnName = nextName(),
                stepIndex = 0,
                keepsEmpty = false,
            )
        } else {
            null
        }
        is Relation.Elements -> {
            val stepIndex = stepIndexByAlias[key.ref.alias]
            if (stepIndex != null && key.ref.alias !in rawUnnests) {
                ProjectedExtraction(
                    key = key,
                    rootSourceAlias = sourceAlias,
                    columnName = nextName(),
                    stepIndex = stepIndex,
                    keepsEmpty = steps[stepIndex].keepsEmpty,
                )
            } else {
                null
            }
        }
        is Relation.Totals, null -> null
    }

    private fun collectOuterKeys(
        expressions: List<DatasetExpression>,
        joinKeys: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
        scope: RelationScope,
    ): List<ExtractionKey> {
        val raw = ArrayList<ExtractionKey>()
        expressions.forEach { collectExpressionReads(it, scope, raw) }
        joinKeys.forEach { (left, right) ->
            val bothInteger = DatasetValueTypes.isIntegerType(scope[left].type) &&
                DatasetValueTypes.isIntegerType(scope[right].type)
            listOf(left, right).forEach { ref ->
                val mode = if (!bothInteger && DatasetJsonExtraction.isJsonTextBacked(ref, scope)) {
                    ExtractionMode.TEXT
                } else {
                    ExtractionMode.VALUE
                }
                raw += ExtractionKey(ref, mode)
            }
        }
        return raw.map { normalizeKey(it, scope) }.distinct()
    }

    /**
     * [key], or for the text of a value that is text the value itself, so that a key which is a column too is projected
     * once: `nullIf(…, '')` compares a join key, and makes a `NULL` and an empty text one.
     */
    internal fun normalizeKey(key: ExtractionKey, scope: RelationScope): ExtractionKey =
        if (key.mode == ExtractionMode.TEXT && scope[key.ref].type == DatasetPathTypes.CH_STRING) {
            ExtractionKey(key.ref, ExtractionMode.VALUE)
        } else {
            key
        }

    private fun collectExpressionReads(
        expression: DatasetExpression,
        scope: RelationScope,
        out: MutableList<ExtractionKey>,
    ) {
        when (expression) {
            is DatasetExpression.Ref -> out += ExtractionKey(expression, ExtractionMode.VALUE)
            is DatasetExpression.Literal -> Unit
            is DatasetExpression.Unary -> collectExpressionReads(expression.operand, scope, out)
            is DatasetExpression.Binary -> {
                collectExpressionReads(expression.left, scope, out)
                collectExpressionReads(expression.right, scope, out)
            }
            is DatasetExpression.In -> {
                collectExpressionReads(expression.operand, scope, out)
                expression.values.forEach { collectExpressionReads(it, scope, out) }
            }
            is DatasetExpression.Between -> {
                collectExpressionReads(expression.operand, scope, out)
                collectExpressionReads(expression.lower, scope, out)
                collectExpressionReads(expression.upper, scope, out)
            }
            is DatasetExpression.IsNull -> collectExpressionReads(expression.operand, scope, out)
            is DatasetExpression.Call -> {
                if (DatasetJsonExtraction.jsonLengthSql(expression, scope) != null) {
                    out += ExtractionKey(expression.arguments[0] as DatasetExpression.Ref, ExtractionMode.LENGTH)
                } else {
                    expression.arguments.forEach { collectExpressionReads(it, scope, out) }
                }
            }
        }
    }
}
