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
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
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
 * Whether Jackson writes none of this property, as its marks say (#7704). Jackson weighs each accessor apart, and a
 * mark is a `@JsonIgnore` or an annotation that bundles one (`@JacksonAnnotationsInside`, at any depth):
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
    // KSP gives a `@get:` and a `@set:` mark on the accessor; the property holds the field's, with its parameter.
    val accessors = mapOf(
        GETTER to chain.mapNotNull { it.getter },
        SETTER to chain.mapNotNull { it.setter },
        FIELD to fields.flatMap { field -> field.ownHolders().filterNot { it == field.getter } },
    )
    val ignored = accessors.filterValues { sites -> jsonIgnoredAt(sites, problems) }.keys
    if (ignored.isEmpty()) return false
    val named = accessors.filterValues { sites ->
        sites.any { it.argumentsOf(JsonProperty::class, problems) != null }
    }.keys
    return GETTER in ignored || (named - ignored).isEmpty()
}

/**
 * The declaration whose mark makes this property write-only (#7828), itself or one it overrides; null when none does.
 * A mark is the `access` of a `@JsonProperty`, or of one an annotation bundles (`@JacksonAnnotationsInside`, at any
 * depth), and each accessor's is the nearest along the declarations, as [jsonIgnored] weighs them: the getter's and the
 * setter's along every declaration, the field's and its constructor parameter's along those whose field it is. The
 * property is write-only when either of two readers takes it so:
 *
 * - Wow's JSON: Jackson writes none of it when the first accessor that says anything but `AUTO`, in its order (getter,
 *   field, constructor parameter, setter), says `WRITE_ONLY`. An interface's or a superclass's getter it overrides
 *   counts, as Jackson reads a method with those it overrides;
 * - the state schema the build writes, which marks it `writeOnly` by its field's mark too, whatever its getter says,
 *   so that no read answers it.
 *
 * A field declared anew hides a supertype's, and its mark with it: Jackson writes such a property.
 */
internal fun KSPropertyDeclaration.jsonWriteOnlyIn(problems: MutableList<String>): KSPropertyDeclaration? {
    val chain = declarations().toList()
    val fields = chain.indexOfFirst { it.declaresField() }.let { if (it < 0) chain else chain.take(it + 1) }
    val field = fields.accessMark(problems) { it }
    val written = listOfNotNull(
        chain.accessMark(problems) { it.getter },
        field,
        fields.accessMark(problems) { it.constructorParameter() },
        chain.accessMark(problems) { it.setter },
    ).firstOrNull { (_, access) -> access != JsonProperty.Access.AUTO.name }
    return listOfNotNull(field, written).firstOrNull { (_, access) -> access == WRITE_ONLY }?.first
}

/**
 * The function whose mark makes this function write-only (#7828), itself or one it overrides; null when none does:
 * the nearest `@JsonProperty` along them, or one an annotation bundles, says `WRITE_ONLY`. Jackson takes a function so
 * marked as a getter, and writes none of it.
 */
internal fun KSFunctionDeclaration.jsonWriteOnlyIn(problems: MutableList<String>): KSFunctionDeclaration? =
    overriddenChain().accessMark(problems) { it }?.takeIf { (_, access) -> access == WRITE_ONLY }?.first

/**
 * Whether the nearest mark at one of [sites], a member's, tells Jackson to write none of it: a `@JsonIgnore`, or one an
 * annotation bundles (`@JacksonAnnotationsInside`).
 */
internal fun jsonIgnoredAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.firstNotNullOfOrNull { it.ignoreMark(problems) } == true

/**
 * Whether a getter of this property, its own or one it overrides, is marked `@JsonAnyGetter` (#7761): Jackson writes
 * the map's entries in the property's place, under whatever name the property has, and no key of it.
 */
internal fun KSPropertyDeclaration.jsonAnyGetterByGetter(problems: MutableList<String>): Boolean =
    jsonAnyGetterAt(declarations().mapNotNull { it.getter }.toList(), problems)

/**
 * Whether this property's field is marked `@JsonAnyGetter`, on the property or its constructor parameter, of it or of
 * a declaration it overrides (#7761). Jackson takes the property of the field's own name as the entries' place: one
 * renamed (`@JsonProperty`, `@JsonNaming`) is written as any other, the entries beside it.
 */
internal fun KSPropertyDeclaration.jsonAnyGetterByField(problems: MutableList<String>): Boolean =
    jsonAnyGetterAt(
        declarations().flatMap { declaration -> declaration.ownHolders().filterNot { it == declaration.getter } }.toList(),
        problems,
    )

/**
 * Whether the nearest mark at one of [sites] makes the member an any-getter: a `@JsonAnyGetter` not disabled
 * (`enabled = false`), or one an annotation bundles (`@JacksonAnnotationsInside`, at any depth).
 */
internal fun jsonAnyGetterAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.firstNotNullOfOrNull { it.anyGetterMark(problems) } == true

/** This function and the functions it overrides, nearest first, as Jackson merges a method's annotations. */
internal fun KSFunctionDeclaration.overriddenChain(): List<KSFunctionDeclaration> =
    generateSequence(this) { it.findOverridee() as? KSFunctionDeclaration }.toList()

/**
 * The names of the functions of this class Jackson takes as an any-getter, by a mark of theirs or of a function they
 * override, that are no property's getter (a Kotlin `fun sku()`): Jackson writes such an any-getter's entries in the
 * place of the property of its name, `sku`, and no key of that property (#7761).
 */
internal fun KSClassDeclaration.jsonAnyGetterNames(problems: MutableList<String>): Set<String> =
    getAllFunctions().filter { jsonAnyGetterAt(it.overriddenChain(), problems) }
        .mapTo(HashSet()) { it.simpleName.asString() }

