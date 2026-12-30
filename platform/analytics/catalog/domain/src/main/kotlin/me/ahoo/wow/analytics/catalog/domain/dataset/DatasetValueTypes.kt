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
import java.math.BigInteger

/**
 * The [ExprType] of each expression over [scope]: a column's by its ClickHouse type, a rollup's total's by what it adds
 * up, and a computed one's by its operands, as ClickHouse computes what [DatasetSums] makes of them.
 */
internal class ExprTypes(private val scope: RelationScope) {
    /** The type of the value [expression] gives. */
    fun of(expression: DatasetExpression): ExprType = when (expression) {
        is DatasetExpression.Ref -> ofRef(expression)
        is DatasetExpression.Literal -> ofLiteral(expression)
        is DatasetExpression.Unary ->
            if (expression.operator == "-") negated(taken(expression.operand)) else ExprType.Flag
        is DatasetExpression.Binary -> ofOperands(expression.operator, expression.left, expression.right)
        is DatasetExpression.Call -> ofCall(expression)
        is DatasetExpression.In, is DatasetExpression.IsNull, is DatasetExpression.Between -> ExprType.Flag
    }

    /**
     * The type of [expression] to what computes with it: its own, but a double's for a decimal of more than 38 digits
     * that a source holds, as it is read as one there ([DatasetCompilerSql.value]).
     */
    fun taken(expression: DatasetExpression): ExprType =
        if (DatasetValueTypes.wideScale(expression, scope) != null) ExprType.Float else of(expression)

    /** Whether [expression] is an integer that may need more than 64 bits. */
    fun isWide(expression: DatasetExpression): Boolean = (taken(expression) as? ExprType.Whole)?.wide == true

    /** Whether arithmetic takes [expression] for an integer, as it does a flag. */
    fun isWhole(expression: DatasetExpression): Boolean = taken(expression).whole != null

    /**
     * Whether [operand] is a literal past 64 bits beside a double or a decimal, [other]. ClickHouse reads its digits as
     * a double, and so it is one there; beside an integer it is converted from its text instead, exactly.
     */
    fun staysDouble(operand: DatasetExpression, other: DatasetExpression): Boolean =
        operand is DatasetExpression.Literal && readAsDouble(operand, of(operand), taken(other))

    /**
     * The arguments one of which the choice [call] may give: `coalesce` and `ifNull` give none after the first that is
     * never null, and ClickHouse does not ask those for their types.
     */
    fun given(call: DatasetExpression.Call): List<DatasetExpression> {
        if (call.function != "coalesce" && call.function != "ifNull") return call.choices
        val last = call.arguments.indexOfFirst(::neverNull)
        return if (last < 0) call.arguments else call.arguments.take(last + 1)
    }

    /**
     * Whether ClickHouse gives [expression] a type that holds no null, as it does what is computed from such values
     * alone. [DatasetValueTypes.isNullable] takes whatever is computed for one that may be null, so that a predicate
     * keeps its rows; asked here, it would have an exact integer converted to a double no row is given.
     */
    private fun neverNull(expression: DatasetExpression): Boolean = when (expression) {
        is DatasetExpression.Ref -> !scope[expression].nullable
        is DatasetExpression.Literal -> !expression.isNull
        is DatasetExpression.IsNull -> true
        is DatasetExpression.Unary -> expression.operator == "NOT" || neverNull(expression.operand)
        is DatasetExpression.Binary -> neverNull(expression.left) && neverNull(expression.right)
        is DatasetExpression.Call -> givesNoNull(expression)
        is DatasetExpression.In, is DatasetExpression.Between -> false
    }

    private fun givesNoNull(call: DatasetExpression.Call): Boolean = when (call.function) {
        "nullIf" -> false
        "ifNull", "coalesce" -> call.arguments.any(::neverNull)
        "isNull", "isNotNull", "empty", "notEmpty" -> true
        else -> call.arguments.all(::neverNull)
    }

