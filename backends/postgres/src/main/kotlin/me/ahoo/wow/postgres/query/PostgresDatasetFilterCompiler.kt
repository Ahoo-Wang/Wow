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
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.CaseFolding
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
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.MAX_PATTERN_BYTES
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.TRUE
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.comparison
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.escapeLike
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.holdsNul
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.resolve.operandValue
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

/**
 * Translates admitted dataset filters and expressions into parameterized PostgreSQL SQL over flat typed columns.
 *
 * Null semantics follow the canonical matrix (`FilterSemantics`): `NE` and `NOT_IN` match `NULL`, comparisons never
 * do, `NOR` wraps operands in `coalesce(..., false)`, strings compare by code point (`COLLATE "C"`), NUL operands are
 * answered without binding them (PostgreSQL refuses NUL in `text`), and `text[]` columns support element matching,
 * `contains-all`, `is-empty` (`cardinality = 0` on non-null arrays), and exact array equality.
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
        is NorFilter -> "NOT coalesce(" + filter.operands.joinToString(" OR ", "(", ")") { compile(it) } + ", false)"
        is IdFilter -> systemEqual(filter, filter.value)
        is IdsFilter -> systemIn(filter, filter.values)
        is TenantIdFilter -> systemEqual(filter, filter.value)
        is OwnerIdFilter -> systemEqual(filter, filter.value)
        is SpaceIdFilter -> systemEqual(filter, filter.value)
        is ExpressionFilter -> "(${computed(filter.expression)} ${comparison(filter.comparison)} " +
            parameters.bind(SqlParameter.Float8(filter.value)) + "::float8)"
        is FieldPredicate -> predicate(filter)
        else -> throw unsupported(filter)
    }

    fun columnOf(field: QueryField<*>): PostgresDatasetColumn = table.column(admitted.physicalPath(field))

    fun raw(column: PostgresDatasetColumn): String = "$prefix${column.quoted}"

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
    fun computed(expression: AggregationExpression): String = when (expression) {
        is AggregationExpression.Field -> "(${raw(columnOf(expression.field))})::float8"
        is AggregationExpression.Constant -> "${parameters.bind(SqlParameter.Float8(expression.value))}::float8"
        is AggregationExpression.Binary -> {
            val left = computed(expression.left)
            val right = computed(expression.right)
            when (expression.operator) {
                AggregationExpressionOperator.ADD -> "($left + $right)"
                AggregationExpressionOperator.SUBTRACT -> "($left - $right)"
                AggregationExpressionOperator.MULTIPLY -> "($left * $right)"
                AggregationExpressionOperator.DIVIDE -> "($left / NULLIF($right, 0))"
            }
        }
        is AggregationExpression.DateDiff -> {
            val from = epochMillis(expression.from)
            val to = epochMillis(expression.to)
            "((($to - $from))::float8 / ${expression.unit.millis})"
        }
    }

    /** [field] as a `timestamptz` instant expression. */
    fun instant(field: QueryField<*>): String {
        val column = columnOf(field)
        if (column.temporal) return compared(column)
        val epoch = admitted.field(field).temporal as? Temporal.Epoch
            ?: throw QueryExecutionException("Field [${field.path}] stores no instant.")
        val millis = epochMillisExpr(raw(column), epoch.timeUnit)
        return "to_timestamp(($millis) / 1000.0)"
    }

    /** [field] in epoch milliseconds (`double precision` / `numeric`). */
    fun epochMillis(field: QueryField<*>): String {
        val column = columnOf(field)
        if (column.temporal) return "(extract(epoch from ${compared(column)}) * 1000.0)"
        val epoch = admitted.field(field).temporal as? Temporal.Epoch
            ?: throw QueryExecutionException("Field [${field.path}] stores no instant.")
        return epochMillisExpr(raw(column), epoch.timeUnit)
    }

    private fun epochMillisExpr(rawColumn: String, unit: TimeUnit): String {
        val perUnit = unit.toNanos(1)
        return when {
            unit == TimeUnit.MILLISECONDS -> rawColumn
            perUnit > NANOS_PER_MILLI -> "($rawColumn * ${perUnit / NANOS_PER_MILLI})"
            else -> "floor($rawColumn / ${NANOS_PER_MILLI / perUnit}.0)"
        }
    }

    private fun systemColumn(filter: FilterExpression): PostgresDatasetColumn =
        table.column(admitted.systemPath(filter))

    private fun systemEqual(filter: FilterExpression, value: String): String {
        if (value.holdsNul()) return FALSE
        val column = systemColumn(filter)
        return "(${compared(column)} = ${bindScalar(column, value, QueryField(column.name))})"
    }

    private fun systemIn(filter: FilterExpression, values: List<String>): String {
        val held = values.filterNot { it.holdsNul() }
        if (held.isEmpty()) return FALSE
        val column = systemColumn(filter)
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
            is IsEmptyFilter -> "($col IS NOT NULL AND cardinality($col) = 0)"
            is IsNullFilter, is NotExistsFilter -> "($col IS NULL)"
            is IsNotNullFilter, is ExistsFilter -> "($col IS NOT NULL)"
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

    @Suppress("CyclomaticComplexMethod")
    private fun nulPredicate(column: PostgresDatasetColumn, filter: FieldPredicate): String? {
        if (column.family != PostgresDatasetTypeFamily.STRING) return null
        fun textOf(value: Any?): String? = value.operandValue() as? String
        return when (filter) {
            is EqualFilter -> FALSE.takeIf { textOf(filter.value)?.holdsNul() == true }
            is NotEqualFilter -> TRUE.takeIf { textOf(filter.value)?.holdsNul() == true }
            is InFilter -> {
                val rawValues = filter.values
                if (rawValues.none { textOf(it)?.holdsNul() == true }) return null
                val held = rawValues.filterNot { textOf(it)?.holdsNul() == true }
                if (held.isEmpty()) FALSE else inPredicate(column, held, filter.field)
            }
            is NotInFilter -> {
                val rawValues = filter.values
                if (rawValues.none { textOf(it)?.holdsNul() == true }) return null
                val held = rawValues.filterNot { textOf(it)?.holdsNul() == true }
                if (held.isEmpty()) TRUE else "(${inPredicate(column, held, filter.field)}) IS NOT TRUE"
            }
            is GreaterThanFilter -> nulRange(column, ">", filter.value, filter.field)
            is GreaterThanOrEqualFilter -> nulRange(column, ">", filter.value, filter.field)
            is LessThanFilter -> nulRange(column, "<=", filter.value, filter.field)
            is LessThanOrEqualFilter -> nulRange(column, "<=", filter.value, filter.field)
            is BetweenFilter -> {
                val lowNul = textOf(filter.lowerBound)?.holdsNul() == true
                val highNul = textOf(filter.upperBound)?.holdsNul() == true
                if (!lowNul && !highNul) {
                    null
                } else {
                    val low = nulRange(column, ">", filter.lowerBound, filter.field)
                        ?: "(${compared(column)} >= ${bindScalar(column, filter.lowerBound, filter.field)})"
                    val high = nulRange(column, "<=", filter.upperBound, filter.field)
                        ?: "(${compared(column)} <= ${bindScalar(column, filter.upperBound, filter.field)})"
                    "($low AND $high)"
                }
            }
            is ContainsFilter -> FALSE.takeIf { filter.value.holdsNul() }
            is StartsWithFilter -> FALSE.takeIf { filter.value.holdsNul() }
            is EndsWithFilter -> FALSE.takeIf { filter.value.holdsNul() }
            else -> null
        }
    }

    private fun nulRange(
        column: PostgresDatasetColumn,
        operator: String,
        value: Any?,
        field: QueryField<*>,
    ): String? {
        val text = value.operandValue() as? String ?: return null
        if (!text.holdsNul()) return null
        val prefix = text.substringBefore('\u0000')
        return "(${compared(column)} $operator ${bindScalar(column, prefix, field)})"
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
            PostgresDatasetTypeFamily.FLOAT -> {
                val floats = operands.mapNotNull { (it as? Number)?.toDouble()?.takeIf(Double::isFinite) }
                if (floats.isEmpty()) {
                    FALSE
                } else {
                    "($col = ANY(${parameters.bind(
                        SqlParameter.Array("float8", floats)
                    )}))"
                }
            }
            PostgresDatasetTypeFamily.DATE, PostgresDatasetTypeFamily.TIMESTAMP -> {
                val placeholders = operands.joinToString(", ") { bindScalar(column, it, field) }
                "($col IN ($placeholders))"
            }
            else -> throw unsupported(InFilter(field, values))
        }
    }

    private fun literal(
        column: PostgresDatasetColumn,
        field: QueryField<*>,
        operand: String,
        comparison: StringComparison,
        leading: Boolean,
        trailing: Boolean,
    ): String {
        val target = compared(column)
        return if (comparison == StringComparison.CASE_INSENSITIVE) {
            val pattern = (if (leading) "" else "^") + CaseFolding.pattern(operand) + (if (trailing) "" else "$")
            val bytes = pattern.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_PATTERN_BYTES) {
                throw QueryViolation.StorageUnsupported(
                    "an ignore-case match of a ${operand.length}-character operand, whose regular expression of " +
                        "$bytes bytes passes the $MAX_PATTERN_BYTES PostgreSQL is sent",
                    field,
                ).rejection()
            }
            "($target ~ ${parameters.bind(SqlParameter.Text(pattern))})"
        } else {
            val pattern = (if (leading) "%" else "") + operand.escapeLike() + (if (trailing) "%" else "")
            "($target LIKE ${parameters.bind(SqlParameter.Text(pattern))} ESCAPE '\\')"
        }
    }

    /** Binds a scalar operand [value] according to [column]'s family; returns SQL placeholder expression. */
    @Suppress("ThrowsCount")
    fun bindScalar(
        column: PostgresDatasetColumn,
        value: Any?,
        field: QueryField<*> = QueryField(column.name),
    ): String {
        val operand = value.operandValue() ?: throw QueryExecutionException("A null operand cannot be bound.")
        return when (column.family) {
            PostgresDatasetTypeFamily.STRING -> {
                val text = operand as? String
                parameters.bind(SqlParameter.Text(text))
            }
            PostgresDatasetTypeFamily.BOOLEAN -> {
                val bool = operand as? Boolean
                parameters.bind(SqlParameter.Bool(bool))
            }
            PostgresDatasetTypeFamily.INTEGER -> {
                val decimal = toBigDecimalOrNull(operand)
                val exactLong = decimal?.toLongExactOrNull()
                if (exactLong != null) {
                    parameters.bind(SqlParameter.Int8(exactLong))
                } else {
                    parameters.bind(SqlParameter.Numeric(decimal))
                }
            }
            PostgresDatasetTypeFamily.DECIMAL -> parameters.bind(SqlParameter.Numeric(toBigDecimalOrNull(operand)))
            PostgresDatasetTypeFamily.FLOAT -> {
                val number = (operand as? Number)?.toDouble()
                if (number == null) {
                    parameters.bind(SqlParameter.Numeric(null))
                } else {
                    if (!number.isFinite()) {
                        throw QueryViolation.StorageUnsupported("a non-finite numeric operand", field).rejection()
                    }
                    "${parameters.bind(SqlParameter.Float8(number))}::float8"
                }
            }
            PostgresDatasetTypeFamily.DATE, PostgresDatasetTypeFamily.TIMESTAMP -> {
                val instant = parseInstant(operand, field)
                parameters.bind(SqlParameter.TimestampTz(OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)))
            }
            else -> throw QueryExecutionException(
                "Column [${column.name}] of type [${column.typeName}] has no scalar operand."
            )
        }
    }

    private fun unsupported(filter: FilterExpression) =
        QueryViolation.StorageUnsupported("filter [${filter.operator}]").rejection()

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L

        fun toBigDecimalOrNull(value: Any?): BigDecimal? = when (value) {
            is BigDecimal -> value
            is BigInteger -> BigDecimal(value)
            is Long, is Int, is Short, is Byte -> BigDecimal.valueOf((value as Number).toLong())
            is Double -> if (value.isFinite()) BigDecimal.valueOf(value) else null
            is Float -> if (value.isFinite()) BigDecimal(value.toString()) else null
            else -> null
        }

        private fun BigDecimal.toLongExactOrNull(): Long? = try {
            longValueExact()
        } catch (_: ArithmeticException) {
            null
        }

        fun parseInstant(operand: Any, field: QueryField<*>): Instant = when (operand) {
            is Instant -> operand
            is OffsetDateTime -> operand.toInstant()
            is Number -> Instant.ofEpochMilli(operand.toLong())
            is String -> parseInstantText(operand, field)
            else -> throw QueryViolation.StorageUnsupported(
                "a [${operand.javaClass.simpleName}] operand for a date field",
                field,
            ).rejection()
        }

        private fun parseInstantText(text: String, field: QueryField<*>): Instant = try {
            when (
                val parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(
                    text,
                    ZonedDateTime::from,
                    LocalDateTime::from
                )
            ) {
                is ZonedDateTime -> parsed.toInstant()
                else -> (parsed as LocalDateTime).toInstant(ZoneOffset.UTC)
            }
        } catch (_: DateTimeParseException) {
            try {
                LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant()
            } catch (_: DateTimeParseException) {
                throw QueryViolation.StorageUnsupported(
                    "a date operand that is not an ISO-8601 date or date-time",
                    field,
                ).rejection()
            }
        }
    }
}
