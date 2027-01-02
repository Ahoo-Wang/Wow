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

package me.ahoo.wow.api.access

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.WireNames
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

/**
 * Evaluates a declarative [AccessRule] for [caller] and [ownership] into an [AccessPredicate] with strict fail-closed
 * semantics: missing, empty or blank claims yield [AccessPredicate.Unknown] (which denies even under negation), as does
 * any role of a caller whose roles are not known ([Caller.roles] is `null`); a role a caller of known roles does not
 * hold yields [AccessPredicate.Denied].
 *
 * When [attributes] supplies the source aggregate's typed [AccessAttribute] references (e.g. an enum attribute),
 * local evaluation preserves the typed attribute and enum constants so in-process kernel checks work identically to
 * closure policies.
 */
@InternalWowApi
fun evaluateAccessRule(
    rule: AccessRule,
    caller: Caller,
    ownership: Ownership = Ownership.OWNER,
    attributes: Map<String, AccessAttribute<*, *>> = emptyMap(),
): AccessPredicate = when (rule) {
    AccessRule.Allow -> AccessPredicate.Allowed
    AccessRule.Deny -> AccessPredicate.Denied
    AccessRule.OwnerAndSpace -> ScopeAccess.of(caller, ownership)
    is AccessRule.HasRole -> when (caller.hasRole(rule.role)) {
        true -> AccessPredicate.Allowed
        false -> AccessPredicate.Denied
        null -> AccessPredicate.Unknown
    }
    is AccessRule.Not -> AccessPredicate.Not(evaluateAccessRule(rule.rule, caller, ownership, attributes))
    is AccessRule.AllOf -> AccessPredicate.AllOf(
        rule.rules.map { evaluateAccessRule(it, caller, ownership, attributes) },
    )
    is AccessRule.AnyOf -> AccessPredicate.AnyOf(
        rule.rules.map { evaluateAccessRule(it, caller, ownership, attributes) },
    )
    is AccessRule.Comparison -> evaluateComparison(rule, caller, attributes)
}

/** Maps an [AccessAttribute] value class to its pure-data [AccessValueType]. */
@InternalWowApi
fun accessValueTypeOf(type: Class<*>): AccessValueType = when (type) {
    Int::class.javaObjectType -> AccessValueType.INT
    Long::class.javaObjectType -> AccessValueType.LONG
    Boolean::class.javaObjectType -> AccessValueType.BOOLEAN
    else -> AccessValueType.STRING
}

/** Converts a typed policy literal value (including enums) to its pure-data IR scalar. */
internal fun toRuleScalar(value: Any): Any = if (value is Enum<*>) value.name else value

private val UPPER_CONTROL_ESCAPE = Regex("""\\(?:\\|u00[01][A-F])""")

/** Deterministic, compact canonical JSON for [rule] with fixed alphabetical property order. */
@InternalWowApi
fun canonicalAccessRuleJson(rule: AccessRule): String {
    val json = ruleNode(rule).toString()
    if ("\\u00" !in json) return json
    return UPPER_CONTROL_ESCAPE.replace(json) { match ->
        if (match.value.length == 2) match.value else match.value.lowercase(Locale.ROOT)
    }
}