    private fun readAsDouble(operand: DatasetExpression, type: ExprType, other: ExprType): Boolean =
        operand is DatasetExpression.Literal && type.whole?.wide == true && isFraction(other)

    private fun isFraction(type: ExprType): Boolean = type == ExprType.Float || type is ExprType.Decimal

    /** The type of a column, or of the rollup's key or total that [ref] names. */
    private fun ofRef(ref: DatasetExpression.Ref): ExprType {
        val resolved = scope[ref]
        val column = DatasetValueTypes.exprTypeOf(resolved.type)
        val rollup = (resolved.relation as? Relation.Totals)?.rollup ?: return column
        val metric = rollup.metricByName(ref.column) ?: return column
        if (metric.function == DatasetRollupFunction.COUNT) return column
        val value = metric.expression ?: metric.ref ?: return column
        return totalOf(metric.function, ExprTypes(rollup.innerScope).of(value))
    }

    private fun ofLiteral(literal: DatasetExpression.Literal): ExprType = when (literal.kind) {
        DatasetExpression.Literal.Kind.NULL -> ExprType.Null
        DatasetExpression.Literal.Kind.BOOLEAN -> ExprType.Flag
        DatasetExpression.Literal.Kind.STRING -> ExprType.Other
        DatasetExpression.Literal.Kind.NUMBER -> if (literal.text.all(Char::isDigit)) {
            ExprType.Whole(BigInteger(literal.text).bitLength().coerceAtLeast(1), signed = false)
        } else {
            ExprType.Float
        }
    }

    private fun ofOperands(operator: String, left: DatasetExpression, right: DatasetExpression): ExprType {
        if (operator !in DatasetValueTypes.ARITHMETIC && operator != INT_DIV) return ExprType.Flag
        val first = taken(left)
        val second = taken(right)
        return computed(
            operator,
            if (readAsDouble(left, first, second)) ExprType.Float else first,
            if (readAsDouble(right, second, first)) ExprType.Float else second,
        )
    }

    private fun ofCall(call: DatasetExpression.Call): ExprType = RESULTS[call.function] ?: when (call.function) {
        "toDecimal64" -> ExprType.Decimal(digitsOf(call) ?: DECIMAL64_SCALE)
        "toDateTime64" -> ExprType.Temporal(digitsOf(call) ?: TIME64_SCALE)
        INT_DIV -> quotient(call)
        in CHOOSING -> wideDecimal(call) ?: common(given(call).map(::taken))
        // The second operand of `nullIf` is only compared with, that of `round` only a number of digits.
        "nullIf" -> wideDecimal(call) ?: ofFirst(call)
        in DatasetValueTypes.ROUNDING -> rounded(call)
        else -> kept(call)
    }

    private fun quotient(call: DatasetExpression.Call): ExprType = if (call.arguments.size == 2) {
        ofOperands(INT_DIV, call.arguments[0], call.arguments[1])
    } else {
        ExprType.Other
    }

    /** The decimal of more than 38 digits that [call] gives as it is, computing nothing; null when it gives none. */
    private fun wideDecimal(call: DatasetExpression.Call): ExprType? =
        DatasetValueTypes.wideScale(call, scope)?.let { ExprType.Decimal(it, ExprType.WIDEST_BITS) }

    private fun ofFirst(call: DatasetExpression.Call): ExprType =
        call.arguments.firstOrNull()?.let(::taken) ?: ExprType.Other

    private fun rounded(call: DatasetExpression.Call): ExprType {
        val type = ofFirst(call)
        val whole = type.whole ?: return type
        return if (call.function == "abs") whole.copy(signed = false) else whole
    }

    /** The type of a function that keeps a `Dynamic` argument's, gives a time, or gives a text. */
    private fun kept(call: DatasetExpression.Call): ExprType = when {
        DatasetValueTypes.isDynamic(call, scope) -> ExprType.Dynamic
        call.function.startsWith("toStartOf") -> ExprType.Temporal()
        // ClickHouse moves the time a text writes too, in milliseconds.
        call.function in MOVING -> ofFirst(call) as? ExprType.Temporal ?: ExprType.Temporal(TEXT_TIME_SCALE)
        else -> ExprType.Other
    }