/**
 * The properties this class's `@JsonIgnoreProperties` names, which Jackson writes none of: the class's own, else the
 * nearest supertype's, as Jackson finds a class annotation (#7704). Its `allowGetters` is not read: the state schema
 * leaves the names out whatever it says, and the constants follow the schema.
 */
internal fun KSClassDeclaration.jsonIgnoredProperties(problems: MutableList<String>): Set<String> {
    val owner = (sequenceOf(this) + getAllSuperTypes().map { it.declaration })
        .firstOrNull { it.annotations.any { annotation -> annotation.isOf(JsonIgnoreProperties::class.java.name) } }
        ?: return emptySet()
    val arguments = owner.argumentsOf(JsonIgnoreProperties::class, problems) ?: return emptySet()
    return arguments.strings(AnnotationArguments.VALUE).toSet()
}

private const val GETTER = "getter"
private const val SETTER = "setter"
private const val FIELD = "field"
private const val ENABLED = "enabled"
private const val ACCESS = "access"
private val WRITE_ONLY = JsonProperty.Access.WRITE_ONLY.name

/**
 * The first of these declarations whose [site] carries an access mark, with the mark ([accessMark]); null when none
 * does.
 */
private fun <T> List<T>.accessMark(
    problems: MutableList<String>,
    site: (T) -> KSAnnotated?,
): Pair<T, String>? = firstNotNullOfOrNull { declaration ->
    site(declaration)?.accessMark(problems)?.let { declaration to it }
}

/** The `access` of this declaration's `@JsonProperty`, else that of one an annotation of it bundles. */
private fun KSAnnotated.accessMark(problems: MutableList<String>): String? =
    argumentsOf(JsonProperty::class, problems)?.enumName(ACCESS)
        ?: annotations.firstNotNullOfOrNull { it.bundledAccess(problems, emptySet()) }

/** The `access` of the `@JsonProperty` this annotation bundles, at any depth; null when it bundles none. */
private fun KSAnnotation.bundledAccess(problems: MutableList<String>, seen: Set<KSDeclaration>): String? {
    val bundle = annotationType.resolve().declaration
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.argumentsOf(JsonProperty::class, problems)?.enumName(ACCESS)
        ?: bundle.annotations.firstNotNullOfOrNull { it.bundledAccess(problems, seen + bundle) }
}

/**
 * Whether this declaration holds a field of its own: one declared here, or an override its class declares anew. A
 * property a class inherits with its type substituted is a member KSP gives the class (an override of another origin
 * than its class's, a library's), whose field is the supertype's: not one of its own.
 */
private fun KSPropertyDeclaration.declaresField(): Boolean =
    hasBackingField &&
        (findOverridee() == null || Modifier.OVERRIDE in modifiers && origin == parentDeclaration?.origin)

/** The value of this declaration's `@JsonAnyGetter`'s `enabled`, else that of one an annotation of it bundles. */
private fun KSAnnotated.anyGetterMark(problems: MutableList<String>): Boolean? =
    argumentsOf(JsonAnyGetter::class, problems)?.boolean(ENABLED)
        ?: annotations.firstNotNullOfOrNull { it.bundledAnyGetter(problems, emptySet()) }

/** The `enabled` of the `@JsonAnyGetter` this annotation bundles, at any depth; null when it bundles none. */
private fun KSAnnotation.bundledAnyGetter(problems: MutableList<String>, seen: Set<KSDeclaration>): Boolean? {
    val bundle = annotationType.resolve().declaration
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.argumentsOf(JsonAnyGetter::class, problems)?.boolean(ENABLED)
        ?: bundle.annotations.firstNotNullOfOrNull { it.bundledAnyGetter(problems, seen + bundle) }
}

/** The value of this declaration's mark: its own `@JsonIgnore`'s, else that of one an annotation of it bundles. */
private fun KSAnnotated.ignoreMark(problems: MutableList<String>): Boolean? =
    argumentsOf(JsonIgnore::class, problems)?.boolean(AnnotationArguments.VALUE)
        ?: annotations.firstNotNullOfOrNull { it.bundledIgnore(problems, emptySet()) }

/**
 * The value of the `@JsonIgnore` this annotation bundles, its class being marked `@JacksonAnnotationsInside`, at any
 * depth ([seen] the bundles already on the way); null when it bundles none.
 */
private fun KSAnnotation.bundledIgnore(problems: MutableList<String>, seen: Set<KSDeclaration>): Boolean? {
    val bundle = annotationType.resolve().declaration
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.argumentsOf(JsonIgnore::class, problems)?.boolean(AnnotationArguments.VALUE)
        ?: bundle.annotations.firstNotNullOfOrNull { it.bundledIgnore(problems, seen + bundle) }
}

/**
 * Where a Jackson annotation of this property stands, nearest first: those of this property and of each declaration
 * it overrides ([declarations]), as Jackson reads a member with the members it overrides.
 */
private fun KSPropertyDeclaration.jacksonHolders(): List<KSAnnotated> =
    declarations().flatMap { it.ownHolders() }.toList()

/** Where a Jackson annotation of a declaration stands: the property, its getter and its constructor parameter. */
private fun KSPropertyDeclaration.ownHolders(): List<KSAnnotated> = listOfNotNull(this, getter, constructorParameter())

/** The parameter of its class's primary constructor this property is declared by, or named as; null for none. */
private fun KSPropertyDeclaration.constructorParameter(): KSAnnotated? {
    val name = simpleName.asString()
    return (parentDeclaration as? KSClassDeclaration)?.primaryConstructor?.parameters
        ?.firstOrNull { it.name?.asString() == name }
}
