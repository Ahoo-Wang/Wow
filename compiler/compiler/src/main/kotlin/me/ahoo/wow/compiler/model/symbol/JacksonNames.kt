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
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.symbol.AnnotationUseSiteTarget
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.Modifier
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

/**
 * Whether Jackson writes none of this property, as its marks say (#7704). Jackson weighs each accessor apart, and a mark
 * is a `@JsonIgnore` or an annotation that bundles one (`@JacksonAnnotationsInside`):
 *
 * - its field: the mark of the nearest declaration with a field of its own, on the property or its constructor
 *   parameter. A property declared anew over a supertype's holds a field of its own, which hides the supertype's, so
 *   the supertype's mark reaches it no more;
 * - its getter, and its setter: the nearest mark along the declarations it overrides, so one set back
 *   (`@get:JsonIgnore(false)`) wins over the one it overrides.
 *
 * An ignored accessor drops the property, unless another one not ignored names it with `@JsonProperty` and its getter
 * is not ignored: Jackson then drops the ignored accessors alone, and still writes it.
 */
internal fun KSPropertyDeclaration.jsonIgnored(problems: MutableList<String>): Boolean {
    val chain = declarations().toList()
    // The declarations whose field is this property's: up to the nearest that declares a field of its own.
    val fields = chain.indexOfFirst { it.declaresField() }.let { if (it < 0) chain else chain.take(it + 1) }
    val accessors = mapOf(
        GETTER to chain.map { declaration -> declaration.marks(GETTER) },
        SETTER to chain.map { declaration -> declaration.marks(SETTER) },
        FIELD to fields.map { declaration -> declaration.marks(FIELD) },
    )
    val ignored = accessors.filterValues { marks -> nearestIgnore(marks, problems) == true }.keys
    if (ignored.isEmpty()) return false
    val named = accessors.filterValues { marks ->
        marks.any { (_, annotations) -> annotations.any { it.isOf(JsonProperty::class.java.name) } }
    }.keys
    return GETTER in ignored || (named - ignored).isEmpty()
}

/** Whether a `@JsonIgnore` at one of [sites], a member's, nearest first, tells Jackson to write none of it. */
internal fun jsonIgnoredAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    nearestIgnore(sites.map { it to it.annotations.toList() }, problems) == true

/**
 * The properties this class's `@JsonIgnoreProperties` names, which Jackson writes none of: the class's own, else the
 * nearest supertype's, as Jackson finds a class annotation (#7704); none when it allows getters, which writes them.
 */
internal fun KSClassDeclaration.jsonIgnoredProperties(problems: MutableList<String>): Set<String> {
    val owner = (sequenceOf(this) + getAllSuperTypes().map { it.declaration })
        .firstOrNull { it.annotations.any { annotation -> annotation.isOf(JsonIgnoreProperties::class.java.name) } }
        ?: return emptySet()
    val arguments = owner.argumentsOf(JsonIgnoreProperties::class, problems) ?: return emptySet()
    if (arguments.boolean(ALLOW_GETTERS)) return emptySet()
    return arguments.strings(AnnotationArguments.VALUE).toSet()
}

private const val ALLOW_GETTERS = "allowGetters"
private const val GETTER = "getter"
private const val SETTER = "setter"
private const val FIELD = "field"

/**
 * Whether this declaration holds a field of its own: one declared here, or an override its class declares anew. A
 * property a class inherits with its type substituted is a member KSP gives the class (an override of another origin
 * than its class's, a library's), whose field is the supertype's: not one of its own.
 */
private fun KSPropertyDeclaration.declaresField(): Boolean =
    hasBackingField && (
        findOverridee() == null ||
            Modifier.OVERRIDE in modifiers && origin == (parentDeclaration as? KSClassDeclaration)?.origin
        )

/**
 * The annotations of this declaration at its [accessor] ([GETTER], [SETTER] or [FIELD]), with the declaration that
 * carries them: a getter's and a setter's own, and those of the property its use-site target names; the field's are
 * the property's untargeted or field-targeted ones and its constructor parameter's.
 */
private fun KSPropertyDeclaration.marks(accessor: String): Pair<KSAnnotated?, List<KSAnnotation>> {
    val targeted = annotations.filter { annotation ->
        when (accessor) {
            GETTER -> annotation.useSiteTarget == AnnotationUseSiteTarget.GET
            SETTER ->
                annotation.useSiteTarget == AnnotationUseSiteTarget.SET ||
                    annotation.useSiteTarget == AnnotationUseSiteTarget.SETPARAM
            else ->
                annotation.useSiteTarget == null || annotation.useSiteTarget == AnnotationUseSiteTarget.FIELD ||
                    annotation.useSiteTarget == AnnotationUseSiteTarget.PROPERTY
        }
    }.toList()
    val own: KSAnnotated? = when (accessor) {
        GETTER -> getter
        SETTER -> setter
        else -> (parentDeclaration as? KSClassDeclaration)?.primaryConstructor?.parameters
            ?.firstOrNull { it.name?.asString() == simpleName.asString() }
    }
    return this to (targeted + own?.annotations.orEmpty())
}

/**
 * The value of the nearest mark among [sites], each the declaration that carries its annotations: a `@JsonIgnore`'s, or
 * that of the one an annotation bundles; null when none carries one.
 */
private fun nearestIgnore(
    sites: List<Pair<KSAnnotated?, List<KSAnnotation>>>,
    problems: MutableList<String>,
): Boolean? =
    sites.firstNotNullOfOrNull { (owner, annotations) ->
        annotations.firstNotNullOfOrNull { it.ignoreValue(owner, problems, emptySet()) }
    }

/**
 * The value this annotation, on [owner], gives `@JsonIgnore`: its own, or the one of a `@JsonIgnore` an annotation
 * class it is bundles (`@JacksonAnnotationsInside`), at any depth; null when it gives none.
 */
private fun KSAnnotation.ignoreValue(owner: KSAnnotated?, problems: MutableList<String>, seen: Set<String>): Boolean? {
    if (isOf(JsonIgnore::class.java.name)) {
        val arguments = AnnotationArguments(JsonIgnore::class, this)
        if (arguments.unread.isNotEmpty()) {
            owner?.let { problems += arguments.problem(it) }
            return null
        }
        return arguments.boolean(AnnotationArguments.VALUE)
    }
    val bundle = annotationType.resolve().declaration as? KSClassDeclaration ?: return null
    val name = bundle.qualifiedName?.asString() ?: return null
    if (name in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.annotations.firstNotNullOfOrNull { it.ignoreValue(bundle, problems, seen + name) }
}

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