    /** The fraction digits the conversion [call] is asked for; null when no literal says how many. */
    private fun digitsOf(call: DatasetExpression.Call): Int? =
        (call.arguments.getOrNull(1) as? DatasetExpression.Literal)?.text?.toIntOrNull()

    companion object {
        const val INT_DIV: String = "intDiv"

        /** The functions that give one of their arguments, and so one type for them all. */
        val CHOOSING: Set<String> = setOf("if", "multiIf", "coalesce", "ifNull", "greatest", "least")

        private val MOVING = setOf("addDays", "addMonths", "addHours")
        private const val TEXT_TIME_SCALE = 3

        /** The most fraction digits these types have, where a definition computes how many it wants. */
        private const val DECIMAL64_SCALE = 18
        private const val TIME64_SCALE = 9

        private val UINT8 = ExprType.Whole(8, signed = false)
        private val UINT16 = ExprType.Whole(16, signed = false)
        private val INT32 = ExprType.Whole(32, signed = true)
        private val UINT32 = ExprType.Whole(32, signed = false)
        private val INT64 = ExprType.Whole(ExprType.NATIVE_BITS, signed = true)
        private val UINT64 = ExprType.Whole(ExprType.NATIVE_BITS, signed = false)

        /** The functions that give a flag. */
        private val FLAGS = DatasetExpression.TEXT_TESTS +
            setOf("toBool", "isNull", "isNotNull", "empty", "notEmpty", "like", "notLike")

        /** The functions of one type, whatever they are given. */
        private val RESULTS: Map<String, ExprType> = mapOf<String, ExprType>(
            "toInt32" to INT32, "toInt64" to INT64, "toUInt32" to UINT32, "toUInt64" to UINT64,
            "toFloat64" to ExprType.Float,
            "toYear" to UINT16, "toQuarter" to UINT8, "toMonth" to UINT8, "toDayOfMonth" to UINT8,
            "toDayOfWeek" to UINT8, "toHour" to UINT8, "toMinute" to UINT8,
            "toYYYYMM" to UINT32, "toYYYYMMDD" to UINT32,
            "dateDiff" to INT64, "length" to UINT64, "position" to UINT64,
            "toDate" to ExprType.Temporal(), "toDateTime" to ExprType.Temporal(),
            "today" to ExprType.Temporal(), "now" to ExprType.Temporal(),
        ) + FLAGS.associateWith { ExprType.Flag }

        /** The type of [left] [operator] [right], each as arithmetic takes it. */
        fun computed(operator: String, left: ExprType, right: ExprType): ExprType {
            val operands = listOf(left, right)
            return when {
                ExprType.Null in operands -> ExprType.Null
                ExprType.Dynamic in operands -> ExprType.Dynamic
                operands.any { it is ExprType.Temporal } -> moved(operator, left, right)
                !operands.all { it.isNumber } -> ExprType.Other
                ExprType.Float in operands -> if (operator == INT_DIV) INT64 else ExprType.Float
                operands.any { it is ExprType.Decimal } -> ofDecimals(operator, operands)
                else -> ofWholes(operator, operands.mapNotNull { it.whole })
            }
        }

        /** Of `+` and `-` one bit more than the wider operand has, of `*` the bits of both, of a rest the wider's. */
        private fun ofWholes(operator: String, operands: List<ExprType.Whole>): ExprType {
            val widest = operands.maxOf { it.bits }
            val signed = operands.any { it.signed }
            return when (operator) {
                "+" -> ExprType.Whole(widest + 1, signed)
                "-" -> ExprType.Whole(widest + 1, signed = true)
                "*" -> ExprType.Whole(operands.sumOf { it.bits }, signed)
                "/" -> ExprType.Float
                else -> ExprType.Whole(widest, signed)
            }
        }

        /**
         * A decimal of the fraction digits of its operands, or more for a quotient, as wide as the wider of them, and
         * of 256 bits beside an integer of more than 64, for which [DatasetSums] converts it. `intDiv` gives no decimal
         * but an integer as wide as that.
         */
        private fun ofDecimals(operator: String, operands: List<ExprType>): ExprType {
            val decimals = operands.filterIsInstance<ExprType.Decimal>()
            val scales = decimals.map { it.scale }
            val wide = operands.any { it.whole?.wide == true }
            val bits = if (wide) ExprType.WIDEST_BITS else decimals.maxOf { it.bits }
            return when (operator) {
                INT_DIV -> ExprType.Whole(bits, signed = true)
                "*" -> ExprType.Decimal(scales.sum(), bits)
                else -> ExprType.Decimal(scales.max(), bits)
            }
        }

        /** The type of arithmetic with a date or a time: one moved by a number, the time between two, a day's rest. */
        private fun moved(operator: String, left: ExprType, right: ExprType): ExprType {
            val time = if (left is ExprType.Temporal) left else right
            val number = if (left is ExprType.Temporal) right else left
            return when (operator) {
                "+" -> if (number.whole != null) time else ExprType.Other
                "-" -> if (left is ExprType.Temporal) since(left, right) else ExprType.Other
                "%" -> if (left == ExprType.Temporal()) restBy(right) else ExprType.Other
                else -> ExprType.Other
            }
        }

        /** The type of [time] less [other]: of two times a number, with a fraction where either has one. */
        private fun since(time: ExprType.Temporal, other: ExprType): ExprType = when {
            other.whole != null -> time
            other !is ExprType.Temporal -> ExprType.Other
            else -> listOfNotNull(time.scale, other.scale).maxOrNull()?.let { ExprType.Decimal(it) } ?: INT32
        }

        private fun restBy(divisor: ExprType): ExprType = when {
            divisor.whole != null -> INT64
            divisor == ExprType.Float -> ExprType.Float
            else -> ExprType.Other
        }

        private fun negated(type: ExprType): ExprType {
            val whole = type.whole ?: return if (type is ExprType.Temporal) ExprType.Other else type
            return ExprType.Whole(whole.bits + 1, signed = true)
        }

        /** The one type ClickHouse gives a choice among values of [types]; a null has none of its own. */
        fun common(types: List<ExprType>): ExprType {
            val given = types.filterNot { it == ExprType.Null }.distinct()
            return when {
                given.isEmpty() -> ExprType.Null
                ExprType.Dynamic in given -> ExprType.Dynamic
                given.size == 1 -> given.single()
                given.all { it is ExprType.Temporal } ->
                    ExprType.Temporal(given.mapNotNull { (it as? ExprType.Temporal)?.scale }.maxOrNull())
                !given.all { it.isNumber } -> ExprType.Other
                ExprType.Float in given -> ExprType.Float
                given.any { it is ExprType.Decimal } -> commonDecimal(given)
                else -> commonWhole(given.mapNotNull { it.whole })
            }
        }

        private fun commonWhole(types: List<ExprType.Whole>): ExprType =
            ExprType.Whole(types.maxOf { it.bits }, types.any { it.signed })

        /** The decimal that holds each of [types], decimals and integers: of more digits than either may need. */
        private fun commonDecimal(types: List<ExprType>): ExprType {
            val decimals = types.filterIsInstance<ExprType.Decimal>()
            val wide = types.any { it.whole?.wide == true }
            val bits = if (wide) ExprType.WIDEST_BITS else maxOf(decimals.maxOf { it.bits }, ExprType.WIDE_BITS)
            return ExprType.Decimal(decimals.maxOf { it.scale }, bits)
        }

        /** The type of a rollup's [function] over values of [type]: a `SUM` adds up in more bits than each has. */
        fun totalOf(function: DatasetRollupFunction, type: ExprType): ExprType = when {
            function != DatasetRollupFunction.SUM -> type
            type is ExprType.Whole ->
                DatasetSums.totalBits(type.bits)?.let { ExprType.Whole(it, signed = true) } ?: type
            type is ExprType.Decimal -> type.copy(bits = maxOf(type.bits, ExprType.WIDE_BITS))
            else -> type
        }
    }
}

