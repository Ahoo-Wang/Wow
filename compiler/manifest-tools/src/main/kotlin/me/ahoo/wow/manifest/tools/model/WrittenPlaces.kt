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

package me.ahoo.wow.manifest.tools.model

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember

/**
 * The paths from a class to everything Wow's state mapper writes of it ([StateJson.mapper]): its properties, as the
 * shared model has them ([DeclaredProperties] of [models]), the elements and values of its containers, the type
 * arguments of a platform type, and the classes a value of a polymorphic type is written as
 * ([TypeIds.subtypesOf], and those a property lists itself). [visit] is told each class met, with the path to
 * it from the root (`a.Order.lines[].sku`, `a.Order{}`, `a.Order.shape<Circle>`), and answers whether to go no deeper.
 */
internal class WrittenPlaces(models: WrittenModels, private val visit: (step: Step) -> Boolean) {
    /**
     * A class met: its [type], the [path] to it, and the [property] whose value, or whose container's element or value,
     * it is, as `<declaring class>#<declared name>` (`wow { schemaOverrides }`'s key of a property, whatever name it is
     * written under in the [path]); null for the root and a polymorphic type's subtype. On the property's own step, the
     * type id the property declares itself ([typeId], `@JsonTypeInfo` on the property), whether it lists subtypes
     * ([listsSubtypes]), and the property's Jackson [member]. [subtype] marks a step descending into a polymorphic
     * subtype; [content] marks an element, map value or referent whose enclosing property declared `@JsonTypeInfo`
     * itself. On the property's step and its elements' and values', the [format] Jackson writes the value in, the
     * property's `@JsonFormat` over its class's, when it sets a shape or a pattern; null otherwise.
     */
    data class Step(
        val type: Class<*>,
        val path: String,
        val property: String?,
        val typeId: JsonTypeInfo?,
        val listsSubtypes: Boolean,
        val format: JsonFormat.Value? = null,
        val member: AnnotatedMember? = null,
        val subtype: Boolean = false,
        val content: Boolean = false,
    )

    private val properties = DeclaredProperties(models)

    /** The types walked, each with the subtypes a property listed for it, which a walk of the type alone misses. */
    private val seen = HashSet<Pair<JavaType, List<Class<*>>>>()

    /** Walks what is written of [root], its paths starting at [path]. */
    fun walk(root: Class<*>, path: String = root.name) = walk(StateJson.mapper.constructType(root), path, null)

    /**
     * Walks [type] at [path], the value of [property] or its container's element or value, which [marks] tells of when
     * it is the property's own step; [listed] are the subtypes the property lists itself (`@JsonSubTypes` on it), which
     * Jackson writes its value, or its container's elements or values, as, beside its type's own.
     */
    private fun walk(
        type: JavaType,
        path: String,
        property: String?,
        marks: Marks? = null,
        listed: List<Class<*>> = marks?.subtypes.orEmpty(),
        format: JsonFormat.Value? = marks?.format,
        subtype: Boolean = false,
        typed: Boolean = false,
    ) {
        val rawClass = type.rawClass
        val step = Step(
            type = rawClass,
            path = path,
            property = property,
            typeId = marks?.typeId,
            listsSubtypes = marks?.subtypes != null,
            format = format,
            member = marks?.member,
            subtype = subtype,
            content = typed,
        )
        fun walkContent(at: String) =
            walk(type.contentType, at, property, listed = listed, format = format, typed = marks?.hasTypeInfo == true)
        when {
            visit(step) -> Unit
            type.isArrayType || type.isCollectionLikeType -> walkContent("$path[]")
            // A key is written as text, never as a bean or with the property's format (#7840).
            type.isMapLikeType -> walkContent("$path{}")
            type.isPrimitive || rawClass.isEnum || !seen.add(type to listed) -> Unit
            else -> walkClass(type, path, property, listed, format, typed || marks?.hasTypeInfo == true)
        }
    }

    /** Walks the subtypes of [type], then its type arguments where it is a platform's, else its properties. */
    private fun walkClass(
        type: JavaType,
        path: String,
        property: String?,
        listed: List<Class<*>>,
        format: JsonFormat.Value?,
        typed: Boolean,
    ) {
        val rawClass = type.rawClass
        val unwalked = WrittenShapes.UNWALKED_PACKAGES.any { rawClass.name.startsWith(it) }
        val subtypes = listed + if (unwalked) emptyList() else TypeIds.subtypesOf(rawClass)
        for (sub in subtypes.distinct()) {
            // With the type's arguments bound, as a value of `Result<Money>` is an `Ok<Money>`.
            val specialized = StateJson.mapper.typeFactory.constructSpecializedType(type, sub)
            walk(specialized, "$path<${sub.simpleName}>", null, subtype = true)
        }
        if (unwalked) {
            // A reference's content is written in the property's format, an `Optional<Instant>`'s instant say.
            val content = format.takeIf { type.isReferenceType }
            val refTyped = type.isReferenceType && typed
            type.bindings.typeParameters.forEach { walk(it, path, property, format = content, typed = refTyped) }
        } else {
            properties.of(type).forEach { written ->
                // The path has the name written in the JSON, the key the declared one, as the schema is declared by.
                val declaredName = written.property?.internalName ?: written.name
                val key = "${written.declaring.name}#$declaredName".takeIf {
                    written.property?.unwrapped == null && WrittenShapes.isOwn(written.declaring)
                }
                walk(written.type, "$path.${written.name}", key, marksOf(written.property))
            }
        }
    }

    /**
     * What a property's own annotations say of its value: the type id it declares, the [subtypes] it lists (null when it
     * carries no `@JsonSubTypes`), the [format] it is written in, and the [member] that holds them.
     */
    private class Marks(
        val typeId: JsonTypeInfo?,
        val subtypes: List<Class<*>>?,
        val format: JsonFormat.Value?,
        val member: AnnotatedMember?,
        val hasTypeInfo: Boolean,
    )

    private fun marksOf(property: WrittenNode.Property?): Marks {
        val member = property?.accessor ?: return Marks(null, null, null, null, false)
        val config = StateJson.mapper.serializationConfig()
        return Marks(
            member.getAnnotation(JsonTypeInfo::class.java),
            member.getAnnotation(JsonSubTypes::class.java)?.value?.map { it.value.java },
            // FormatShapes.formatOf merges the class's own under it.
            property.format,
            member,
            config.annotationIntrospector.findPolymorphicTypeInfo(config, member) != null,
        )
    }
}
