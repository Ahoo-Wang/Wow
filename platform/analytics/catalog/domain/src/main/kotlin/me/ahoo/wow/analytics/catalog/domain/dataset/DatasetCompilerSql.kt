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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource

/**
 * SQL rendering helpers for collection `unnest` (`LEFT ARRAY JOIN` / inner `ARRAY JOIN`), the subqueries that expand a
 * source's unnests, pre-aggregated `rollup` subqueries, and the values an expression computes with.
 */
internal object DatasetCompilerSql {
    /** The keyword of a table join: its right side is read once, by the node that runs the view, whatever the tables are. */
    fun joinKeyword(kind: DatasetJoinKind): String = when (kind) {
        DatasetJoinKind.INNER -> "GLOBAL INNER JOIN "
        DatasetJoinKind.LEFT -> "GLOBAL LEFT JOIN "
    }

    /**
     * Renders an `ARRAY JOIN` clause for [unnest]: `LEFT ARRAY JOIN` when [inner] is false, inner `ARRAY JOIN` inside
     * rollups and for the unnests a join keys on. Wraps nullable parent expressions (such as a `LEFT JOIN` source under
     * `join_use_nulls = 1` or a `Nullable(String)` column) in `ifNull(..., '')` so ClickHouse never fails analysis with
     * `Nested type Array(String) cannot be inside Nullable type`.
     */
    fun unnestClause(unnest: BoundUnnest, scope: RelationScope, inner: Boolean = false): String {
        val rawParent = (scope.relationOf(unnest.parentAlias) as? Relation.Elements)
            ?.let { DatasetJsonExtraction.unnestContainer(it.unnest, scope) }
            ?: "${DatasetCompiler.quote(unnest.parentAlias)}.${DatasetCompiler.quote(unnest.column)}"
        val parentExpr = if (isParentNullable(unnest, scope, inner)) "ifNull($rawParent, '')" else rawParent
        val extract = if (unnest.parentPath.isEmpty()) {
            "JSONExtractArrayRaw($parentExpr)"
        } else {
            val args = unnest.parentPath.joinToString(", ") { DatasetCompiler.literal(it) }
            "JSONExtractArrayRaw($parentExpr, $args)"
        }
        val keyword = if (inner) "ARRAY JOIN" else "LEFT ARRAY JOIN"
        return "$keyword $extract AS ${DatasetCompiler.quote(unnest.alias)}"
    }

    private fun isParentNullable(unnest: BoundUnnest, scope: RelationScope, inner: Boolean): Boolean {
        if (!inner && scope.isLeftJoined(unnest.rootSourceAlias)) return true
        if (scope.relationOf(unnest.parentAlias) !is Relation.Elements) {
            return DatasetValueTypes.isNullableType(scope.physicalType(unnest.parentAlias, unnest.column))
        }
        return false
    }

