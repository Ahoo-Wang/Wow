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
 * How wide the whole numbers of a definition are computed. ClickHouse adds up an `Int64` in 64 bits, and adds, subtracts
 * and multiplies two in 64 bits, and wraps around without an error where the result needs more: a total of large amounts
 * turns negative. So what may need more than 64 bits is computed in 256 ([widened]), and a rollup's `SUM` adds up in 128
 * or 256 ([summed]), without a sign where its values have none. Integers stay exact: 256 bits are ClickHouse's widest,
 * a value past them wraps around, and none is computed as a double, which would round every one past 2^53. One without
 * a sign that may need all 256 is computed without one too: an `Int256` would make a negative number of what is past
 * its half, without an error.
 *
 * Whatever ClickHouse takes as a definition writes it, it takes as widened, with the same value where that did not wrap
 * around. So an integer of more than 64 bits is converted where ClickHouse takes none: beside a double and in a choice
 * with one to a double, in a choice with a decimal to a decimal, where a time or a number of days goes to 64 bits, and
 * as a condition to whether it is other than 0. Beside a decimal it is the decimal that is converted, to 256 bits. The
 * branches of a choice among integers have one sign: computed in 256 bits, one may have a sign that it has not as the
 * definition writes it, or have none where the others do. What each value is, [ExprTypes] tells, and what holds it,
 * [HeldTypes].
 */
internal object DatasetSums {
    /**
     * The bits the value of [expression] may need: of a column its type's, of a literal its own, of `+` and `-` one
     * more than the wider operand's, of `*` both operands' together, of a choice (`if`, `coalesce`) its widest
     * branch's. Null when it is no integer: a decimal, a double (`/` gives one), a text, a date, a flag that nothing
     * computes with.
     */
    fun integerBits(expression: DatasetExpression, scope: RelationScope): Int? =
        (ExprTypes(scope).taken(expression) as? ExprType.Whole)?.bits

    /**
     * [expression] with every integer arithmetic in it that may need more than 64 bits computed in 256: each operand of
     * its `+`, `-` and `*` is converted before they compute.
     */
    fun widened(expression: DatasetExpression, scope: RelationScope): DatasetExpression =
        Widening(scope).widened(expression)

    /** [expression], [widened], where ClickHouse asks whether it holds: a filter. */
    fun condition(expression: DatasetExpression, scope: RelationScope): DatasetExpression =
        Widening(scope).condition(expression)

    /**
     * What a rollup's `SUM` of [expression] adds up, [sql] being its text: an integer converted to the type of its
     * total ([totalOf]) unless it is held in that already, and what is no integer as it is.
     */
    fun summed(expression: DatasetExpression, sql: String, scope: RelationScope): String {
        val total = totalOf(expression, scope) ?: return sql
        return if (made(expression, scope) == total) sql else "to${total.sql}($sql)"
    }

    /**
     * The ClickHouse type of [function] over [expression], an integer, `Nullable` when the integer is: of a `SUM` the
     * type it adds up in ([totalOf]), of `MIN` and `MAX` the one that holds the integer. Null when [expression] is no
     * integer, or a column whose own type it is.
     */
    fun typeOf(function: DatasetRollupFunction, expression: DatasetExpression, scope: RelationScope): String? {
        val total = totalOf(expression, scope) ?: return null
        val type = when {
            function == DatasetRollupFunction.SUM -> total
            expression is DatasetExpression.Ref -> null
            else -> made(expression, scope)
        } ?: return null
        return if (DatasetValueTypes.isNullable(expression, scope)) "Nullable(${type.sql})" else type.sql
    }

    /**
     * The type a rollup's `SUM` of [expression] adds up in, null when that is no integer. No number of rows a warehouse
     * holds overflows it, but where the values need more than 191 bits themselves.
     */
    fun totalOf(expression: DatasetExpression, scope: RelationScope): ExprType.Whole? =
        (ExprTypes(scope).taken(expression) as? ExprType.Whole)?.total

    /** The type ClickHouse holds [expression] in once [widened]. */
    private fun made(expression: DatasetExpression, scope: RelationScope): ExprType.Whole? =
        HeldTypes(scope, written = false).of(widened(expression, scope))
}

/**
 * What ClickHouse computes with a value as, whether a null may stand in its place or not. Each expression has one
 * ([ExprTypes]), so every rule on how wide a definition computes ([DatasetSums]) asks the same question.
 */
