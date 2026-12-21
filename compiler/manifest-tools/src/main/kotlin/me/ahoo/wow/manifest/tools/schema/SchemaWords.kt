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

import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.reflect.KProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter

/**
 * The words of a schema, the two annotation keywords JSON Schema has for them: `title`, the `@Summary` of what the
 * schema describes, and `description`, its `@Description`. Neither stands in for the other, and a blank one is left
 * out; both are trimmed.
 *
 * - A type's are its class's. A command's or an event's `description` is its fragment entry's
 *   ([entryDescription]), which the compiler reads from the `@Description`, else from the KDoc.
 * - A property's are its own, read where each language lets the annotations stand: on a Kotlin property (declared in
 *   the constructor or the body, or computed), on its field (`@field:Summary`), and on a Java field, which a record's
 *   component is annotated as. Where the declaring member does not provide a summary or description, it falls back
 *   independently to overridden or matching non-private property/getter declarations across the target class's
 *   supertypes (superclasses and interfaces, transitively, in BFS order), so a concrete class takes precedence over
 *   superclasses and interfaces, a direct interface over its superinterfaces, and an inherited `final` property
 *   (such as `TreeState.children`) inherits words declared on an interface the target class implements. They are
 *   keywords of the property's schema, beside its `$ref` when its type is a definition: JSON Schema 2020-12 reads
 *   both, so the property's words hold where it is used and the type's stay in its definition. Where the type is
 *   written in place, the property's replace the type's keyword by keyword ([inPlace]).
 * - Swagger's `@Schema` (`io.swagger.v3.oas.annotations.media.Schema`) is a second source of the same two words, for
 *   code that carried them before Wow 10: its `title` is the summary and its `description` the description of the
 *   element it stands on, where Wow's own annotation is absent or blank on that same declaration. Nothing else of it
 *   is read, and it is found by its name, so no build needs swagger. On a property it is read wherever Kotlin and Java
 *   put it: the field (`@field:Schema`, a bare `@Schema` on a body property, a Java field or record component), the
 *   getter (`@get:Schema`, a Java getter) and the primary constructor's parameter (a bare `@Schema` on a Kotlin
 *   constructor property). On a class it is the class's own: `@Schema` is inherited by a subclass, whose schema it
 *   does not describe.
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
            .withTypeAttributeOverride { attributes, scope, _ ->
                writeEnumDescriptions(attributes, scope.type.erasedType)
            }
        builder.forFields()
            .withTitleResolver { wordOf(it, ::summary) }
            .withDescriptionResolver { wordOf(it, ::description) }
        builder.forMethods()
            .withTitleResolver { wordOf(it, ::summary) }
            .withDescriptionResolver { wordOf(it, ::description) }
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
     * Writes `x-wow-enum-descriptions` onto an enum type's schema for every constant listed in `enum` or `const` that
     * carries `@Description`, `@Schema(description = ...)`, `@Summary` or `@Schema(title = ...)`, keyed by its wire
     * value so property-level descriptions never shadow per-value enum descriptions.
     */
    private fun writeEnumDescriptions(attributes: ObjectNode, type: Class<*>) {
        if (!type.isEnum) return
        val listed = listedWireKeys(attributes)
        if (listed.isEmpty()) return
        val descriptions = linkedMapOf<String, String>()
        type.enumConstants.orEmpty().forEach { constant ->
            val enumConstant = constant as Enum<*>
            val annotations = type.getDeclaredField(enumConstant.name).declaredAnnotations.asList()
            val text = description(annotations) ?: summary(annotations) ?: return@forEach
            val key = wireKeyOf(StateJson.mapper.valueToTree(enumConstant))
            if (key in listed) descriptions[key] = text
        }
        if (descriptions.isEmpty()) return
        val target = attributes.putObject(SchemaDialect.ENUM_DESCRIPTIONS)
        descriptions.forEach(target::put)
    }

    private fun listedWireKeys(attributes: ObjectNode): Set<String> {
        val enumNode = attributes.get(SchemaShapes.ENUM) as? ArrayNode
        if (enumNode != null) {
            return enumNode.mapTo(linkedSetOf(), ::wireKeyOf)
        }
        return attributes.get(SchemaShapes.CONST)?.let { setOf(wireKeyOf(it)) } ?: emptySet()
    }

    private fun wireKeyOf(node: JsonNode): String = if (node.isString) node.asString() else node.toString()

    /**
     * What swagger's `@Schema` among [annotations] says by its [attribute], `title` or `description`: the first that
     * says something. The annotation is told by its name and read by reflection, so nothing here needs its class.
     */
    private fun swagger(annotations: List<Annotation>, attribute: String): String? =
        annotations.filter { it.annotationClass.java.name == SWAGGER_SCHEMA }.firstNotNullOfOrNull { schema ->
            words(schema.annotationClass.java.getMethod(attribute).invoke(schema) as String)
        }

    /**
     * Resolves one word (`title` or `description`) of [member]'s property by [read], nearest declaration first across
     * the target class and its supertypes (superclasses and interfaces, transitively, in BFS order). Each type's
     * annotations are evaluated as a unit so a nearer `@Schema` still wins over a further `@Summary`/`@Description`,
     * while `title` and `description` fall back independently when absent or blank. None for the items of a container,
     * which the generator asks of the container's member: the words are the property's, not each item's.
     */
    private fun wordOf(member: MemberScope<*, *>, read: (List<Annotation>) -> String?): String? {
        if (member.isFakeContainerItemScope) return null
        return candidateAnnotations(member).firstNotNullOfOrNull(read)
    }

    /**
     * The annotations of [member]'s property at each type in the target class's hierarchy, nearest first and each type
     * once. A field with no getter cannot override or implement a supertype member and contributes only its own
     * annotations.
     */
    private fun candidateAnnotations(member: MemberScope<*, *>): Sequence<List<Annotation>> {
        val getter = getterOf(member) ?: return sequenceOf(ownAnnotations(member, null))
        val declaring = member.declaringType.erasedType
        val target = member.declarationDetails.schemaTargetType.erasedType
        val propertyName = KotlinMembers.nameOf(member)
        val fieldName = (member as? FieldScope)?.declaredName
        val hierarchy = sequenceOf(target) + OverriddenMembers.supertypes(target).asSequence()
        return hierarchy.map { type ->
            if (type == declaring) {
                ownAnnotations(member, getter)
            } else {
                memberAnnotationsOf(type, getter.name, fieldName, propertyName)
            }
        }
    }

    /**
     * The getter or Java record component accessor of [member]'s property; null for a field without one.
     */
    private fun getterOf(member: MemberScope<*, *>): Method? = when (member) {
        is FieldScope -> KotlinMembers.getterOf(member)
            ?: member.declaringType.erasedType.takeIf(Class<*>::isRecord)
                ?.let { OverriddenMembers.getterAmong(it.declaredMethods.asList(), member.declaredName) }

        else -> KotlinMembers.getterOf(member)
    }

    /**
     * The annotations of [member]'s property on its declaring class, wherever a language puts one: the Kotlin
     * property's and its parameter's in the primary constructor ([kotlinAnnotations]), its field's and its getter's.
     */
    private fun ownAnnotations(member: MemberScope<*, *>, getter: Method?): List<Annotation> {
        val field = (member as? FieldScope)?.rawMember?.annotations.orEmpty()
        return kotlinAnnotations(member.declaringType.erasedType, KotlinMembers.propertyOf(member)) +
            field + getter?.annotations.orEmpty()
    }

    /**
     * The annotations of the non-private property or getter declared on [type] corresponding to a member with
     * [getterName], optional [fieldName], and [propertyName]; empty when [type] declares none.
     */
    private fun memberAnnotationsOf(
        type: Class<*>,
        getterName: String,
        fieldName: String?,
        propertyName: String,
    ): List<Annotation> {
        val property = kotlinPropertyOf(type, propertyName, getterName)
        if (property != null) {
            return kotlinAnnotations(type, property) +
                property.javaField?.annotations.orEmpty() +
                property.javaGetter?.annotations.orEmpty()
        }
        val overridden = OverriddenMembers.getterAmong(type.declaredMethods.asList(), getterName)
            ?: return emptyList()
        val backing = fieldName?.let { name ->
            type.declaredFields.firstOrNull { it.name == name && !Modifier.isStatic(it.modifiers) }
        }
        return backing?.annotations.orEmpty().asList() + overridden.annotations.asList()
    }

    /**
     * The non-private Kotlin property declared on [type] matching [propertyName] or [getterName]; null for a Java
     * type, one Kotlin reflection cannot read, or when [type] declares none.
     */
    private fun kotlinPropertyOf(type: Class<*>, propertyName: String, getterName: String): KProperty<*>? =
        runCatching {
            type.takeIf { it.isAnnotationPresent(Metadata::class.java) }?.kotlin?.declaredMemberProperties
                ?.firstOrNull { property ->
                    property.visibility != KVisibility.PRIVATE &&
                        (property.name == propertyName || property.javaGetter?.name == getterName)
                }
        }.getOrNull()

    /**
     * What only Kotlin reflection finds of [property] on [owner]: the annotations of the property itself, where Kotlin
     * puts Wow's own, and of its parameter in the primary constructor, where it puts a bare `@Schema` of a constructor
     * property. None when [property] is null.
     */
    private fun kotlinAnnotations(owner: Class<*>, property: KProperty<*>?): List<Annotation> {
        property ?: return emptyList()
        val parameter = owner.kotlin.primaryConstructor?.parameters?.firstOrNull { it.name == property.name }
        return property.annotations + parameter?.annotations.orEmpty()
    }

    private fun words(value: String?): String? = value?.trim()?.ifEmpty { null }
}
