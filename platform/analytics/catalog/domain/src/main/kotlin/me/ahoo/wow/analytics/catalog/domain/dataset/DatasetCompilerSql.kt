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
 * SQL rendering helpers for collection `unnest` (`LEFT ARRAY JOIN` / inner `ARRAY JOIN`), right-hand pre-unnest join
 * subqueries, pre-aggregated `rollup` subqueries, and the values an expression computes with.
 */
internal object DatasetCompilerSql {
    /** The keyword of a table join: its right side is read once, by the node that runs the view, whatever the tables are. */
    fun joinKeyword(kind: DatasetJoinKind): String = when (kind) {
        DatasetJoinKind.INNER -> "GLOBAL INNER JOIN "
        DatasetJoinKind.LEFT -> "GLOBAL LEFT JOIN "
    }

    /**
     * Renders an `ARRAY JOIN` clause for [unnest]: outer `LEFT ARRAY JOIN` when [inner] is false, inner `ARRAY JOIN`
     * inside rollups and right-hand pre-unnest subqueries. Wraps nullable parent expressions (such as a `LEFT JOIN`
     * source under `join_use_nulls = 1` or a `Nullable(String)` column) in `ifNull(..., '')` so ClickHouse never fails
     * analysis with `Nested type Array(String) cannot be inside Nullable type`.
     */
    fun unnestClause(unnest: BoundUnnest, dataset: BoundDataset, inner: Boolean = false): String {
        val parentUnnest = dataset.unnestsByAlias[unnest.parentAlias]
        val rawParent = when {
            parentUnnest != null && !inner && parentUnnest.alias in dataset.preUnnestedAliases ->
                DatasetJsonExtraction.unnestContainer(parentUnnest, dataset)
            parentUnnest != null -> DatasetCompiler.quote(parentUnnest.alias)
            else -> "${DatasetCompiler.quote(unnest.parentAlias)}.${DatasetCompiler.quote(unnest.column)}"
        }
        val parentExpr = if (isParentNullable(unnest, dataset, inner)) "ifNull($rawParent, '')" else rawParent
        val extract = if (unnest.parentPath.isEmpty()) {
            "JSONExtractArrayRaw($parentExpr)"
        } else {
            val args = unnest.parentPath.joinToString(", ") { DatasetCompiler.literal(it) }
            "JSONExtractArrayRaw($parentExpr, $args)"
        }
        val keyword = if (inner) "ARRAY JOIN" else "LEFT ARRAY JOIN"
        return "$keyword $extract AS ${DatasetCompiler.quote(unnest.alias)}"
    }

    private fun isParentNullable(unnest: BoundUnnest, dataset: BoundDataset, inner: Boolean): Boolean {
        if (!inner && dataset.joins.any { it.kind == DatasetJoinKind.LEFT && it.source.alias == unnest.rootSourceAlias }) {
            return true
        }
        if (unnest.parentAlias !in dataset.unnestsByAlias) {
            return DatasetValueTypes.isNullableColumn(unnest.parentAlias, unnest.column, dataset)
        }
        return false
    }

    /** Physical/access columns and pre-unnested aliases referenced outside a right-hand pre-unnest subquery. */
    fun preUnnestProjections(
        join: BoundJoin,
        dataset: BoundDataset,
        access: PublishedDatasetAccessSource?,
    ): Pair<List<String>, List<String>> {
        val preSet = join.preUnnested.toSet()
        val alias = join.source.alias
        val outerRefs = (dataset.columns.map { it.expression } + dataset.filters).flatMap { it.refs() } +
            dataset.joins.flatMap { j -> j.on.flatMap { listOf(it.first, it.second) } }
        val outerUnnests = dataset.unnests.filter { it.alias !in preSet }
        val physicalNames = outerRefs.filter { it.alias == alias }.mapTo(HashSet()) { it.column } +
            outerUnnests.filter { it.parentAlias == alias }.map { it.column } +
            accessColumns(access).keys
        val outerRead = join.source.state.columns.map { it.name }.filter { it in physicalNames }
        val neededUnnests = outerRefs.mapTo(HashSet()) { it.alias } + outerUnnests.map { it.parentAlias }
        val projectedUnnests = join.preUnnested.filter { it in neededUnnests }
        return outerRead to projectedUnnests
    }