internal sealed interface ExprType {
    /**
     * An integer that may need [bits]: a column or a function those of its type, a literal its own, what is computed
     * those its operands make. [signed] when its type has a sign, as the definition writes it. The type that holds it,
     * of fewer bits or of more, [HeldTypes] tells.
     */
    data class Whole(val bits: Int, val signed: Boolean) : ExprType {
        /** Whether it may need more bits than ClickHouse computes integers in by itself. */
        val wide: Boolean get() = bits > NATIVE_BITS

        /** Its ClickHouse name, where [bits] are those of a type. */
        val sql: String get() = "${if (signed) "" else "U"}Int$bits"

        /** What a `SUM` adds it up in: 128 bits, or 256 where it may need more than 64, with a sign if it has one. */
        val total: Whole get() = Whole(if (wide) WIDEST_BITS else WIDE_BITS, signed)
    }

    /** A decimal of at most [scale] fraction digits, which ClickHouse holds in at most [bits]. */
    data class Decimal(val scale: Int, val bits: Int = NATIVE_BITS) : ExprType

    data object Float : ExprType

    /** True or false, 1 or 0 to arithmetic. */
    data object Flag : ExprType

    /** A date or a time: a `DateTime64` of [scale] fraction digits, any other when that is null. */
    data class Temporal(val scale: Int? = null) : ExprType

    /** The literal `null`, and what is computed with it. */
    data object Null : ExprType

    /** A value whose type only its row tells: `Dynamic`, or one inside a `JSON` column. */
    data object Dynamic : ExprType

    /** What arithmetic takes no value of, a text say. */
    data object Other : ExprType

    /** The integer arithmetic takes this for, a flag for one of a single bit; null when it takes it for none. */
    val whole: Whole? get() = if (this == Flag) Whole(1, signed = false) else this as? Whole

    val isNumber: Boolean get() = whole != null || this is Decimal || this == Float

    companion object {
        /** The bits of the widest integers ClickHouse computes with by itself, and of a decimal of up to 18 digits. */
        const val NATIVE_BITS: Int = 64

        /** The bits of a decimal of up to 38 digits, and of a total of 64-bit integers. */
        const val WIDE_BITS: Int = 128

        /** The most bits an integer or a decimal of ClickHouse has. */
        const val WIDEST_BITS: Int = 256
    }
}

/** What [DatasetSums] makes of the expressions over [scope], each by its [ExprType] and that of what takes it. */
private class Widening(private val scope: RelationScope) {
    private val types = ExprTypes(scope)

    /** What holds an expression of the definition as it writes it, and one that this has made. */
    private val written = HeldTypes(scope, written = true)
    private val made = HeldTypes(scope, written = false)

    fun widened(expression: DatasetExpression): DatasetExpression = when (expression) {
        is DatasetExpression.Ref, is DatasetExpression.Literal -> expression
        is DatasetExpression.Unary -> when {
            expression.operator != "-" -> expression.copy(operand = condition(expression.operand))
            types.isWide(expression) -> exact(expression)
            else -> expression.copy(operand = widened(expression.operand))
        }
        is DatasetExpression.Binary -> computed(expression)
        is DatasetExpression.Call -> called(expression)
        is DatasetExpression.In -> expression.copy(
            operand = widened(expression.operand),
            values = expression.values.map(::widened),
        )
        is DatasetExpression.IsNull -> expression.copy(operand = widened(expression.operand))
        is DatasetExpression.Between -> expression.copy(
            operand = widened(expression.operand),
            lower = widened(expression.lower),
            upper = widened(expression.upper),
        )
    }

    /**
     * [expression] where ClickHouse asks whether it holds, a filter, an operand of `and`, `or` and `not`, what an `if`
     * chooses by: it asks no integer of more than 64 bits, so whether that is other than 0. Null stays null.
     */
    fun condition(expression: DatasetExpression): DatasetExpression {
        val widened = widened(expression)
        return if (types.isWide(expression)) callOf(NOT_EQUALS, widened, number(0)) else widened
    }

    private fun computed(binary: DatasetExpression.Binary): DatasetExpression = when {
        binary.operator in LOGIC ->
            binary.copy(left = condition(binary.left), right = condition(binary.right))
        binary.operator !in DatasetValueTypes.ARITHMETIC ->
            binary.copy(left = widened(binary.left), right = widened(binary.right))
        binary.operator in GROWING && types.isWide(binary) -> exact(binary)
        else -> {
            val left = beside(binary.left, binary.right, binary.operator)
            val right = beside(binary.right, binary.left, binary.operator)
            if (binary.operator == "%") rest(binary, left, right) else binary.copy(left = left, right = right)
        }
    }

