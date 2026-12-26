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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.tools.model.Declared
import me.ahoo.wow.manifest.tools.model.OverriddenMember
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.model.agreed
import me.ahoo.wow.manifest.tools.model.sensitivesOf
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords.Companion.PLATFORM_PACKAGES
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords.Companion.TYPES
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords.Companion.valueClass
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords.Companion.valuesOf
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Modifier

/** One effective `@Sensitive`: its level and mask. */
internal data class SensitiveRule(
    val level: SensitivityLevel,
    val keepPrefix: Int,
    val keepSuffix: Int,
    val strategy: Class<*>?
) {
    /** The rule as a failure names it: `@Sensitive(level=DISPLAY, keepPrefix=3, keepSuffix=4)`. */
    fun declaration(): String = if (strategy == null) {
        "@Sensitive(level=$level, keepPrefix=$keepPrefix, keepSuffix=$keepSuffix)"
    } else {
        "@Sensitive(level=$level, strategy=${strategy.name})"
    }

    companion object {
        fun of(sensitive: Sensitive, declarer: String): SensitiveRule {
            val keepPrefix = sensitive.mask.keepPrefix
            val keepSuffix = sensitive.mask.keepSuffix
            val strategy = sensitive.mask.strategy.java.takeIf { it != MaskStrategy::class.java }
            check(keepPrefix >= 0 && keepSuffix >= 0) {
                "@Sensitive on $declarer: a mask keeps no negative count of code points."
            }
            if (strategy != null) {
                check(keepPrefix == 0 && keepSuffix == 0) {
                    "@Sensitive on $declarer: a custom mask strategy keeps no prefix or suffix."
                }
                check(strategy.isInstantiable()) {
                    "@Sensitive on $declarer: the mask strategy ${strategy.name} must be a Kotlin object or a " +
                        "public class with a public no-argument constructor."
                }
            }
            return SensitiveRule(sensitive.level, keepPrefix, keepSuffix, strategy)
        }

        private fun Class<*>.isInstantiable(): Boolean {
            if (runCatching { kotlin.objectInstance }.getOrNull() != null) return true
            if (!Modifier.isPublic(modifiers) || Modifier.isAbstract(modifiers) || isInterface) return false
            return constructors.any { it.parameterCount == 0 && Modifier.isPublic(it.modifiers) }
        }
    }
}

internal fun writeSensitiveRule(attributes: ObjectNode, rule: SensitiveRule) {
    attributes.putObject(QueryKeywords.SENSITIVE_KEYWORD).put("level", WireNames.of(rule.level))
    attributes.putObject(QueryKeywords.MASK_KEYWORD).apply {
        if (rule.strategy == null) {
            put("keepPrefix", rule.keepPrefix)
            put("keepSuffix", rule.keepSuffix)
        } else {
            put("strategy", rule.strategy.name)
        }
    }
}

/**
 * The `@Sensitive` a member declares in [own] (directly or through an annotation class), else the one the
 * members it overrides ([overridden]) agree on. What it declares may tighten theirs and choose the mask, never
 * loosen the level; two of them that differ, when it declares none, fail the generation, naming both.
 */
internal fun sensitivityOf(
    own: List<Annotation>,
    overridden: List<OverriddenMember>,
    field: String
): SensitiveRule? {
    val declared = sensitiveOf(own, field)
    val members = overridden.mapNotNull { member ->
        sensitiveOf(member.annotations, member.toString())?.let { Declared(member, it) }
    }
    if (declared == null) {
        return members.agreed("@Sensitive", field, SensitiveRule::declaration) {
            "Declare @Sensitive on $field, at the stricter level, to choose the mask."
        }
    }
    members.forEach { (member, rule) ->
        check(declared.level >= rule.level) {
            "@Sensitive on $field loosens $member's ${rule.level} to ${declared.level}: an overridden " +
                "member's sensitivity holds, a property may tighten it."
        }
    }
    return declared
}

/** The one `@Sensitive` [annotations] declare, directly or through an annotation class they carry. */
private fun sensitiveOf(annotations: List<Annotation>, declarer: String): SensitiveRule? {
    val declared = sensitivesOf(annotations)
    check(declared.size <= 1) { "$declarer declares several @Sensitive." }
    return declared.singleOrNull()?.let { SensitiveRule.of(it, declarer) }
}

/**
 * The `@Sensitive` of this class when it is a sensitive value type, one Jackson writes as one value ([ValueMember]):
 * declared on the class (directly or through an annotation class), on the member it is written by (a value
 * class's property, a `@JsonValue` member, or a getter that member overrides), or held by that member's own
 * value type, through its containers: a value class wrapping a sensitive one, or
 * a list of them. A class carrying it must be a value type; a class and its member that both declare one
 * declare the same; what they declare may tighten the level of the value type they wrap, never loosen it; and
 * a `@Sensitive` on a member the type is not written by fails the generation, since no read would honour it.
 * A class reached again through its own member ([within]: a `@JsonValue` member listing its own kind) adds
 * nothing.
 */
internal fun Class<*>.sensitiveValueType(within: Set<Class<*>> = emptySet()): SensitiveRule? {
    if (isPrimitive || PLATFORM_PACKAGES.any { name.startsWith(it) } || this in within) return null
    val declared = sensitiveOf(annotations.asList(), name)
    val member = ValueMember.of(this)
    check(declared == null || member != null) {
        "@Sensitive on $name: only a value type, a Kotlin value class or a class with a @JsonValue member, " +
            "may carry it."
    }
    member ?: return null
    member.stray()?.let { stray ->
        error(
            "@Sensitive on $stray: $name is written by $member alone, so only $member or $name declares its " +
                "sensitivity; declare it there."
        )
    }
    val own = sensitivityOf(member.annotations, member.overridden, "$member")
    if (declared != null && own != null) {
        check(own == declared) {
            "@Sensitive on $name, ${declared.declaration()}, and on its value $member, ${own.declaration()}, " +
                "disagree: declare it once, on $name."
        }
    }
    val valueType = member.kotlinType?.valueClass() ?: valuesOf(TYPES.resolve(member.javaType)).type
    val wrapped = valueType.sensitiveValueType(within + this)
    val stated = declared ?: own ?: return wrapped
    if (wrapped != null) {
        check(stated.level >= wrapped.level) {
            "@Sensitive on ${if (declared != null) name else "$member"} loosens the value type it wraps, " +
                "${valueType.name}, from ${wrapped.level} to ${stated.level}: a value type may tighten the " +
                "sensitivity of the one it wraps, never loosen it."
        }
    }
    return stated
}
