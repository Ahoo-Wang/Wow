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

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.classmate.members.ResolvedField
import com.fasterxml.classmate.members.ResolvedMember
import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.github.victools.jsonschema.generator.AnnotationHelper
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.SchemaGeneratorGeneralConfigPart
import com.github.victools.jsonschema.generator.SchemaKeyword
import com.github.victools.jsonschema.module.jackson.JsonUnwrappedDefinitionProvider
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import kotlin.reflect.KClass

/**
 * A class with `@JsonUnwrapped` members as Wow's JSON writes it: its own definition, and for each enabled unwrapped
 * member an `allOf` part, the member type's definition with the member's `prefix` and `suffix` on every name it
 * lists, its `properties` and its `required` alike, through the parts it holds of its own (an unwrapped member of an
 * unwrapped type, whose names Jackson reads with both prefixes). The Jackson module's provider, which this one is
 * asked ahead of, renames the properties only, so a prefixed member's type required names Jackson never writes (#7405).
 *
 * The class's own definition is created past that provider ([general]'s, the providers up to it skipped), as the
 * provider creates it, so it is not asked for the class again.
 *
 * A reference unwrapped stops the generation ([ReferenceTypes]), and so does a value type ([ValueMember]: a value class,
 * generic or not, a class with a `@JsonValue` member): Jackson unwraps an object of properties alone, and writes a value
 * type whole under the property's name, where the definition would put its member's properties, or none (#7819).
 */
internal class UnwrappedMembers(private val general: SchemaGeneratorGeneralConfigPart) : CustomDefinitionProviderV2 {
    /** The Jackson module's provider of unwrapped members, which the class's own definition is created past. */
    private val moduleProvider: CustomDefinitionProviderV2 by lazy {
        general.customDefinitionProviders.last { it is JsonUnwrappedDefinitionProvider }
    }

    override fun provideCustomSchemaDefinition(type: ResolvedType?, context: SchemaGenerationContext): CustomDefinition? {
        // A void method's type is null.
        type ?: return null
        val resolved = context.typeContext.resolveWithMembers(type)
        val unwrapped = (resolved.memberFields.asList() + resolved.memberMethods.asList()).mapNotNull { member ->
            unwrappedOf(member)?.let { member to it }
        }
        if (unwrapped.isEmpty()) {
            return null
        }
        val definition = context.createStandardDefinition(type, moduleProvider)
        val parts = definition.withArray(context.getKeyword(SchemaKeyword.TAG_ALLOF))
        unwrapped.forEach { (member, annotation) ->
            // A reference unwrapped writes what it refers to in its place, which no reference's description is.
            check(!ReferenceTypes.isReference(member.type)) {
                ReferenceTypes.unwrappedStopOf(member.type, "${type.erasedType.name}#${propertyOf(member)}") {
                    context.typeContext.resolve(it)
                }
            }
            // A value type is written whole, under the property's name: Jackson unwraps an object of properties alone.
            valueTypeOf(member)?.let { value ->
                error(
                    "Jackson does not unwrap ${type.erasedType.name}#${propertyOf(member)}, a $value: it writes a value " +
                        "type, a value class or a class with a @JsonValue member, as its member's value under the " +
                        "property's own name, which the build would describe unwrapped: drop @JsonUnwrapped, or unwrap " +
                        "the class its member writes."
                )
            }
            val part = context.createStandardDefinition(member.type, null)
            if (annotation.prefix.isNotEmpty() || annotation.suffix.isNotEmpty()) {
                rename(part, annotation.prefix, annotation.suffix, context)
            }
            parts.add(part)
        }
        return CustomDefinition(definition)
    }

    /** The name of the property [member] is: a field's own, a getter's without its `get` or `is`. */
    private fun propertyOf(member: ResolvedMember<*>): String {
        val name = member.name
        val prefix = listOf(
            "get",
            "is"
        ).firstOrNull { name.startsWith(it) && name.getOrNull(it.length)?.isUpperCase() == true }
        if (member is ResolvedField || prefix == null) return name
        return name.removePrefix(prefix).replaceFirstChar { it.lowercase() }
    }

    /**
     * The value type [member] holds as its author declares it, when it is one ([ValueMember]: a value class, a class
     * or an enumeration with a `@JsonValue` member): its Kotlin type where Kotlin declares the member, which keeps a
     * value class the JVM unboxes, else its JVM type. Null for any other.
     */
    private fun valueTypeOf(member: ResolvedMember<*>): String? {
        // A member of a type parameter is its argument, as the class is used.
        val kotlinType = KotlinMembers.propertyOf(member.rawMember)?.returnType?.takeIf { it.classifier is KClass<*> }
        val declared = (kotlinType?.classifier as? KClass<*>)?.java ?: member.type.erasedType
        ValueMember.of(declared) ?: return null
        return kotlinType?.toString() ?: declared.name
    }

    /** The member's enabled `@JsonUnwrapped`, declared on it or on an annotation it carries; null for none. */
    private fun unwrappedOf(member: ResolvedMember<*>): JsonUnwrapped? =
        AnnotationHelper.resolveAnnotation(member, JsonUnwrapped::class.java) {
            it.annotationClass.java.isAnnotationPresent(JacksonAnnotationsInside::class.java)
        }.filter { it.enabled }.orElse(null)

    /**
     * Each name [schema] lists, and each inlined `allOf` part of it lists, with [prefix] and [suffix]: as written. The
     * properties are all taken before any is set under its new name, which may be another one's old name (`a` and
     * `xa` under the prefix `x`).
     */
    private fun rename(schema: JsonNode, prefix: String, suffix: String, context: SchemaGenerationContext) {
        (schema.get(context.getKeyword(SchemaKeyword.TAG_PROPERTIES)) as? ObjectNode)?.let { properties ->
            val entries = properties.properties().map { (name, value) -> name to value }
            properties.removeAll()
            entries.forEach { (name, value) -> properties.set(prefix + name + suffix, value) }
        }
        (schema.get(context.getKeyword(SchemaKeyword.TAG_REQUIRED)) as? ArrayNode)?.let { required ->
            val names: List<String> = required.values().map { prefix + it.stringValue() + suffix }
            required.removeAll()
            names.forEach { name -> required.add(name) }
        }
        (schema.get(context.getKeyword(SchemaKeyword.TAG_ALLOF)) as? ArrayNode)?.forEach { part ->
            rename(part, prefix, suffix, context)
        }
    }
}