/**
 * ClickHouse type classification and expression type/nullability/precision rules over a [RelationScope].
 */
internal object DatasetValueTypes {
    /** What a type may stand in: a state of one in an aggregating table (`SimpleAggregateFunction(f, T)`), a null. */
    private const val STATE = "^(?:SimpleAggregateFunction\\(\\w+, ?)?"

    /** The types a null can stand in, a state of an aggregating table's by its `T`. */
    private val NULLABLE = Regex("$STATE(?:LowCardinality\\()?(?:Nullable\\(|Dynamic|Variant\\()")
    private val JSON = Regex("$STATE(?:Nullable\\()?(?:JSON|Object\\()")
    private val JSON_WITH_PARAMS = Regex("$STATE(?:Nullable\\()?JSON\\(")
    private val DYNAMIC = Regex("$STATE(?:Nullable\\()?Dynamic(?:\\([^)]*\\))?\\)*$")

    /** The text types: `String` and `FixedString`, maybe `Nullable` or `LowCardinality`. */
    private val TEXT = Regex("^(LowCardinality\\()?(Nullable\\()?(String|FixedString\\(\\d+\\))\\)*$")

    /** Integer ClickHouse types (`U` without a sign, and its bits), maybe wrapped in `Nullable`/`LowCardinality`. */
    private val INTEGER = Regex("$STATE(?:LowCardinality\\()?(?:Nullable\\()?(U?)Int(8|16|32|64|128|256)\\)*$")

