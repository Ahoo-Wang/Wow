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

package me.ahoo.wow.migrate

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.NumericNode
import java.math.BigDecimal

/*
 * The whole numbers of 9.x's documents (its streams, snapshots and executions), read by one rule: a store may hold any
 * of them as an integer, a double, as the old mongo shell writes every number, or a `Decimal128`, and it is the number
 * it is when that is whole and in range (#9004, #10300). A number the tool needs that is none of these fails, by its
 * name: it is never rounded, wrapped or taken for missing. Only [wholeOrNull] answers null for one, of a field nothing
 * depends on.
 */

/** The whole number at [field], a dotted path, in this document, which [subject] names in a failure. */
internal fun JsonNode.requiredInt(field: String, subject: String): Int {
    val value = requiredField(field, subject)
    return if (value.isInt) value.intValue() else value.required(field, subject, "an Int", BigDecimal::intValueExact)
}

/** As [requiredInt], a `Long`. */
internal fun JsonNode.requiredLong(field: String, subject: String): Long {
    val value = requiredField(field, subject)
    return when {
        value.isInt || value.isLong -> value.longValue()
        else -> value.required(field, subject, "a Long", BigDecimal::longValueExact)
    }
}

/** This number as a `Long` by the same rule; null when it is no whole number. */
internal fun JsonNode.wholeOrNull(): Long? = exactly(BigDecimal::longValueExact)

/** The value at [field], a dotted path, in this document, which [subject] names when it has none there, or a null. */
internal fun JsonNode.requiredField(field: String, subject: String): JsonNode =
    field.split('.').fold<String, JsonNode?>(this) { node, name -> node?.get(name) }?.takeUnless { it.isNull }
        ?: throw MigrationException("$subject has no $field.")

private fun <T : Any> JsonNode.required(field: String, subject: String, type: String, exact: (BigDecimal) -> T): T =
    exactly(exact) ?: throw MigrationException("$subject has $field $this, not a whole number $type holds.")

private fun <T : Any> JsonNode.exactly(exact: (BigDecimal) -> T): T? = if (!isNumber || (this as NumericNode).isNaN()) {
    null
} else {
    try {
        exact(decimalValue())
    } catch (_: ArithmeticException) {
        // Not a whole number, or outside the target integer range.
        null
    }
}
