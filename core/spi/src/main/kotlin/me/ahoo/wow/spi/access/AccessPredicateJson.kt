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

package me.ahoo.wow.spi.access

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Wire JSON codec for [AccessPredicate] shared between internal partial-evaluation endpoints
 * (`POST /wow/internal/access/resolve`) and their internal clients.
 *
 * Serialization writes enum values as their Jackson wire strings and preserves `Int`/`Long`/`Boolean`/`String` scalar
 * types via `valueType`. Deserialization enforces a maximum nesting depth and fails closed with
 * [IllegalArgumentException] on any malformed, unknown, or type-mismatched input.
 */
@InternalWowApi
object AccessPredicateJson {
    private const val MAX_DEPTH = 64

    /** Serializes [predicate] into a JSON [ObjectNode]. */
    fun toJsonNode(predicate: AccessPredicate): ObjectNode = encodePredicate(predicate)

    /** Parses [node] into an [AccessPredicate], failing closed with [IllegalArgumentException] on invalid input. */
    fun fromJsonNode(node: JsonNode): AccessPredicate = decodePredicate(node, depth = 0)

    private fun encodePredicate(predicate: AccessPredicate): ObjectNode {
        val obj = WowJson.mapper.createObjectNode()
        when (predicate) {
            AccessPredicate.Allowed -> obj.put("type", "allowed")
            AccessPredicate.Denied -> obj.put("type", "denied")
            AccessPredicate.Unknown -> obj.put("type", "unknown")
            is AccessPredicate.Not -> {
                obj.put("type", "not")
                obj.set("predicate", encodePredicate(predicate.predicate))
            }
            is AccessPredicate.AllOf -> {
                obj.put("type", "all-of")
                val array = obj.putArray("predicates")
                predicate.predicates.forEach { array.add(encodePredicate(it)) }
            }
            is AccessPredicate.AnyOf -> {
                obj.put("type", "any-of")
                val array = obj.putArray("predicates")
                predicate.predicates.forEach { array.add(encodePredicate(it)) }
            }
            is AccessPredicate.Comparison -> {
                obj.put("type", "comparison")
                obj.put("attribute", predicate.attribute.name)
                obj.put("valueType", valueTypeWireName(predicate.attribute.type))
                obj.put("operator", operatorWireName(predicate.operator))
                if (predicate.operator.compares) {
                    val values = obj.putArray("values")
                    predicate.values.forEach { values.addScalar(it) }
                }
            }
        }
        return obj
    }

    private fun decodePredicate(node: JsonNode, depth: Int): AccessPredicate {
        require(depth <= MAX_DEPTH) { "AccessPredicate nesting depth exceeds maximum of $MAX_DEPTH." }
        require(node.isObject) { "AccessPredicate must be a JSON object, not ${node.nodeType}." }
        return when (val type = node.requireText("type")) {
            "allowed" -> AccessPredicate.Allowed
            "denied" -> AccessPredicate.Denied
            "unknown" -> AccessPredicate.Unknown
            "not" -> AccessPredicate.Not(decodePredicate(node.requireChild("predicate"), depth + 1))
            "all-of" -> AccessPredicate.AllOf(decodePredicates(node.requireChild("predicates"), depth + 1))
            "any-of" -> AccessPredicate.AnyOf(decodePredicates(node.requireChild("predicates"), depth + 1))
            "comparison" -> decodeComparison(node)
            else -> throw IllegalArgumentException("Unknown AccessPredicate type: $type.")
        }
    }