    /** Numeric ClickHouse types (integers, floats, decimals), maybe wrapped in `Nullable`/`LowCardinality`. */
    private val NUMERIC = Regex(
        "$STATE(?:LowCardinality\\()?(?:Nullable\\()?(?:U?Int(?:8|16|32|64|128|256)|Float(?:32|64)|Decimal(?:\\(\\d+, ?\\d+\\)|32\\(\\d+\\)|64\\(\\d+\\)|128\\(\\d+\\)|256\\(\\d+\\)))\\)*$",
    )

    /** A `Decimal` of 39 to 76 digits, as a Wow table's of a `BigDecimal` is, and its fraction digits. */
    private val WIDE_DECIMAL = Regex("$STATE(?:Nullable\\()?Decimal\\((?:39|[4-7]\\d), ?(\\d+)\\)")

    /** What may stand before the name of a number's type, or of a time's. */
    private const val WRAPPED = "$STATE(?:LowCardinality\\()?(?:Nullable\\()?"
    private val FLOAT = Regex("${WRAPPED}Float(?:32|64)\\)*$")
    private val INT256 = Regex("${WRAPPED}Int256\\)*$")
    private val BOOL = Regex("${WRAPPED}Bool\\)*$")

    /** A `Decimal`, by its digits or by its bits, and its fraction digits. */
    private val DECIMAL = Regex("${WRAPPED}Decimal(?:\\((\\d+), ?|(32|64|128|256)\\()(\\d+)\\)")

    /** The most digits of a decimal ClickHouse holds in 64 bits, and in 128. */
    private const val DECIMAL64_DIGITS = 18
    private const val DECIMAL128_DIGITS = 38

    /** `Date`, `Date32`, `DateTime` and `DateTime64` with its fraction digits, with a time zone or without. */
    private val TIME = Regex("${WRAPPED}Date(?:32|Time(?:64\\((\\d+))?)?(?:\\W|$)")

    /** The most digits of a whole literal a decimal takes as one of its own type. */
    private const val LITERAL_DIGITS = 18

    /** The operators that compute a number, or move a time. */
    val ARITHMETIC: Set<String> = setOf("+", "-", "*", "/", "%")
    private val NUMERIC_FUNCTIONS = setOf(
        "toInt32", "toInt64", "toUInt32", "toUInt64", "toFloat64", "toDecimal64",
        "toYear", "toQuarter", "toMonth", "toDayOfMonth", "toDayOfWeek", "toHour", "toMinute",
        "toYYYYMM", "toYYYYMMDD", "dateDiff",
        "length", "position",
        "abs", "round", "floor", "ceil", "intDiv",
    )

