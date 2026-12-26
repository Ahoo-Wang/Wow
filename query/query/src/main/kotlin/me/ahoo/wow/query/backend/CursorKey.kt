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

package me.ahoo.wow.query.backend

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.query.resolve.MAX_OPERAND_INTEGER_DIGITS
import me.ahoo.wow.query.resolve.MAX_OPERAND_SCALE
import me.ahoo.wow.query.resolve.SystemOperands.hasUnpairedSurrogate
import me.ahoo.wow.query.resolve.withinStoredDigits
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Collections
import kotlin.math.truncate

/**
 * The expected scalar contract of one sort field in a [CursorPosition]: its declared [valueTypes] (empty when the
 * field's type is unknown), its [temporal] encoding if any, and whether a `null` position is allowed ([mayHoldNull]).
 */
@WowSpi
class CursorKey @InternalWowApi constructor(
    valueTypes: Set<QueryValueType>,
    val temporal: Temporal?,
    val mayHoldNull: Boolean,
) {
    val valueTypes: Set<QueryValueType> = Collections.unmodifiableSet(LinkedHashSet(valueTypes))

    /**
     * Whether [value], a decoded scalar from a cursor payload, fits this sort key's declared kind and nullability.
     * Strings reject unpaired UTF-16 surrogates; numbers must be finite and within stored digit limits; an empty
     * [valueTypes] set accepts any well-formed scalar.
     */
    @Suppress("CyclomaticComplexMethod")
    fun holds(value: Any?): Boolean {
        if (value == null) return mayHoldNull
        val unconstrained = valueTypes.isEmpty()
        return when (value) {
            is String -> (unconstrained || QueryValueType.STRING in valueTypes) && !value.hasUnpairedSurrogate()
            is Boolean -> unconstrained || QueryValueType.BOOLEAN in valueTypes
            is Byte, is Short, is Int, is Long ->
                unconstrained || QueryValueType.INTEGER in valueTypes || QueryValueType.DECIMAL in valueTypes
            is BigInteger -> value.toBigDecimal().withinStoredDigits() &&
                (unconstrained || QueryValueType.INTEGER in valueTypes || QueryValueType.DECIMAL in valueTypes)
            is BigDecimal -> value.withinStoredDigits() && (
                unconstrained ||
                    QueryValueType.DECIMAL in valueTypes ||
                    (QueryValueType.INTEGER in valueTypes && value.isIntegral())
                )
            is Double -> value.isFinite() && (
                unconstrained ||
                    QueryValueType.DECIMAL in valueTypes ||
                    (QueryValueType.INTEGER in valueTypes && truncate(value) == value)
                )
            is Float -> value.isFinite() && (
                unconstrained ||
                    QueryValueType.DECIMAL in valueTypes ||
                    (QueryValueType.INTEGER in valueTypes && truncate(value) == value)
                )
            else -> false
        }
    }

    /**
     * Whether [text] is an ASCII numeric literal within stored digit limits accepted for a numeric key in a JSON
     * cursor payload (such as ClickHouse's string-encoded wide integers and decimals).
     */
    internal fun acceptsNumericText(text: String): Boolean {
        if (QueryValueType.INTEGER !in valueTypes && QueryValueType.DECIMAL !in valueTypes) return false
        if (text.isEmpty() || text.length > MAX_NUMERIC_TEXT_LENGTH) return false
        if (!text.all(::isAsciiNumberChar)) return false
        val parsed = text.toBigDecimalOrNull() ?: return false
        if (!parsed.withinStoredDigits()) return false
        return QueryValueType.DECIMAL in valueTypes || parsed.isIntegral()
    }

    /**
     * Whether [text] is a readable date/date-time literal accepted in a [Temporal.Date] cursor position (ISO-8601
     * dates/instants or ClickHouse's space-separated UTC `YYYY-MM-DD HH:MM:SS[.fractional]` form).
     */
    internal fun acceptsDateText(text: String): Boolean {
        if (parseInstant(text) != null) return true
        return text.length >= CLICKHOUSE_DATETIME_MIN_LENGTH &&
            text[DATE_PART_LENGTH] == ' ' &&
            parseInstant(text.replaceFirst(' ', 'T')) != null
    }

    override fun equals(other: Any?): Boolean = other is CursorKey &&
        valueTypes == other.valueTypes &&
        temporal == other.temporal &&
        mayHoldNull == other.mayHoldNull

    override fun hashCode(): Int {
        var result = valueTypes.hashCode()
        result = 31 * result + (temporal?.hashCode() ?: 0)
        result = 31 * result + mayHoldNull.hashCode()
        return result
    }

    override fun toString(): String = "CursorKey(valueTypes=$valueTypes, temporal=$temporal, mayHoldNull=$mayHoldNull)"

    private companion object {
        const val MAX_NUMERIC_TEXT_LENGTH: Int = MAX_OPERAND_INTEGER_DIGITS + MAX_OPERAND_SCALE + 16
        const val DATE_PART_LENGTH: Int = 10
        const val CLICKHOUSE_DATETIME_MIN_LENGTH: Int = 19

        fun BigDecimal.isIntegral(): Boolean = scale() <= 0 || stripTrailingZeros().scale() <= 0

        fun isAsciiNumberChar(char: Char): Boolean =
            char in '0'..'9' || char == '-' || char == '+' || char == '.' || char == 'e' || char == 'E'
    }
}