    /**
     * The rest that [binary] computes, of [left] and [right], made of its operands. ClickHouse gives a rest the sign of
     * its dividend and the bits of its divisor. A dividend without a sign as written keeps none once widened, and its
     * divisor counts by its magnitude, which gives a rest no sign.
     */
    private fun rest(
        binary: DatasetExpression.Binary,
        left: DatasetExpression,
        right: DatasetExpression,
    ): DatasetExpression.Binary {
        val rest = binary.copy(left = left, right = right)
        val dividend = made.of(left) ?: return rest
        val divisor = made.of(right) ?: return rest
        val wide = types.isWide(binary.left) || types.isWide(binary.right)
        if (!wide || written.of(binary.left)?.signed != false) return rest
        return rest.copy(
            left = if (dividend.signed) unsigned(binary.left, left) else left,
            right = if (divisor.signed) callOf("abs", right) else right,
        )
    }

    /**
     * The `intDiv` of [left] and [right]. ClickHouse gives a quotient the bits of its dividend, and a sign where either
     * has one: a sign that only the widened divisor has would halve what those bits hold.
     */
    private fun quotient(left: DatasetExpression, right: DatasetExpression): DatasetExpression {
        val dividend = beside(left, right, ExprTypes.INT_DIV)
        val divisor = beside(right, left, ExprTypes.INT_DIV)
        val halved = made.of(dividend)?.signed == false &&
            written.of(right)?.signed == false && made.of(divisor)?.signed == true
        return callOf(ExprTypes.INT_DIV, dividend, if (halved) unsigned(right, divisor) else divisor)
    }

    /** [value], made of [own], which is never less than 0: converted to a type without a sign. */
    private fun unsigned(own: DatasetExpression, value: DatasetExpression): DatasetExpression =
        callOf(UNSIGNED, if (own is DatasetExpression.Literal) digits(own) else value)

    private fun called(call: DatasetExpression.Call): DatasetExpression {
        val arguments = call.arguments
        if (call.function == ExprTypes.INT_DIV && arguments.size == 2) return quotient(arguments[0], arguments[1])
        return when (call.function) {
            in ExprTypes.CHOOSING -> alike(call)
            in NATIVE_ARGUMENTS -> call.copy(arguments = arguments.map(::native))
            in DatasetValueTypes.ROUNDING, "nullIf" -> call.copy(
                arguments = arguments.mapIndexed { index, value -> if (index == 0) integer(value) else widened(value) },
            )
            else -> call.copy(arguments = arguments.map(::widened))
        }
    }

    /**
     * [expression], an integer, computed in 256 bits: every operand its `+`, `-` and `*` compute with is converted by
     * [conversion], the whole's own; but one that needs all 256 without a sign is given none, whatever computes with it.
     */
    private fun exact(
        expression: DatasetExpression,
        conversion: String = conversionTo(types.of(expression)),
    ): DatasetExpression = when {
        expression is DatasetExpression.Binary && grows(expression) ->
            expression.copy(left = exact(expression.left, conversion), right = exact(expression.right, conversion))
        expression is DatasetExpression.Unary && grows(expression) ->
            expression.copy(operand = exact(expression.operand, conversion))
        expression is DatasetExpression.Ref && isWidest(expression) -> expression
        conversionTo(types.of(expression)) == UNSIGNED -> callOf(UNSIGNED, digits(widened(expression)))
        else -> callOf(conversion, digits(widened(expression)))
    }

    /** The conversion to 256 bits that keeps every value of [type]: an `Int256` holds half of those without a sign. */
    private fun conversionTo(type: ExprType): String =
        if (type is ExprType.Whole && !type.signed && type.bits >= ExprType.WIDEST_BITS) UNSIGNED else EXACT

    /** Whether [expression] is a `+`, `-` or `*` of integers alone: the days between two dates are none of them. */
    private fun grows(expression: DatasetExpression): Boolean = when (expression) {
        is DatasetExpression.Unary -> expression.operator == "-" && types.isWhole(expression.operand)
        is DatasetExpression.Binary ->
            expression.operator in GROWING && types.isWhole(expression.left) && types.isWhole(expression.right)
        else -> false
    }

    /** Whether [ref], a column or a rollup's total, has 256 bits to ClickHouse. */
    private fun isWidest(ref: DatasetExpression.Ref): Boolean = made.of(ref)?.bits == ExprType.WIDEST_BITS

