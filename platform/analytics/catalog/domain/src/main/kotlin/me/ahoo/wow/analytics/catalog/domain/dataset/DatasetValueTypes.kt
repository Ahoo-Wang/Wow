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

    /** Integer ClickHouse types (signed or unsigned, any width), maybe wrapped in `Nullable`/`LowCardinality`. */
    private val INTEGER = Regex("$STATE(?:LowCardinality\\()?(?:Nullable\\()?U?Int(8|16|32|64|128|256)\\)*$")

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

    /** A `Decimal` of any number of digits, and its fraction digits. */
    private val DECIMAL = Regex("${WRAPPED}Decimal(?:\\(\\d+, ?|(?:32|64|128|256)\\()(\\d+)\\)")

    /** `Date`, `Date32`, `DateTime` and `DateTime64`, with a time zone or without. */
    private val TIME = Regex("${WRAPPED}Date(?:32|Time|Time64)?(?:\\(|\\)|$)")

    /** The most digits of a whole literal a decimal takes as one of its own type. */
    private const val LITERAL_DIGITS = 18

    private val ARITHMETIC = setOf("+", "-", "*", "/", "%")
    private val NUMERIC_FUNCTIONS = setOf(
        "toInt32", "toInt64", "toUInt32", "toUInt64", "toFloat64", "toDecimal64",
        "toYear", "toQuarter", "toMonth", "toDayOfMonth", "toDayOfWeek", "toHour", "toMinute",
        "toYYYYMM", "toYYYYMMDD", "dateDiff",
        "length", "position",
        "abs", "round", "floor", "ceil", "intDiv",
    )

    /** The functions that give a flag. */
    private val FLAG_FUNCTIONS =
        setOf("toBool", "isNull", "isNotNull", "empty", "notEmpty", "like", "notLike") + DatasetExpression.TEXT_TESTS

    /** The functions that round a number: a double's result is a double, a decimal's a decimal, an integer's an integer. */
    val ROUNDING: Set<String> = setOf("abs", "round", "floor", "ceil")

    /** The functions that give a date or a time. */
    private val TIME_FUNCTIONS = setOf(
        "toDate", "toDateTime", "toDateTime64", "today", "now", "addDays", "addMonths", "addHours",
        "toStartOfYear", "toStartOfQuarter", "toStartOfMonth", "toStartOfWeek", "toStartOfDay", "toStartOfHour",
    )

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

    /** The bits of the integer type [type], signed or not; null when it is no integer type. */
    fun integerBits(type: String): Int? = INTEGER.matchEntire(type)?.groupValues?.get(1)?.toInt()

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

    /**
     * Whether ClickHouse computes with [expression] as a double: a column of `Float32` or `Float64`, a decimal of more
     * than 38 digits, which arithmetic reads as one ([wideScale]), a literal with a fraction or an exponent, a quotient
     * without a decimal in it, and whatever is computed from one of these or chooses one.
     */
    fun isFloat(expression: DatasetExpression, scope: RelationScope): Boolean =
        wideScale(expression, scope) != null || when (expression) {
            is DatasetExpression.Ref -> totalled(expression, scope)?.let { (value, inner) -> isFloat(value, inner) }
                ?: FLOAT.matches(scope[expression].type)
            is DatasetExpression.Literal ->
                expression.kind == DatasetExpression.Literal.Kind.NUMBER && !expression.text.all(Char::isDigit)
            is DatasetExpression.Unary -> expression.operator == "-" && isFloat(expression.operand, scope)
            is DatasetExpression.Binary -> isFloatResult(expression, scope)
            is DatasetExpression.Call -> isFloatCall(expression, scope)
            else -> false
        }

    private fun isFloatResult(binary: DatasetExpression.Binary, scope: RelationScope): Boolean {
        if (binary.operator !in ARITHMETIC) return false
        val operands = listOf(binary.left, binary.right)
        return operands.any { isFloat(it, scope) } ||
            binary.operator == "/" && operands.all { scaleOf(it, scope) == null }
    }

    private fun isFloatCall(call: DatasetExpression.Call, scope: RelationScope): Boolean = when (call.function) {
        "toFloat64" -> true
        // The second operand of `nullIf` is only compared with, that of `round` only a number of digits.
        in ROUNDING, "nullIf" -> call.arguments.take(1).any { isFloat(it, scope) }
        else -> call.choices.any { isFloat(it, scope) }
    }

    /**
     * The fraction digits of [expression] where ClickHouse computes with it as a decimal: those of its type, or more
     * for a quotient. Null for any other value, and for a decimal that is read as a double ([isFloat]).
     */
    fun decimalScale(expression: DatasetExpression, scope: RelationScope): Int? =
        if (isFloat(expression, scope)) null else scaleOf(expression, scope)

    private fun scaleOf(expression: DatasetExpression, scope: RelationScope): Int? = when (expression) {
        is DatasetExpression.Ref -> totalled(expression, scope)?.let { (value, inner) -> scaleOf(value, inner) }
            ?: DECIMAL.find(scope[expression].type)?.groupValues?.get(1)?.toInt()
        is DatasetExpression.Unary -> scaleOf(expression.operand, scope)
        is DatasetExpression.Binary -> scaleOfResult(expression, scope)
        is DatasetExpression.Call -> when (expression.function) {
            "toDecimal64" -> (expression.arguments.getOrNull(1) as? DatasetExpression.Literal)?.text?.toIntOrNull()
            in ROUNDING, "nullIf" -> expression.arguments.take(1).firstNotNullOfOrNull { scaleOf(it, scope) }
            else -> expression.choices.mapNotNull { scaleOf(it, scope) }.maxOrNull()
        }
        else -> null
    }

    private fun scaleOfResult(binary: DatasetExpression.Binary, scope: RelationScope): Int? {
        if (binary.operator !in ARITHMETIC) return null
        val scales = listOfNotNull(scaleOf(binary.left, scope), scaleOf(binary.right, scope))
        return if (binary.operator == "*") scales.reduceOrNull(Int::plus) else scales.maxOrNull()
    }

    /**
     * Whether [expression] is a flag: a column of `Bool`, `true` or `false`, a comparison, a test, or a condition of
     * these. ClickHouse computes with one as with a number, 0 or 1.
     */
    fun isFlag(expression: DatasetExpression, scope: RelationScope): Boolean = when (expression) {
        is DatasetExpression.Ref -> totalled(expression, scope)?.let { (value, inner) -> isFlag(value, inner) }
            ?: BOOL.matches(scope[expression].type)
        is DatasetExpression.Literal -> expression.kind == DatasetExpression.Literal.Kind.BOOLEAN
        is DatasetExpression.Unary -> expression.operator == "NOT"
        is DatasetExpression.Binary -> expression.operator !in ARITHMETIC
        is DatasetExpression.Call -> expression.function in FLAG_FUNCTIONS
        is DatasetExpression.In, is DatasetExpression.IsNull, is DatasetExpression.Between -> true
    }

    /** Whether [expression] is a date or a time: a column of one, a function's result, or either moved by a number. */
    fun isTime(expression: DatasetExpression, scope: RelationScope): Boolean = when (expression) {
        is DatasetExpression.Ref -> totalled(expression, scope)?.let { (value, inner) -> isTime(value, inner) }
            ?: TIME.containsMatchIn(scope[expression].type)
        is DatasetExpression.Binary -> when (expression.operator) {
            "+" -> isTime(expression.left, scope) || isTime(expression.right, scope)
            // Two times apart are a number.
            "-" -> isTime(expression.left, scope) && !isTime(expression.right, scope)
            else -> false
        }
        is DatasetExpression.Call ->
            expression.function in TIME_FUNCTIONS || expression.choices.any { isTime(it, scope) }
        else -> false
    }

    /**
     * What the rollup's `SUM`, `MIN` or `MAX` that [ref] names is computed from when that is an expression, and the
     * scope it reads: ClickHouse gives a double, a decimal or a time as the expression does, which the type the scope
     * holds for such a total does not tell. Null for any other reference.
     */
    private fun totalled(ref: DatasetExpression.Ref, scope: RelationScope): Pair<DatasetExpression, RelationScope>? {
        val rollup = (scope[ref].relation as? Relation.Totals)?.rollup ?: return null
        val metric = rollup.metricByName(ref.column)?.takeIf { it.function != DatasetRollupFunction.COUNT }
        return metric?.expression?.let { it to rollup.innerScope }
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
