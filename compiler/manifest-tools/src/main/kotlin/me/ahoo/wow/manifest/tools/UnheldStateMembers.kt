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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.WrittenNode as Node

/**
 * The build's check that every value a state's sourcing functions can assign survives its snapshot (#9181): Wow's JSON
 * writes a state in its snapshot, the state a node shares and a state event's state, and reads it back from them, so a
 * member assignable after construction that it does not both write and read back holds, in a state loaded from a
 * snapshot, the value its class gives on construction, not the one its events set, and a decide function reads that.
 *
 * Such a member is a Kotlin `var` with a backing field (a private one, a `lateinit` one, a `@JvmField` one, a delegated
 * one's delegate) or a Java field neither static nor final, of the state's class or of any object its JSON holds (a
 * value object, an unwrapped member's class, a container's element, a polymorphic value's branch: the state's model,
 * [WrittenModel]). It is held when Jackson's writer and Jackson's reader of its class both reach it: through its field,
 * its getter, its setter or a creator's parameter of the property Jackson makes of it. Whatever leaves it out is
 * Jackson's to say, never this check's: `@JsonIgnore` on any of its accessors, `@JsonIgnoreProperties`, a class
 * `@JsonIgnoreType` marks, a mix-in, a transient field, a visibility. A member read and not written is [UnwrittenReads]'
 * (it refuses it, knows it set again, or takes it as a back reference, which the reader sets from its holder).
 *
 * Not refused, since the build cannot tell an evolve changes it: a `val` (a lazy one included) holding a mutable value,
 * whose content a sourcing function may change and a snapshot leaves out when Wow's JSON does not write it. Nor, since
 * the build cannot tell which member they set: the members of a class, and of its superclasses, with a property Wow's
 * JSON writes and reads back through a setter or a creator's parameter of no field of its own, or whose any-setter
 * reads back its any-getter's entries; an ignored member among them is a known miss. Not
 * walked: a class its reader reads whole (a delegating creator, a deserializer of its own), whose members the reader
 * does not set one by one.
 */
internal object UnheldStateMembers {
    /** Why a member is not held: what Wow's JSON does with it. */
    enum class Why(val text: String) {
        IGNORED("Jackson ignores it"),
        UNSEEN("Jackson does not see it: a transient field, or one of no accessor Jackson takes"),
        UNREAD("written and not read back"),
    }

    /** A member [name] of [type] in the state [label] that a snapshot does not hold, and [why]. */
    data class Found(val label: String, val type: Class<*>, val name: String, val why: Why) {
        override fun toString(): String = "${type.name}#$name (${why.text})"
    }

    /** The members of the states of [fragment], of the classes [types] holds by schema key, no snapshot holds. */
    fun problems(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels): List<Found> = buildList {
        fragment.contexts.forEach { context ->
            context.aggregates.forEach { aggregate ->
                val state = types[Manifest.schemaKey(aggregate.state.schema)] ?: return@forEach
                addAll(problems("${context.name}.${aggregate.name} state (${state.name})", state, models))
            }
        }
    }.distinctBy { listOf(it.label, it.type, it.name) }

    /**
     * The members of [state], labelled [label], and of each object its JSON holds, that no snapshot holds: each object
     * at each position the model writes it (a holder's `@JsonIgnoreProperties` or `@JsonIncludeProperties` drops
     * properties there, a type argument of an ignored type there).
     */
    fun problems(label: String, state: Class<*>, models: WrittenModels): List<Found> {
        val model = models.of(state, StateJson.mapper, StateJson.mapper)
        val writing = StateJson.mapper._serializationContext()
        val reading = StateJson.mapper._deserializationContext()
        return model.objects.filter { it.readsProperties && !isPlatform(it.type.rawClass) }
            .flatMap { owner -> unheld(writing, reading, owner) }
            .map { (type, name, why) -> Found(label, type, name, why) }
            .distinct()
    }

    /** The failure of [problems]: each state's members, the cause and the two ways out. */
    fun problem(found: List<Found>): String =
        "States whose classes hold a value a sourcing function can assign that Wow's JSON does not write and read " +
            "back: " + found.groupBy { it.label }.entries.joinToString("; ") { (label, members) ->
                "$label: ${members.joinToString(", ")}"
            } + ". A snapshot, the state a node shares and a state event's state hold what Wow's JSON writes and " +
            "reads back, so a state loaded from one holds the value such a member's class gives on construction, " +
            "not the one its events set, and a decide function reads that. Have Wow's JSON write it and read it " +
            "back (remove what ignores it; give it, or the property that exposes it, a setter or a constructor " +
            "parameter Jackson takes: Wow's JSON uses no getter as a setter, so a private var behind a getter-only " +
            "val is written and never read back), or make it a val, a by lazy val or a computed getter derived " +
            "from the members Wow's JSON writes."

