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
import me.ahoo.wow.query.resolve.DateOperands
import me.ahoo.wow.query.schema.Temporal
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

/*
 * The identity and the order of JSON values wherever the core compares them itself (the in-memory reference backend,
 * the residual windows and Top-N): a number by its exact value, whatever its JSON width (an int, a long, a big
 * integer, a double or a decimal); a string by its code points ([compareCodePoints]), as every store orders text,
 * unless its field reads it as a date ([Temporal.Date]), when it is its instant; a boolean false before true. Each comparison takes the field's [Temporal], or the alias's
 * that carries a field's value ([outputReadings][me.ahoo.wow.query.aggregation.outputReadings]): no string is read as
 * a date unless its field says so.
 */

/** This number's exact value. */
internal fun JsonNode.decimal(): BigDecimal = if (isIntegralNumber) BigDecimal(bigIntegerValue()) else decimalValue()

/**
 * This number's nearest double: an infinity of its sign when it is beyond a double's range, where [JsonNode.doubleValue]
 * throws instead. A caller that computes with it refuses or leaves out what is not finite.
 */
internal fun JsonNode.nearestDouble(): Double = when {
    isBigDecimal -> decimalValue().toDouble()
    isBigInteger -> bigIntegerValue().toDouble()
    else -> doubleValue()
}

/** This number as the double a computed value reads it as; `null` when it is beyond a double's range or non-finite. */
internal fun JsonNode.computedOrNull(): Double? =
    if (isNumber) nearestDouble().takeIf(Double::isFinite) else null

/**
 * The exact sum of [values], all finite, whatever their order: its nearest double is an infinity only when the sum
 * itself is beyond a double's range, never for a step on the way to it.
 */
internal fun exactSum(values: List<Double>): BigDecimal =
    values.fold(BigDecimal.ZERO) { acc, value -> acc.add(BigDecimal(value)) }

/**
 * The mean of [count] values whose exact sum this is ([exactSum]): the double nearest the exact quotient, the even one
 * of two as near. It is rounded once: a quotient cut to some digits first may cross the middle of two doubles, so that
 * one only finds the two the mean lies between.
 */
internal fun BigDecimal.meanOf(count: Int): Double {
    val magnitude = abs()
    val divisor = BigDecimal.valueOf(count.toLong())
    val near = magnitude.divide(divisor, MathContext.DECIMAL128).toDouble().coerceAtMost(Double.MAX_VALUE)
    val lower = if (magnitude < BigDecimal(near).multiply(divisor)) Math.nextDown(near) else near
    // Above the greatest double it is where a double's range ends: from there on the nearest is an infinity.
    val middle = BigDecimal(lower).add(BigDecimal(Math.ulp(lower)).divide(BigDecimal.valueOf(2)))
    val order = magnitude.compareTo(middle.multiply(divisor))
    val isLower = order < 0 || (order == 0 && (lower.toRawBits() and 1L) == 0L)
    val nearest = if (isLower) lower else Math.nextUp(lower)
    return if (signum() < 0 && nearest > 0.0) -nearest else nearest
}

/** The order of two values of one kind (numbers, strings, booleans), or `null` when they do not compare. */
internal fun compareScalars(left: JsonNode, right: JsonNode): Int? = when {
    left.isNumber && right.isNumber -> left.decimal().compareTo(right.decimal())
    left.isString && right.isString -> compareCodePoints(left.stringValue(), right.stringValue())
    left.isBoolean && right.isBoolean -> left.booleanValue().compareTo(right.booleanValue())
    else -> null
}

/**
 * A total order over values read as [temporal] says ([orderKey]), following MongoDB's BSON type order for values a
 * sort can reach (#9038): a missing value and `null` first, then numbers, strings, objects (in field order, by key
 * code points then value), arrays (element by element), booleans, and anything else by its JSON text; values of
 * different kinds by kind, so a mixed set never fails.
 */
