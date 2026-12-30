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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.AnnotatedMember

/**
 * Polymorphic type-id and subtype facts read from Jackson annotations and Kotlin/Java sealed hierarchies: which
 * supertype declares `@JsonTypeInfo` ([idOwnerOf]), which subtypes a type declares or permits ([subtypesOf],
 * [sealedSubclasses], [leavesOf]), and whether Jackson reads any subtype under more than one type id
 * ([multiTypeIdProblemsFor], #11116).
 */
internal object TypeIds {
    /**
     * The class that declares the type id of [type], found as Jackson finds a class annotation: on [type], else on its
     * interfaces, each before its own superinterfaces, else on its superclass, in the same order; null for none.
     */
    fun idOwnerOf(type: Class<*>): Class<*>? =
        supertypesOf(type).firstOrNull { it.isAnnotationPresent(JsonTypeInfo::class.java) }

    /**
     * [type] and its supertypes in the order Jackson looks for a class annotation: its interfaces, each before its own
     * superinterfaces, then its superclass. [OverriddenMembers.hierarchy] has another order, the nearest first.
     */
    fun supertypesOf(type: Class<*>): Sequence<Class<*>> = sequence {
        yield(type)
        type.interfaces.forEach { yieldAll(supertypesOf(it)) }
        type.superclass?.let { yieldAll(supertypesOf(it)) }
    }

    /** The type id Jackson writes [type] with, its own or inherited; null when it has none, or `NONE`. */
    fun typeIdOf(type: Class<*>): JsonTypeInfo? =
        idOwnerOf(type)?.getAnnotation(JsonTypeInfo::class.java)?.takeIf { it.use != JsonTypeInfo.Id.NONE }

    /** Whether Jackson writes [type] with a type id, its own or inherited, of a use other than `NONE`. */
    fun hasTypeId(type: Class<*>): Boolean = typeIdOf(type) != null

    /** Whether [type] lists its subtypes (`@JsonSubTypes`). */
    fun listsSubtypes(type: Class<*>): Boolean = type.isAnnotationPresent(JsonSubTypes::class.java)

    /** The direct subclasses of the sealed [type], as Wow's mapper finds them; none for a type that is not sealed. */
    fun sealedSubclasses(type: Class<*>): List<Class<*>> = when {
        type.isAnnotationPresent(Metadata::class.java) -> type.kotlin.sealedSubclasses.map { it.java }
        type.isSealed -> type.permittedSubclasses.orEmpty().toList()
        else -> emptyList()
    }

    /** The subclasses of the sealed [type] a value is written as: the subclasses of a sealed subclass, at any depth. */
    fun leavesOf(type: Class<*>): List<Class<*>> = sealedSubclasses(type).flatMap { subclass ->
        if (sealedSubclasses(subclass).isEmpty()) listOf(subclass) else leavesOf(subclass)
    }.distinct()

    /**
     * The subtypes Wow's JSON writes a value of [type] as, that a walk of what it writes visits ([WrittenPlaces]): a
     * Kotlin or Java sealed type's subclasses, and those its `@JsonSubTypes` lists.
     */
    fun subtypesOf(type: Class<*>): List<Class<*>> {
        val listed = type.getAnnotation(JsonSubTypes::class.java)?.value?.map { it.value.java }.orEmpty()
        return (sealedSubclasses(type) + listed).distinct()
    }

    /**
     * Any subtype Jackson's deserializer subtype resolver maps to more than one distinct type id at [path] (for
     * `use = NAME` on [member] or [type], e.g. `@JsonSubTypes.Type(names = …)` or listing one class under two names):
     * a schema describes only the single id Jackson writes (#11116).
     */
    fun multiTypeIdProblemsFor(
        type: Class<*>,
        member: AnnotatedMember?,
        path: String,
        subtype: Boolean,
        content: Boolean,
    ): List<String> {
        val config = StateJson.mapper.deserializationConfig()
        val introspector = config.annotationIntrospector
        val propTypeId = member?.let { introspector.findPolymorphicTypeInfo(config, it) }
        val target: Class<*>
        val resolved = if (propTypeId != null) {
            if (propTypeId.idType != JsonTypeInfo.Id.NAME) return emptyList()
            val declared = member.type
            val base = if (declared.isContainerType || declared.isReferenceType) declared.contentType else declared
            target = base.rawClass
            config.subtypeResolver.collectAndResolveSubtypesByTypeId(config, member, base)
        } else if (!subtype && !content) {
            target = type
            val annotated = JacksonReads.annotationsOf(config, type)
            if (introspector.findPolymorphicTypeInfo(config, annotated)?.idType != JsonTypeInfo.Id.NAME) {
                return emptyList()
            }
            config.subtypeResolver.collectAndResolveSubtypesByTypeId(config, annotated)
        } else {
            return emptyList()
        }
        return resolved
            .filter { target.isAssignableFrom(it.type) }
            .groupBy({ it.type }, { it.name })
            .mapNotNull { (sub, names) ->
                val ids = names.filterNotNull().distinct()
                if (ids.size > 1) {
                    "$path (${sub.name}): Wow's JSON reads it under more than one type id " +
                        "(${ids.joinToString(", ")}), and a schema describes only the one it writes: " +
                        "give it one name in @JsonSubTypes.Type or @JsonTypeName without names " +
                        "(for stored events use @Revision and @Upgrade; for state use a state revision)"
                } else {
                    null
                }
            }
    }
}
