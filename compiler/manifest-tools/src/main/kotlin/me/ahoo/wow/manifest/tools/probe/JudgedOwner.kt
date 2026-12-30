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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.manifest.tools.model.JacksonReads
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.membersOf
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Member
import kotlin.reflect.full.declaredMemberProperties
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * A member of a class whose value a state's snapshot ([AssignableMembers]) or the log of an event
 * ([UnheldEventMembers]) may not hold: [accessors] are its field, getter and setter, and [transientField] says that
 * Jackson does not see a `@JvmField @Transient` one. [read] reads a value given at construction, a Kotlin `val`'s or a
 * Java field's; [snapshotSlot] and [roundTripSlot] are what a probe assigns or builds it by, null where none can.
 */
internal class HeldMember(
    val declaring: Class<*>,
    val name: String,
    val valueType: Class<*>,
    val accessors: List<Member>,
    val transientField: Boolean = false,
    val read: ((Any) -> Any?)? = null,
    val snapshotSlot: StateSnapshotProbe.Slot? = null,
    val roundTripSlot: () -> StateRoundTripProbe.Slot? = { null },
) {
    companion object {
        /**
         * The members of [ownerType]'s class and of its supertypes, each level's by [ofKotlin], given the names of the
         * Kotlin properties the levels below declare, or by [ofJava].
         */
        fun of(
            ownerType: JavaType,
            ofKotlin: (level: Class<*>, overridden: Set<String>) -> Sequence<HeldMember>,
            ofJava: (level: Class<*>) -> Sequence<HeldMember>,
        ): List<HeldMember> {
            val overridden = HashSet<String>()
            return generateSequence(ownerType.rawClass) { it.superclass }
                .takeWhile { !UnheldStateMembers.isPlatform(it) }
                .flatMap { level ->
                    if (level.isAnnotationPresent(Metadata::class.java)) {
                        val own = ofKotlin(level, overridden).toList()
                        overridden += level.kotlin.declaredMemberProperties.map { it.name }
                        own.asSequence()
                    } else {
                        ofJava(level)
                    }
                }.toList()
        }
    }
}

/**
 * What Wow's JSON does with the members of the class of [node], an object a model holds, as the checks of a state
 * ([UnheldStateMembers]) and of an event ([UnheldEventMembers]) both read it: what it writes and reads at the object's
 * position is the model's (its writer's and its reader's own properties, an unwrapped one and a builder's among them),
 * each property known by its internal name, which Jackson's descriptions of the class ([writes], [reads]) give a member
 * by its field, getter, setter or creator's parameter. What either check makes of it is its own.
 */