    /**
     * The members of [owner]'s class that [owner], as the model holds it at its position, does not hold: what Wow's
     * JSON writes and reads there is the model's (its writer's and its reader's own properties, an unwrapped one and
     * a builder's among them), each property known by its internal name, which Jackson's descriptions of the class
     * give a member by its field, getter, setter or creator's parameter.
     */
    private fun unheld(
        writing: SerializationContext,
        reading: DeserializationContext,
        owner: Node.Object,
    ): List<Triple<Class<*>, String, Why>> {
        val type = owner.type
        val writes = writing.introspectBeanDescription(type)
        val reads = reading.introspectBeanDescription(type)
        val written = owner.properties.filter { it.written }.mapTo(HashSet()) { it.internalName }
        val read = owner.properties.filter { it.read != null }.mapTo(HashSet()) { it.internalName }
        val anyGetter = writes.findAnyGetter()?.member
        // The any-getter's property, which a field of its name joins (a Java field behind `getExtras`).
        val anyGetterName = anyGetter?.let { getter ->
            (writes.findProperties() + reads.findProperties())
                .firstOrNull { definition -> membersOf(definition).any { it.member == getter } }?.internalName
        }
        // An any-setter reads back what an any-getter writes, from members the build cannot tell.
        val entriesHeld = owner.open?.anyGetter != null && owner.anySetter != null
        val members = assignableOf(type.rawClass)
        // A setter or a creator's parameter of no field of its own anywhere in the object's class may set any member.
        val bridging = isBridging(writes, reads, written, read, members)
        return members.mapNotNull { member ->
            val names = internalNamesOf(member, members, writes, reads)
            val isWritten = names.any { it in written }
            val isRead = names.any { it in read }
            when {
                // Written as entries under other names, which no any-setter reads back.
                anyGetter != null && (anyGetter in member.accessors || anyGetterName in names) ->
                    Triple(member.declaring, member.name, Why.UNREAD).takeIf { owner.anySetter == null }
                isWritten && isRead -> null
                // A setter or a creator's parameter of no field of its own, or an any-setter, may set it: no telling.
                bridging || entriesHeld -> null
                // [UnwrittenReads]' to refuse, or a value a written property's setter sets again, or a back reference;
                // in an object with an any-getter neither check refuses it (#9180).
                isRead -> null
                isWritten -> Triple(member.declaring, member.name, Why.UNREAD)
                isIgnored(writes, reads, member) -> Triple(member.declaring, member.name, Why.IGNORED)
                else -> Triple(member.declaring, member.name, Why.UNSEEN)
            }
        }
    }

    /**
     * The internal names of every property Jackson makes of [member]: of each definition, in the writer's description
     * or the reader's, one of whose members is the member's field, getter or setter (a Boolean `isActive`'s field and
     * getter are `isActive`'s, its setter `active`'s); with none, the member's own name, by which Jackson joins a field
     * it does not use (a transient one) to the accessors it does, unless a member of a subclass of [members] goes by
     * that name and hides it.
     */
    private fun internalNamesOf(
        member: Assignable,
        members: List<Assignable>,
        writes: BeanDescription,
        reads: BeanDescription,
    ): Set<String> {
        val names = (writes.findProperties() + reads.findProperties()).filter { definition ->
            membersOf(definition).any { it.member in member.accessors }
        }.mapTo(HashSet()) { it.internalName }
        if (names.isNotEmpty()) return names
        val hidden = members.any {
            it.name == member.name && it.declaring != member.declaring && member.declaring.isAssignableFrom(it.declaring)
        }
        return if (hidden) emptySet() else setOf(member.name)
    }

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
    private fun isBridging(
        writes: BeanDescription,
        reads: BeanDescription,
        written: Set<String>,
        read: Set<String>,
        members: List<Assignable>,
    ): Boolean {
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

    /** A member a sourcing function can assign: [accessors] are its field, getter and setter. */
    private class Assignable(val declaring: Class<*>, val name: String, val accessors: List<Member>)

    /**
     * [type]'s members assignable after construction, its own and its supertypes', each level read as it is written.
     * A Kotlin property a subclass overrides is not one: its accessors dispatch to the override, so nothing assigns its
     * field.
     */
    private fun assignableOf(type: Class<*>): List<Assignable> {
        val overridden = HashSet<String>()
        return generateSequence(type) { it.superclass }.takeWhile { !isPlatform(it) }.flatMap { level ->
            if (level.isAnnotationPresent(Metadata::class.java)) {
                val own = kotlinAssignable(level, overridden).toList()
                overridden += level.kotlin.declaredMemberProperties.map { it.name }
                own.asSequence()
            } else {
                javaAssignable(level)
            }
        }.toList()
    }

    private fun kotlinAssignable(level: Class<*>, overridden: Set<String>): Sequence<Assignable> =
        level.kotlin.declaredMemberProperties.asSequence()
            .filterIsInstance<KMutableProperty<*>>()
            .filter { it.visibility == KVisibility.PRIVATE || it.name !in overridden }
            .mapNotNull { property ->
                val field = attempt { property.javaField } ?: return@mapNotNull null
                val accessors = listOfNotNull(field, attempt { property.javaGetter }, attempt { property.javaSetter })
                Assignable(level, property.name, accessors)
            }

    private fun javaAssignable(level: Class<*>): Sequence<Assignable> = level.declaredFields.asSequence()
        .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers) }
        .map { Assignable(level, it.name, listOf(it)) }

    /**
     * Whether Jackson's descriptions know [member] and leave it out: by a name an explicit ignoral names (the reader's
     * description collects them; the writer's collects none), or as a property its writer drops
     * (`@JsonIgnoreProperties`, `@JsonIgnoreType`).
     */
    private fun isIgnored(writes: BeanDescription, reads: BeanDescription, member: Assignable): Boolean =
        member.name in reads.ignoredPropertyNames ||
            writes.findProperties().any { definition -> membersOf(definition).any { it.member in member.accessors } }

    private fun isPlatform(type: Class<*>): Boolean = WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
