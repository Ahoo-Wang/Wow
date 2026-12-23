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

/** SQL rendering helpers for collection `unnest` (`LEFT ARRAY JOIN`) and pre-aggregated `rollup` subqueries. */
internal object DatasetCompilerSql {
    /** A `Decimal` of 39 to 76 digits. */
    private val WIDE_DECIMAL = Regex("^(Nullable\\()?Decimal\\((39|[4-7]\\d),")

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
     * Whether [ref] is a source's column of a `Decimal` of more than 38 digits, as a Wow table's of a `BigDecimal` is, or
     * a rollup's key, total or edge of one.
     */
    fun wideDecimal(ref: DatasetExpression.Ref, dataset: BoundDataset): Boolean {
        if (ref.alias in dataset.unnestsByAlias) return false
        val rollup = dataset.rollupsByAlias[ref.alias]
        val metric = rollup?.metricByName(ref.column)
        if (metric?.function == DatasetRollupFunction.COUNT) return false
        val column = if (rollup == null) ref else metric?.ref ?: rollup.keyByName(ref.column)?.ref ?: return false
        val source = rollup?.source ?: dataset.sources.first { it.alias == ref.alias }
        return column.path.isEmpty() &&
            WIDE_DECIMAL.containsMatchIn(source.state.columns.first { it.name == column.column }.type)
    }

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
        val accessCols = if (access?.rawAccessColumn != null) {
            listOf("access") + access.attributes.map { "access_${it.name}" }
        } else {
            emptyList()
        }
        val aliasQ = DatasetCompiler.quote(rollup.alias)
        val accessSelects = accessCols.map { "$aliasQ.${DatasetCompiler.quote(it)} AS ${DatasetCompiler.quote(it)}" }
        val accessGroupBy = accessCols.map { "$aliasQ.${DatasetCompiler.quote(it)}" }
        val projections = rollup.groupBy.map { "${exprSql(it.ref, innerDataset)} AS ${DatasetCompiler.quote(it.name)}" } +
            rollup.metrics.map { metric ->
                "${rollupAggregate(metric, innerDataset, exprSql)} AS ${DatasetCompiler.quote(metric.name)}"
            } +
            accessSelects
        val allGroupBy = groupExprs + accessGroupBy
        return buildString {
            append("(SELECT ")
            append(projections.joinToString(", "))
            append(" FROM ").append(sourceSql(rollup.source, read))
            if (rollup.filters.isNotEmpty()) {
                append(" WHERE ").append(rollup.filters.joinToString(" AND ") { "(${exprSql(it, innerDataset)})" })
            }
            append(" GROUP BY ").append(allGroupBy.joinToString(", "))
            append(") AS $aliasQ")
        }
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
