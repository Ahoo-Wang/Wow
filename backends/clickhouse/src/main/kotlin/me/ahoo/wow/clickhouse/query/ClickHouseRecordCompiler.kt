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

package me.ahoo.wow.clickhouse.query

import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.KeysetPlan
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.dataset.DatasetFloatPlan
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryViolation
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * One record query: its columns, filter and sort, and for a keyset page the position columns. The columns a
 * statement selects for itself are named apart from every column of the table, so none replaces or removes a
 * declared field of its name.
 */
internal class ClickHouseRecordCompiler(
    private val dataset: QueryDataset,
    private val admitted: AdmittedQuery<Queryable<*>>,
    private val table: ClickHouseTable,
    source: String,
    access: ClickHouseDatasetAccess? = null,
    private val fields: List<String> = dataset.declaration.fields.keys.map(QueryField<*>::path),
) {
    private val query = admitted.query
    private val parameters = SqlParameters()
    private val plan = ClickHouseAccessPlan.of(
        dataset,
        admitted,
        table,
        source,
        parameters,
        access,
        query.filter,
        postFloatGuards = { _, compiler ->
            DatasetFloatPlan.sortFloatGuards(
                query.sort,
                compiler::columnOf,
                { it.family == ClickHouseTypeFamily.FLOAT },
                TypedColumn::name,
            )
        },
    )
    private val filters = ClickHouseFilterCompiler(
        admitted,
        plan.effectiveTable,
        parameters,
        access,
        allowInlinedAccess = !plan.hasMaskedColumns,
    )
    private val columns = columns(query.projection)
    private val sort: List<Pair<TypedColumn, Sort.Direction>> = query.sort.map {
        filters.columnOf(it.field) to it.direction
    }
    private val positionAliases: List<String> = sort.indices.map { table.ownName("__position$it") }
    private val totalAlias: String = table.ownName("__total")

    /** The selected columns of a float type, a keyset page's positions among them ([ClickHouseStatement.floats]). */
    private val floats: Set<String> = buildSet {
        columns.filterTo(this) { plan.effectiveTable.columns[it]?.family == ClickHouseTypeFamily.FLOAT }
        sort.forEachIndexed { index, (column, _) ->
            if (column.family == ClickHouseTypeFamily.FLOAT) add(positionAliases[index])
        }
    }

    /** The one column a statement selects when the projection keeps none: a `SELECT` lists at least one. */
    private val placeholder: String? = if (columns.isEmpty()) table.ownName("__record") else null

    /**
     * A list or an offset page, its order made total by the record's key ([AdmittedQuery.tieBreakers]): rows that
     * tie on the sort keep one order from page to page.
     */
    fun records(limit: Int?, offset: Long, withTotal: Boolean = false): ClickHouseStatement {
        val ties = admitted.tieBreakers.map { plan.effectiveTable.column(it.field.path) to it.direction }
        return statement(plan.where, limit, offset, withTotal = withTotal, order = sort + ties)
    }

    fun keyset(window: PageWindow.Keyset): ClickHouseStatement {
        val after = window.after?.let { position -> after(position.values) }
        val where = listOfNotNull(plan.where, after).joinToString(" AND ") { "($it)" }
        return statement(where, window.limit, 0, positions = true)
    }

    /**
     * [row] as the dataset returns it: the projected columns, without the columns this statement selected for
     * itself. A keyset page reads its [position] first, and a counted offset page reads its [total] first.
     */
    fun record(row: ObjectNode): ObjectNode {
        placeholder?.let(row::remove)
        row.remove(totalAlias)
        positionAliases.forEach(row::remove)
        return row
    }

    fun total(row: ObjectNode): Long = row.get(totalAlias).longValue()

    fun position(row: ObjectNode): CursorPosition = CursorPosition(
        sort.mapIndexed { index, (column, _) ->
            val value = row.path(positionAliases[index])
            if (value.isDouble && !value.doubleValue().isFinite()) {
                throw QueryExecutionException("Query result [${column.name}] must be finite.")
            }
            value.positionValue()
        },
    )

    private fun statement(
        where: String,
        limit: Int?,
        offset: Long,
        positions: Boolean = false,
        withTotal: Boolean = false,
        order: List<Pair<TypedColumn, Sort.Direction>> = sort,
    ): ClickHouseStatement {
        val selected = columns.map(ClickHouseSql::identifier) + if (positions) {
            sort.mapIndexed { index, (column, _) ->
                "${positionExpression(column)} AS ${ClickHouseSql.identifier(positionAliases[index])}"
            }
        } else {
            emptyList()
        } + listOfNotNull(
            if (withTotal) "count() OVER () AS ${ClickHouseSql.identifier(totalAlias)}" else null,
            placeholder?.let { "1 AS ${ClickHouseSql.identifier(it)}" },
        )
        val sql = buildString {
            append("SELECT ").append(selected.joinToString(", "))
            append(" FROM ").append(plan.fromSource)
            append(" WHERE ").append(where)
            if (order.isNotEmpty()) {
                val terms = order.map { (column, direction) -> ordered(column.compared, direction) }
                append(" ORDER BY ").append(terms.joinToString(", "))
            }
            limit?.let { append(" LIMIT ").append(it) }
            if (offset > 0) append(" OFFSET ").append(offset)
        }
        return parameters.statement(sql, floats)
    }

    /** Rows strictly after [values] in the sort, planned via [KeysetPlan]. */
    private fun after(values: List<Any?>): String {
        val keys = sort.map { (column, direction) -> KeysetPlan.Key(direction, column.nullable) }
        val plan = KeysetPlan.of(keys, values)
        if (plan.branches.isEmpty()) return "0"
        return plan.branches.joinToString(" OR ") { branch ->
            buildList {
                branch.ties.forEach { tie ->
                    add(
                        if (tie.isNull) {
                            "isNull(${sort[tie.key].first.compared})"
                        } else {
                            position(tie.key, ComparisonOperator.EQ, values[tie.key])
                        },
                    )
                }
                add(printStep(branch.step, values))
            }.joinToString(" AND ", "(", ")")
        }
    }

    private fun printStep(step: KeysetPlan.Step, values: List<Any?>): String = when (step) {
        is KeysetPlan.Step.NotNull -> "isNotNull(${sort[step.key].first.compared})"
        is KeysetPlan.Step.After -> {
            val (column, direction) = sort[step.key]
            val operator = if (direction == Sort.Direction.ASC) ComparisonOperator.GT else ComparisonOperator.LT
            val comparison = position(step.key, operator, values[step.key])
            if (step.orNull) "($comparison OR isNull(${column.compared}))" else comparison
        }
    }

    /** The column of [index] in the sort [operator] [value], its part of a cursor's position. */
    private fun position(index: Int, operator: ComparisonOperator, value: Any?): String {
        if (value == null) throw QueryExecutionException("Cursor position holds a null value.")
        val column = sort[index].first
        if (!column.temporal) return filters.comparison(column, operator, value)
        // An instant is its exact UTC text ([positionExpression]); anything else is no position of this backend.
        if (value !is String) throw QueryViolation.InvalidCursor.rejection()
        val text = parameters.bind(value, "String")
        val instant = if (column.family == ClickHouseTypeFamily.DATE) {
            "toDate32($text)"
        } else {
            "toDateTime64($text, ${column.scale}, 'UTC')"
        }
        return "${column.compared} ${ClickHouseFilterCompiler.comparison(operator)} $instant"
    }

    /** The included fields, or every declared one when the projection includes none, less the excluded ones. */
    private fun columns(projection: Projection): List<String> {
        val included = if (projection.include.isEmpty()) fields else projection.include.map(admitted::physicalPath)
        return included - projection.exclude.map(admitted::physicalPath).toSet()
    }

    private companion object {
        fun positionExpression(column: TypedColumn): String {
            val quoted = ClickHouseSql.identifier(column.name)
            return when (column.family) {
                // Exact at the column's own precision, a microsecond or a nanosecond included, as the column orders.
                ClickHouseTypeFamily.DATE -> "toString($quoted)"
                ClickHouseTypeFamily.DATE_TIME -> "toString($quoted, 'UTC')"
                // Exact, as the JSON codec keeps no decimals: bound back as the column's Decimal type.
                ClickHouseTypeFamily.DECIMAL -> "toString($quoted)"
                else -> quoted
            }
        }

        /** A position value as the JSON codec keeps it: strings, booleans, longs and finite doubles. */
        fun JsonNode?.positionValue(): Any? = when {
            this == null || isNull -> null
            isString -> stringValue()
            isBoolean -> booleanValue()
            isIntegralNumber && canConvertToLong() -> longValue()
            // A UInt64 beyond a long: its exact text, bound back as the column's type.
            isIntegralNumber -> bigIntegerValue().toString()
            isNumber -> doubleValue()
            else -> throw QueryExecutionException("Cursor position must be a scalar.")
        }
    }
}