    /**
     * Renders [source], reading its columns [read], with the unnests of [steps] expanded: a subquery around another for
     * each, so that none has two `ARRAY JOIN`s, and [source] itself without any. All of it is one line, as
     * [DatasetExposure.readOf] takes the first line that starts with `FROM ` for the view's own.
     *
     * `FINAL` stays innermost. Each subquery projects only what later steps, [plan] and the hidden columns of [access]
     * still read, extracting JSON sub-path values as scalar columns at the earliest step where their container is live
     * so raw JSON columns and parent unnest elements end where their arrays are expanded and never fill a join's hash
     * table (unless [plan] keeps them raw).
     */
    @Suppress("LongParameterList")
    fun expandedSource(
        source: BoundSource,
        steps: List<UnnestStep>,
        read: List<String>,
        plan: SourceExpansionPlan,
        access: PublishedDatasetAccessSource?,
        sourceSql: (BoundSource, List<String>) -> String,
    ): String {
        val alias = DatasetCompiler.quote(source.alias)
        val unnests = steps.map { it.unnest }
        return steps.foldIndexed(sourceSql(source, read)) { index, from, step ->
            val scope = RelationScope.of(source, unnests, expanded = steps.take(index))
            val laterParents = unnests.drop(index + 1).map { it.parentRef }
            val columns = plan.rawColumns +
                laterParents.filter { it.alias == source.alias }.map { it.column } +
                accessColumns(access).keys
            val elements = plan.rawUnnests + laterParents.map { it.alias }
            fun projected(unnest: BoundUnnest): String =
                "${DatasetJsonExtraction.unnestContainer(
                    unnest,
                    scope
                )} AS ${DatasetCompiler.quote(unnest.projectedName)}"
            val carried = plan.extractions.filter { it.stepIndex < index }.map { ext ->
                "$alias.${DatasetCompiler.quote(ext.columnName)} AS ${DatasetCompiler.quote(ext.columnName)}"
            }
            val extractedHere = plan.extractions.filter { it.stepIndex == index }.map { ext ->
                "${renderExtraction(ext, scope)} AS ${DatasetCompiler.quote(ext.columnName)}"
            }
            val projections = source.state.columns.map { it.name }.filter { it in columns }
                .map { "$alias.${DatasetCompiler.quote(it)} AS ${DatasetCompiler.quote(it)}" } +
                unnests.take(index + 1).filter { it.alias in elements }.map(::projected) +
                carried +
                extractedHere
            // Its rows count even where nothing reads a value of them, and a subquery projects one column at least.
            val shown = projections.ifEmpty { listOf(projected(step.unnest)) }.joinToString(", ")
            "(SELECT $shown FROM $from ${unnestClause(step.unnest, scope, inner = !step.keepsEmpty)}) AS $alias"
        }
    }

    private fun renderExtraction(extraction: ProjectedExtraction, scope: RelationScope): String =
        when (extraction.key.mode) {
            ExtractionMode.VALUE -> DatasetJsonExtraction.refSql(extraction.key.ref, scope, forceText = false)
            ExtractionMode.TEXT -> DatasetJsonExtraction.refSql(extraction.key.ref, scope, forceText = true)
            ExtractionMode.LENGTH -> checkNotNull(
                DatasetJsonExtraction.jsonLengthSql(
                    DatasetExpression.Call("length", listOf(extraction.key.ref)),
                    scope,
                ),
            )
        }

    /**
     * [sql], the text of [expression], as an operator or a function computes with it: a decimal of more than 38 digits
     * ([DatasetValueTypes.wideScale]) as the double nearest it, as every value the query language computes is.
     * ClickHouse itself multiplies and divides two such decimals past their 256 bits without an error (10.5 * 2 of
     * `Decimal(76, 38)`s is -2.16), and turns one into another double than its nearest. Read as JSON, as a state's
     * number is, its text is the nearest; with an exponent, as the JSON functions read a whole number past 64 bits as 0.
     */
    fun value(expression: DatasetExpression, sql: String, scope: RelationScope): String =
        if (DatasetValueTypes.wideScale(expression, scope) == null) {
            sql
        } else {
            "JSONExtractFloat(concat(toString($sql), 'e0'))"
        }

    /**
     * Renders `in` / `not in` over a `Dynamic` or `JSON` operand via `arrayExists` with `ifNull((__wow_in = v), 0)`
     * and depth-suffixed lambda parameters: ClickHouse rejects `IN` / `NOT IN` on `Dynamic` and `JSON` (`Code: 43`)
     * and folds chains of 3+ bare `=` disjunctions back into `IN` (`optimize_min_equality_disjunction_chain_length`).
     * Binding the operand once in `[operand]` avoids repeated evaluation and returns `0` on `NULL`/missing operands so
     * `NOT arrayExists(...)` keeps null rows (#10597).
     */
    fun dynamicIn(operand: String, values: List<String>, negated: Boolean, lambdaDepth: Int): String {
        val param = if (lambdaDepth == 0) "__wow_in" else "__wow_in_$lambdaDepth"
        val checks = values.map { "ifNull(($param = $it), 0)" }
        val predicate = if (checks.size == 1) checks.single() else "(${checks.joinToString(" OR ")})"
        val exists = "arrayExists($param -> $predicate, [$operand])"
        return if (negated) "(NOT $exists)" else exists
    }

    /**
     * Renders [rollup] as the subquery that groups and adds up its source: a key and what a metric adds up by
     * [exprSql], a filter by [conditionSql].
     */
    @Suppress("LongParameterList")
    fun rollupSource(
        rollup: BoundRollup,
        read: List<String>,
        access: PublishedDatasetAccessSource?,
        sourceSql: (BoundSource, List<String>) -> String,
        exprSql: (DatasetExpression, RelationScope) -> String,
        conditionSql: (DatasetExpression, RelationScope) -> String,
    ): String {
        val innerScope = rollup.innerScope
        val plan = if (rollup.expansion.isEmpty()) {
            SourceExpansionPlan()
        } else {
            val rollupExprs = rollup.groupBy.map { it.ref } +
                rollup.metrics.mapNotNull { it.ref } +
                rollup.metrics.mapNotNull { it.expression } +
                rollup.filters
            DatasetUnnestPlan.planExtractions(
                sources = mapOf(rollup.alias to rollup.source),
                expansions = mapOf(rollup.alias to rollup.expansion),
                scope = innerScope,
                expressions = rollupExprs,
                joinKeys = emptyList(),
                ownUnnests = emptyList(),
            )[rollup.alias] ?: SourceExpansionPlan()
        }
        val renderScope = innerScope.withExtracted(plan.extractions.associateBy { it.key })
        val groupExprs = rollup.groupBy.map { exprSql(it.ref, renderScope) }
        val projections = rollup.groupBy.map { "${exprSql(it.ref, renderScope)} AS ${DatasetCompiler.quote(it.name)}" } +
            rollup.metrics.map { metric ->
                "${rollupAggregate(metric, renderScope, exprSql)} AS ${DatasetCompiler.quote(metric.name)}"
            } +
            listOfNotNull(accessRecords(rollup, access))
        return buildString {
            append("(SELECT ")
            append(projections.joinToString(", "))
            append(" FROM ")
            append(expandedSource(rollup.source, rollup.expansion, read, plan, access, sourceSql))
            rollup.unnests.filter { innerScope.expandedStep(it.alias) == null }.forEach { unnest ->
                append(' ').append(unnestClause(unnest, innerScope, inner = true))
            }
            if (rollup.filters.isNotEmpty()) {
                append(" WHERE ").append(rollup.filters.joinToString(" AND ") { "(${conditionSql(it, renderScope)})" })
            }
            append(" GROUP BY ").append(groupExprs.joinToString(", "))
            append(") AS ${DatasetCompiler.quote(rollup.alias)}")
        }
    }

    /**
     * The source columns that hold [access]'s record of one row, the raw text and each attribute, by the name the view
     * hides each under; none of a source read without its policy.
     */
    fun accessColumns(access: PublishedDatasetAccessSource?): Map<String, String> {
        val raw = access?.rawAccessColumn ?: return emptyMap()
        return mapOf("access" to raw) +
            access.attributes.associate { "access_${it.name}" to "${access.accessColumnPrefix}${it.name}" }
    }

    /** The hidden column of a view that holds the access records of the rows a group of the rollup [alias] adds up. */
    fun recordsColumn(alias: String): String = "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${alias}__records"

    /**
     * The access records of the rows a group of [rollup] adds up, each distinct one once: an array of tuples, whose
     * parts are the source's own access columns. The rollup is grouped by its declared keys alone, so the join pairs a
     * row with one group however many records its rows have, and with an empty array, never a null one, when with none.
     *
     * A node tells this form by the column's name and type. One of a version that knows only a row's own columns looks
     * the raw one up before it reads anything, finds none, and refuses the query.
     */
    private fun accessRecords(rollup: BoundRollup, access: PublishedDatasetAccessSource?): String? {
        val columns = accessColumns(access).keys.ifEmpty { return null }
        val types = rollup.source.state.columns.associate { it.name to it.type }
        val alias = DatasetCompiler.quote(rollup.alias)
        val values = columns.joinToString(", ") { "$alias.${DatasetCompiler.quote(it)}" }
        // The parts keep the columns' names: a server set to name the tuple itself does so too, and casts it by name.
        val parts = columns.joinToString(", ") { "${DatasetCompiler.quote(it)} ${types.getValue(it)}" }
        return "CAST(groupUniqArray(tuple($values)), ${DatasetCompiler.literal("Array(Tuple($parts))")}) AS " +
            DatasetCompiler.quote(recordsColumn(rollup.alias))
    }

    private fun rollupAggregate(
        metric: BoundRollupMetric,
        innerScope: RelationScope,
        exprSql: (DatasetExpression, RelationScope) -> String,
    ): String {
        val fn = when (metric.function) {
            DatasetRollupFunction.SUM -> "sum"
            DatasetRollupFunction.COUNT -> "count"
            DatasetRollupFunction.MIN -> "min"
            DatasetRollupFunction.MAX -> "max"
        }
        val argExpr = metric.expression ?: metric.ref
        val arg = argExpr?.let { value ->
            val sql = exprSql(value, innerScope)
            if (metric.function == DatasetRollupFunction.SUM) DatasetSums.summed(value, sql, innerScope) else sql
        }.orEmpty()
        return "$fn($arg)"
    }
}
