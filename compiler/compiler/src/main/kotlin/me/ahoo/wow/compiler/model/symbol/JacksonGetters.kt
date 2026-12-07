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

package me.ahoo.wow.compiler.model.symbol

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonGetter
import com.fasterxml.jackson.annotation.JsonProperty
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.isPublic
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.Origin

/**
 * The properties of the state [owner] Jackson joins this function to as a getter (#7862):
 *
 * - By its bean getter name, when public (`getPin` -> `pin`, `getURL` -> `URL`, or a Java class's boolean `isOpen` ->
 *   `open`), following Jackson 3's `DefaultAccessorNamingStrategy` (`FirstCharBasedValidator(false, false)`): the
 *   character after the prefix must be a non-lowercase letter (`gettable` and `get_pin` are no getters).
 * - By an explicit Jackson serialization name on this function or one it overrides (`@JsonProperty("phone")`,
 *   `@JsonGetter("phone")`, directly or inside a `@JacksonAnnotationsInside` bundle): matched against each property's
 *   Jackson wire name in [owner] (`wireNameIn`, `@JsonNaming` included) or its unrenamed declared name.
 * - By a bare serialization naming mark on a non-bean function (`@JsonProperty fun phone()`): matched by the
 *   function's own name.
 *
 * Properties are searched across [owner] and its supertypes (nearest first, private properties included), as Jackson
 * merges a class's fields with its getters.
 */
internal fun KSFunctionDeclaration.jsonPropertiesIn(
    owner: KSClassDeclaration,
    problems: MutableList<String>,
): List<KSPropertyDeclaration> {
    if (parameters.isNotEmpty() || extensionReceiver != null) return emptyList()
    val beanName = beanGetterName()
    val chain = overriddenChain()
    val explicitName = chain.firstNotNullOfOrNull { it.explicitGetterName(problems) }
    val bareExplicit = explicitName == null && beanName == null && jsonNamedExplicitlyAt(chain)
    if (beanName == null && explicitName == null && !bareExplicit) return emptyList()

    val declared = owner.selfAndSupertypes()
        .flatMap { it.getDeclaredProperties() }
        .distinctBy { it.simpleName.asString() }
        .toList()
    val naming = if (explicitName != null) owner.jsonNaming(problems) else null
    val matches = LinkedHashSet<KSPropertyDeclaration>()
    beanName?.let { name ->
        declared.firstOrNull { it.simpleName.asString() == name }?.let(matches::add)
    }
    explicitName?.let { name ->
        declared.filter { property ->
            property.wireNameIn(owner, problems, naming, KotlinVersion.CURRENT) == name ||
                property.simpleName.asString() == name &&
                property.wireNameIn(owner, problems, null, KotlinVersion.CURRENT) == name
        }.forEach(matches::add)
    }
    if (bareExplicit) {
        val ownName = simpleName.asString()
        declared.firstOrNull { it.simpleName.asString() == ownName }?.let(matches::add)
    }
    return matches.toList()
}

/**
 * The bean property name Jackson 3's default accessor naming gives this function (`getPin` -> `pin`, `getURL` -> `URL`,
 * or a Java class's `isOpen` returning a boolean -> `open`); null when not a public bean getter.
 */
private fun KSFunctionDeclaration.beanGetterName(): String? {
    if (!isPublic()) return null
    // Jackson's Kotlin module names a Kotlin class's `isOpen()` `isOpen`, the getter of no field.
    val java = origin == Origin.JAVA || origin == Origin.JAVA_LIB
    return beanName(GET) ?: beanName(IS)?.takeIf {
        java && returnType?.resolve()?.declaration?.qualifiedName?.asString() in BOOLEANS
    }
}

/**
 * The non-empty explicit serialization name of this function from `@JsonProperty` or `@JsonGetter`, directly or inside
 * a `@JacksonAnnotationsInside` bundle (at any depth, cycle-guarded); null when none gives a non-empty name.
 */
private fun KSAnnotated.explicitGetterName(problems: MutableList<String>): String? =
    directGetterName(problems) ?: annotations.firstNotNullOfOrNull { it.bundledGetterName(problems, emptySet()) }

private fun KSAnnotated.directGetterName(problems: MutableList<String>): String? =
    argumentsOf(JsonProperty::class, problems)?.string(AnnotationArguments.VALUE)?.takeIf(String::isNotEmpty)
        ?: argumentsOf(JsonGetter::class, problems)?.string(AnnotationArguments.VALUE)?.takeIf(String::isNotEmpty)

private fun KSAnnotation.bundledGetterName(problems: MutableList<String>, seen: Set<KSDeclaration>): String? {
    val bundle = annotationClass()
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.directGetterName(problems)
        ?: bundle.annotations.firstNotNullOfOrNull { it.bundledGetterName(problems, seen + bundle) }
}

/**
 * The property name Jackson 3's `DefaultAccessorNamingStrategy` (`FirstCharBasedValidator(false, false)`) gives a
 * function named [prefix] and a name (`getPin` -> `pin`, `getURL` -> `URL`, `setCity` -> `city`); null for a function
 * whose first character after [prefix] is not a non-lowercase letter (`gettable`, `get_pin`).
 */
internal fun KSFunctionDeclaration.beanName(prefix: String): String? {
    val base = simpleName.asString().takeIf { it.length > prefix.length && it.startsWith(prefix) }
        ?.substring(prefix.length) ?: return null
    if (!base[0].isLetter() || base[0].isLowerCase()) return null
    return when {
        base[0] == base[0].lowercaseChar() || base.length > 1 && base[1].isUpperCase() -> base
        else -> base.replaceFirstChar(Char::lowercaseChar)
    }
}

private const val GET = "get"
private const val IS = "is"
private val BOOLEANS = setOf("kotlin.Boolean", "java.lang.Boolean")
