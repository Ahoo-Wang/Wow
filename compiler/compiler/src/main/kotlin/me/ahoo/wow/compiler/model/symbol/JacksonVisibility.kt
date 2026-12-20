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
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import kotlin.reflect.KClass

// Jackson serialization visibility rules in KSP: @JsonIgnore, @JsonIgnoreProperties, WRITE_ONLY access marks,
// explicit serialization-naming marks, and @JsonAnyGetter detection.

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
 * The declaration whose mark makes this property of [owner], a state or a class its query paths walk into, write-only
 * (#7828), itself or one it overrides;
 * null when none does. A mark is the `access` of a `@JsonProperty` ([accessMark]), and each accessor's is the nearest
 * along the declarations, as [jsonIgnored] weighs them: the getter's and the setter's along every declaration, the
 * field's along those whose field it is. The property is write-only when the first accessor that says anything but
 * `AUTO`, in Jackson's order for writing (getter, field, constructor parameter, setter), says `WRITE_ONLY`. An
 * interface's or a superclass's getter it overrides counts, as Jackson reads a method with those it overrides, and the
 * constructor parameter is the state's primary constructor's, whichever class declares the property.
 *
 * It reads the marks alone, as KSP gives them: not a secondary constructor's or a factory's parameter
 * (`@JsonCreator`), a Java class having no primary constructor, and nothing else that leaves a property unwritten (an
 * ignored getter beside a named setter, a getter Jackson does not detect). The state schema asks Jackson's own
 * descriptions of the compiled class instead (#7835), so the two can differ. A field declared anew hides a
 * supertype's, and its mark with it.
 */
internal fun KSPropertyDeclaration.jsonWriteOnlyIn(
    owner: KSClassDeclaration,
    problems: MutableList<String>,
): KSDeclaration? {
    val chain = declarations().toList()
    val getter = chain.accessMark(problems) { it.getter }
    return chain.writeOnlyIn(owner, getter, chain.accessMark(problems) { it.setter }, problems)
}

/**
 * The declaration whose mark makes this function of the state [owner] write-only (#7828); null when none does. Jackson
 * takes a function as a getter by a `@JsonProperty` / `@JsonGetter` of its own, or of a function it overrides, and as
 * the getter of the property its bean name names ([jsonPropertiesIn]). A function that is the getter of no property is
 * write-only when the nearest of those marks says `WRITE_ONLY`; the getter of a property is weighed as [jsonWriteOnlyIn]
 * weighs a property, its marks being the getter's, with the property's field, its constructor parameter and its setter,
 * a Java class's `setPin` among them. The property is then the one named.
 */
internal fun KSFunctionDeclaration.jsonWriteOnlyIn(
    owner: KSClassDeclaration,
    problems: MutableList<String>,
): KSDeclaration? {
    val getter = overriddenChain().accessMark(problems) { it }
    val properties = jsonPropertiesIn(owner, problems)
    if (properties.isEmpty()) return getter?.takeIf { (_, access) -> access == WRITE_ONLY }?.first
    return properties.firstNotNullOfOrNull { property ->
        val name = property.simpleName.asString()
        val setter = owner.beanSetter(name)
            ?.overriddenChain()?.accessMark(problems) { it }?.let { (_, access) -> property to access }
        property.declarations().toList().writeOnlyIn(owner, getter, setter, problems)
    }
}

/**
 * The declaration whose mark makes the property of these declarations (nearest first) write-only, its getter's mark
 * being [getter] and its setter's [setter] ([KSPropertyDeclaration.jsonWriteOnlyIn]); null when none does.
 */
private fun List<KSPropertyDeclaration>.writeOnlyIn(
    owner: KSClassDeclaration,
    getter: Pair<KSDeclaration, String>?,
    setter: Pair<KSDeclaration, String>?,
    problems: MutableList<String>,
): KSDeclaration? {
    val fields = indexOfFirst { it.declaresField() }.let { if (it < 0) this else take(it + 1) }
    val field = fields.accessMark(problems) { it }
    // Jackson writes the state by the state's own constructor, whichever class declares the property.
    val parameter = owner.constructorParameter(first().simpleName.asString())?.accessMark(problems)
    return listOfNotNull(getter, field, parameter?.let { first() to it }, setter)
        .firstOrNull { (_, access) -> access != JsonProperty.Access.AUTO.name }
        ?.takeIf { (_, access) -> access == WRITE_ONLY }?.first
}

/**
 * Whether the nearest mark at one of [sites], a member's, tells Jackson to write none of it: a `@JsonIgnore`, or one an
 * annotation bundles (`@JacksonAnnotationsInside`).
 */
internal fun jsonIgnoredAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.firstNotNullOfOrNull { it.bundledBooleanMark(JsonIgnore::class, AnnotationArguments.VALUE, problems) } == true

/**
 * Whether one of [sites], where Jackson reads a member's name, carries a mark Jackson takes or infers the name it
 * writes the member under from ([SERIALIZATION_NAMING_MARKS]), directly or in a bundle (`@JacksonAnnotationsInside`):
 * an explicit accessor, beside which Jackson drops only an ignored setter and goes on writing the property (the
 * read-only idiom of a named getter and an ignored setter).
 */
internal fun jsonNamedExplicitlyAt(sites: List<KSAnnotated>): Boolean =
    sites.any { site -> site.annotations.any { it.namesForSerialization(emptySet()) } }

/**
 * The annotations Jackson 3's `findNameForSerialization` finds a member's name from: `@JsonGetter` and `@JsonProperty`,
 * with or without a value, and those it infers one from (`ANNOTATIONS_TO_INFER_SER`).
 */
private val SERIALIZATION_NAMING_MARKS = setOf(
    "com.fasterxml.jackson.annotation.JsonGetter",
    JsonProperty::class.java.name,
    "tools.jackson.databind.annotation.JsonSerialize",
    "com.fasterxml.jackson.annotation.JsonSerializeAs",
    "com.fasterxml.jackson.annotation.JsonView",
    "com.fasterxml.jackson.annotation.JsonFormat",
    "com.fasterxml.jackson.annotation.JsonTypeInfo",
    "com.fasterxml.jackson.annotation.JsonRawValue",
    "com.fasterxml.jackson.annotation.JsonUnwrapped",
    "com.fasterxml.jackson.annotation.JsonBackReference",
    "com.fasterxml.jackson.annotation.JsonManagedReference",
)

/** Whether this annotation is one of [SERIALIZATION_NAMING_MARKS], or a bundle carrying one at any depth. */
private fun KSAnnotation.namesForSerialization(seen: Set<KSDeclaration>): Boolean {
    if (SERIALIZATION_NAMING_MARKS.any { isOf(it) }) return true
    val bundle = annotationClass()
    return bundle !in seen && bundle.annotations.any { it.isOf(JacksonAnnotationsInside::class.java.name) } &&
        bundle.annotations.any { it.namesForSerialization(seen + bundle) }
}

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
        declarations()
            .flatMap { declaration -> declaration.ownHolders().filterNot { it == declaration.getter } }
            .toList(),
        problems,
    )

/**
 * Whether the nearest mark at one of [sites] makes the member an any-getter: a `@JsonAnyGetter` not disabled
 * (`enabled = false`), or one an annotation bundles (`@JacksonAnnotationsInside`, at any depth).
 */
internal fun jsonAnyGetterAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.firstNotNullOfOrNull { it.bundledBooleanMark(JsonAnyGetter::class, ENABLED, problems) } == true

/**
 * The names of the functions of this class Jackson takes as an any-getter, by a mark of theirs or of a function they
 * override, that are no property's getter (a Kotlin `fun sku()`): Jackson writes such an any-getter's entries in the
 * place of the property of its name, `sku`, and no key of that property (#7761).
 */
internal fun KSClassDeclaration.jsonAnyGetterNames(problems: MutableList<String>): Set<String> =
    getAllFunctions().filter { jsonAnyGetterAt(it.overriddenChain(), problems) }
        .mapTo(HashSet()) { it.simpleName.asString() }

/**
 * The properties this class's `@JsonIgnoreProperties` names that Jackson writes none of: the class's own, else the
 * nearest supertype's, as Jackson finds a class annotation (#7704), a supertype written through a type alias being the
 * alias's class ([selfAndSupertypes]). When `allowGetters = true`, Jackson still writes the listed properties and the
 * state schema describes them as `readOnly` (#7717), so none are ignored for writing.
 */
internal fun KSClassDeclaration.jsonIgnoredProperties(problems: MutableList<String>): Set<String> {
    val owner = selfAndSupertypes()
        .firstOrNull { it.annotations.any { annotation -> annotation.isOf(JsonIgnoreProperties::class.java.name) } }
        ?: return emptySet()
    val arguments = owner.argumentsOf(JsonIgnoreProperties::class, problems) ?: return emptySet()
    if (arguments.boolean("allowGetters")) return emptySet()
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

/**
 * The `access` of the `@JsonProperty` Jackson takes at this declaration: the one declared last, a bundle's
 * (`@JacksonAnnotationsInside`, at any depth) counted where the bundle stands, as Jackson's collector lets an annotation
 * override one declared before it (`@JsonProperty("pinCode") @Secret` is `Secret`'s, `@Secret @JsonProperty("pinCode")`
 * the rename's); null when there is none.
 */
private fun KSAnnotated.accessMark(problems: MutableList<String>): String? =
    lastJsonProperty(problems) { it.enumName(ACCESS) }

/**
 * The boolean [argument] of [annotation] on this declaration, else that of one bundled via `@JacksonAnnotationsInside`
 * at any depth; null when none is declared.
 */
private fun KSAnnotated.bundledBooleanMark(
    annotation: KClass<out Annotation>,
    argument: String,
    problems: MutableList<String>,
): Boolean? = argumentsOf(annotation, problems)?.boolean(argument)
    ?: annotations.firstNotNullOfOrNull { it.bundledBooleanMark(annotation, argument, problems, emptySet()) }

/** The boolean [argument] of [annotation] this annotation bundles at any depth; null when it bundles none. */
private fun KSAnnotation.bundledBooleanMark(
    annotation: KClass<out Annotation>,
    argument: String,
    problems: MutableList<String>,
    seen: Set<KSDeclaration>,
): Boolean? {
    val bundle = annotationClass()
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.argumentsOf(annotation, problems)?.boolean(argument)
        ?: bundle.annotations.firstNotNullOfOrNull {
            it.bundledBooleanMark(annotation, argument, problems, seen + bundle)
        }
}
