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
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor

/**
 * What Wow's JSON writes of a declared type by its own serializer, the untyped `@JsonSubTypes` a property lists, and
 * the bounded stack of declared types [UnwrittenReads]'s walk is in while keeping `main`'s descents
 * ([UnwrittenReads.KeptAtMain.OWN_DECLARATIONS], [UnwrittenReads.KeptAtMain.DECLARED_VALUES],
 * [UnwrittenReads.KeptAtMain.OWN_SUBTYPES], [UnwrittenReads.KeptAtMain.UNTYPED_SUBTYPES]).
 */
internal class DeclaredWrites(
    private val writing: SerializationContext,
    private val lookups: WrittenLookups,
) {
    private val writtenBy = HashMap<JavaType, Map<String, BeanProperty>>()

    // The declared types whose values the walk is in, outermost first: it goes into none of them again, nor, but where
    // its member declares it over no type variable, a deeper one of its class ([DeeperTypes]), which a class whose
    // arguments grow at each level writes, since the last such fixed type ([sinceFixed], its index).
    private val declaredTypes = ArrayList<JavaType>()
    private var sinceFixed = 0

    /**
     * What Wow's JSON writes of [type] by its own serializer, each name's writer, as its writers told this check
     * before, which walked it below a value read as another class: an unwrapped value's properties in its place,
     * under the names written there, and no any-getter's entries; where it is written as another object, by its
     * `@JsonValue` or its class's converter, that object's, as its serializer hands the visit on. None where it
     * writes no properties, or Jackson refuses to build its serializer or what it unwraps.
     */
    fun of(type: JavaType): Map<String, BeanProperty> = writtenBy.getOrPut(type) {
        val serializer = lookups.plainOf(type) ?: return@getOrPut emptyMap()
        val written = LinkedHashMap<String, BeanProperty>()
        val properties = object : JsonObjectFormatVisitor.Base(writing) {
            override fun property(prop: BeanProperty) {
                written[prop.name] = prop
            }

            override fun optionalProperty(prop: BeanProperty) {
                written[prop.name] = prop
            }
        }
        val visitor = object : JsonFormatVisitorWrapper.Base(writing) {
            override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor = properties
        }
        lookups.built { serializer.acceptJsonFormatVisitor(visitor, type) }?.let { written }.orEmpty()
    }

    /**
     * Enters [type] once on the way down ([declaredTypes]): where it is not in it already, and, but where its member
     * declares it over no type variable ([fixed]), as `main` went into each type once, not in a deeper one of its class
     * ([DeeperTypes]) the walk went into since the last such fixed type, which holds no argument of a type above it.
     */
    fun enter(type: JavaType, fixed: Boolean, block: () -> Unit) {
        val held = if (fixed) {
            declaredTypes.any { it == type }
        } else {
            declaredTypes.subList(sinceFixed, declaredTypes.size).any { DeeperTypes.isAtLeast(type, it) }
        }
        if (!held) {
            val outer = sinceFixed
            if (fixed) sinceFixed = declaredTypes.size
            holding(type, block)
            sinceFixed = outer
        }
    }

    /** [block] walked with [type] held among the declared types the walk is in ([declaredTypes]). */
    fun holding(type: JavaType, block: () -> Unit) {
        declaredTypes += type
        block()
        declaredTypes.removeAt(declaredTypes.lastIndex)
    }

    /**
     * Subtypes a concrete [type] with no type id lists itself (`@JsonSubTypes`), empty for platform types or types with
     * a type serializer.
     */
    fun untypedClassSubtypesOf(type: JavaType): List<Class<*>> {
        if (WrittenShapes.UNWALKED_PACKAGES.any { type.rawClass.name.startsWith(it) } ||
            attempt { writing.findTypeSerializer(type) } != null
        ) {
            return emptyList()
        }
        return PolymorphicTypes.subtypesOf(type.rawClass)
    }

    /**
     * The writing member of [property] on [owner] and the `@JsonSubTypes` it lists on a concrete type with no type id,
     * read from Jackson's bean description without invoking the format visitor; null when none are listed. Matches by
     * wire name first and falls back to [WrittenNode.Property.internalName] for prefixed/suffixed unwrapped properties.
     */
    fun untypedSubtypesOf(owner: JavaType, property: WrittenNode.Property): Pair<AnnotatedMember, List<Class<*>>>? {
        val properties = attempt { writing.introspectBeanDescription(owner).findProperties() }.orEmpty()
        val member = (
            properties.firstOrNull { it.name == property.name }
                ?: properties.firstOrNull { it.internalName == property.internalName }
            )?.accessor ?: return null
        val listed = attempt { writing.annotationIntrospector.findSubtypes(writing.config, member) }
            .orEmpty().map { it.type }
        return if (listed.isEmpty()) null else member to listed
    }

    companion object {
        /** The subtypes this check found of [type] before, at any depth: a sealed type's, and its own listed ones. */
        fun ownLeavesOf(type: Class<*>, seen: MutableSet<Class<*>> = HashSet()): Set<Class<*>> {
            if (!seen.add(type)) return emptySet()
            return PolymorphicTypes.subtypesOf(type).flatMapTo(HashSet()) { ownLeavesOf(it, seen) + it }
        }

        /** Whether [node], or the content of any containers or references it wraps, is a union. */
        fun isUnionContent(node: WrittenNode): Boolean = when (node) {
            is WrittenNode.Union -> true
            is WrittenNode.Array -> isUnionContent(node.element)
            is WrittenNode.Map -> isUnionContent(node.value)
            is WrittenNode.Reference -> isUnionContent(node.content)
            else -> false
        }
    }
}
