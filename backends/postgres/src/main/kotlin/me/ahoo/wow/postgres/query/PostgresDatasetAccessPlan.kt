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

package me.ahoo.wow.postgres.query

import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.dataset.QueryDataset

internal typealias PostgresPostFloatGuards =
    (PostgresDatasetFilterCompiler) -> List<Pair<PostgresDatasetColumn, String>>

/**
 * Compiled `FROM` and `WHERE` plan for a PostgreSQL dataset query over a flat table or view.
 *
 * When raising non-finite guards run over an ordinary view (`relkind = 'v'`), wraps the view in an explicit-column
 * `OFFSET 0` subquery so PostgreSQL does not push raising guards below the view's `JOIN` / `WHERE` onto excluded base
 * rows, while keeping non-expression filters inside the view scan so tenant isolation and base indexes still push down.
 */
internal class PostgresDatasetAccessPlan(
    val fromSource: String,
    val where: String,
) {
    companion object {
        @Suppress("LongParameterList")
        fun of(
            dataset: QueryDataset,
            admitted: AdmittedQuery<*>,
            table: PostgresDatasetTable,
            parameters: SqlParameters,
            filter: FilterExpression = (admitted.query as? FilterCapable<*>)?.filter ?: MatchAllFilter,
            tableAlias: String? = null,
            postConditions: List<String> = emptyList(),
            postFloatGuards: PostgresPostFloatGuards = { emptyList() },
        ): PostgresDatasetAccessPlan {
            val probeCompiler = PostgresDatasetFilterCompiler(admitted, table, parameters, tableAlias)
            val probeGuards = postFloatGuards(probeCompiler)
            val (nonFloatFilter, floatFilter) = probeCompiler.splitFloatConjuncts(filter)
            val hasRaisingGuards = probeGuards.isNotEmpty() || probeCompiler.floatColumnsIn(floatFilter).isNotEmpty()
            if (!table.isView || !hasRaisingGuards) {
                val baseFrom = tableAlias?.let { "${table.qualifiedName} AS $it" } ?: table.qualifiedName
                val where = probeCompiler.compileGuarded(
                    filter,
                    postConditions = postConditions,
                    postGuards = probeGuards,
                )
                return PostgresDatasetAccessPlan(fromSource = baseFrom, where = where)
            }
            val (innerFilter, outerNonFloat) = splitInnerConjuncts(nonFloatFilter)
            val innerCompiler = PostgresDatasetFilterCompiler(admitted, table, parameters)
            val innerWhere = if (innerFilter === MatchAllFilter) {
                ""
            } else {
                " WHERE ${innerCompiler.compile(innerFilter)}"
            }
            val projections = dataset.declaration.fields.keys.joinToString(", ") { table.column(it.path).quoted }
            val alias = tableAlias ?: "_wow_view"
            val fromSource = "(SELECT $projections FROM ${table.qualifiedName}$innerWhere OFFSET 0) AS $alias"
            val outerCompiler = PostgresDatasetFilterCompiler(admitted, table, parameters, alias)
            val outerFilter = combineAnd(listOf(outerNonFloat, floatFilter).filter { it !== MatchAllFilter })
            val where = outerCompiler.compileGuarded(
                outerFilter,
                postConditions = postConditions,
                postGuards = probeGuards,
            )
            return PostgresDatasetAccessPlan(fromSource = fromSource, where = where)
        }

        private fun splitInnerConjuncts(filter: FilterExpression): Pair<FilterExpression, FilterExpression> {
            val conjuncts = ArrayList<FilterExpression>()
            flattenAnd(filter, conjuncts)
            val (outer, inner) = conjuncts.partition(::staysOutsideFence)
            return combineAnd(inner) to combineAnd(outer)
        }

        private fun flattenAnd(filter: FilterExpression, target: MutableList<FilterExpression>) {
            when (filter) {
                MatchAllFilter -> Unit
                is AndFilter -> filter.operands.forEach { flattenAnd(it, target) }
                else -> target += filter
            }
        }

        private fun combineAnd(operands: List<FilterExpression>): FilterExpression = when (operands.size) {
            0 -> MatchAllFilter
            1 -> operands.single()
            else -> AndFilter(operands)
        }

        private fun staysOutsideFence(filter: FilterExpression): Boolean = when (filter) {
            MatchAllFilter, MatchNoneFilter,
            is IdFilter, is IdsFilter, is TenantIdFilter, is OwnerIdFilter, is SpaceIdFilter,
            -> false
            is AndFilter -> filter.operands.any(::staysOutsideFence)
            is OrFilter -> filter.operands.any(::staysOutsideFence)
            is NorFilter -> filter.operands.any(::staysOutsideFence)
            is ExpressionFilter -> true
            is FieldPredicate -> false
            else -> true
        }
    }
}
