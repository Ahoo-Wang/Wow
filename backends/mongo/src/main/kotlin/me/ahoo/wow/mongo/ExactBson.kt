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

package me.ahoo.wow.mongo

import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDecimal128
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonNull
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.Document
import org.bson.types.Decimal128
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.exc.StreamReadException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.BigIntegerNode
import tools.jackson.databind.node.BooleanNode
import tools.jackson.databind.node.DecimalNode
import tools.jackson.databind.node.DoubleNode
import tools.jackson.databind.node.IntNode
import tools.jackson.databind.node.LongNode
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.node.StringNode
import java.math.BigDecimal

/**
 * Turns a JSON document (an event payload, a snapshot state) into a BSON document and back without losing a number:
 * `Document.parse` would store a decimal as a double.
 *
 * - A decimal is a `Decimal128`, which keeps its digits and its scale: `2.50` reads back as `2.50`. One with more
 *   than 34 significant digits, or an exponent `Decimal128` cannot hold, is refused, never rounded.
 * - An integer is an int32 or an int64 as it fits; beyond int64 it is stored as a `Decimal128` of scale 0 (refused like
 *   a decimal beyond 34 digits) and read back as a whole-number node (`BigIntegerNode`).
 * - Strings, booleans, nulls, objects and arrays are their BSON counterparts; field order is kept.
 *
 * Reading accepts what a JSON document turns into, a BSON double included (which MongoDB aggregation stages such as
 * `$avg`, `$toDouble` and `DateDiff` emit when [node] converts aggregation results).
 */
internal object ExactBson {
    private val mapper = WowJson.mapper

    /** Decimal128 holds 34 significant digits. */
    private const val DECIMAL128_DIGITS = 34
    private const val NUL = '\u0000'

    /** The JSON object [text] as a BSON document. */
    fun document(text: String): Document {
        val node = mapper.readTree(text)
        require(node is ObjectNode) { "A stored JSON document must be an object, not ${node.nodeType}." }
        return document(node)
    }

    /**
     * The JSON object [text] as a BSON document, by the rules [document] follows, read token by token: no JSON tree and
     * no [Document] in between, and a value the driver writes without looking a codec up.
     */
    fun bson(text: String): BsonDocument = mapper.createParser(text).use { parser ->
        val first = parser.nextToken()
        require(first == JsonToken.START_OBJECT) { "A stored JSON document must be an object, not $first." }
        val document = documentOf(parser)
        // As the mapper reads a tree: what follows the object is a malformed document, not a value refused.
        if (mapper.isEnabled(DeserializationFeature.FAIL_ON_TRAILING_TOKENS) && parser.nextToken() != null) {
            throw StreamReadException(parser, "A stored JSON document is one object, with nothing after it.")
        }
        document
    }

