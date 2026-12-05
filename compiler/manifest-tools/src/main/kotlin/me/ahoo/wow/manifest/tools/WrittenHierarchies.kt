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

import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import java.lang.reflect.Modifier

/**
 * The classes the walk ([WrittenModelWalk]) finds a polymorphic value written as, through [writing]'s introspection:
 * its subtypes the writer names.
 */
internal class WrittenHierarchies(private val writing: SerializationContext) {
    private val config = writing.config
    private val introspector = config.annotationIntrospector

    /**
     * The classes a value of [type] is written as: [type] itself when it is concrete, and the subtypes the
     * introspector finds (`@JsonSubTypes`, a mix-in's, a sealed type's, and those [property] lists itself), an
     * abstract one by its own, at any depth.
     */
    fun leavesOf(type: Class<*>, property: BeanProperty?): List<Class<*>> {
        val listed = property?.member?.let { attempt { introspector.findSubtypes(config, it) } }.orEmpty()
        return (
            leavesOf(type, HashSet()) + listed.map { it.type }.filter { type.isAssignableFrom(it) }
                .flatMap { leavesOf(it, HashSet()) }
            ).distinct()
    }

    private fun leavesOf(type: Class<*>, seen: MutableSet<Class<*>>): List<Class<*>> {
        if (!seen.add(type)) return emptyList()
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(writing.constructType(type))
        val subtypes = attempt { introspector.findSubtypes(config, annotated) }.orEmpty()
            .map { it.type }.filter { type.isAssignableFrom(it) }
        return (listOf(type).filterNot(::isAbstract) + subtypes.flatMap { leavesOf(it, seen) }).distinct()
    }

    /** Whether [type] is an application's abstract class or interface, whose values are written as their own classes. */
    fun isOpen(type: JavaType): Boolean {
        val raw = type.rawClass
        return !type.isContainerType && !type.isReferenceType && !raw.isPrimitive && !raw.isEnum && isAbstract(raw) &&
            WrittenShapes.UNWALKED_PACKAGES.none { raw.name.startsWith(it) }
    }

    private fun isAbstract(type: Class<*>) = type.isInterface || Modifier.isAbstract(type.modifiers)
}
