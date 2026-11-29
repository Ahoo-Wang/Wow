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

package me.ahoo.wow.manifest.tools

import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.MethodScope
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary
import kotlin.reflect.full.primaryConstructor

/**
 * The words of a schema, the two annotation keywords JSON Schema has for them: `title`, the `@Summary` of what the
 * schema describes, and `description`, its `@Description`. Neither stands in for the other, and a blank one is left
 * out; both are trimmed.
 *
 * - A type's are its class's. A command's or an event's `description` is its fragment entry's
 *   ([entryDescription]), which the compiler reads from the `@Description`, else from the KDoc.
 * - A property's are its own, read where each language lets the annotations stand: on a Kotlin property (declared in
 *   the constructor or the body, or computed), on its field (`@field:Summary`), and on a Java field, which a record's
 *   component is annotated as. They are keywords of the property's schema, beside its `$ref` when its type is a
 *   definition: JSON Schema 2020-12 reads both, so the property's words hold where it is used and the type's stay in
 *   its definition. Where the type is written in place, the property's replace the type's keyword by keyword
 *   ([inPlace]).
 * - Swagger's `@Schema` (`io.swagger.v3.oas.annotations.media.Schema`) is a second source of the same two words, for
 *   code that carried them before Wow 10: its `title` is the summary and its `description` the description of the
 *   element it stands on, where Wow's own annotation is absent or blank. Nothing else of it is read, and it is found
 *   by its name, so no build needs swagger. On a property it is read wherever Kotlin and Java put it: the field
 *   (`@field:Schema`, a bare `@Schema` on a body property, a Java field or record component), the getter
 *   (`@get:Schema`, a Java getter) and the primary constructor's parameter (a bare `@Schema` on a Kotlin constructor
 *   property). On a class it is the class's own: `@Schema` is inherited by a subclass, whose schema it does not
 *   describe.
 *
 * Words are no contract: the compatibility gate reads neither keyword ([SchemaShapes.ANNOTATIONS]).
 */
internal object SchemaWords {
    const val TITLE = "title"
    const val DESCRIPTION = "description"

    /** Swagger's schema annotation, by name: Wow depends on no swagger artifact. */
    private const val SWAGGER_SCHEMA = "io.swagger.v3.oas.annotations.media.Schema"

    /**
     * Resolves both keywords of types and members from Wow's annotations. Called ahead of the Jackson module, whose
     * `@JsonClassDescription` and `@JsonPropertyDescription` describe what Wow's annotations do not.
     */
    fun applyTo(builder: SchemaGeneratorConfigBuilder) {
        builder.forTypesInGeneral()
            .withTitleResolver { scope -> summary(scope.type.erasedType.declaredAnnotations.asList()) }
            .withDescriptionResolver { scope -> description(scope.type.erasedType.declaredAnnotations.asList()) }
        builder.forFields()
            .withTitleResolver { summary(annotationsOf(it)) }
            .withDescriptionResolver { description(annotationsOf(it)) }
        builder.forMethods()
            .withTitleResolver { summary(annotationsOf(it)) }
            .withDescriptionResolver { description(annotationsOf(it)) }
    }

    /**
     * The [schema] of a command or an event, described as its fragment [entry] says, ahead of its class's own
     * description as the entry always was. An entry that only repeats the summary, which the compiler falls back to
     * and the schema already carries as its `title`, describes nothing more and is left out.
     */
    fun entryDescription(schema: Map<String, Any?>, entry: String): Map<String, Any?> =
        if (schema[TITLE] == entry) schema else schema + (DESCRIPTION to entry)

    /**
     * [schema] with each property's words written into its type's schema where that stands in place. The generator
     * writes a member's keyword that its type's schema has too as a conjunction of the two,
     * `{"allOf": [<the type's>, {"description": …}]}`; for the words the property's replaces the type's, so a property
     * is one plain schema whether its type is written in place or referred to. A conjunction whose parts differ in
     * any other keyword, a bound each of them sets, keeps both.
     */
    @Suppress("UNCHECKED_CAST")
    fun inPlace(schema: Map<String, Any?>): Map<String, Any?> = folded(schema) as Map<String, Any?>

    private fun folded(node: Any?): Any? = when (node) {
        is Map<*, *> -> {
            val written = node.entries.associate { (key, value) -> key.toString() to folded(value) }
            // The generator's conjunction is the schema's one keyword, of two parts: the type's, then the property's.
            val parts = (written[SchemaShapes.ALL_OF] as? List<*>)?.takeIf { written.size == 1 && it.size == 2 }
            val type = parts?.first() as? Map<*, *>
            val own = parts?.last() as? Map<*, *>
            if (type != null && own != null && sameButWords(type, own)) type + own else written
        }

        is List<*> -> node.map(::folded)
        else -> node
    }

    /** Whether every keyword both [type] and [own] have is a word, or the same in both. */
    private fun sameButWords(type: Map<*, *>, own: Map<*, *>): Boolean =
        own.all { (keyword, value) -> keyword !in type || keyword == TITLE || keyword == DESCRIPTION || type[keyword] == value }

    /**
     * The summary the [annotations] of one element declare, a class's or a property's: the first that says something.
     * Every source of a summary is read here, so a type and a property take theirs by one rule.
     */
    private fun summary(annotations: List<Annotation>): String? =
        annotations.firstNotNullOfOrNull { words((it as? Summary)?.value) } ?: swagger(annotations, "title")

    /** The description the [annotations] of one element declare, as [summary] reads the summary. */
    private fun description(annotations: List<Annotation>): String? =
        annotations.firstNotNullOfOrNull { words((it as? Description)?.value) } ?: swagger(annotations, "description")

    /**
     * What swagger's `@Schema` among [annotations] says by its [attribute], `title` or `description`: the first that
     * says something. The annotation is told by its name and read by reflection, so nothing here needs its class.
     */
    private fun swagger(annotations: List<Annotation>, attribute: String): String? =
        annotations.filter { it.annotationClass.java.name == SWAGGER_SCHEMA }.firstNotNullOfOrNull { schema ->
            words(schema.annotationClass.java.getMethod(attribute).invoke(schema) as String)
        }

    /**
     * The annotations of [member]'s property, wherever a language puts one: the Kotlin property's and its parameter's
     * in the primary constructor ([kotlinAnnotations]), its field's and its getter's. None for the items of a
     * container, which the generator asks of the container's member: the words are the property's, not each item's.
     */
    private fun annotationsOf(member: MemberScope<*, *>): List<Annotation> {
        if (member.isFakeContainerItemScope) return emptyList()
        val field = (member as? FieldScope)?.rawMember?.annotations.orEmpty()
        val getter = if (member is FieldScope) member.findGetter()?.rawMember else (member as MethodScope).rawMember
        return kotlinAnnotations(member) + field + getter?.annotations.orEmpty()
    }

    /**
     * What only Kotlin reflection finds of [member]'s property: the annotations of the property itself, where Kotlin
     * puts Wow's own, and of its parameter in the primary constructor, where it puts a bare `@Schema` of a constructor
     * property. None for a member of a Java class, or of one Kotlin reflection cannot read ([KotlinMembers]).
     */
    private fun kotlinAnnotations(member: MemberScope<*, *>): List<Annotation> {
        val property = KotlinMembers.propertyOf(member) ?: return emptyList()
        val constructor = member.declaringType.erasedType.kotlin.primaryConstructor
        val parameter = constructor?.parameters?.firstOrNull { it.name == property.name }
        return property.annotations + parameter?.annotations.orEmpty()
    }

    private fun words(value: String?): String? = value?.trim()?.ifEmpty { null }
}
