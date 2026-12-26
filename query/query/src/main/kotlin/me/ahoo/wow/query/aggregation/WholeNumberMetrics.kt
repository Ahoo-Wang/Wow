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

package me.ahoo.wow.query.aggregation

import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.operationValues
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.BigIntegerNode
import tools.jackson.databind.node.LongNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * Metric aliases whose plain-field `SUM`, `MIN`, or `MAX` aggregates a strictly whole-number (`INTEGER`) field
 * (#10814). Normalized at final emission (after residual `HAVING`, windows, and top-N) so typed `Long` / `BigInteger`
 * decoding and `Map` reads agree across every query backend without changing `HAVING` arithmetic.
 */
internal fun AdmittedQuery<AggregationQuery>.wholeNumberAliases(): Set<String> = buildSet {
    query.metrics.forEach { metric ->
        if (metric is AggregationMetric.Numeric && metric.function in WHOLE_NUMBER_FUNCTIONS) {
            val expression = metric.expression
            if (expression is AggregationExpression.Field && field(expression.field).definition.value.isWholeNumber()) {
                add(metric.alias)
            }
        }
    }
}

/**
 * Rewrites every qualifying [aliases] value in this emitted group row to a [LongNode] when whole and fitting signed
 * 64-bit, or a [BigIntegerNode] when whole and wider than 64 bits. Non-whole values and values past [MAX_WHOLE_DIGITS]
 * integer digits stay untouched so callers never receive truncated data.
 */
internal fun ObjectNode.normalizeWholeNumbers(aliases: Set<String>): ObjectNode {
    if (aliases.isEmpty()) return this
    aliases.forEach { alias ->
        val current = get(alias) ?: return@forEach
        val normalized = current.toWholeNumberNode()
        if (normalized != null) set(alias, normalized)
    }
    return this
}

private fun QueryValueSchema.isWholeNumber(): Boolean {
    val scalars = operationValues().filter { it.kind != QueryValueKind.NULL }
    return scalars.isNotEmpty() && scalars.all {
        it.kind == QueryValueKind.SCALAR && it.valueTypes == setOf(QueryValueType.INTEGER)
    }
}

private fun JsonNode.toWholeNumberNode(): JsonNode? = when {
    isNull || isMissingNode || isLong -> null
    isInt || isShort -> LongNode.valueOf(longValue())
    isBigInteger -> bigIntegerValue().takeIf { it.bitLength() < LONG_VALUE_BITS }?.let { LongNode.valueOf(it.toLong()) }
    isBigDecimal -> decimalValue().toWholeNumberNode()
    isFloatingPointNumber -> doubleValue().takeIf(Double::isFinite)?.let { BigDecimal(it).toWholeNumberNode() }
    else -> null
}

private fun BigDecimal.toWholeNumberNode(): JsonNode? {
    if (precision() - scale() > MAX_WHOLE_DIGITS) return null
    val stripped = stripTrailingZeros()
    if (stripped.scale() > 0) return null
    val integer = stripped.toBigIntegerExact()
    return if (integer.bitLength() < LONG_VALUE_BITS) {
        LongNode.valueOf(integer.toLong())
    } else {
        BigIntegerNode.valueOf(integer)
    }
}

private val WHOLE_NUMBER_FUNCTIONS: Set<AggregationFunction> = setOf(
    AggregationFunction.SUM,
    AggregationFunction.MIN,
    AggregationFunction.MAX,
)

/** Signed 64-bit values (`Long.MIN_VALUE..Long.MAX_VALUE`) have `BigInteger.bitLength() < 64`. */
private const val LONG_VALUE_BITS = 64

/** Upper bound on integer digits (matching PostgreSQL `numeric` limit) to guard against huge exponent allocation. */
private const val MAX_WHOLE_DIGITS = 131_072