internal class JudgedOwner(
    writing: SerializationContext,
    val reading: DeserializationContext,
    val node: Node.Object,
) {
    val type: JavaType = node.type
    val writes: BeanDescription = writing.introspectBeanDescription(type)
    val reads: BeanDescription = reading.introspectBeanDescription(type)
    val definitions: List<BeanPropertyDefinition> = writes.findProperties() + reads.findProperties()

    /** The internal names of the properties written, and of those read back. */
    val written: Set<String> = node.properties.filter { it.written }.mapTo(HashSet()) { it.internalName }
    val read: Set<String> = node.properties.filter { it.read != null }.mapTo(HashSet()) { it.internalName }

    /** The properties written and read back, which may leave out some values ([PartialHolds]). */
    val heldProperties: List<Node.Property> = node.properties.filter { it.written && it.read != null }

    /** The any-getter whose entries no any-setter reads back; null for none. */
    val unpairedAnyGetter: String? = node.open?.anyGetter?.takeIf { node.anySetter == null }

    /** Whether an any-setter reads back what an any-getter writes, from members the build cannot tell. */
    val entriesHeld: Boolean = node.open?.anyGetter != null && node.anySetter != null

    /** The names the class's `@JsonIgnoreProperties` lists. */
    val classIgnoredNames: Set<String> = attempt {
        reading.config.getDefaultPropertyIgnorals(type.rawClass, reads.classInfo).ignored
    }.orEmpty()

    /** The names the class's `@JsonIncludeProperties` lists; null where it has none. */
    val includedNames: Set<String>? = attempt {
        reading.config.getDefaultPropertyInclusions(type.rawClass, reads.classInfo).included
    }

    private val annotated = listOf(reads, writes).flatMap { it.classInfo.fields() + it.classInfo.memberMethods() }

    /**
     * The Java members of the class Jackson's introspection finds an ignoral marker on (`@JsonIgnore`, in a bundle or a
     * mix-in as well): its fields and its methods, as the reader's and the writer's descriptions hold them.
     */
    val ignoreMarked: Set<Member> = annotated
        .filter { attempt { reading.annotationIntrospector.hasIgnoreMarker(reading.config, it) } == true }
        .mapNotNullTo(HashSet()) { it.member }

    /** The `READ_ONLY` and `WRITE_ONLY` marks of the Java members of the class that carry one. */
    val accessMarks: Map<Member, Set<JsonProperty.Access>> = buildMap<Member, MutableSet<JsonProperty.Access>> {
        annotated.forEach {
            val access = attempt { reading.annotationIntrospector.findPropertyAccess(reading.config, it) }
            val member = it.member
            if (member != null && access != null && access in ACCESS_MARKS) {
                getOrPut(member) { HashSet() } += access
            }
        }
    }

    /** The property definitions Jackson makes of [member]'s field, getter or setter. */
    fun definitionsOf(member: HeldMember): List<BeanPropertyDefinition> = definitions.filter { definition ->
        membersOf(definition).any { it.member in member.accessors }
    }

    /**
     * The internal names of every property Jackson makes of [member]: those of its [own] definitions, or with none, the
     * member's own name, by which Jackson joins a field it does not use (a transient one) to the accessors it does,
     * unless a member of a subclass among [members] goes by that name and hides it.
     */
    fun internalNamesOf(
        member: HeldMember,
        members: List<HeldMember>,
        own: List<BeanPropertyDefinition>,
    ): Set<String> {
        if (own.isNotEmpty()) return own.mapTo(HashSet()) { it.internalName }
        val hidden = members.any {
            it.name == member.name && it.declaring != member.declaring && member.declaring.isAssignableFrom(it.declaring)
        }
        return if (hidden) emptySet() else setOf(member.name)
    }

    /** The names in the JSON of the properties that go by one of [names], or are one of a member's [own] definitions. */
    fun wireNamesOf(names: Set<String>, own: List<BeanPropertyDefinition>): Set<String> =
        definitions.filter { it.internalName in names || it in own }.mapTo(HashSet()) { it.name }

    /** Whether the class's `@JsonIncludeProperties` leaves out [member], of the internal [names]. */
    fun isExcluded(member: HeldMember, names: Set<String>): Boolean =
        includedNames != null && member.name !in includedNames && names.none { it in includedNames }

    /** Whether the type of [member] is marked `@JsonIgnoreType`. */
    fun isIgnoredType(member: HeldMember): Boolean = attempt {
        val valueClass = JacksonReads.annotationsOf(reading.config, member.valueType)
        reading.annotationIntrospector.isIgnorableType(reading.config, valueClass)
    } == true

    /**
     * Whether the object's class, at any level, has a property Wow's JSON writes and reads back with no field of its
     * own: a computed getter beside a setter, or beside a creator's parameter (`class Account(balance: Long) { private
     * var current = balance; val balance get() = current }`), declared by the class or inherited (an abstract base's
     * accessor pair over a subclass's member). The setter or the creator may set any member of the object (a private
     * backing one), so the build cannot tell which member it holds, and refuses none of them. A property one of
     * [members] is behind has a field of its own: its field (one Jackson does not use, a transient one, joins it by
     * name), or its accessors, which name it apart from its field (an `internal` one's `region$module`, a `@JvmName`
     * one's).
     */
    fun isBridging(members: List<HeldMember>): Boolean {
        val accessors = members.flatMapTo(HashSet()) { it.accessors }
        val names = members.mapTo(HashSet()) { it.name }
        fun fieldless(definition: BeanPropertyDefinition): Boolean = !definition.hasField() &&
            definition.internalName !in names && membersOf(definition).none { it.member in accessors }
        val writtenNames = writes.findProperties().filter { it.internalName in written && fieldless(it) }
            .mapTo(HashSet()) { it.internalName }
        return reads.findProperties().any {
            it.internalName in writtenNames && it.internalName in read && fieldless(it) &&
                (attempt { it.setter } != null || it.constructorParameters.hasNext())
        }
    }

    private companion object {
        val ACCESS_MARKS = setOf(JsonProperty.Access.READ_ONLY, JsonProperty.Access.WRITE_ONLY)
    }
}