    private fun decodePredicates(node: JsonNode, depth: Int): List<AccessPredicate> {
        require(node.isArray) { "AccessPredicate predicates must be a JSON array, not ${node.nodeType}." }
        return buildList(node.size()) {
            for (child in node) {
                add(decodePredicate(child, depth))
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun decodeComparison(node: JsonNode): AccessPredicate.Comparison {
        val name = node.requireText("attribute")
        require(name.isNotBlank()) { "AccessPredicate comparison attribute is blank." }
        val valueType = node.requireText("valueType")
        val operator = parseOperator(node.requireText("operator"))
        val attribute: AccessAttribute<*, *> = when (name) {
            AccessAttribute.OWNER.name -> {
                require(
                    valueType == "string"
                ) { "Built-in attribute owner requires valueType 'string', got $valueType." }
                AccessAttribute.OWNER
            }
            AccessAttribute.SPACE.name -> {
                require(
                    valueType == "string"
                ) { "Built-in attribute space requires valueType 'string', got $valueType." }
                AccessAttribute.SPACE
            }
            else -> {
                val clazz = parseValueClass(valueType) as Class<Any>
                if (operator.multiple) {
                    AccessAttribute.multiple<Any, Any>(name, clazz)
                } else {
                    AccessAttribute.single<Any, Any>(name, clazz)
                }
            }
        }
        val valuesNode = node.get("values")
        val values: List<Any> = if (!operator.compares) {
            require(valuesNode == null || valuesNode.isNull || valuesNode.isMissingNode) {
                "$operator of $name takes no values."
            }
            emptyList()
        } else {
            require(valuesNode != null && valuesNode.isArray) {
                "$operator of $name requires a JSON array of values."
            }
            buildList(valuesNode.size()) {
                for (item in valuesNode) {
                    add(parseScalar(item, valueType))
                }
            }
        }
        return AccessPredicate.Comparison(attribute, operator, values)
    }

    private fun ArrayNode.addScalar(value: Any) {
        when (value) {
            is String -> add(value)
            is Int -> add(value)
            is Long -> add(value)
            is Boolean -> add(value)
            is Enum<*> -> add(WowJson.mapper.valueToTree<JsonNode>(value).stringValue())
            else -> throw IllegalArgumentException("Unsupported AccessPredicate value: ${value.javaClass.name}.")
        }
    }

    private fun parseScalar(node: JsonNode, valueType: String): Any = when (valueType) {
        "string" -> {
            require(node.isString) { "Expected string value for STRING attribute, got ${node.nodeType}." }
            node.asString()
        }
        "int" -> {
            require(node.isIntegralNumber && node.canConvertToInt()) {
                "Expected 32-bit integer value for INT attribute, got ${node.nodeType}."
            }
            node.intValue()
        }
        "long" -> {
            require(node.isIntegralNumber && node.canConvertToLong()) {
                "Expected 64-bit integer value for LONG attribute, got ${node.nodeType}."
            }
            node.longValue()
        }
        "boolean" -> {
            require(node.isBoolean) { "Expected boolean value for BOOLEAN attribute, got ${node.nodeType}." }
            node.booleanValue()
        }
        else -> throw IllegalArgumentException("Unknown AccessPredicate valueType: $valueType.")
    }

    private fun valueTypeWireName(type: Class<*>): String = when (type) {
        Int::class.javaObjectType -> "int"
        Long::class.javaObjectType -> "long"
        Boolean::class.javaObjectType -> "boolean"
        else -> "string"
    }

    private fun parseValueClass(wire: String): Class<*> = when (wire) {
        "string" -> String::class.java
        "int" -> Int::class.javaObjectType
        "long" -> Long::class.javaObjectType
        "boolean" -> Boolean::class.javaObjectType
        else -> throw IllegalArgumentException("Unknown AccessPredicate valueType: $wire.")
    }

    private fun operatorWireName(operator: AccessOperator): String = when (operator) {
        AccessOperator.EQUAL -> "equal"
        AccessOperator.IN -> "in"
        AccessOperator.STARTS_WITH -> "starts-with"
        AccessOperator.IS_NULL -> "is-null"
        AccessOperator.CONTAINS -> "contains"
        AccessOperator.CONTAINS_ANY -> "contains-any"
        AccessOperator.IS_EMPTY -> "is-empty"
    }

    private fun parseOperator(wire: String): AccessOperator = when (wire) {
        "equal" -> AccessOperator.EQUAL
        "in" -> AccessOperator.IN
        "starts-with" -> AccessOperator.STARTS_WITH
        "is-null" -> AccessOperator.IS_NULL
        "contains" -> AccessOperator.CONTAINS
        "contains-any" -> AccessOperator.CONTAINS_ANY
        "is-empty" -> AccessOperator.IS_EMPTY
        else -> throw IllegalArgumentException("Unknown AccessOperator: $wire.")
    }

    private fun JsonNode.requireChild(field: String): JsonNode {
        val child = get(field)
        require(child != null && !child.isMissingNode && !child.isNull) {
            "Missing required field '$field'."
        }
        return child
    }

    private fun JsonNode.requireText(field: String): String {
        val child = requireChild(field)
        require(child.isString) { "Field '$field' must be a JSON string, not ${child.nodeType}." }
        return child.asString()
    }
}
