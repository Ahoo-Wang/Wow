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

import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonUndefined
import org.bson.Document
import org.bson.types.Binary
import org.bson.types.Decimal128
import org.bson.types.ObjectId
import org.bson.types.Symbol
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.util.Date
import java.util.UUID

/**
 * A 9.x MongoDB value as JSON, both ways: [toNode] reads what the driver read from a 9.x store (its streams, snapshots,
 * reserved keys and compensation executions), [bsonOf] writes back what the rollback export writes into it.
 */
internal object NineXBson {
    private val NODES: JsonNodeFactory = WowJson.mapper.nodeFactory

    /**
     * [value], a BSON value the driver read, as JSON; a `Decimal128` stays an exact decimal, its NaN and infinities
     * the doubles they are, as a BSON double's read.
     */
    fun toNode(value: Any?): JsonNode = when (value) {
        null, is BsonUndefined -> NODES.nullNode()
        is Map<*, *> -> NODES.objectNode().also { node ->
            value.forEach { (key, item) -> node.set(key.toString(), toNode(item)) }
        }

        is Collection<*> -> NODES.arrayNode().also { node -> value.forEach { node.add(toNode(it)) } }
        is String -> NODES.stringNode(value)
        is Boolean -> NODES.booleanNode(value)
        is Number -> numberNode(value)
        else -> extendedNode(value)
    }

    private fun extendedNode(value: Any): JsonNode = when (value) {
        is Char -> NODES.stringNode(value.toString())
        is Date -> NODES.numberNode(value.time)
        is ObjectId -> NODES.stringNode(value.toHexString())
        is UUID -> NODES.stringNode(value.toString())
        is Binary -> NODES.binaryNode(value.data)
        is ByteArray -> NODES.binaryNode(value)
        is Symbol -> NODES.stringNode(value.symbol)
        else -> throw MigrationException(
            "Unsupported BSON value of type ${value.javaClass.name} cannot be converted to JSON losslessly.",
        )
    }

    private fun numberNode(value: Number): JsonNode = when (value) {
        is Decimal128 -> decimalNode(value)
        is Int -> NODES.numberNode(value)
        is Long -> NODES.numberNode(value)
        else -> NODES.numberNode(value.toDouble())
    }

    /**
     * [value] as a number: NaN and the infinities as the doubles they are, a negative zero (which the driver refuses)
     * as zero at its scale, and any other as the exact decimal the driver reads, its scale kept, as 9.x read it
     * through the same driver.
     */
    private fun decimalNode(value: Decimal128): JsonNode {
        if (value.isNaN || value.isInfinite) {
            return NODES.numberNode(value.toDouble())
        }
        // `BigDecimal` has no negative zero, which `bigDecimalValue` refuses: `-0.00` reads as its text, `0.00`.
        val decimal = if (value.isNegative) BigDecimal(value.toString()) else value.bigDecimalValue()
        return NODES.numberNode(decimal)
    }

    /**
     * Field paths in [node] holding a JSON number (neither `Int` nor `Long`) that BSON `Decimal128` cannot hold
     * exactly (more than 34 significant digits, or an exponent outside Decimal128's range), paired with the reason
     * (#8160), which never names the number: it is the domain's data.
     */
    fun unrepresentableDecimals(node: JsonNode): List<Pair<String, String>> = buildList {
        values(node, "") { path, value ->
            if (value.isNumber && !value.isInt && !value.isLong) {
                try {
                    Decimal128(value.decimalValue())
                } catch (_: NumberFormatException) {
                    val wide = value.decimalValue().precision() > DECIMAL128_PRECISION
                    val digits = "more than $DECIMAL128_PRECISION significant digits"
                    add(path to if (wide) digits else "exponent outside Decimal128 range")
                }
            }
        }
    }

    /**
     * Field paths in [node] holding a text with U+0000 in it, which PostgreSQL refuses ([MigrationPlan.keepsNul]). No
     * field's name holds one: BSON ends a name with it.
     */
    fun textsHoldingNul(node: JsonNode): List<String> = buildList {
        values(node, "") { path, value -> if (value.isString && NUL in value.stringValue()) add(path) }
    }

    /**
     * Whether a text in [json], a JSON text, holds U+0000. JSON writes the character as its escape alone, so one
     * without the escape is not read.
     */
    fun holdsNul(json: String): Boolean =
        NUL_ESCAPE in json && textsHoldingNul(WowJson.mapper.readTree(json)).isNotEmpty()

    /** Hands [each] value in [node], at [path], that is neither an object nor an array, with its own path. */
    private fun values(node: JsonNode, path: String, each: (String, JsonNode) -> Unit) {
        when {
            node.isObject -> node.properties().forEach { (name, value) -> values(value, childPath(path, name), each) }
            node.isArray -> for (index in 0 until node.size()) {
                values(node.get(index), "$path[$index]", each)
            }

            else -> each(path, node)
        }
    }

    /**
     * [node] as the BSON value 9.x writes for it: a decimal as an exact `Decimal128`. A number `Decimal128` holds reads
     * back through [toNode] as the same number; V10's JSON holds a NaN or an infinity as a string. A number `Decimal128`
     * cannot hold exactly throws a named [MigrationException] (#8160).
     */
    fun bsonOf(node: JsonNode, path: String = "", context: String? = null): Any? = when {
        node.isObject -> Document().also { document ->
            node.properties().forEach { (name, value) ->
                document.append(name, bsonOf(value, childPath(path, name), context))
            }
        }

        node.isArray -> (0 until node.size()).map { index -> bsonOf(node.get(index), "$path[$index]", context) }
        node.isNull || node.isMissingNode -> null
        node.isBoolean -> node.booleanValue()
        node.isInt -> node.intValue()
        node.isLong -> node.longValue()
        node.isIntegralNumber || node.isNumber -> decimal128Of(node, path, context)
        else -> node.asString()
    }

    private fun decimal128Of(node: JsonNode, path: String, context: String?): Decimal128 = try {
        Decimal128(node.decimalValue())
    } catch (invalid: NumberFormatException) {
        val where = listOfNotNull(context, path.takeIf { it.isNotEmpty() }?.let { "field $it" })
            .joinToString(" ")
            .ifEmpty { "value" }
        throw MigrationException(
            "Cannot write $where as BSON Decimal128 (${invalid.message}): " +
                "Decimal128 holds at most 34 significant digits and exponents in [-6176, 6111].",
        ).apply { initCause(invalid) }
    }

    private fun childPath(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    /** The most significant digits a `Decimal128` holds. */
    private const val DECIMAL128_PRECISION = 34

    /** U+0000, which PostgreSQL's `text` and `jsonb` refuse and MongoDB keeps. */
    const val NUL: Char = '\u0000'
    private const val NUL_ESCAPE = "\\u0000"
}