    /** The object [parser] is at the start of, through its end. */
    private fun documentOf(parser: JsonParser, path: String = ""): BsonDocument = BsonDocument().apply {
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            val name = parser.currentName()
            require(NUL !in name) { "The key ${name.replace(NUL, '?')} holds \\u0000, which a BSON key cannot." }
            parser.nextToken()
            put(name, valueOf(parser, child(path, name)))
        }
    }

    private fun valueOf(parser: JsonParser, path: String): BsonValue = when (val token = parser.currentToken()) {
        JsonToken.START_OBJECT -> documentOf(parser, path)
        JsonToken.START_ARRAY -> BsonArray().apply {
            var index = 0
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                add(valueOf(parser, element(path, index++)))
            }
        }

        JsonToken.VALUE_STRING -> BsonString(parser.string)
        JsonToken.VALUE_TRUE -> BsonBoolean.TRUE
        JsonToken.VALUE_FALSE -> BsonBoolean.FALSE
        JsonToken.VALUE_NULL -> BsonNull.VALUE
        JsonToken.VALUE_NUMBER_INT -> integerOf(parser, path)
        JsonToken.VALUE_NUMBER_FLOAT -> BsonDecimal128(decimal128(parser.decimalValue, path))
        else -> throw IllegalArgumentException("A stored JSON document holds no $token.")
    }

    /** The integer [parser] is at: an int32 or an int64 as it fits, beyond int64 a Decimal128 of scale 0. */
    private fun integerOf(parser: JsonParser, path: String): BsonValue = when (parser.numberType) {
        JsonParser.NumberType.INT -> BsonInt32(parser.intValue)
        JsonParser.NumberType.LONG -> BsonInt64(parser.longValue)
        else -> BsonDecimal128(decimal128(BigDecimal(parser.bigIntegerValue), path))
    }

    /** The BSON [document] as JSON text, its decimals as written. */
    fun json(document: Document): String = mapper.writeValueAsString(node(document))

    private fun document(node: ObjectNode, path: String = ""): Document = Document().apply {
        for ((name, value) in node.properties()) {
            // A BSON key is a C string: refused here, as a value, not by the driver as it writes.
            require(NUL !in name) { "The key ${name.replace(NUL, '?')} holds \\u0000, which a BSON key cannot." }
            put(name, value(value, child(path, name)))
        }
    }

    private fun value(node: JsonNode, path: String): Any? = when {
        node is ObjectNode -> document(node, path)
        node is ArrayNode -> ArrayList<Any?>(node.size()).apply {
            // ArrayNode has a map member of its own, so iterate rather than map.
            for ((index, item) in node.withIndex()) {
                add(value(item, element(path, index)))
            }
        }

        node.isString -> node.stringValue()
        node.isBoolean -> node.booleanValue()
        node.isNull -> null
        node.isInt -> node.intValue()
        node.isLong -> node.longValue()
        node.isBigInteger -> decimal128(BigDecimal(node.bigIntegerValue()), path)
        // What Wow's mapper reads besides the nodes above is a decimal.
        else -> decimal128(node.decimalValue(), path)
    }

    private fun child(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    private fun element(path: String, index: Int): String = "$path[$index]"

    /**
     * [value] at [path] as a Decimal128 of the same digits and scale; refused when it has no such Decimal128, naming
     * [path] and never [value].
     */
    fun decimal128(value: BigDecimal, path: String = ""): Decimal128 {
        val subject = if (path.isEmpty()) "A number" else "Field '$path'"
        require(value.precision() <= DECIMAL128_DIGITS) {
            "$subject has ${value.precision()} significant digits; MongoDB stores at most $DECIMAL128_DIGITS exactly."
        }
        val decimal = try {
            Decimal128(value)
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("$subject is beyond what MongoDB stores exactly.", e)
        }
        // Decimal128 clamps an exponent out of its range by padding or dropping zeros, which would change the scale.
        require(decimal.bigDecimalValue() == value) { "$subject is beyond what MongoDB stores exactly." }
        return decimal
    }

    /** A stored BSON [value] as JSON: a document as an object, a list as an array, a decimal as written. */
    fun node(value: Any?): JsonNode = when (value) {
        null -> NullNode.instance
        is Document -> mapper.createObjectNode().apply {
            for ((name, field) in value) {
                set(name, node(field))
            }
        }

        is List<*> -> mapper.createArrayNode().apply {
            value.forEach { add(node(it)) }
        }

        is String -> StringNode.valueOf(value)
        is Boolean -> BooleanNode.valueOf(value)
        else -> number(value)
    }

    private fun number(value: Any): JsonNode = when (value) {
        is Int -> IntNode.valueOf(value)
        is Long -> LongNode.valueOf(value)
        is Double -> DoubleNode.valueOf(value)
        // A NaN or an infinity has no JSON number; an aggregation computes them only from values that are not JSON.
        is Decimal128 -> decimalNode(value)
        else -> throw IllegalStateException("A stored ${value.javaClass.name} is not JSON.")
    }

    private fun decimalNode(value: Decimal128): JsonNode {
        if (value.isNaN || value.isInfinite) {
            return NullNode.instance
        }
        // `BigDecimal` has no negative zero, which `bigDecimalValue` refuses: `-0.00` reads as its text, `0.00`.
        val decimal = if (value.isNegative) BigDecimal(value.toString()) else value.bigDecimalValue()
        // The inverse of [integerOf]: within 64 bits it stores an int32/int64, so a Decimal128 there stays a decimal.
        val whole = decimal.takeIf { it.scale() == 0 }?.unscaledValue()
        return if (whole != null && whole.bitLength() >= Long.SIZE_BITS) {
            BigIntegerNode.valueOf(whole)
        } else {
            DecimalNode.valueOf(decimal)
        }
    }
}
