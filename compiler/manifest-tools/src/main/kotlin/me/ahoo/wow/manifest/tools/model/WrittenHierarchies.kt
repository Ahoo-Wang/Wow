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

import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import java.lang.reflect.Modifier

/**
 * The classes the walk ([WrittenModelWalk]) finds a polymorphic value written and read as, through [writing]'s and
 * [reading]'s introspection: its subtypes the writer names, and the one class the reader reads an abstract type as.
 */
internal class WrittenHierarchies(
    private val writing: SerializationContext,
    private val reading: DeserializationContext,
) {
    private val config = writing.config
    private val introspector = config.annotationIntrospector

    /**
     * The classes a value of [type] is written as: [type] itself when it is concrete, and the subtypes the
     * introspector finds (`@JsonSubTypes`, a mix-in's, a sealed type's, and those [property] lists itself), an
     * abstract one by its own, at any depth.
     */
    fun leavesOf(type: Class<*>, property: BeanProperty?): List<Class<*>> =
        (leavesOf(type, HashSet()) + listedOf(type, property).flatMap { leavesOf(it, HashSet()) }).distinct()

    /** The subtypes of [type] that [property] lists itself (`@JsonSubTypes` on the property), in its order. */
    fun listedOf(type: Class<*>, property: BeanProperty?): List<Class<*>> =
        property?.member?.let { attempt { introspector.findSubtypes(config, it) } }.orEmpty()
            .map { it.type }.filter { type.isAssignableFrom(it) }.distinct()

    private fun leavesOf(type: Class<*>, seen: MutableSet<Class<*>>): List<Class<*>> {
        if (!seen.add(type)) return emptyList()
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(writing.constructType(type))
        val subtypes = attempt { introspector.findSubtypes(config, annotated) }.orEmpty()
            .map { it.type }.filter { type.isAssignableFrom(it) }
        return (listOf(type).filterNot(::isAbstract) + subtypes.flatMap { leavesOf(it, seen) }).distinct()
    }

    /**
     * The class the reader reads a value of abstract [type] as, at [property], as its deserializer cache finds it: the
     * property's `@JsonDeserialize(as = …)` where [type] is the property's own type, its `contentAs` where [type] is the
     * content of the property's own container or reference [holder] (not deeper); then the class the reader's
     * configuration maps the type to; then the `as` on that class. None where a deserializer of the property's own (its
     * `using` at its own type, its `contentUsing` at its content) or of the class's own reads it, or where it names no
     * class, an abstract class or a class that is no subtype: Jackson reads such a value nowhere (it cannot construct
     * it, or refuses to narrow the type).
     */
    fun readClassesOf(type: JavaType, property: BeanProperty?, holder: JavaType?): List<Class<*>> {
        val reads = reading.config
        val introspector = reads.annotationIntrospector
        val refined = attempt {
            val member = property?.member
            val own = property?.type
            // None where a deserializer of the property's own reads it, which comes before any `as`.
            val byProperty = when {
                member == null -> type
                holder == null && type == own -> {
                    if (introspector.findDeserializer(reads, member) != null) return@attempt null
                    introspector.refineDeserializationType(reads, member, type)
                }
                holder != null && holder == own -> {
                    if (introspector.findContentDeserializer(reads, member) != null) return@attempt null
                    introspector.refineDeserializationType(reads, member, holder).contentType ?: return@attempt null
                }
                else -> type
            }
            val mapped = if (byProperty.isAbstract) reads.mapAbstractType(byProperty) else byProperty
            val annotated = reads.classIntrospectorInstance().introspectClassAnnotations(mapped)
            if (introspector.findDeserializer(reads, annotated) != null) return@attempt null
            introspector.refineDeserializationType(reads, annotated, mapped)
        } ?: return emptyList()
        return listOf(refined.rawClass).filter { it != type.rawClass && !isAbstract(it) }
    }

    /** Whether [type] is an application's abstract class or interface, whose values are written as their own classes. */
    fun isOpen(type: JavaType): Boolean {
        val raw = type.rawClass
        return !type.isContainerType && !type.isReferenceType && !raw.isPrimitive && !raw.isEnum && isAbstract(raw) &&
            WrittenShapes.UNWALKED_PACKAGES.none { raw.name.startsWith(it) }
    }

    private fun isAbstract(type: Class<*>) = type.isInterface || Modifier.isAbstract(type.modifiers)
}