    /** The functions that round a number: a double's result is a double, a decimal's a decimal, an integer's an integer. */
    val ROUNDING: Set<String> = setOf("abs", "round", "floor", "ceil")

    /**
     * Functions whose ClickHouse return type is always a fixed concrete (or `Nullable` concrete) type even when an
     * argument is `Dynamic`. Any other function in [DatasetExpression.FUNCTIONS] (`trim`, `coalesce`, `ifNull`,
     * `greatest`, `least`, `toStartOf*`, `add*`, `formatDateTime`, `abs`, `round`, `floor`, `ceil`, `intDiv`, …)
     * preserves `Dynamic`.
     */
    private val FIXED_TYPE_FUNCTIONS = setOf(
        // Conversions.
        "toString", "toInt32", "toInt64", "toUInt32", "toUInt64", "toFloat64", "toDecimal64", "toDate",
        "toDateTime", "toDateTime64", "toBool",
        // Fixed-type date extractors, nullaries, and diff.
        "toYear", "toQuarter", "toMonth", "toDayOfMonth", "toDayOfWeek", "toHour", "toMinute",
        "toYYYYMM", "toYYYYMMDD", "dateDiff", "today", "now",
        // Fixed-type text functions.
        "concat", "lower", "upper", "substring", "length", "replaceAll", "position", "like", "notLike",
        "leftPad", "rightPad",
        // Predicates and null-producing fixed-type helpers (`nullIf(Dynamic, ...)` is rejected by ClickHouse).
        "isNull", "isNotNull", "empty", "notEmpty", "nullIf",
    ) + DatasetExpression.TEXT_TESTS

    /**
     * ClickHouse type declared for [path] inside a typed `JSON(...)` column [type] (for example
     * ``JSON(city Nullable(String), `nested.x` Int64)``), or null when [type] declares no type for [path].
     */
    internal fun jsonPathType(type: String, path: List<String>): String? {
        val target = path.joinToString(".")
        val declared = jsonTypeEntries(type).firstNotNullOfOrNull { parseJsonTypedPath(it.trim(), target) }
            ?: return null
        return if (NULLABLE.containsMatchIn(type) && !NULLABLE.containsMatchIn(declared) && !isJson(declared)) {
            "Nullable($declared)"
        } else {
            declared
        }
    }