    /**
     * [operand] of [operator] with [other] on its other side. Beside an integer of more than 64 bits a decimal has 256:
     * ClickHouse computes the two in the bits of the decimal and cuts the integer to them without an error, so 2.5
     * times 2^64 - 2 would be -5.
     */
    private fun beside(operand: DatasetExpression, other: DatasetExpression, operator: String): DatasetExpression {
        if (types.staysDouble(operand, other)) return operand
        val type = types.taken(operand)
        return when {
            type is ExprType.Decimal && types.isWide(other) && !types.staysDouble(other, operand) ->
                decimal(operand, type.scale)
            types.isWide(operand) -> wideBeside(operand, types.taken(other), operator)
            else -> widened(operand)
        }
    }

    /**
     * [operand], an integer of more than 64 bits, beside a value of [other]. ClickHouse adds, subtracts and multiplies
     * none with a double or a time (`Code: 43`): beside a double it computes as one, beside a time in 64 bits.
     */
    private fun wideBeside(operand: DatasetExpression, other: ExprType, operator: String): DatasetExpression =
        when (other) {
            is ExprType.Temporal -> native(operand)
            ExprType.Float -> if (operator in FLOATING) widened(operand) else double(operand)
            ExprType.Dynamic, ExprType.Other -> if (operator in GROWING) asWritten(operand) else widened(operand)
            else -> if (operator == "/") widened(operand) else integer(operand, other)
        }

    /**
     * [expression], an integer beside a value whose type only its row tells (`Dynamic`), in the types its columns have:
     * the row may hold a double, which ClickHouse adds to no integer of 256 bits, and a total cut to 64 would be
     * another number. What it is chosen by is as wide as it needs all the same, and so is a quotient of decimals.
     */
    private fun asWritten(expression: DatasetExpression): DatasetExpression = when {
        !types.isWide(expression) -> widened(expression)
        expression is DatasetExpression.Unary -> expression.copy(operand = asWritten(expression.operand))
        expression is DatasetExpression.Binary ->
            expression.copy(left = asWritten(expression.left), right = asWritten(expression.right))
        expression is DatasetExpression.Call && !dividesDecimals(expression) -> expression.copy(
            arguments = expression.arguments.map {
                if (isCondition(expression, it)) condition(it) else asWritten(it)
            },
        )
        else -> widened(expression)
    }

    private fun dividesDecimals(call: DatasetExpression.Call): Boolean =
        call.function == ExprTypes.INT_DIV && !call.arguments.all(types::isWhole)

    /** Whether [argument] is what the `if` or `multiIf` [call] chooses by. */
    private fun isCondition(call: DatasetExpression.Call, argument: DatasetExpression): Boolean =
        call.function in CONDITIONAL && call.choices.none { it === argument }

    /**
     * [call] with branches of types ClickHouse has a common one of when it chooses among them (`Code: 386`): beside a
     * double an integer of more than 64 bits is one too, and beside decimals a decimal of the most fraction digits
     * among them. `greatest` and `least` compare it with what a row holds, so beside a `Dynamic` it is [asWritten].
     */
    private fun alike(call: DatasetExpression.Call): DatasetExpression {
        val given = types.given(call)
        val common = ExprTypes.common(given.map(types::taken))
        // Each argument is made once: choices nest, and making them twice a level would take exponential time.
        val values = call.arguments.map { argument ->
            when {
                isCondition(call, argument) -> condition(argument)
                given.none { it === argument } || !types.isWide(argument) -> widened(argument)
                common == ExprType.Dynamic && call.function in COMPARING -> asWritten(argument)
                else -> chosen(argument, common)
            }
        }
        return call.copy(arguments = if (common is ExprType.Whole) ofOneSign(call.arguments, values, given) else values)
    }

    /**
     * [values], made of [arguments], where ClickHouse has one type for those [given]: it has none of an `Int256` and a
     * `UInt256`. All have a sign where one has it as written, and none otherwise. One that is a `UInt256` as written
     * stays one: ClickHouse refuses it beside a sign, where a conversion would silently make it negative.
     */
    private fun ofOneSign(
        arguments: List<DatasetExpression>,
        values: List<DatasetExpression>,
        given: List<DatasetExpression>,
    ): List<DatasetExpression> {
        val held = arguments.zip(values) { own, value -> if (given.any { it === own }) made.of(value) else null }
        val signed = given.any { written.of(it)?.signed == true }
        if (!signed && WIDEST_UNSIGNED !in held) return values
        return values.mapIndexed { index, value ->
            val own = arguments[index]
            when {
                signed && held[index] == WIDEST_UNSIGNED && written.of(own) != WIDEST_UNSIGNED -> callOf(EXACT, value)
                !signed && held[index]?.signed == true -> unsigned(own, value)
                else -> value
            }
        }
    }

