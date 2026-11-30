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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.PropertyNamingStrategy
import tools.jackson.databind.annotation.JsonNaming

// What Jackson, and so Wow's JSON, makes of a property, as its annotations say: the name it writes it under, and whether
// it writes it at all. The query fields of a state and the property of a command that holds its aggregate's id follow it.
// A Jackson annotation with an argument without a value is one of the problems ([argumentsOf]).

/**
 * The name Jackson writes this property under: its `@JsonProperty` value, else its own name as the [naming] strategy
 * of the class being written translates it ([jsonNaming]).
 */
internal fun KSPropertyDeclaration.wireName(
    problems: MutableList<String>,
    naming: PropertyNamingStrategies.NamingBase?,
): String = wireNameAt(simpleName.asString(), jacksonHolders(), problems, naming)

/**
 * The name Jackson writes the member [name], whose annotations stand at [sites] (nearest first), under: the first
 * `@JsonProperty` value there, else [name] as the [naming] strategy translates it. A record component's sites are its
 * constructor parameter and its accessor (#6839).
 */
internal fun wireNameAt(
    name: String,
    sites: List<KSAnnotated>,
    problems: MutableList<String>,
    naming: PropertyNamingStrategies.NamingBase?,
): String = sites.mapNotNull { it.argumentsOf(JsonProperty::class, problems)?.string(AnnotationArguments.VALUE) }
    .firstOrNull(String::isNotEmpty)
    // A NamingBase translates every name alike, whatever the mapper and the member.
    ?: naming?.nameForField(null, null, name) ?: name

/**
 * The naming strategy Jackson writes this class's properties with: the `@JsonNaming` of the class, else of the nearest
 * supertype that has one, as Jackson finds it; null when none has, or when the nearest names none (`@JsonNaming`'s
 * default, `PropertyNamingStrategy` itself, which lifts a supertype's). The processor runs the strategy class itself,
 * so a path is the name Jackson writes, not a copy of its rule: one of Jackson's `PropertyNamingStrategies`. Another
 * (an application's own, which the processor cannot load) is one of [problems].
 */
internal fun KSClassDeclaration.jsonNaming(problems: MutableList<String>): PropertyNamingStrategies.NamingBase? {
    val owner = (sequenceOf(this) + getAllSuperTypes().map { it.declaration })
        .firstOrNull { it.annotations.any { annotation -> annotation.isOf(JsonNaming::class.java.name) } }
        ?: return null
    // An argument KSP has not read is one of the problems already.
    val arguments = owner.argumentsOf(JsonNaming::class, problems) ?: return null
    val name = arguments.type(AnnotationArguments.VALUE).declaration.binaryName()
    if (name == PropertyNamingStrategy::class.java.name) return null
    val loaded = runCatching {
        Class.forName(name, true, JsonNaming::class.java.classLoader)
            .asSubclass(PropertyNamingStrategies.NamingBase::class.java)
    }.getOrNull()
    if (loaded == null) {
        problems += "@JsonNaming of ${owner.binaryName()} names $name: the model names its properties as Jackson " +
            "writes them only with one of Jackson's PropertyNamingStrategies, which it runs; name each property " +
            "with @JsonProperty instead"
        return null
    }
    return loaded.getDeclaredConstructor().newInstance()
}

/** Whether this property is `@JsonIgnore`d, on itself, its getter or its primary-constructor parameter. */
internal fun KSPropertyDeclaration.jsonIgnored(problems: MutableList<String>): Boolean =
    jsonIgnoredAt(jacksonHolders(), problems)

/** Whether a `@JsonIgnore` at one of [sites], a member's, tells Jackson to write none of it. */
internal fun jsonIgnoredAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.mapNotNull { it.argumentsOf(JsonIgnore::class, problems)?.boolean(AnnotationArguments.VALUE) }.any { it }

/** Whether this property is `@JsonProperty(access = WRITE_ONLY)`: on itself, its getter or its parameter. */
internal fun KSPropertyDeclaration.jsonWriteOnly(problems: MutableList<String>): Boolean =
    jsonWriteOnlyAt(jacksonHolders(), problems)

/** Whether a `@JsonProperty(access = WRITE_ONLY)` at one of [sites], a member's: Jackson reads it, never writes it. */
internal fun jsonWriteOnlyAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.mapNotNull { it.argumentsOf(JsonProperty::class, problems)?.enumName(ACCESS) }
        .any { it == JsonProperty.Access.WRITE_ONLY.name }

private const val ACCESS = "access"

/** The properties this class's `@JsonIgnoreProperties` names, which Jackson writes none of. */
internal fun KSClassDeclaration.jsonIgnoredProperties(problems: MutableList<String>): Set<String> =
    argumentsOf(JsonIgnoreProperties::class, problems)?.strings(AnnotationArguments.VALUE).orEmpty().toSet()

/**
 * Where a Jackson annotation of this property stands, nearest first: those of this property and of each declaration
 * it overrides ([declarations]), as Jackson reads a member with the members it overrides.
 */
private fun KSPropertyDeclaration.jacksonHolders(): List<KSAnnotated> =
    declarations().flatMap { it.ownHolders() }.toList()

/** Where a Jackson annotation of a declaration stands: the property, its getter and its constructor parameter. */
private fun KSPropertyDeclaration.ownHolders(): List<KSAnnotated> {
    val name = simpleName.asString()
    val parameter = (parentDeclaration as? KSClassDeclaration)?.primaryConstructor?.parameters
        ?.firstOrNull { it.name?.asString() == name }
    return listOfNotNull(this, getter, parameter)
}
