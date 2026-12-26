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

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.FALSE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.TRUE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.holdsNul
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.parseInstantOperand
import me.ahoo.wow.query.backend.toLongExactOrNull
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.DatasetFloatPlan
import me.ahoo.wow.query.dataset.SqlAccessDialect
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.resolve.operandValue
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import java.math.BigDecimal
import java.time.Instant
import me.ahoo.wow.query.backend.toBigDecimalOrNull as coerceBigDecimalOrNull

/**
 * Translates admitted dataset filters and expressions into parameterized PostgreSQL SQL over flat typed columns.
 *
 * Null semantics follow the canonical matrix (`FilterSemantics`): `NE` and `NOT_IN` match `NULL`, comparisons never
 * do, `NOR` wraps operands in `coalesce(..., false)`, strings compare by code point (`COLLATE "C"`), NUL operands are
 * answered without binding them (PostgreSQL refuses NUL in `text`), and `text[]` columns support element matching,
 * `contains-all`, exact array equality, and empty-as-missing presence (`is-empty`, `is-null`, and `not-exists` match
 * `NULL` or `cardinality = 0`; `is-not-null` and `exists` require a non-null array with `cardinality > 0`, matching
 * `AbsentValues.AS_MISSING`).
 */
@Suppress("LargeClass")
internal class PostgresDatasetFilterCompiler(
    private val admitted: AdmittedQuery<*>,
    private val table: PostgresDatasetTable,
    private val parameters: SqlParameters,
    private val tableAlias: String? = null,
) {
    private val prefix: String = tableAlias?.let { "$it." }.orEmpty()

    @Suppress("CyclomaticComplexMethod")
    fun compile(filter: FilterExpression): String = when (filter) {
        MatchAllFilter -> TRUE
        MatchNoneFilter -> FALSE
        is AndFilter -> filter.operands.joinToString(" AND ", "(", ")") { compile(it) }
        is OrFilter -> filter.operands.joinToString(" OR ", "(", ")") { compile(it) }
        is NorFilter -> norSql(filter.operands, ::compile)
        is IdFilter -> systemEqual(filter, filter.value)
        is IdsFilter -> systemIn(filter, filter.values)
        is TenantIdFilter -> systemEqual(filter, filter.value)
        is OwnerIdFilter -> systemEqual(filter, filter.value)
        is SpaceIdFilter -> systemEqual(filter, filter.value)
        is ExpressionFilter -> expressionFilterSql(
            computed(filter.expression),
            filter.comparison,
            filter.value,
            parameters,
        )
        is FieldPredicate -> predicate(filter)
        else -> throw unsupported(filter)
    }

    fun columnOf(field: QueryField<*>): PostgresDatasetColumn = table.column(admitted.physicalPath(field))

    fun raw(column: PostgresDatasetColumn): String = "$prefix${column.quoted}"

    /**
     * Compiles [filter] alongside optional [postConditions] (such as required date-group presence checks evaluated
     * after `WHERE` and before grouping) and [postGuards] (such as `ORDER BY` or `GROUP BY` columns), refusing stored
     * non-finite values on surviving rows in exact left-to-right SQL parameter order (#10747).
     */
    fun compileGuarded(
        filter: FilterExpression,
        postConditions: List<String> = emptyList(),
        postGuards: List<Pair<PostgresDatasetColumn, String>> = emptyList(),
    ): String {
        val (nonFloatFilter, floatFilter) = splitFloatConjuncts(filter)
        val filterFloatCols = floatColumnsIn(floatFilter)
        if (filterFloatCols.isEmpty() && postGuards.isEmpty()) {
            return DatasetAccessSql.combineAnd(
                listOf(compile(filter)) + postConditions,
                SqlAccessDialect.POSTGRES,
            )
        }
        val gate1 = if (nonFloatFilter === MatchAllFilter) null else compile(nonFloatFilter)
        val branches = ArrayList<String>()
        if (gate1 != null) {
            val gate2 = compile(nonFloatFilter)
            branches += "WHEN ($gate2) IS NOT TRUE THEN FALSE"
        }
        filterFloatCols.forEach { col ->
            val rawCol = raw(col)
            val message = if (col.temporal) {
                "Query expression over [${col.name}] must be finite."
            } else {
                "Query result [${col.name}] must be finite."
            }
            branches += "WHEN ${nonFiniteSql(col)} " +
                "THEN ${PostgresQueryBackend.nonFiniteFailSql(message, rawCol)}"
        }
        if (floatFilter !== MatchAllFilter) {
            branches += "WHEN (${compile(floatFilter)}) IS NOT TRUE THEN FALSE"
        }
        postConditions.forEach { condition ->
            branches += "WHEN ($condition) IS NOT TRUE THEN FALSE"
        }
        val filterNames = filterFloatCols.mapTo(HashSet(), PostgresDatasetColumn::name)
        postGuards.filter { (col, _) -> col.name !in filterNames }.forEach { (col, message) ->
            val rawCol = raw(col)
            branches += "WHEN ${nonFiniteSql(col)} " +
                "THEN ${PostgresQueryBackend.nonFiniteFailSql(message, rawCol)}"
        }
        val caseSql = "(CASE ${branches.joinToString(" ")} ELSE TRUE END)"
        return if (gate1 == null) caseSql else "(($gate1) AND $caseSql)"
    }

    /** SQL predicate matching non-finite values of [column]: temporal `NOT isfinite`, `numeric`, or `float8`. */
    fun nonFiniteSql(column: PostgresDatasetColumn): String = when {
        column.temporal -> "(NOT isfinite(${raw(column)}))"
        column.family == PostgresDatasetTypeFamily.DECIMAL -> PostgresQueryBackend.nonFiniteNumericSql(raw(column))
        else -> PostgresQueryBackend.nonFiniteFloatSql(raw(column))
    }

    /** Splits top-level `AND` conjuncts into row-gate conjuncts and float/decimal/computed-temporal conjuncts. */
    fun splitFloatConjuncts(filter: FilterExpression): Pair<FilterExpression, FilterExpression> =
        DatasetFloatPlan.splitFloatConjuncts(
            filter,
            ::columnOf,
            PostgresDatasetColumn::mayHoldNonFinite,
            PostgresDatasetColumn::name,
            holdsInfiniteTimes = PostgresDatasetColumn::temporal,
        )

    /** Distinct float, decimal, or computed-temporal columns guarded by [filter]. */
    fun floatColumnsIn(filter: FilterExpression): List<PostgresDatasetColumn> =
        DatasetFloatPlan.floatColumnsIn(
            filter,
            ::columnOf,
            PostgresDatasetColumn::mayHoldNonFinite,
            PostgresDatasetColumn::name,
            holdsInfiniteTimes = PostgresDatasetColumn::temporal,
        )

    fun compared(column: PostgresDatasetColumn): String = when (column.family) {
        PostgresDatasetTypeFamily.STRING -> if (column.typeName == "text" || column.typeName == "varchar") {
            "(${raw(column)} COLLATE \"C\")"
        } else {
            "(${raw(column)}::text COLLATE \"C\")"
        }
        PostgresDatasetTypeFamily.DATE -> "((${raw(column)}::timestamp) AT TIME ZONE 'UTC')"
        PostgresDatasetTypeFamily.TIMESTAMP -> if (column.typeName == "timestamptz") {
            raw(column)
        } else {
            "(${raw(column)} AT TIME ZONE 'UTC')"
        }
        else -> raw(column)
    }

    /** The numeric SQL expression of [expression]: exact `numeric` for plain integer/decimal columns, `float8` otherwise. */
    fun numeric(expression: AggregationExpression): String = when (expression) {
        is AggregationExpression.Field -> {
            val column = columnOf(expression.field)
            requireExecution(column.numeric) { "Column [${column.name}] is not numeric." }
            when (column.family) {
                PostgresDatasetTypeFamily.DECIMAL -> raw(column)
                PostgresDatasetTypeFamily.INTEGER -> "(${raw(column)})::numeric"
                PostgresDatasetTypeFamily.FLOAT -> "(${raw(column)})::float8"
                else -> throw QueryExecutionException("Column [${column.name}] is not numeric.")
            }
        }
        else -> computed(expression)
    }

    /** Computed expression in IEEE-754 doubles (`float8`). */
    fun computed(expression: AggregationExpression): String = compileComputedExpression(
        parameters = parameters,
        expression = expression,
        fieldAsFloat8 = { "(${raw(columnOf(it))})::float8" },
        epochMillis = ::epochMillis,
    )

    /** [field] as a `timestamptz` instant expression. */
    fun instant(field: QueryField<*>): String {
        val column = columnOf(field)
        if (column.temporal) return compared(column)
        val epoch = admitted.field(field).temporal as? Temporal.Epoch
            ?: throw QueryExecutionException("Field [${field.path}] stores no instant.")
        val millis = epochMillisSql(raw(column), epoch.timeUnit)
        return "to_timestamp(($millis) / 1000.0)"
    }

    /** [field] in epoch milliseconds (`double precision` / `numeric`). */
    fun epochMillis(field: QueryField<*>): String {
        val column = columnOf(field)
        if (column.temporal) return "(extract(epoch from ${compared(column)}) * 1000.0)"
        val epoch = admitted.field(field).temporal as? Temporal.Epoch
            ?: throw QueryExecutionException("Field [${field.path}] stores no instant.")
        return epochMillisSql(raw(column), epoch.timeUnit)
    }

    private fun systemColumn(filter: FilterExpression): PostgresDatasetColumn =
        table.column(admitted.systemPath(filter))

    private fun systemEqual(filter: FilterExpression, value: String): String {
        val column = systemColumn(filter)
        if (column.family == PostgresDatasetTypeFamily.INTEGER) {
            val exact = value.toLongOrNull() ?: return FALSE
            return "(${compared(column)} = ${parameters.bind(SqlParameter.Int8(exact))})"
        }
        if (value.holdsNul()) return FALSE
        return "(${compared(column)} = ${bindScalar(column, value, QueryField(column.name))})"
    }

    private fun systemIn(filter: FilterExpression, values: List<String>): String {
        val column = systemColumn(filter)
        if (column.family == PostgresDatasetTypeFamily.INTEGER) {
            val exact = values.mapNotNull(String::toLongOrNull)
            if (exact.isEmpty()) return FALSE
            return "(${compared(column)} = ANY(${parameters.bind(SqlParameter.Array("int8", exact))}))"
        }
        val held = values.filterNot { it.holdsNul() }
        if (held.isEmpty()) return FALSE
        return "(${compared(column)} = ANY(${parameters.bind(SqlParameter.Array("text", held))}))"
    }

    @Suppress("CyclomaticComplexMethod")
    private fun predicate(filter: FieldPredicate): String {
        val column = columnOf(filter.field)
        if (column.array) return arrayPredicate(column, filter)
        nulPredicate(column, filter)?.let { return it }
        return when (filter) {
            is EqualFilter -> "(${compared(column)} = ${bindScalar(column, filter.value, filter.field)})"
            is NotEqualFilter -> "(${compared(column)} = ${bindScalar(column, filter.value, filter.field)}) IS NOT TRUE"
            is InFilter -> inPredicate(column, filter.values, filter.field)
            is NotInFilter -> "(${inPredicate(column, filter.values, filter.field)}) IS NOT TRUE"
            is GreaterThanFilter -> "(${compared(column)} > ${bindScalar(column, filter.value, filter.field)})"
            is GreaterThanOrEqualFilter -> "(${compared(column)} >= ${bindScalar(column, filter.value, filter.field)})"
            is LessThanFilter -> "(${compared(column)} < ${bindScalar(column, filter.value, filter.field)})"
            is LessThanOrEqualFilter -> "(${compared(column)} <= ${bindScalar(column, filter.value, filter.field)})"
            is BetweenFilter -> "(${compared(column)} >= ${bindScalar(column, filter.lowerBound, filter.field)} AND " +
                "${compared(column)} <= ${bindScalar(column, filter.upperBound, filter.field)})"
            is ContainsFilter -> literal(column, filter.field, filter.value, filter.stringComparison, true, true)
            is StartsWithFilter -> literal(column, filter.field, filter.value, filter.stringComparison, false, true)
            is EndsWithFilter -> literal(column, filter.field, filter.value, filter.stringComparison, true, false)
            is IsNullFilter, is NotExistsFilter -> "(${raw(column)} IS NULL)"
            is IsNotNullFilter, is ExistsFilter -> "(${raw(column)} IS NOT NULL)"
            else -> throw unsupported(filter)
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun arrayPredicate(column: PostgresDatasetColumn, filter: FieldPredicate): String {
        val col = raw(column)
        return when (filter) {
            is EqualFilter -> arrayEqual(col, filter.value)
            is NotEqualFilter -> "(${arrayEqual(col, filter.value)}) IS NOT TRUE"
            is InFilter -> {
                val strings = filter.values.mapNotNull { it.operandValue() as? String }.filterNot { it.holdsNul() }
                if (strings.isEmpty()) {
                    FALSE
                } else {
                    "($col && ${parameters.bind(
                        SqlParameter.Array("text", strings)
                    )}::text[])"
                }
            }
            is NotInFilter -> {
                val strings = filter.values.mapNotNull { it.operandValue() as? String }.filterNot { it.holdsNul() }
                if (strings.isEmpty()) {
                    TRUE
                } else {
                    "($col && ${parameters.bind(
                        SqlParameter.Array("text", strings)
                    )}::text[]) IS NOT TRUE"
                }
            }
            is ContainsAllFilter -> {
                val values = filter.values.map { it.operandValue() }
                if (values.any { it !is String || it.holdsNul() }) {
                    FALSE
                } else {
                    val strings = values.map { it as String }
                    "($col @> ${parameters.bind(SqlParameter.Array("text", strings))}::text[])"
                }
            }
            is IsEmptyFilter, is IsNullFilter, is NotExistsFilter -> "($col IS NULL OR cardinality($col) = 0)"
            is IsNotNullFilter, is ExistsFilter -> "($col IS NOT NULL AND cardinality($col) > 0)"
            else -> throw unsupported(filter)
        }
    }

    private fun arrayEqual(col: String, value: Any?): String {
        val operand = value.operandValue() ?: return FALSE
        if (operand is List<*>) {
            if (operand.any { it !is String || it.holdsNul() }) return FALSE
            val strings = operand.map { it as String }
            return "($col = ${parameters.bind(SqlParameter.Array("text", strings))}::text[])"
        }
        val text = operand as? String ?: return FALSE
        if (text.holdsNul()) return FALSE
        return "(${parameters.bind(SqlParameter.Text(text))}::text = ANY($col))"
    }

    private fun nulPredicate(column: PostgresDatasetColumn, filter: FieldPredicate): String? {
        if (column.family != PostgresDatasetTypeFamily.STRING) return null
        return compileNulPredicate(
            filter = filter,
            toOperand = { it },
            hasNul = { (it.operandValue() as? String)?.holdsNul() == true },
            nulTextPrefix = { value ->
                (value.operandValue() as? String)?.takeIf { it.holdsNul() }?.substringBefore(POSTGRES_NUL)
            },
            compileIn = { held -> inPredicate(column, held, filter.field) },
            compileRange = { operator, operand ->
                "(${compared(column)} $operator ${bindScalar(column, operand, filter.field)})"
            },
            compilePrefixRange = { operator, prefix ->
                "(${compared(column)} $operator ${bindScalar(column, prefix, filter.field)})"
            },
        )
    }

    @Suppress("CyclomaticComplexMethod")
    private fun inPredicate(column: PostgresDatasetColumn, values: List<Any?>, field: QueryField<*>): String {
        val operands = values.mapNotNull { it.operandValue() }
        if (operands.isEmpty()) return FALSE
        val col = compared(column)
        return when (column.family) {
            PostgresDatasetTypeFamily.STRING -> {
                val texts = operands.filterIsInstance<String>()
                if (texts.isEmpty()) FALSE else "($col = ANY(${parameters.bind(SqlParameter.Array("text", texts))}))"
            }
            PostgresDatasetTypeFamily.BOOLEAN -> {
                val bools = operands.filterIsInstance<Boolean>()
                if (bools.isEmpty()) FALSE else "($col = ANY(${parameters.bind(SqlParameter.Array("bool", bools))}))"
            }
            PostgresDatasetTypeFamily.INTEGER -> {
                val decimals = operands.mapNotNull(::toBigDecimalOrNull)
                if (decimals.isEmpty()) {
                    FALSE
                } else {
                    val longs = decimals.mapNotNull { it.toLongExactOrNull() }
                    val array = if (longs.size == decimals.size) {
                        SqlParameter.Array("int8", longs)
                    } else {
                        SqlParameter.Array("numeric", decimals)
                    }
                    "($col = ANY(${parameters.bind(array)}))"
                }
            }
            PostgresDatasetTypeFamily.DECIMAL -> {
                val decimals = operands.mapNotNull(::toBigDecimalOrNull)
                if (decimals.isEmpty()) {
                    FALSE
                } else {
                    "($col = ANY(${parameters.bind(
                        SqlParameter.Array("numeric", decimals)
                    )}))"
                }
            }
            PostgresDatasetTypeFamily.FLOAT -> floatInPredicate(col, column, operands, field)
            PostgresDatasetTypeFamily.DATE, PostgresDatasetTypeFamily.TIMESTAMP -> {
                val placeholders = operands.joinToString(", ") { bindScalar(column, it, field) }
                "($col IN ($placeholders))"
            }
            else -> throw unsupported(InFilter(field, values))
        }
    }

    private fun floatInPredicate(
        col: String,
        column: PostgresDatasetColumn,
        operands: List<Any>,
        field: QueryField<*>,
    ): String {
        val (type, floats) = if (column.typeName == FLOAT4) {
            FLOAT4 to operands.filterIsInstance<Number>().map { DatasetFloatPlan.coerceFloat32(it, field) }
        } else {
            "float8" to operands.mapNotNull { (it as? Number)?.toDouble()?.takeIf(Double::isFinite) }
        }
        return if (floats.isEmpty()) FALSE else "($col = ANY(${parameters.bind(SqlParameter.Array(type, floats))}))"
    }

    private fun literal(
        column: PostgresDatasetColumn,
        field: QueryField<*>,
        operand: String,
        comparison: StringComparison,
        leading: Boolean,
        trailing: Boolean,
    ): String = "(${literalMatchSql(compared(column), field, operand, comparison, leading, trailing, parameters)})"

    /** Binds a scalar operand [value] according to [column]'s family; returns SQL placeholder expression. */
    @Suppress("ThrowsCount")
    fun bindScalar(
        column: PostgresDatasetColumn,
        value: Any?,
        field: QueryField<*> = QueryField(column.name),
    ): String {
        val operand = value.operandValue() ?: throw QueryExecutionException("A null operand cannot be bound.")
        return when (column.family) {
            PostgresDatasetTypeFamily.STRING -> parameters.bind(
                SqlParameter.Text(operand as? String ?: throw expectedOperand(column, "text")),
            )
            PostgresDatasetTypeFamily.BOOLEAN -> parameters.bind(
                SqlParameter.Bool(operand as? Boolean ?: throw expectedOperand(column, "boolean")),
            )
            PostgresDatasetTypeFamily.INTEGER -> bindIntegerScalar(column, operand)
            PostgresDatasetTypeFamily.DECIMAL -> parameters.bind(
                SqlParameter.Numeric(toBigDecimalOrNull(operand) ?: throw expectedOperand(column, "numeric")),
            )
            PostgresDatasetTypeFamily.FLOAT -> bindFloatScalar(column, operand, field)
            PostgresDatasetTypeFamily.DATE, PostgresDatasetTypeFamily.TIMESTAMP -> bindTemporalScalar(operand, field)
            else -> throw QueryExecutionException(
                "Column [${column.name}] of type [${column.typeName}] has no scalar operand."
            )
        }
    }

    private fun bindIntegerScalar(column: PostgresDatasetColumn, operand: Any): String {
        val decimal = toBigDecimalOrNull(operand) ?: throw expectedOperand(column, "numeric")
        val exactLong = decimal.toLongExactOrNull()
        return if (exactLong != null) {
            parameters.bind(SqlParameter.Int8(exactLong))
        } else {
            parameters.bind(SqlParameter.Numeric(decimal))
        }
    }

    private fun bindFloatScalar(column: PostgresDatasetColumn, operand: Any, field: QueryField<*>): String {
        if (operand !is Number) throw expectedOperand(column, "numeric")
        if (column.typeName == FLOAT4) {
            val single = DatasetFloatPlan.coerceFloat32(operand, field)
            return "${parameters.bind(SqlParameter.Float8(single.toDouble()))}::$FLOAT4"
        }
        val number = operand.toDouble()
        if (!number.isFinite()) {
            throw QueryViolation.StorageUnsupported("a non-finite numeric operand", field).rejection()
        }
        return "${parameters.bind(SqlParameter.Float8(number))}::float8"
    }

    private fun bindTemporalScalar(operand: Any, field: QueryField<*>): String {
        val parameter = SqlParameter.TimestampTz.ofOrNull(parseInstant(operand, field))
            ?: throw QueryViolation.StorageUnsupported(
                "a date operand outside ${SqlParameter.TimestampTz.EARLIEST} to " +
                    "${SqlParameter.TimestampTz.LATEST}",
                field,
            ).rejection()
        return parameters.bind(parameter)
    }

    private fun expectedOperand(column: PostgresDatasetColumn, kind: String): QueryExecutionException =
        QueryExecutionException("Column [${column.name}] expects a $kind operand.")

    private fun unsupported(filter: FilterExpression) =
        QueryViolation.StorageUnsupported("filter [${filter.operator}]").rejection()

    companion object {
        private const val FLOAT4 = "float4"

        fun toBigDecimalOrNull(value: Any?): BigDecimal? = coerceBigDecimalOrNull(value)

        fun parseInstant(operand: Any, field: QueryField<*>): Instant = parseInstantOperand(operand, field)
    }
}
