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

package me.ahoo.wow.manifest.tools.probe

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor

/**
 * A walk through everything Wow's state mapper writes of a class ([StateJson.mapper]): its properties, the elements,
 * keys and values of its containers, the type arguments of a platform type, and the classes a value of a polymorphic
 * type is written as ([PolymorphicTypes.subtypesOf], and those a property lists itself). [visit] is told each class
 * met, with the path to it from the
 * root (`a.Order.lines[].sku`, `a.Order{}`, `a.Order.shape<Circle>`), and answers whether to go no deeper.
 */
internal class WrittenTypes(private val visit: (step: Step) -> Boolean) {
    /**
     * A class the walk meets: its [type], the [path] to it, and the [property] whose value, or whose container's
     * element, key or value, it is, as `<declaring class>#<name>` (`wow { schemaOverrides }`'s key of a property); null
     * for the root and a polymorphic type's subtype. On the property's own step, the type id the property declares
     * itself ([typeId], `@JsonTypeInfo` on the property), whether it lists subtypes ([listsSubtypes]), and the
     * property's Jackson [member]. [subtype] marks a step descending into a polymorphic subtype; [content] marks an
     * element, map value or referent whose enclosing property declared `@JsonTypeInfo` itself. On the property's step
     * and its elements' and values', the [format] Jackson writes the value in, the property's `@JsonFormat` over its
     * class's, when it sets a shape or a pattern; null otherwise.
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

    /** The types walked, each with the subtypes a property listed for it, which a walk of the type alone misses. */
    private val seen = HashSet<Pair<JavaType, List<Class<*>>>>()

    /** Walks what is written of [root], its paths starting at [path]. */
    fun walk(root: Class<*>, path: String = root.name) = walk(StateJson.mapper.constructType(root), path, null)

    /**
     * Walks [type] at [path], the value of [property] or its container's element or value, which [written] declares
     * when it is the property's own step; [listed] are the subtypes the property lists itself (`@JsonSubTypes` on it),
     * which Jackson writes its value, or its container's elements or values, as, beside its type's own.
     */
    private fun walk(
        type: JavaType,
        path: String,
        property: String?,
        written: Written? = null,
        listed: List<Class<*>> = written?.subtypes.orEmpty(),
        format: JsonFormat.Value? = written?.format,
        subtype: Boolean = false,
        typed: Boolean = false,
    ) {
        val rawClass = type.rawClass
        val step = Step(
            type = rawClass,
            path = path,
            property = property,
            typeId = written?.typeId,
            listsSubtypes = written?.subtypes != null,
            format = format,
            member = written?.member,
            subtype = subtype,
            content = typed,
        )
        when {
            visit(step) -> Unit
            type.isArrayType || type.isCollectionLikeType ->
                walk(
                    type.contentType,
                    "$path[]",
                    property,
                    listed = listed,
                    format = format,
                    typed = written?.hasTypeInfo == true,
                )

            type.isMapLikeType -> {
                // A key is written as text, never as a bean or with the property's format (#7840).
                walk(
                    type.contentType,
                    "$path{}",
                    property,
                    listed = listed,
                    format = format,
                    typed = written?.hasTypeInfo == true,
                )
            }

            type.isPrimitive || rawClass.isEnum || !seen.add(type to listed) -> Unit
            else -> {
                val unwalked = UNWALKED_PACKAGES.any { rawClass.name.startsWith(it) }
                val subtypes = listed + if (unwalked) emptyList() else PolymorphicTypes.subtypesOf(rawClass)
                for (sub in subtypes.distinct()) {
                    // With the type's arguments bound, as a value of `Result<Money>` is an `Ok<Money>`.
                    val specialized = StateJson.mapper.typeFactory.constructSpecializedType(type, sub)
                    walk(specialized, "$path<${sub.simpleName}>", null, subtype = true)
                }
                if (unwalked) {
                    walkUnwalked(type, path, property, format, typed || written?.hasTypeInfo == true)
                } else {
                    propertiesOf(type).forEach { (name, written) ->
                        walk(written.type, "$path.$name", "${written.declaring.name}#$name", written)
                    }
                }
            }
        }
    }

    private fun walkUnwalked(
        type: JavaType,
        path: String,
        property: String?,
        format: JsonFormat.Value?,
        typed: Boolean,
    ) {
        // A reference's content is written in the property's format, an `Optional<Instant>`'s instant say.
        val content = format.takeIf { type.isReferenceType }
        val refTyped = type.isReferenceType && typed
        type.bindings.typeParameters.forEach {
            walk(it, path, property, format = content, typed = refTyped)
        }
    }

    /**
     * A property's [type], the class that declares it, the type id it declares itself and the [subtypes] it lists
     * itself (null when it carries no `@JsonSubTypes`).
     */
    private data class Written(
        val type: JavaType,
        val declaring: Class<*>,
        val typeId: JsonTypeInfo?,
        val subtypes: List<Class<*>>?,
        val format: JsonFormat.Value?,
        val member: AnnotatedMember,
        val hasTypeInfo: Boolean,
    )

    /** The properties Wow's state mapper writes of [type], with their types; none when it is no object. */
    private fun propertiesOf(type: JavaType): Map<String, Written> {
        val config = StateJson.mapper.serializationConfig()
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(type)
        // A @JsonFilter class (only reached here when explicitly declared in schemaOverrides) throws on format-visitor
        // resolution because no FilterProvider is configured at build time.
        if (config.annotationIntrospector.findFilterId(config, annotated) != null) return emptyMap()
        val properties = LinkedHashMap<String, Written>()
        StateJson.mapper.acceptJsonFormatVisitor(
            type,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor =
                    object : JsonObjectFormatVisitor.Base(context) {
                        override fun property(prop: BeanProperty) {
                            properties[prop.name] = writtenOf(prop, context.config)
                        }

                        override fun optionalProperty(prop: BeanProperty) {
                            properties[prop.name] = writtenOf(prop, context.config)
                        }
                    }
            },
        )
        return properties
    }

    private fun writtenOf(prop: BeanProperty, config: SerializationConfig): Written = Written(
        prop.type,
        prop.member.declaringClass,
        prop.getAnnotation(JsonTypeInfo::class.java),
        prop.getAnnotation(JsonSubTypes::class.java)?.value?.map { it.value.java },
        // The property's own @JsonFormat, with the mapper's configured override for its class, as Jackson finds it;
        // FormatShapes.formatOf merges the class's own under it.
        prop.findPropertyFormat(config, prop.type.rawClass)
            .takeIf { it.shape != JsonFormat.Shape.ANY || it.hasPattern() },
        prop.member,
        config.annotationIntrospector.findPolymorphicTypeInfo(config, prop.member) != null,
    )

    private companion object {
        val UNWALKED_PACKAGES = WrittenShapes.UNWALKED_PACKAGES
    }
}