/** Lowercase hexadecimal SHA-256 digest of [text] encoded as UTF-8. */
@InternalWowApi
fun sha256Hex(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

/**
 * The values of [caller]'s claim [name] a policy compares, by a rule and by a closure alike: none when the caller does
 * not hold it, a blank one left out. Refuses `"roles"` because roles live on [Caller.roles] rather than
 * [Caller.attributes]. An identity provider that sends `""` says it has no value: compared as one, it would be the
 * prefix of every value, and equal to an attribute still at its default `""`. Beside other values it is left out
 * alone, and the comparison, negated or not, is with those.
 */
internal fun claimsOf(caller: Caller, name: String): List<String> {
    require(name != Caller.ROLES_ATTRIBUTE) {
        "A caller's roles are not a claim; use caller.hasRole(role) or caller.roles instead of " +
            "claim(\"roles\") / claims(\"roles\")."
    }
    return caller.attributes[name].orEmpty().filter { it.isNotBlank() }
}

private fun evaluateComparison(
    rule: AccessRule.Comparison,
    caller: Caller,
    attributes: Map<String, AccessAttribute<*, *>>,
): AccessPredicate {
    val attribute = resolveAttribute(rule.attribute, rule.valueType, rule.operator.multiple, attributes)
    if (!rule.operator.compares) {
        return AccessPredicate.Comparison(attribute, rule.operator)
    }
    val rawValues: List<Any> = when (val value = rule.value!!) {
        AccessValue.CallerSubject -> listOfNotNull(caller.subject)
        AccessValue.CallerTenant -> listOf(caller.tenantId)
        AccessValue.CallerOwner -> listOfNotNull(caller.scope.ownerId)
        AccessValue.CallerSpace -> listOfNotNull(caller.scope.spaceId)
        AccessValue.CallerApp -> listOfNotNull(caller.app)
        is AccessValue.CallerClaim -> listOfNotNull(claimsOf(caller, value.name).firstOrNull())
        is AccessValue.CallerClaims -> claimsOf(caller, value.name)
        is AccessValue.Literal -> listOf(value.value)
        is AccessValue.Literals -> value.values
    }
    val resolved = rawValues.mapNotNull { coerceValue(it, attribute.type) }.distinct()
    return if (resolved.isEmpty()) {
        AccessPredicate.Unknown
    } else {
        AccessPredicate.Comparison(attribute, rule.operator, resolved)
    }
}

@Suppress("UNCHECKED_CAST")
private fun resolveAttribute(
    name: String,
    valueType: AccessValueType,
    multiple: Boolean,
    attributes: Map<String, AccessAttribute<*, *>>,
): AccessAttribute<*, *> {
    if (name == AccessAttribute.OWNER.name) return AccessAttribute.OWNER
    if (name == AccessAttribute.SPACE.name) return AccessAttribute.SPACE
    attributes[name]?.takeIf { it.multiple == multiple && accessValueTypeOf(it.type) == valueType }
        ?.let { return it }
    val type: Class<Any> = when (valueType) {
        AccessValueType.STRING -> String::class.java as Class<Any>
        AccessValueType.INT -> Int::class.javaObjectType as Class<Any>
        AccessValueType.LONG -> Long::class.javaObjectType as Class<Any>
        AccessValueType.BOOLEAN -> Boolean::class.javaObjectType as Class<Any>
    }
    return if (multiple) {
        AccessAttribute.multiple<Any, Any>(name, type)
    } else {
        AccessAttribute.single<Any, Any>(name, type)
    }
}

private fun coerceValue(value: Any, targetType: Class<*>): Any? {
    if (targetType.isInstance(value)) return value
    if (value !is String) return null
    if (targetType.isEnum) {
        return targetType.enumConstants.firstOrNull { (it as Enum<*>).name == value }
    }
    return when (targetType) {
        Int::class.javaObjectType -> value.toIntOrNull()
        Long::class.javaObjectType -> value.toLongOrNull()
        Boolean::class.javaObjectType -> value.toBooleanStrictOrNull()
        else -> null
    }
}

private fun ruleNode(rule: AccessRule): ObjectNode = when (rule) {
    AccessRule.Allow -> typeNode("allow")
    AccessRule.Deny -> typeNode("deny")
    AccessRule.OwnerAndSpace -> typeNode("owner-and-space")
    is AccessRule.HasRole -> JsonNodeFactory.instance.objectNode().apply {
        put("role", rule.role)
        put("type", "has-role")
    }
    is AccessRule.Not -> JsonNodeFactory.instance.objectNode().apply {
        set("rule", ruleNode(rule.rule))
        put("type", "not")
    }
    is AccessRule.AllOf -> compositeNode("all-of", rule.rules)
    is AccessRule.AnyOf -> compositeNode("any-of", rule.rules)
    is AccessRule.Comparison -> comparisonNode(rule)
}

private fun typeNode(type: String): ObjectNode = JsonNodeFactory.instance.objectNode().put("type", type)

private fun compositeNode(type: String, rules: List<AccessRule>): ObjectNode =
    JsonNodeFactory.instance.objectNode().apply {
        putArray("rules").apply { rules.forEach { add(ruleNode(it)) } }
        put("type", type)
    }

private fun comparisonNode(rule: AccessRule.Comparison): ObjectNode =
    JsonNodeFactory.instance.objectNode().apply {
        put("attribute", rule.attribute)
        put("operator", WireNames.of(rule.operator))
        put("type", "comparison")
        rule.value?.let { set("value", valueNode(it)) }
        put("valueType", WireNames.of(rule.valueType))
    }

private fun valueNode(value: AccessValue): ObjectNode = when (value) {
    AccessValue.CallerSubject -> typeNode("caller-subject")
    AccessValue.CallerTenant -> typeNode("caller-tenant")
    AccessValue.CallerOwner -> typeNode("caller-owner")
    AccessValue.CallerSpace -> typeNode("caller-space")
    AccessValue.CallerApp -> typeNode("caller-app")
    is AccessValue.CallerClaim -> namedValueNode("caller-claim", value.name)
    is AccessValue.CallerClaims -> namedValueNode("caller-claims", value.name)
    is AccessValue.Literal -> JsonNodeFactory.instance.objectNode().apply {
        put("type", "literal")
        putScalar("value", value.value)
    }
    is AccessValue.Literals -> JsonNodeFactory.instance.objectNode().apply {
        put("type", "literals")
        putArray("values").apply { value.values.forEach(::addScalar) }
    }
}

private fun namedValueNode(type: String, name: String): ObjectNode =
    JsonNodeFactory.instance.objectNode().put("name", name).put("type", type)

private fun ObjectNode.putScalar(field: String, value: Any) {
    when (value) {
        is String -> put(field, value)
        is Int -> put(field, value)
        is Long -> put(field, value)
        is Boolean -> put(field, value)
        else -> throw IllegalArgumentException("Unsupported access rule scalar: ${value.javaClass.name}")
    }
}

private fun ArrayNode.addScalar(value: Any) {
    when (value) {
        is String -> add(value)
        is Int -> add(value)
        is Long -> add(value)
        is Boolean -> add(value)
        else -> throw IllegalArgumentException("Unsupported access rule scalar: ${value.javaClass.name}")
    }
}