    /**
     * Renders a single-line right-hand pre-unnest subquery (no line starts with `FROM `, preserving
     * [DatasetExposure.readOf] line scanning), keeping `FINAL` innermost, projecting only needed physical/access
     * columns (never bloating the join hash table with unused `state`) and externally referenced `__unnest_<alias>`
     * projections.
     */
    @Suppress("LongParameterList")
    fun preUnnestSource(
        join: BoundJoin,
        dataset: BoundDataset,
        innerRead: List<String>,
        outerRead: List<String>,
        projectedUnnests: List<String>,
        sourceSql: (BoundSource, List<String>) -> String,
    ): String {
        val alias = DatasetCompiler.quote(join.source.alias)
        val preUnnests = join.preUnnested.map { dataset.unnestsByAlias.getValue(it) }
        val innerDataset = BoundDataset(
            subject = join.source,
            joins = emptyList(),
            columns = emptyList(),
            filters = emptyList(),
            identity = null,
            eventTime = null,
            approvals = emptyList(),
            unnests = preUnnests,
        )
        val projections = outerRead.map { col -> "$alias.${DatasetCompiler.quote(col)} AS ${DatasetCompiler.quote(col)}" } +
            projectedUnnests.map { uAlias ->
                "${DatasetCompiler.quote(uAlias)} AS " +
                    DatasetCompiler.quote("${DatasetBinder.HIDDEN_UNNEST_PREFIX}$uAlias")
            }
        return buildString {
            append("(SELECT ")
            append(projections.joinToString(", "))
            append(" FROM ").append(sourceSql(join.source, innerRead))
            preUnnests.forEach { unnest ->
                append(' ').append(unnestClause(unnest, innerDataset, inner = true))
            }
            append(") AS $alias")
        }
    }

    /**
     * [sql], the text of [expression], as an operator or a function computes with it: a decimal of more than 38 digits
     * ([DatasetValueTypes.wideScale]) as the double nearest it, as every value the query language computes is.
     * ClickHouse itself multiplies and divides two such decimals past their 256 bits without an error (10.5 * 2 of
     * `Decimal(76, 38)`s is -2.16), and turns one into another double than its nearest. Read as JSON, as a state's
     * number is, its text is the nearest; with an exponent, as the JSON functions read a whole number past 64 bits as 0.
     */
    fun value(expression: DatasetExpression, sql: String, dataset: BoundDataset): String =
        if (DatasetValueTypes.wideScale(expression, dataset) == null) {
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

    fun rollupSource(
        rollup: BoundRollup,
        read: List<String>,
        access: PublishedDatasetAccessSource?,
        sourceSql: (BoundSource, List<String>) -> String,
        exprSql: (DatasetExpression, BoundDataset) -> String,
    ): String {
        val innerDataset = rollup.innerDataset()
        val groupExprs = rollup.groupBy.map { exprSql(it.ref, innerDataset) }
        val projections = rollup.groupBy.map { "${exprSql(it.ref, innerDataset)} AS ${DatasetCompiler.quote(it.name)}" } +
            rollup.metrics.map { metric ->
                "${rollupAggregate(metric, innerDataset, exprSql)} AS ${DatasetCompiler.quote(metric.name)}"
            } +
            listOfNotNull(accessRecords(rollup, access))
        return buildString {
            append("(SELECT ")
            append(projections.joinToString(", "))
            append(" FROM ").append(sourceSql(rollup.source, read))
            rollup.unnests.forEach { unnest ->
                append(' ').append(unnestClause(unnest, innerDataset, inner = true))
            }
            if (rollup.filters.isNotEmpty()) {
                append(" WHERE ").append(rollup.filters.joinToString(" AND ") { "(${exprSql(it, innerDataset)})" })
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
        innerDataset: BoundDataset,
        exprSql: (DatasetExpression, BoundDataset) -> String,
    ): String {
        val fn = when (metric.function) {
            DatasetRollupFunction.SUM -> "sum"
            DatasetRollupFunction.COUNT -> "count"
            DatasetRollupFunction.MIN -> "min"
            DatasetRollupFunction.MAX -> "max"
        }
        val argExpr = metric.expression ?: metric.ref
        val arg = argExpr?.let { exprSql(it, innerDataset) }.orEmpty()
        return "$fn($arg)"
    }
}