internal fun orderOf(left: JsonNode?, right: JsonNode?, temporal: Temporal?): Int {
    if (temporal != null) return orderOf(left?.orderKey(temporal), right?.orderKey(temporal), null)
    val leftRank = left.kindRank()
    val rightRank = right.kindRank()
    if (leftRank != rightRank) return leftRank.compareTo(rightRank)
    return when (leftRank) {
        RANK_NULL -> 0
        RANK_OBJECT -> compareObjects(left!!, right!!)
        RANK_ARRAY -> compareArrays(left!!, right!!)
        else -> compareScalars(left!!, right!!) ?: compareCodePoints(left.toString(), right.toString())
    }
}

/**
 * The directed sort comparison of [left] and [right] under [ascending] and [temporal], as MongoDB's `$sort` and list
 * sort order a field (#9038): a non-empty array sorts by its least element ascending and its greatest element
 * descending ([sortElement]); every other value orders by [orderOf].
 */
internal fun sortOrderOf(left: JsonNode?, right: JsonNode?, ascending: Boolean, temporal: Temporal?): Int {
    val comparison = orderOf(left.sortElement(ascending, temporal), right.sortElement(ascending, temporal), temporal)
    return if (ascending) comparison else -comparison
}

/**
 * The element a top-level sort compares this value by: for a non-empty array, its least element when [ascending] and
 * its greatest otherwise (under [orderOf]); for an empty array, `null`; for any other value, itself.
 */
internal fun JsonNode?.sortElement(ascending: Boolean, temporal: Temporal?): JsonNode? {
    if (this == null || !isArray) return this
    if (isEmpty) return null
    var best = get(0)
    for (index in 1 until size()) {
        val next = get(index)
        val order = orderOf(next, best, temporal)
        if (if (ascending) order < 0 else order > 0) best = next
    }
    return best
}

private fun compareObjects(left: JsonNode, right: JsonNode): Int {
    val leftEntries = left.properties().iterator()
    val rightEntries = right.properties().iterator()
    while (leftEntries.hasNext() && rightEntries.hasNext()) {
        val leftEntry = leftEntries.next()
        val rightEntry = rightEntries.next()
        val keyOrder = compareCodePoints(leftEntry.key, rightEntry.key)
        if (keyOrder != 0) return keyOrder
        val valueOrder = orderOf(leftEntry.value, rightEntry.value, null)
        if (valueOrder != 0) return valueOrder
    }
    return leftEntries.hasNext().compareTo(rightEntries.hasNext())
}

private fun compareArrays(left: JsonNode, right: JsonNode): Int {
    val shorter = minOf(left.size(), right.size())
    for (index in 0 until shorter) {
        val elementOrder = orderOf(left[index], right[index], null)
        if (elementOrder != 0) return elementOrder
    }
    return left.size().compareTo(right.size())
}

/**
 * [left] against [right] by code point, the order in which every store compares text: PostgreSQL by `COLLATE "C"`,
 * MongoDB, Elasticsearch's keywords and ClickHouse by the bytes of their UTF-8, which order as the code points do.
 * [String.compareTo] orders by UTF-16 code unit instead, which parts from it where a character above U+FFFF (an emoji,
 * a CJK extension ideograph), stored as two surrogates (the code units 0xD800 to 0xDFFF), meets one of U+E000 to
 * U+FFFF (the fullwidth forms, the compatibility ideographs, private use): `Ａ` (U+FF21) is before `😀` (U+1F600) here.
 *
 * One pass over the code units, as [String.compareTo] makes, with no allocation: at the first unit that differs, a
 * surrogate is moved past U+E000 to U+FFFF ([codePointRank]), so the two compare as their code points would. A negative
 * number, zero or a positive one, as a comparator answers.
 */
@InternalWowApi
fun compareCodePoints(left: String, right: String): Int {
    val shorter = minOf(left.length, right.length)
    for (index in 0 until shorter) {
        val leftUnit = left[index]
        val rightUnit = right[index]
        if (leftUnit != rightUnit) {
            return codePointRank(leftUnit) - codePointRank(rightUnit)
        }
    }
    return left.length - right.length
}

