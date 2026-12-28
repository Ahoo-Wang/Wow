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

package me.ahoo.wow.query.policy

import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.AccessValue
import me.ahoo.wow.api.access.AccessValueType
import me.ahoo.wow.api.access.canonicalAccessRuleJson
import me.ahoo.wow.api.access.sha256Hex
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Deterministic canonical JSON codec and SHA-256 digest helpers for declarative [AccessRule] IR.
 *
 * Canonical serialization emits compact JSON with fixed alphabetical object keys so identical rules always hash to
 * the exact same [digest] across nodes, JVM versions and key orderings. Deserialization fails closed with
 * [IllegalArgumentException] on any malformed, unknown, over-nested or type-mismatched input.
 */
@WowSpi
object AccessRuleJson {
    private const val MAX_DEPTH = 64

    /**
     * Tree-only reader backed by `SafeNumberJsonFactory` (via [WowJson.peerReaderBuilder]) so an overflowing float
     * exponent on Jackson 3.2 throws a [JacksonException] instead of leaking a raw [NumberFormatException] (#11556).
     * Never used for typed databind decoding: [fromJsonNode] validates every node strictly.
     */
    private val treeMapper: JsonMapper = WowJson.peerReaderBuilder().build()

    /** Canonical compact JSON of [rule], with fixed alphabetical keys for deterministic hashing. */
    @JvmStatic
    fun toCanonicalJson(rule: AccessRule): String = canonicalAccessRuleJson(rule)

    /** Parses [json] into an [AccessRule], failing closed with [IllegalArgumentException] on invalid input. */
    @JvmStatic
    fun fromJson(json: String): AccessRule {
        require(json.isNotBlank()) { "AccessRule JSON is blank." }
        val node = try {
            treeMapper.readTree(json)
        } catch (ex: JacksonException) {
            throw IllegalArgumentException("Invalid AccessRule JSON (${parseFailureReason(ex)}).")
        }
        return fromJsonNode(node)
    }

    /** Parses [node] into an [AccessRule], failing closed with [IllegalArgumentException] on invalid input. */
    @JvmStatic
    fun fromJsonNode(node: JsonNode): AccessRule = parseRule(node, depth = 0)

    /** Deterministic lowercase SHA-256 hex digest of [rule]'s canonical JSON. */
    @JvmStatic
    fun digest(rule: AccessRule): String = sha256Hex(toCanonicalJson(rule))

    private fun parseRule(node: JsonNode, depth: Int): AccessRule {
        require(depth <= MAX_DEPTH) { "AccessRule nesting depth exceeds maximum of $MAX_DEPTH." }
        require(node.isObject) { "AccessRule must be a JSON object, not ${node.nodeType}." }
        return when (val type = node.requireText("type")) {
            "allow" -> AccessRule.Allow
            "deny" -> AccessRule.Deny
            "owner-and-space" -> AccessRule.OwnerAndSpace
            "has-role" -> AccessRule.HasRole(node.requireText("role"))
            "not" -> AccessRule.Not(parseRule(node.requireChild("rule"), depth + 1))
            "all-of" -> AccessRule.AllOf(parseRules(node.requireChild("rules"), depth + 1))
            "any-of" -> AccessRule.AnyOf(parseRules(node.requireChild("rules"), depth + 1))
            "comparison" -> parseComparison(node)
            else -> throw IllegalArgumentException("Unknown AccessRule type: $type.")
        }
    }

    private fun parseRules(node: JsonNode, depth: Int): List<AccessRule> {
        require(node.isArray) { "AccessRule rules must be a JSON array, not ${node.nodeType}." }
        return buildList(node.size()) {
            for (child in node) {
                add(parseRule(child, depth))
            }
        }
    }

    private fun parseComparison(node: JsonNode): AccessRule.Comparison {
        val attribute = node.requireText("attribute")
        val valueType = parseValueType(node.requireText("valueType"))
        val operator = parseOperator(node.requireText("operator"))
        val valueNode = node.get("value")
        val value = if (valueNode == null || valueNode.isNull || valueNode.isMissingNode) {
            null
        } else {
            parseValue(valueNode, valueType)
        }
        return AccessRule.Comparison(attribute, valueType, operator, value)
    }

    private fun parseValue(node: JsonNode, valueType: AccessValueType): AccessValue {
        require(node.isObject) { "AccessValue must be a JSON object, not ${node.nodeType}." }
        return when (val type = node.requireText("type")) {
            "caller-subject" -> AccessValue.CallerSubject
            "caller-tenant" -> AccessValue.CallerTenant
            "caller-owner" -> AccessValue.CallerOwner
            "caller-space" -> AccessValue.CallerSpace
            "caller-app" -> AccessValue.CallerApp
            "caller-claim" -> AccessValue.CallerClaim(node.requireText("name"))
            "caller-claims" -> AccessValue.CallerClaims(node.requireText("name"))
            "literal" -> AccessValue.Literal(parseScalar(node.requireChild("value"), valueType))
            "literals" -> {
                val array = node.requireChild("values")
                require(array.isArray) { "AccessValue literals values must be a JSON array, not ${array.nodeType}." }
                AccessValue.Literals(
                    buildList(array.size()) {
                        for (item in array) {
                            add(parseScalar(item, valueType))
                        }
                    },
                )
            }
            else -> throw IllegalArgumentException("Unknown AccessValue type: $type.")
        }
    }

    private fun parseScalar(node: JsonNode, valueType: AccessValueType): Any = when (valueType) {
        AccessValueType.STRING -> {
            require(node.isString) { "Expected string literal for STRING attribute, got ${node.nodeType}." }
            node.asString()
        }
        AccessValueType.INT -> {
            require(node.isIntegralNumber && node.canConvertToInt()) {
                "Expected 32-bit integer literal for INT attribute, got ${node.nodeType}."
            }
            node.intValue()
        }
        AccessValueType.LONG -> {
            require(node.isIntegralNumber && node.canConvertToLong()) {
                "Expected 64-bit integer literal for LONG attribute, got ${node.nodeType}."
            }
            node.longValue()
        }
        AccessValueType.BOOLEAN -> {
            require(node.isBoolean) { "Expected boolean literal for BOOLEAN attribute, got ${node.nodeType}." }
            node.booleanValue()
        }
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

    private fun parseValueType(wire: String): AccessValueType = when (wire) {
        "string" -> AccessValueType.STRING
        "int" -> AccessValueType.INT
        "long" -> AccessValueType.LONG
        "boolean" -> AccessValueType.BOOLEAN
        else -> throw IllegalArgumentException("Unknown AccessValueType: $wire.")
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

    /**
     * Value-free parse failure diagnostic: names only the exception class and, when [failure] is a [JacksonException]
     * carrying a known token stream location, the line/column or offset — never raw parser messages or payload
     * snippets.
     */
    @InternalWowApi
    fun parseFailureReason(failure: Throwable): String {
        val name = failure.javaClass.name
        val location = (failure as? JacksonException)?.location ?: return name
        val position = when {
            location.lineNr > 0 && location.columnNr > 0 -> "line ${location.lineNr}, column ${location.columnNr}"
            location.lineNr > 0 -> "line ${location.lineNr}"
            location.columnNr > 0 -> "column ${location.columnNr}"
            location.byteOffset >= 0L -> "byte offset ${location.byteOffset}"
            location.charOffset >= 0L -> "char offset ${location.charOffset}"
            else -> return name
        }
        return "$name at $position"
    }
}