    /** [branch], an integer of more than 64 bits, as one of a choice among values of the type [common]. */
    private fun chosen(branch: DatasetExpression, common: ExprType): DatasetExpression = when (common) {
        is ExprType.Decimal -> decimal(branch, common.scale)
        is ExprType.Whole -> integer(branch)
        ExprType.Float -> double(branch)
        else -> widened(branch)
    }

    /**
     * [expression] where no integer of more than 64 bits is taken: [widened] first, as what it computes on the way may
     * need more bits than its result, and then in 64 bits when its result may need more all the same.
     */
    private fun native(expression: DatasetExpression): DatasetExpression =
        widened(expression).let { if (types.isWide(expression)) callOf(NATIVE, it) else it }

    /** [expression], an integer, as a double; ClickHouse reads a literal past 64 bits as one already. */
    private fun double(expression: DatasetExpression): DatasetExpression =
        if (expression is DatasetExpression.Literal) expression else callOf(DOUBLE, widened(expression))

    /** [expression], a decimal or an integer, as a decimal of 256 bits and [scale] fraction digits, if there is one. */
    private fun decimal(expression: DatasetExpression, scale: Int): DatasetExpression =
        widened(expression).let { if (scale in 0..MOST_DIGITS) callOf(DECIMAL, digits(it), number(scale)) else it }

    /**
     * [expression] where its value is taken as an integer, which a literal past 64 bits is only as converted. Beside an
     * [other] that needs all 256 bits without a sign, one that has none as written is computed without one too:
     * ClickHouse takes both as an `Int256` where either is.
     */
    private fun integer(expression: DatasetExpression, other: ExprType = ExprType.Null): DatasetExpression {
        val own = types.of(expression)
        val conversion = conversionTo(ExprTypes.common(listOf(own, other)))
        val unsigned = conversion == UNSIGNED && conversionTo(own) == EXACT
        val literal = expression is DatasetExpression.Literal && types.isWide(expression)
        return if (unsigned || literal) exact(expression, conversion) else widened(expression)
    }

    /** What a conversion takes for [expression]: of a literal past 64 bits, which would be a double, its text. */
    private fun digits(expression: DatasetExpression): DatasetExpression =
        if (expression is DatasetExpression.Literal && types.isWide(expression)) {
            expression.copy(kind = DatasetExpression.Literal.Kind.STRING)
        } else {
            expression
        }

    private fun number(value: Int): DatasetExpression =
        DatasetExpression.Literal(DatasetExpression.Literal.Kind.NUMBER, value.toString())

    private fun callOf(function: String, vararg arguments: DatasetExpression): DatasetExpression =
        DatasetExpression.Call(function, arguments.toList())

    private companion object {
        const val NATIVE = "toInt64"
        const val EXACT = "toInt256"
        const val UNSIGNED = "toUInt256"
        const val DOUBLE = "toFloat64"
        const val DECIMAL = "toDecimal256"

        /** The integer that has no common type with an `Int256`, which holds only half of its values. */
        val WIDEST_UNSIGNED = ExprType.Whole(ExprType.WIDEST_BITS, signed = false)

        /** The function: a definition's `!=` holds for a null. */
        const val NOT_EQUALS = "notEquals"

        /** The most digits a decimal has, and so the most fraction digits. */
        const val MOST_DIGITS = 76

        /** The operators whose result may need more bits than their operands have. */
        val GROWING = setOf("+", "-", "*")

        /** The operators that take an integer of any width beside a double. */
        val FLOATING = setOf("/", "%")

        val LOGIC = setOf("AND", "OR")

        /** The functions that choose by conditions. */
        val CONDITIONAL = setOf("if", "multiIf")

        /** The functions that choose by comparing what they are given. */
        val COMPARING = setOf("greatest", "least")

        /**
         * The functions that take no integer of more than 64 bits: a time, a number of days, a place in a text. None of
         * these means anything past 64 bits, so their integers are computed in 64.
         */
        val NATIVE_ARGUMENTS = setOf(
            "toDate", "toDateTime", "toDateTime64", "addDays", "addMonths", "addHours",
            "substring", "leftPad", "rightPad", "position",
        )
    }
}
