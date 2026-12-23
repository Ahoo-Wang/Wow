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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource

/**
 * SQL rendering helpers for collection `unnest` (`LEFT ARRAY JOIN`), pre-aggregated `rollup` subqueries, and the values
 * an expression computes with.
 */
internal object DatasetCompilerSql {
    fun unnestClause(unnest: BoundUnnest, dataset: BoundDataset): String {
        val parentExpr = if (unnest.parentAlias in dataset.unnestsByAlias) {
            DatasetCompiler.quote(unnest.parentAlias)
        } else {
            "${DatasetCompiler.quote(unnest.parentAlias)}.${DatasetCompiler.quote(unnest.column)}"
        }
        val extract = if (unnest.parentPath.isEmpty()) {
            "JSONExtractArrayRaw($parentExpr)"
        } else {
            val args = unnest.parentPath.joinToString(", ") { DatasetCompiler.literal(it) }
            "JSONExtractArrayRaw($parentExpr, $args)"
        }
        return "LEFT ARRAY JOIN $extract AS ${DatasetCompiler.quote(unnest.alias)}"
    }

    /**
     * [sql], the text of [expression], as an operator or a function computes with it: a decimal of more than 38 digits
     * ([DatasetValueTypes.wideScale]) as the double nearest it, as every value the query language computes is.
     * ClickHouse itself multiplies and divides two such decimals past their 256 bits without an error (10.5 * 2 of
     * `Decimal(76, 38)`s is -2.16), and turns one into another double than its nearest. Read as JSON, as a state's
     * number is, its text is the nearest; with an exponent, as the JSON functions read a whole number past 64 bits as 0.
     */
    fun value(expression: DatasetExpression, sql: String, dataset: BoundDataset): String =
        if (DatasetValueTypes.wideScale(expression, dataset) == null) sql else "$DOUBLE$sql$DOUBLE_END"

    /** What [sql] reads as a double ([value]), each as it is written there, one inside another too. */
    fun doublesOf(sql: String): Set<String> {
        val starts = ArrayDeque<Int>()
        return DOUBLES.findAll(sql).mapNotNullTo(HashSet()) { mark ->
            if (mark.value == DOUBLE) {
                starts.addLast(mark.range.last + 1)
                null
            } else {
                starts.removeLastOrNull()?.let { sql.substring(it, mark.range.first) }
            }
        }
    }

    /** [sql] as its definition reads, without the conversions of [value]. */
    fun withoutDoubles(sql: String): String = sql.replace(DOUBLES, "")

    private const val DOUBLE = "JSONExtractFloat(concat(toString("
    private const val DOUBLE_END = "), 'e0'))"
    private val DOUBLES = Regex("${Regex.escape(DOUBLE)}|${Regex.escape(DOUBLE_END)}")

    fun rollupSource(
        rollup: BoundRollup,
        read: List<String>,
        access: PublishedDatasetAccessSource?,
        sourceSql: (BoundSource, List<String>) -> String,
        exprSql: (DatasetExpression, BoundDataset) -> String,
    ): String {
        val innerDataset = BoundDataset(
            subject = rollup.source,
            joins = emptyList(),
            columns = emptyList(),
            filters = rollup.filters,
            identity = null,
            eventTime = null,
            approvals = emptyList(),
        )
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
        val arg = metric.ref?.let { exprSql(it, innerDataset) }.orEmpty()
        return "$fn($arg)"
    }
}
