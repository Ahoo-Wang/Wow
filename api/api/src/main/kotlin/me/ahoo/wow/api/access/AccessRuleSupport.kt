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
import java.security.MessageDigest

/**
 * Evaluates a declarative [AccessRule] for [caller] and [ownership] into an [AccessPredicate] with strict fail-closed
 * semantics: missing, empty or blank claims yield [AccessPredicate.Unknown] (which denies even under negation), and
 * missing roles yield [AccessPredicate.Denied].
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
    AccessRule.OwnerAndSpace -> ScopeAccess.of(ownership.scopeOf(caller.scope))
    is AccessRule.HasRole -> if (caller.hasRole(rule.role)) AccessPredicate.Allowed else AccessPredicate.Denied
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

/** Deterministic, compact canonical JSON for [rule] with fixed alphabetical property order. */
@InternalWowApi
fun canonicalAccessRuleJson(rule: AccessRule): String = buildString {
    appendRuleJson(rule)
}

/** Deterministic, compact canonical JSON for a declarative policy's [read] and [write] rules. */
@InternalWowApi
fun canonicalAccessPolicyJson(read: AccessRule, write: AccessRule): String = buildString {
    append("{\"read\":")
    appendRuleJson(read)
    append(",\"write\":")
    appendRuleJson(write)
    append('}')
}

/** Lowercase hexadecimal SHA-256 digest of [text] encoded as UTF-8. */
@InternalWowApi
fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return buildString(digest.size * 2) {
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            append(HEX_CHARS[value ushr 4])
            append(HEX_CHARS[value and 0x0F])
        }
    }
}

private const val HEX_CHARS = "0123456789abcdef"

/**
 * The values of [caller]'s claim [name] a policy compares, by a rule and by a closure alike: none when the caller does
 * not hold it, a blank one left out. An identity provider that sends `""` says it has no value: compared as one, it
 * would be the prefix of every value, and equal to an attribute still at its default `""`. Beside other values it is left
 * out alone, and the comparison, negated or not, is with those.
 */
internal fun claimsOf(caller: Caller, name: String): List<String> =
    caller.attributes[name].orEmpty().filter { it.isNotBlank() }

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

private fun StringBuilder.appendRuleJson(rule: AccessRule) {
    when (rule) {
        AccessRule.Allow -> append("{\"type\":\"allow\"}")
        AccessRule.Deny -> append("{\"type\":\"deny\"}")
        AccessRule.OwnerAndSpace -> append("{\"type\":\"owner-and-space\"}")
        is AccessRule.HasRole -> {
            append("{\"role\":")
            appendJsonString(rule.role)
            append(",\"type\":\"has-role\"}")
        }
        is AccessRule.Not -> {
            append("{\"rule\":")
            appendRuleJson(rule.rule)
            append(",\"type\":\"not\"}")
        }
        is AccessRule.AllOf -> {
            append("{\"rules\":[")
            rule.rules.forEachIndexed { index, child ->
                if (index > 0) append(',')
                appendRuleJson(child)
            }
            append("],\"type\":\"all-of\"}")
        }
        is AccessRule.AnyOf -> {
            append("{\"rules\":[")
            rule.rules.forEachIndexed { index, child ->
                if (index > 0) append(',')
                appendRuleJson(child)
            }
            append("],\"type\":\"any-of\"}")
        }
        is AccessRule.Comparison -> {
            append("{\"attribute\":")
            appendJsonString(rule.attribute)
            append(",\"operator\":\"")
            append(operatorWireName(rule.operator))
            append("\",\"type\":\"comparison\"")
            rule.value?.let { value ->
                append(",\"value\":")
                appendValueJson(value)
            }
            append(",\"valueType\":\"")
            append(valueTypeWireName(rule.valueType))
            append("\"}")
        }
    }
}

private fun StringBuilder.appendValueJson(value: AccessValue) {
    when (value) {
        AccessValue.CallerSubject -> append("{\"type\":\"caller-subject\"}")
        AccessValue.CallerTenant -> append("{\"type\":\"caller-tenant\"}")
        AccessValue.CallerOwner -> append("{\"type\":\"caller-owner\"}")
        AccessValue.CallerSpace -> append("{\"type\":\"caller-space\"}")
        AccessValue.CallerApp -> append("{\"type\":\"caller-app\"}")
        is AccessValue.CallerClaim -> {
            append("{\"name\":")
            appendJsonString(value.name)
            append(",\"type\":\"caller-claim\"}")
        }
        is AccessValue.CallerClaims -> {
            append("{\"name\":")
            appendJsonString(value.name)
            append(",\"type\":\"caller-claims\"}")
        }
        is AccessValue.Literal -> {
            append("{\"type\":\"literal\",\"value\":")
            appendScalarJson(value.value)
            append('}')
        }
        is AccessValue.Literals -> {
            append("{\"type\":\"literals\",\"values\":[")
            value.values.forEachIndexed { index, item ->
                if (index > 0) append(',')
                appendScalarJson(item)
            }
            append("]}")
        }
    }
}

private fun StringBuilder.appendScalarJson(value: Any) {
    when (value) {
        is String -> appendJsonString(value)
        is Int, is Long, is Boolean -> append(value)
        else -> throw IllegalArgumentException("Unsupported access rule scalar: ${value.javaClass.name}")
    }
}

private fun StringBuilder.appendJsonString(text: String) {
    append('"')
    for (ch in text) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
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

private fun valueTypeWireName(valueType: AccessValueType): String = when (valueType) {
    AccessValueType.STRING -> "string"
    AccessValueType.INT -> "int"
    AccessValueType.LONG -> "long"
    AccessValueType.BOOLEAN -> "boolean"
}