/**
 * [unit]'s rank in code point order: a unit below the surrogates is its own code point, one of U+E000 to U+FFFF moves down below
 * the surrogates, and a surrogate moves up above U+FFFF, as the code point it is half of is. Within each group the order
 * is kept, so two units of one group compare as before.
 */
private fun codePointRank(unit: Char): Int = when {
    unit >= BMP_UPPER_START -> unit.code - SURROGATES
    unit >= Char.MIN_SURROGATE -> unit.code + BMP_UPPER_SIZE
    else -> unit.code
}

/** The first code unit above the surrogates, U+E000. */
private const val BMP_UPPER_START: Char = '\uE000'

/** The number of surrogate code units, 0xD800 to 0xDFFF. */
private const val SURROGATES: Int = Char.MAX_SURROGATE.code - Char.MIN_SURROGATE.code + 1

/** The number of code units from U+E000 to U+FFFF. */
private const val BMP_UPPER_SIZE: Int = Char.MAX_VALUE.code - BMP_UPPER_START.code + 1

/**
 * A key equal for values equal by value, read as [temporal] says ([orderKey]), to group, partition or deduplicate
 * them: a number's exact value without trailing zeros (`1`, `1L` and `1.0` are one key), a date its instant
 * (`…T00:00:00Z` and `…T01:00:00+01:00` are one key), any other value itself.
 */
internal fun JsonNode?.valueKey(temporal: Temporal?): Any? {
    val value = this?.orderKey(temporal)
    return if (value != null && value.isNumber) value.decimal().stripTrailingZeros() else value
}

/**
 * What a value compares by: a date string ([Temporal.Date]) by its instant, as an exact number of seconds, so
 * `…T00:00:00Z`, `…T00:00:00.001Z` and `…T01:00:00+01:00` compare by time and not by text; any other value itself. A
 * string that is not a date stays a string, after every date.
 */
internal fun JsonNode.orderKey(temporal: Temporal?): JsonNode {
    if (temporal != Temporal.Date || !isString) return this
    val instant = parseInstant(stringValue()) ?: return this
    return JsonNodeFactory.instance.numberNode(
        BigDecimal.valueOf(instant.epochSecond).add(BigDecimal.valueOf(instant.nano.toLong(), NANO_SCALE)),
    )
}

/**
 * An ISO-8601 instant, offset date-time, local date-time (at UTC) or date (its start, at UTC): how the core reads a
 * date string ([Temporal.Date]), and how a backend that sends a date operand as its instant reads it, so the two never
 * read one text as different instants. It reads every form admission does ([DateOperands.instantOf]), lower-case `t`
 * and `z` among them. An epoch number is read by its field's unit instead ([me.ahoo.wow.query.schema.Temporal.Epoch]).
 */
@InternalWowApi
fun parseInstant(text: String): Instant? = DateOperands.instantOf(text) ?: try {
    // Only an instant reads a leap second.
    if (text.endsWith('Z', ignoreCase = true)) {
        Instant.parse(text)
    } else {
        LocalDateTime.parse(text.uppercase()).toInstant(ZoneOffset.UTC)
    }
} catch (_: DateTimeParseException) {
    null
}

private const val NANO_SCALE = 9

private const val RANK_NULL = 0
private const val RANK_NUMBER = 1
private const val RANK_STRING = 2
private const val RANK_OBJECT = 3
private const val RANK_ARRAY = 4
private const val RANK_BOOLEAN = 5
private const val RANK_OTHER = 6

private fun JsonNode?.kindRank(): Int = when {
    this == null || isNull -> RANK_NULL
    isNumber -> RANK_NUMBER
    isString -> RANK_STRING
    isObject -> RANK_OBJECT
    isArray -> RANK_ARRAY
    isBoolean -> RANK_BOOLEAN
    else -> RANK_OTHER
}
