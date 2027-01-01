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

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.CaseFolding
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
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
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.parseIsoInstant
import me.ahoo.wow.query.backend.toBigDecimalOrNull
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetFloatPlan
import me.ahoo.wow.query.dataset.SourceGrant
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.filter.predicateField
import me.ahoo.wow.query.resolve.ignoreCase
import me.ahoo.wow.query.resolve.operandValue
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import java.math.BigDecimal
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Translates an admitted filter into a `WHERE` predicate. Columns come from each node's resolution, system-field
 * filters included (a dataset's identity, tenant, owner and space are its own columns); values are bound as typed
 * parameters.
 *
 * A dataset bound to an aggregate reads an access policy's restriction as one semi-join on the aggregate's current
 * access records ([ClickHouseDatasetAccess]).
 *
 * Null semantics follow the canonical matrix (`FilterSemantics`, MongoDB's): NE and NOT_IN also match a NULL, and
 * comparisons never do. A NULL is the table's only missing value (`AbsentValues.AS_MISSING`), so EXISTS reads it as
 * missing, and an array column stores no NULL, so an empty array is its missing value.
 */
internal class ClickHouseFilterCompiler(
    private val admitted: AdmittedQuery<*>,
    private val table: ClickHouseTable,
    private val parameters: SqlParameters,
    /** The current access records of a dataset bound to an aggregate; null for a dataset bound to none. */
    private val access: ClickHouseDatasetAccess? = null,
    /** The resolved `_state` read state paired with [access]. */
    private val accessState: StateRead = StateRead.NotNeeded,
    /** Whether direct pushdown onto inlined `access_*` columns is valid on [table] (false over a masked subquery). */
    private val allowInlinedAccess: Boolean = true,
) {
    @Suppress("CyclomaticComplexMethod")
    fun compile(filter: FilterExpression): String = when (filter) {
        MatchAllFilter -> "1"
        MatchNoneFilter -> "0"
        is AndFilter -> filter.operands.joinToString(" AND ", "(", ")") { compile(it) }
        is OrFilter -> filter.operands.joinToString(" OR ", "(", ")") { compile(it) }
        is NorFilter -> nor(filter.operands.map(::compile))
        is IdFilter -> systemEqual(filter, filter.value)
        is IdsFilter -> oneOf(systemColumn(filter), filter.values)
        is TenantIdFilter -> systemEqual(filter, filter.value)
        is OwnerIdFilter -> systemEqual(filter, filter.value)
        is SpaceIdFilter -> systemEqual(filter, filter.value)
        // An array column matches by element: a scalar operand is one of its values.
        is EqualFilter, is NotEqualFilter, is InFilter, is NotInFilter, is ContainsAllFilter, is IsEmptyFilter,
        is IsNullFilter, is IsNotNullFilter, is ExistsFilter, is NotExistsFilter,
        -> if (columnOf(checkNotNull(filter.predicateField())).array) array(filter) else scalar(filter)
        is GreaterThanFilter -> comparison(filter.field, ComparisonOperator.GT, filter.value)
        is GreaterThanOrEqualFilter -> comparison(filter.field, ComparisonOperator.GTE, filter.value)
        is LessThanFilter -> comparison(filter.field, ComparisonOperator.LT, filter.value)
        is LessThanOrEqualFilter -> comparison(filter.field, ComparisonOperator.LTE, filter.value)
        is BetweenFilter -> "(${comparison(filter.field, ComparisonOperator.GTE, filter.lowerBound)} AND " +
            "${comparison(filter.field, ComparisonOperator.LTE, filter.upperBound)})"
        is ContainsFilter -> if (filter.stringComparison.ignoreCase) {
            folded(filter.field, filter.value)
        } else {
            "position(${compared(filter.field)}, ${text(filter.value, filter.field)}) > 0"
        }
        is StartsWithFilter -> if (filter.stringComparison.ignoreCase) {
            folded(filter.field, filter.value, before = "^")
        } else {
            "startsWith(${compared(filter.field)}, ${text(filter.value, filter.field)})"
        }
        is EndsWithFilter -> if (filter.stringComparison.ignoreCase) {
            folded(filter.field, filter.value, after = "$")
        } else {
            "endsWith(${compared(filter.field)}, ${text(filter.value, filter.field)})"
        }
        is ExpressionFilter -> expressionComparison(filter)
        // The one ELEMENT_MATCH a dataset's storage reads: an access policy's restriction (DatasetAccess).
        is ElementMatchFilter -> {
            val predicate = DatasetAccess.predicateOf(filter)
            if (predicate == null || access == null) throw unsupported(filter)
            access.compile(SourceGrant.of(predicate), admitted, table, accessState, parameters, allowInlinedAccess)
        }
        // Admission never lets the others through: a dataset's storage grants no capability they need.
        else -> throw unsupported(filter)
    }

    /** A predicate on a scalar column. Admission normalizes EQ and NE with a null operand into IS_NULL and IS_NOT_NULL. */
    private fun scalar(filter: FilterExpression): String = when (filter) {
        is EqualFilter -> comparison(filter.field, ComparisonOperator.EQ, filter.value)
        is NotEqualFilter -> orNull(filter.field, comparison(filter.field, ComparisonOperator.NE, filter.value))
        is InFilter -> oneOf(columnOf(filter.field), filter.values, filter.field)
        is NotInFilter ->
            orNull(filter.field, oneOf(columnOf(filter.field), filter.values, filter.field, negated = true))
        is IsNullFilter, is NotExistsFilter -> "isNull(${column(checkNotNull(filter.predicateField()))})"
        is IsNotNullFilter, is ExistsFilter -> "isNotNull(${column(checkNotNull(filter.predicateField()))})"
        // IS_EMPTY and CONTAINS_ALL need a collection, and the only collections are array columns.
        else -> throw unsupported(filter)
    }

    /**
     * A predicate on an array column: a scalar operand matches any element, and an empty array is the record without
     * values (`AbsentValues.AS_MISSING`), so presence reads emptiness. Exact array equality is not supported, so
     * admission never passes an array operand.
     */
    private fun array(filter: FilterExpression): String {
        val field = checkNotNull(filter.predicateField())
        val column = column(field)
        fun element(value: Any?) = bind(columnOf(field), value, field)
        fun elements(values: List<Any?>) = values.joinToString(", ", "[", "]", transform = ::element)
        return when (filter) {
            is EqualFilter -> "has($column, ${element(filter.value)})"
            is NotEqualFilter -> "NOT has($column, ${element(filter.value)})"
            is InFilter -> "hasAny($column, ${elements(filter.values)})"
            is NotInFilter -> "NOT hasAny($column, ${elements(filter.values)})"
            is ContainsAllFilter -> "hasAll($column, ${elements(filter.values)})"
            is IsEmptyFilter, is IsNullFilter, is NotExistsFilter -> "empty($column)"
            is IsNotNullFilter, is ExistsFilter -> "notEmpty($column)"
            else -> throw unsupported(filter)
        }
    }

    private fun unsupported(filter: FilterExpression) =
        QueryViolation.StorageUnsupported("filter [${filter.operator}]").rejection()

    /** The quoted column [field] resolved to. */
    fun column(field: QueryField<*>): String = ClickHouseSql.identifier(admitted.physicalPath(field))

    fun columnOf(field: QueryField<*>): TypedColumn = table.column(admitted.physicalPath(field))

    /** [field]'s column as an order or a literal match compares it ([TypedColumn.compared]). */
    private fun compared(field: QueryField<*>): String = columnOf(field).compared

    private fun comparison(field: QueryField<*>, operator: ComparisonOperator, value: Any?): String =
        comparison(columnOf(field), operator, value, field)

    /**
     * [column] [operator] [value], as [value] is, never narrowed to what the column holds: a column of exact numbers
     * meets its operand as [exact] says, and another its operand bound ([bind]).
     */
    fun comparison(
        column: TypedColumn,
        operator: ComparisonOperator,
        value: Any?,
        field: QueryField<*> = QueryField(column.name),
    ): String {
        if (column.exactScale != null) {
            return exact(column, operator, value, field)?.let { "${column.compared} ${comparison(operator)} $it" }
                ?: answered(column.compared, operator, above = number(value, field).signum() > 0)
        }
        val equality = operator == ComparisonOperator.EQ || operator == ComparisonOperator.NE
        val compared = if (equality) column.equated(value as? List<*> ?: listOf(value)) else column.compared
        if (equality && column.family == ClickHouseTypeFamily.FLOAT) {
            val terms = floatInTerms(column, value, field)
            if (terms.size > 1) {
                val membership = if (operator == ComparisonOperator.NE) "NOT IN" else "IN"
                return "$compared $membership (${terms.joinToString(", ")})"
            }
            return "$compared ${comparison(operator)} ${terms.single()}"
        }
        return "$compared ${comparison(operator)} ${bind(column, value, field)}"
    }

    /** Whether [column] is one of [values], or, [negated], none of them. */
    private fun oneOf(
        column: TypedColumn,
        values: List<Any?>,
        field: QueryField<*> = QueryField(column.name),
        negated: Boolean = false,
    ): String {
        val numeric = column.exactScale != null
        // A number the column does not hold is none of its own.
        val terms = if (column.family == ClickHouseTypeFamily.FLOAT) {
            values.flatMap { floatInTerms(column, it, field) }
        } else {
            values.mapNotNull {
                if (numeric) exact(column, ComparisonOperator.EQ, it, field) else bind(column, it, field)
            }
        }
        if (terms.isEmpty()) {
            val operator = if (negated) ComparisonOperator.NE else ComparisonOperator.EQ
            return answered(column.compared, operator, above = false)
        }
        // ClickHouse turns each term into the column's type and fails on one past its bits, so such a column widens.
        val widened = column.decimal?.takeIf { (precision, scale) ->
            values.any { integral(number(it, field)) > precision - scale }
        }?.let { (_, scale) -> "toDecimal256(${column.compared}, $scale)" }
        val list = terms.joinToString(", ", "(", ")")
        return "${widened ?: column.equated(values)} ${if (negated) "NOT IN" else "IN"} $list"
    }

    /**
     * The column as an equality with [values] compares it: natively while each is a value it prints, so a lookup keeps
     * its key's index, else as its text ([TypedColumn.prints]).
     */
    private fun TypedColumn.equated(values: List<*>): String =
        if (values.all { it.operandValue().let { value -> value !is String || prints(value) } }) {
            ClickHouseSql.identifier(name)
        } else {
            compared
        }

    /**
     * [field] as a `DateTime64`: a native date column at its own precision, an epoch column converted from its unit
     * (all [TimeUnit]s supported; sub-millisecond units floor exact integer division so pre-1970 timestamps stay exact).
     * Admission admits a date group or date difference only on a field with one of these encodings.
     */
    fun instant(field: QueryField<*>): String {
        val column = column(field)
        val typed = columnOf(field)
        if (typed.temporal) return "toDateTime64($column, ${typed.scale}, 'UTC')"
        val epoch = admitted.field(field).temporal as? Temporal.Epoch
            ?: throw QueryExecutionException("Field [${field.path}] stores no instant.")
        val perUnit = epoch.timeUnit.toNanos(1)
        val millis = when {
            epoch.timeUnit == TimeUnit.MILLISECONDS -> "toInt64($column)"
            perUnit > NANOS_PER_MILLI -> "toInt64($column) * ${perUnit / NANOS_PER_MILLI}"
            epoch.timeUnit == TimeUnit.NANOSECONDS && typed.baseType !in INT64_FITTING_TYPES -> {
                val wide = "toInt128($column)"
                val divisor = NANOS_PER_MILLI / perUnit
                "toInt64(intDiv($wide, $divisor) - toInt128($wide < 0 AND modulo($wide, $divisor) != 0))"
            }
            else -> {
                val raw = "toInt64($column)"
                val divisor = NANOS_PER_MILLI / perUnit
                "intDiv($raw, $divisor) - toInt64($raw < 0 AND modulo($raw, $divisor) != 0)"
            }
        }
        return "fromUnixTimestamp64Milli($millis, 'UTC')"
    }

    private fun systemColumn(filter: FilterExpression): TypedColumn = table.column(admitted.systemPath(filter))

    private fun systemEqual(filter: FilterExpression, value: String): String =
        comparison(systemColumn(filter), ComparisonOperator.EQ, value)

    private fun orNull(field: QueryField<*>, predicate: String): String =
        if (columnOf(field).nullable) "($predicate OR isNull(${column(field)}))" else predicate

    /**
     * An ignore-case literal match of [operand], between [before] and [after]: `match`, RE2 over the text's UTF-8,
     * case-sensitive, of the core's pattern of the texts that fold equal to it ([CaseFolding.pattern]). Not
     * `lowerUTF8` or `positionCaseInsensitiveUTF8`, whose folding is ClickHouse's own: `ς` is not `σ` to them. RE2's
     * `$` is the end of the text, never before a trailing newline. Neither form uses an index.
     */
    private fun folded(field: QueryField<*>, operand: String, before: String = "", after: String = ""): String =
        "match(${compared(field)}, ${text(before + CaseFolding.pattern(operand) + after, field)})"

    private fun text(value: String, field: QueryField<*>): String = parameters.bind(bounded(value, field), "String")

    /**
     * [value], a text bound as a query parameter, refused as the storage's limit ([QueryViolation.StorageUnsupported])
     * when the form field it travels in passes [MAX_PARAMETER_BYTES], where ClickHouse would refuse the query with its
     * own error ("Field value too long"): a long operand, or the folding pattern of an ignore-case match, whose
     * brackets the field encodes.
     */
    private fun bounded(value: String, field: QueryField<*>): String {
        val length = encodedLength(value)
        if (length > MAX_PARAMETER_BYTES) {
            throw QueryViolation.StorageUnsupported(
                "an operand of ${value.length} characters, $length bytes as a query parameter, past the " +
                    "$MAX_PARAMETER_BYTES a ClickHouse query parameter holds",
                field,
            ).rejection()
        }
        return value
    }

    /**
     * An operand of [column], which holds no exact numbers ([exact] is theirs), bound in a type that holds it exactly,
     * never narrowed to the column's own: the comparison decides, not the bind. A date-time is a `DateTime64` at every
     * digit it has (#6304), an epoch number its milliseconds; a float is its bits ([float]); anything else is bound as
     * its column's parameter type.
     */
    fun bind(column: TypedColumn, value: Any?, field: QueryField<*> = QueryField(column.name)): String {
        val operand = scalar(value, field)
        if (column.temporal) return instant(operand, column, field)
        if (column.family == ClickHouseTypeFamily.FLOAT) return float(operand, column, field)
        val text = when (operand) {
            is BigDecimal -> operand.toPlainString()
            else -> operand.toString()
        }
        return parameters.bind(bounded(text, field), column.parameterType)
    }

    private fun scalar(value: Any?, field: QueryField<*>): Any {
        val operand = value.operandValue() ?: throw QueryExecutionException("A null operand cannot be bound.")
        if (operand is List<*>) {
            throw QueryViolation.StorageUnsupported("an array operand", field).rejection()
        }
        return operand
    }

    /**
     * [operand] of a float column by the bits of the float of the column's width nearest it: ClickHouse reads the text
     * of some floats as the one beside, which is neither equal to the value nor in its place in an order (#10805). One
     * no float of that width holds, past its range or rounding to zero, is refused, never its every digit written out
     * (#7070), and so is a subnormal double, which a `Distributed` table sends its shards as a literal they do not read
     * (#7009).
     */
    private fun float(operand: Any, column: TypedColumn, field: QueryField<*>): String =
        if (column.baseType == "Float32") {
            bindFloat32(DatasetFloatPlan.coerceFloat32(operand, field))
        } else {
            bindFloat64(coerceFloat64(operand, field))
        }

    /**
     * ClickHouse evaluates `IN` / `NOT IN` and `bloom_filter` skip indexes by raw float bits, so a zero operand binds
     * both `+0.0` and `-0.0` while keeping the column expression bare for key indexes (#11281, #11291).
     */
    private fun floatInTerms(column: TypedColumn, value: Any?, field: QueryField<*>): List<String> {
        val operand = scalar(value, field)
        if (column.baseType == "Float32") {
            val single = DatasetFloatPlan.coerceFloat32(operand, field)
            return if (single == 0.0f) listOf(bindFloat32(0.0f), bindFloat32(-0.0f)) else listOf(bindFloat32(single))
        }
        val nearest = coerceFloat64(operand, field)
        return if (nearest == 0.0) listOf(bindFloat64(0.0), bindFloat64(-0.0)) else listOf(bindFloat64(nearest))
    }

    private fun coerceFloat64(operand: Any, field: QueryField<*>): Double {
        // A cursor position past a long is its text.
        val exact = toBigDecimalOrNull(operand) ?: operand.toString().toBigDecimalOrNull()
        return exact?.toDouble()?.takeIf {
            it.isFinite() && (exact.signum() == 0 || abs(it) >= java.lang.Double.MIN_NORMAL)
        } ?: throw QueryViolation.StorageUnsupported("a numeric operand beyond the column's range", field).rejection()
    }

    private fun bindFloat32(value: Float): String =
        "reinterpretAsFloat32(${parameters.bind(value.toRawBits().toUInt().toString(), "UInt32")})"

    private fun bindFloat64(value: Double): String =
        "reinterpretAsFloat64(${parameters.bind(value.toRawBits().toULong().toString(), "UInt64")})"

    private fun instant(operand: Any, column: TypedColumn, field: QueryField<*>): String = when (operand) {
        is Number -> "fromUnixTimestamp64Milli(${parameters.bind(operand.toLong().toString(), "Int64")}, 'UTC')"
        is String -> {
            val instant = parseIsoInstant(operand, field)
            val digits = instant.nano.toString().padStart(NANO_DIGITS, '0').trimEnd('0').length
            val scale = maxOf(MILLI_DIGITS, column.scale, digits)
            "toDateTime64(${parameters.bind(DATE_TIME_TEXT.format(instant), "String")}, $scale, 'UTC')"
        }
        else -> throw QueryViolation.StorageUnsupported(
            "a [${operand.javaClass.simpleName}] operand for a date field",
            field
        )
            .rejection()
    }

    /**
     * [value] as [operator] meets a [column] of exact numbers: rounded to the column's digits ([towards]) and bound in
     * the column's own type, an integer's in an `Int256`, so that a comparison answers as with every digit of it (#6321)
     * and a key keeps its index; one of more whole digits than a decimal column declares, in the widest decimal of its
     * scale. Null when none holds it, past every number of the column, or, of EQ and NE, when none equals it
     * ([answered]).
     */
    private fun exact(column: TypedColumn, operator: ComparisonOperator, value: Any?, field: QueryField<*>): String? {
        val operand = number(value, field).towards(operator, checkNotNull(column.exactScale)) ?: return null
        val (precision, scale) = column.decimal ?: (MAX_DECIMAL_DIGITS to 0)
        val type = when {
            column.decimal == null -> "Int256"
            integral(operand) <= precision - scale -> column.baseType
            integral(operand) <= MAX_DECIMAL_DIGITS - scale -> "Decimal($MAX_DECIMAL_DIGITS, $scale)"
            else -> return null
        }
        return parameters.bind(operand.stripTrailingZeros().toPlainString(), type)
    }

    private fun number(value: Any?, field: QueryField<*>): BigDecimal {
        val operand = scalar(value, field)
        val exact = (
            toBigDecimalOrNull(operand)
                // A cursor position's exact text: a decimal, or an integer past a long.
                ?: (operand as? String)?.toBigDecimalOrNull()
            )?.stripTrailingZeros() ?: throw QueryViolation.StorageUnsupported(
            "a [${operand.javaClass.simpleName}] operand for a numeric field",
            field,
        ).rejection()
        if (integral(exact) + maxOf(exact.scale(), 0) > MAX_DECIMAL_DIGITS) {
            throw QueryViolation.StorageUnsupported(
                "a number of more than $MAX_DECIMAL_DIGITS digits",
                field
            ).rejection()
        }
        return exact
    }

    private fun expressionComparison(filter: ExpressionFilter): String {
        val value = expression(filter.expression)
        return "(isNotNull($value) AND $value ${comparison(filter.comparison)} ${filter.value.sqlLiteral()})"
    }

    /**
     * A numeric expression as `Nullable(Float64)`: a field without a value, a division by zero or a non-finite result
     * contributes nothing, as the protocol says. Admission takes only numeric fields as an operand; dates enter
     * through a date difference.
     */
    fun expression(expression: AggregationExpression): String = when (expression) {
        is AggregationExpression.Field -> columnOf(expression.field).double(column(expression.field))
        is AggregationExpression.Constant -> expression.value.sqlLiteral()
        is AggregationExpression.Binary -> {
            val left = expression(expression.left)
            val right = expression(expression.right)
            arithmetic(expression.operator, left, right)
        }
        is AggregationExpression.DateDiff -> {
            val from = "toUnixTimestamp64Milli(${instant(expression.from)})"
            val to = "toUnixTimestamp64Milli(${instant(expression.to)})"
            "(toFloat64($to - $from) / ${expression.unit.millis})"
        }
    }

    /** The digits of [value]'s whole part. */
    private fun integral(value: BigDecimal): Int = maxOf(value.precision() - value.scale(), 0)

    companion object {
        /**
         * The longest query parameter sent, as its HTTP form field holds it ([encodedLength]): ClickHouse's default
         * `http_max_field_value_size`. The bound is fixed: a server whose setting is raised does not raise it, since a
         * query is compiled without reading the server's settings.
         */
        const val MAX_PARAMETER_BYTES: Int = 131_072

        /** The characters a parameter's form field holds as they are: RFC 3986's unreserved ones. */
        private const val UNRESERVED = "-._~"

        /** The bytes of a percent-encoded byte, `%XX`. */
        private const val ENCODED_BYTE = 3

        /**
         * The length of [value] in the form field the client sends a parameter in. The client escapes a text first
         * (`\` as `\\`, a tab as `\t`, a newline as `\n`), then sends an unreserved ASCII character (a letter, a
         * digit, `-._~`) as it is and every other byte of its UTF-8 percent-encoded, `%XX`.
         */
        fun encodedLength(value: String): Int = escaped(value).toByteArray(Charsets.UTF_8).sumOf { byte ->
            val char = byte.toInt().toChar()
            if (byte >= 0 && (char.isLetterOrDigit() || char in UNRESERVED)) 1 else ENCODED_BYTE
        }

        /** [value] as the client escapes a text parameter before it encodes it. */
        private fun escaped(value: String): String =
            value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

        private const val NANO_DIGITS = 9
        private const val MILLI_DIGITS = 3
        private const val NANOS_PER_MILLI = 1_000_000L
        private val INT64_FITTING_TYPES: Set<String> =
            setOf("Int8", "UInt8", "Int16", "UInt16", "Int32", "UInt32", "Int64")

        /** The digits a `Decimal256` holds, and so an `Int256`'s too (76 of its 77). */
        private const val MAX_DECIMAL_DIGITS = 76

        /** An instant as `toDateTime64` parses it, every digit to the nanosecond, in UTC. */
        private val DATE_TIME_TEXT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSSSSS").withZone(ZoneOffset.UTC)

        /**
         * `left op right` as the protocol computes it, a finite double: a division by zero, and a result past the
         * double range (`inf`, `nan`), is NULL.
         */
        fun arithmetic(operator: AggregationExpressionOperator, left: String, right: String): String {
            val result = when (operator) {
                AggregationExpressionOperator.ADD -> "($left + $right)"
                AggregationExpressionOperator.SUBTRACT -> "($left - $right)"
                AggregationExpressionOperator.MULTIPLY -> "($left * $right)"
                AggregationExpressionOperator.DIVIDE -> "if($right = 0, NULL, $left / $right)"
            }
            return "ifNotFinite($result, NULL)"
        }

        /**
         * None of [operands] holds. An operand that is NULL (a comparison with a NULL, in ClickHouse's three-valued
         * logic) does not hold, so NOR holds for it, as the canonical semantics say: `NOT NULL` alone would be NULL.
         */
        fun nor(operands: List<String>): String = operands.joinToString(" OR ", "NOT ifNull((", "), 0)")

        fun comparison(operator: ComparisonOperator): String = when (operator) {
            ComparisonOperator.EQ -> "="
            ComparisonOperator.NE -> "!="
            ComparisonOperator.GT -> ">"
            ComparisonOperator.GTE -> ">="
            ComparisonOperator.LT -> "<"
            ComparisonOperator.LTE -> "<="
        }
    }
}