    private fun jsonTypeEntries(type: String): List<String> {
        val match = JSON_WITH_PARAMS.find(type) ?: return emptyList()
        val entries = mutableListOf<String>()
        var start = match.range.last + 1
        var depth = 1
        var quote = '\u0000'
        for (i in start until type.length) {
            val c = type[i]
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
                continue
            }
            when (c) {
                '\'', '`' -> quote = c
                '(' -> depth++
                ',' -> if (depth == 1) {
                    entries += type.substring(start, i)
                    start = i + 1
                }
                ')' -> if (--depth == 0) {
                    entries += type.substring(start, i)
                    return entries
                }
            }
        }
        return emptyList()
    }

    private fun parseJsonTypedPath(entry: String, target: String): String? {
        if (entry.startsWith("SKIP ", ignoreCase = true)) return null
        val split = if (entry.startsWith('`')) {
            entry.indexOf('`', 1) + 1
        } else {
            entry.indexOfFirst(Char::isWhitespace)
        }
        if (split <= 0 || split >= entry.length) return null
        val declared = entry.substring(0, split).replace("`", "")
        val valueType = entry.substring(split).trim()
        return valueType.takeIf { declared == target && !valueType.startsWith('=') }
    }

    /** Whether a value inside [type] is read by its subcolumn, not out of JSON text. */
    fun isJson(type: String): Boolean = JSON.containsMatchIn(type)

    /**
     * Whether [expression] may evaluate to ClickHouse `Dynamic` or `JSON` — a `Dynamic` column, an untyped native
     * `JSON` subcolumn or whole `JSON` column, or a compound expression that propagates `Dynamic` (`if`, `multiIf`,
     * `coalesce`, `ifNull`, `greatest`, `least`, `trim`, arithmetic, unary `-`, `toStartOf*`, `add*`,
     * `formatDateTime`, `abs`, `round`, `floor`, `ceil`, `intDiv`, …). ClickHouse rejects `IN` / `NOT IN` on `Dynamic`
     * and `JSON` with `Code: 43`.
     */
    fun isDynamic(expression: DatasetExpression, scope: RelationScope): Boolean = when (expression) {
        is DatasetExpression.Ref -> scope[expression].type.let { DYNAMIC.matches(it) || isJson(it) }
        is DatasetExpression.Unary -> expression.operator == "-" && isDynamic(expression.operand, scope)
        is DatasetExpression.Binary ->
            expression.operator in ARITHMETIC &&
                (isDynamic(expression.left, scope) || isDynamic(expression.right, scope))
        is DatasetExpression.Call -> isDynamicCall(expression, scope)
        else -> false
    }

    private fun isDynamicCall(call: DatasetExpression.Call, scope: RelationScope): Boolean = when (call.function) {
        in FIXED_TYPE_FUNCTIONS -> false
        "if", "multiIf" -> call.choices.any { isDynamic(it, scope) }
        "coalesce", "ifNull" -> isDynamicCoalesce(call.arguments, scope)
        else -> call.arguments.any { isDynamic(it, scope) }
    }

    private fun isDynamicCoalesce(arguments: List<DatasetExpression>, scope: RelationScope): Boolean {
        for (arg in arguments) {
            if (isDynamic(arg, scope)) return true
            if (!isNullable(arg, scope)) return false
        }
        return false
    }

    /**
     * Whether [expression] may evaluate to null: a [DatasetExpression.Ref] per [ResolvedRef.nullable], a `null`
     * literal, or a computed expression (`NOT` and `IS NULL` are never null).
     */
    fun isNullable(expression: DatasetExpression, scope: RelationScope): Boolean = when (expression) {
        is DatasetExpression.Ref -> scope[expression].nullable
        is DatasetExpression.Literal -> expression.isNull
        is DatasetExpression.IsNull -> false
        is DatasetExpression.Unary -> expression.operator != "NOT" && isNullable(expression.operand, scope)
        else -> true
    }

    /** Whether [type] is a text type (`String` or `FixedString`). */
    fun isTextType(type: String): Boolean = TEXT.matches(type)

    /** Whether [type] is an integer type (`Int*` / `UInt*`). */
    fun isIntegerType(type: String): Boolean = INTEGER.matches(type)

    /** The [ExprType] of a value of the column type [type]. */
    fun exprTypeOf(type: String): ExprType {
        val integer = INTEGER.matchEntire(type)?.groupValues
        val decimal = DECIMAL.find(type)?.groupValues
        val time = TIME.find(type)?.groupValues
        return when {
            integer != null -> ExprType.Whole(integer[2].toInt(), signed = integer[1].isEmpty())
            decimal != null -> ExprType.Decimal(decimal[3].toInt(), decimalBits(decimal[1], decimal[2]))
            time != null -> ExprType.Temporal(time[1].toIntOrNull())
            FLOAT.matches(type) -> ExprType.Float
            BOOL.matches(type) -> ExprType.Flag
            DYNAMIC.matches(type) || isJson(type) -> ExprType.Dynamic
            else -> ExprType.Other
        }
    }

    /** The bits ClickHouse holds a decimal in: of as many [digits], or, where its type names them instead, [bits]. */
    private fun decimalBits(digits: String, bits: String): Int = when {
        digits.isEmpty() -> bits.toInt().coerceAtLeast(ExprType.NATIVE_BITS)
        digits.toInt() <= DECIMAL64_DIGITS -> ExprType.NATIVE_BITS
        digits.toInt() <= DECIMAL128_DIGITS -> ExprType.WIDE_BITS
        else -> ExprType.WIDEST_BITS
    }

    /** Whether [type] is `Int256`, the widest integer type with a sign. */
    fun isInt256(type: String): Boolean = INT256.matches(type)

    /** Whether [type] is a numeric type (integer, float, or decimal). */
    fun isNumericType(type: String): Boolean = NUMERIC.matches(type)

    /** Whether [type] may hold null (`Nullable`, `LowCardinality(Nullable)`, `Dynamic`, or `Variant`). */
    fun isNullableType(type: String): Boolean = NULLABLE.containsMatchIn(type)

    /**
     * Effective ClickHouse type if [ref] is a typed numeric JSON text sub-path or unnest field; null for physical
     * columns, native JSON columns, string/boolean JSON paths, and untyped paths.
     */
    fun typedNumericJsonTypeOf(ref: DatasetExpression.Ref, scope: RelationScope): String? {
        if (!DatasetJsonExtraction.isJsonTextBacked(ref, scope)) return null
        return scope.known(listOf(ref)).singleOrNull()?.type?.takeIf(::isNumericType)
    }

    /** Whether [expression] yields a numeric value in [scope] (used to guard rollup `SUM`). */
    fun isNumericExpression(expression: DatasetExpression, scope: RelationScope): Boolean = when (expression) {
        is DatasetExpression.Ref -> isNumericType(scope[expression].type)
        is DatasetExpression.Literal -> expression.kind == DatasetExpression.Literal.Kind.NUMBER
        is DatasetExpression.Unary -> expression.operator == "-" && isNumericExpression(expression.operand, scope)
        is DatasetExpression.Binary ->
            expression.operator in ARITHMETIC &&
                isNumericExpression(expression.left, scope) &&
                isNumericExpression(expression.right, scope)
        is DatasetExpression.Call -> when {
            expression.function in NUMERIC_FUNCTIONS -> true
            expression.choices.isNotEmpty() -> {
                val nonNull = expression.choices.filterNot { it.isNull }
                nonNull.isNotEmpty() && nonNull.all { isNumericExpression(it, scope) }
            }
            else -> false
        }
        is DatasetExpression.In, is DatasetExpression.Between, is DatasetExpression.IsNull -> false
    }

    /** Whether [expression] is text already: a column of a text type, or a value read out of JSON text as `String`. */
    fun isText(expression: DatasetExpression, scope: RelationScope): Boolean {
        val ref = expression as? DatasetExpression.Ref ?: return false
        val resolved = scope[ref]
        if (resolved.relation is Relation.Totals && resolved.relation.rollup.keyByName(ref.column) == null) return false
        return TEXT.matches(resolved.type)
    }

    /**
     * The fraction digits of [expression] when it is a decimal of more than 38 digits: a source's column, a typed
     * nested `decimal` JSON path, a rollup's key, total or edge of one, or a call that gives one of its arguments
     * ([DatasetExpression.Call.choices]), each such a decimal, a whole literal or null. Null for any other value.
     */
    fun wideScale(expression: DatasetExpression, scope: RelationScope): Int? = when (expression) {
        is DatasetExpression.Ref -> WIDE_DECIMAL.find(scope[expression].type)?.groupValues?.get(1)?.toInt()
        is DatasetExpression.Call -> expression.choices.filterNot(::isWhole).map { wideScale(it, scope) }
            // ClickHouse has no common type of decimals of two scales, nor of one and a double.
            .distinct().singleOrNull()
        else -> null
    }

    /** Whether [expression] is a literal a decimal of any scale takes as one of its own type: null, or a whole number. */
    private fun isWhole(expression: DatasetExpression): Boolean = when (expression) {
        is DatasetExpression.Literal ->
            expression.isNull ||
                expression.kind == DatasetExpression.Literal.Kind.NUMBER &&
                expression.text.length <= LITERAL_DIGITS && expression.text.all(Char::isDigit)
        is DatasetExpression.Unary -> expression.operand is DatasetExpression.Literal && isWhole(expression.operand)
        else -> false
    }
}
