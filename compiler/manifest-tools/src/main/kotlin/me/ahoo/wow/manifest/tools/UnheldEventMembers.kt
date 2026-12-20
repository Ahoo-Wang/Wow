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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.UnheldStateMembers.Found
import me.ahoo.wow.manifest.tools.UnheldStateMembers.Why
import me.ahoo.wow.manifest.tools.WrittenNode as Node

/**
 * The build's check that an event holds nothing its JSON does not hold (#9188): the committing node evolves from
 * the decided event object, while every replay reads the event back from the log, where an ignored member is not, so
 * the same command can decide one way on the committing node and another after a replay or on another node.
 *
 * Such a member carries a value given at construction or assigned after it: a Kotlin `var` with a backing field, a
 * Kotlin `val` with a backing field whose name is a parameter of a constructor of its class, or a Java non-static field
 * (non-final, or final in a class with a parameterized constructor), on the event's class or any object its JSON holds
 * (a value object, an unwrapped member's class, a container's element, a polymorphic value's branch: the event's
 * [WrittenModel]). It is refused when Wow's JSON neither writes nor reads any property Jackson makes of it and the
 * member itself is explicitly ignored (`@JsonIgnore` on its field or accessors, in a bundle or mix-in as well; its name
 * in the class's `@JsonIgnoreProperties`; or a `@JvmField @Transient` field), and, as the state's check refuses one
 * ([UnheldStateMembers]), when Wow's JSON writes it and never reads it back: marked `@JsonProperty(access = READ_ONLY)`,
 * or an `@JsonAnyGetter`'s map beside no `@JsonAnySetter` (#9839).
 *
 * A member assigned after construction is held to the state's check as well (#10001), by a round trip of an instance
 * where the build can make one and with that check's exemptions: one Jackson does not see, one its class's
 * `@JsonIncludeProperties` leaves out and one of an `@JsonIgnoreType` type are lost on a replay as those are. Computed
 * getters, `by lazy` properties and non-constructor body `val`s are derived and accepted; a member read and not written
 * is [UnwrittenReads]'.
 */
internal object UnheldEventMembers {
    /**
     * The members of the events of [fragment], of the classes [types] holds by schema key, that the log does not hold;
     * each class a probe could not round-trip told to [warn] once ([UnprobedClasses]).
     */
    fun problems(
        fragment: Manifest,
        types: Map<String, Class<*>>,
        models: WrittenModels,
        warn: (String) -> Unit = {},
    ): List<Found> {
        val told = HashSet<String>()
        return buildList {
            fragment.contexts.forEach { context ->
                context.aggregates.forEach { aggregate ->
                    aggregate.events.forEach { event ->
                        val type = types[Manifest.schemaKey(event.schema)] ?: return@forEach
                        val label = "${context.name}.${aggregate.name} event ${event.name} (${type.name})"
                        addAll(problems(label, type, models) { if (told.add(it)) warn(it) })
                    }
                }
            }
        }
    }

    /**
     * The members of [event], labelled [label], and of each object its JSON holds, that the log does not hold: those
     * given at construction or assigned after it that their own marks say it does not, then those assigned after
     * construction a state's snapshot would not hold (#10001).
     */
    fun problems(label: String, event: Class<*>, models: WrittenModels, warn: (String) -> Unit = {}): List<Found> {
        val model = models.of(event, StateJson.mapper, StateJson.mapper)
        val writing = StateJson.mapper._serializationContext()
        val reading = StateJson.mapper._deserializationContext()
        return model.objects.filter { it.readsProperties && !isPlatform(it.type.rawClass) }
            .flatMap { owner -> unheld(writing, reading, owner) }
            .map { (type, name, why) -> Found(label, type, name, why) }
            .plus(UnheldStateMembers.unheldOf(label, model, partly = false, warn))
            .distinctBy { it.type to it.name }
    }

    /** The failure of [problems]: each event's members, the cause and the ways out. */
    fun problem(found: List<Found>): String =
        "Events whose classes hold a value given at construction or assigned after it that Wow's JSON does not write " +
            "and read back: " + found.groupBy { it.label }.entries.joinToString("; ") { (label, members) ->
                "$label: ${members.joinToString(", ")}"
            } + ". The committing node evolves from the decided event object, while every replay reads the event " +
            "back from the log, where such a member is not, so the same command can decide one way on the committing " +
            "node and another after a replay. Have Wow's JSON write it and read it back (remove what ignores it or " +
            "marks it read-only), or derive it from what is written: a computed getter, a by lazy val, or a val its " +
            "class computes from its constructor's arguments."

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
        val entriesHeld = owner.open?.anyGetter != null && owner.anySetter != null
        val members = carriedOf(type.rawClass)
        val bridging = isBridging(writes, reads, written, read, members)
        val classIgnoredNames = attempt {
            reading.config.getDefaultPropertyIgnorals(type.rawClass, reads.classInfo).ignored
        }.orEmpty()
        val memberIgnoredNames = reads.ignoredPropertyNames
        val marked = ignoreMarked(reading, reads, writes)
        val accessMarks = accessMarksOf(reading, reads, writes)
        val definitions = writes.findProperties() + reads.findProperties()
        val unpairedAnyGetterName = owner.open?.anyGetter?.takeIf { owner.anySetter == null }
        return members.mapNotNull { member ->
            val ownDefinitions = definitions.filter { definition ->
                membersOf(definition).any { it.member in member.accessors }
            }
            val names = internalNamesOf(member, members, ownDefinitions)
            val isWritten = names.any { it in written }
            val isRead = names.any { it in read }
            val unpairedAnyGetter = unpairedAnyGetterName?.let { isAnyGetterOf(it, member.name, names) } == true
            val wireNames = definitions.filter { it.internalName in names || it in ownDefinitions }
                .mapTo(HashSet()) { it.name }.ifEmpty { names }
            val holderWhy = UnheldStateMembers.holderUnheldWhy(owner, wireNames, isWritten)
            val explicitlyIgnored = isExplicitlyIgnored(
                member = member,
                ownDefinitions = ownDefinitions,
                names = names,
                marked = marked,
                accessMarks = accessMarks,
                memberIgnoredNames = memberIgnoredNames,
                classIgnoredNames = classIgnoredNames,
            )
            val why = when {
                isWritten && isRead -> null
                unpairedAnyGetter -> Why.UNREAD
                isRead -> null
                holderWhy != null -> holderWhy
                // Written and never read back, as its own mark or its class's ignorals say: a replay reads the event
                // without it (#9839, #10025).
                isWritten -> Why.UNREAD.takeIf {
                    explicitlyIgnored || isReadOnlyMarked(reading, writes, reads, names, member.accessors)
                }
                explicitlyIgnored -> Why.IGNORED
                member.transientField -> Why.TRANSIENT
                else -> null
            }
            // A bridge or an any-setter may read any member back: lost only where a round trip shows it (#10024).
            val mayBeRead = (bridging || entriesHeld) && why != holderWhy && !unpairedAnyGetter
            why?.takeUnless { mayBeRead && !isLostGiven(type, member) }
                ?.let { Triple(member.declaring, member.name, it) }
        }
    }

    /**
     * Whether a round trip shows that [member], given to the constructor of [type] itself, is not read back. One
     * assigned after construction is the state check's to probe ([UnheldStateMembers.unheldOf]).
     */
    private fun isLostGiven(type: JavaType, member: Carried): Boolean = member.read != null &&
        member.declaring == type.rawClass &&
        StateSnapshotProbe.roundTripsGiven(type, member.name, member.read) == false

    @Suppress("LongParameterList")
    private fun isExplicitlyIgnored(
        member: Carried,
        ownDefinitions: List<BeanPropertyDefinition>,
        names: Set<String>,
        marked: Set<Member>,
        accessMarks: Map<Member, Set<JsonProperty.Access>>,
        memberIgnoredNames: Set<String>,
        classIgnoredNames: Set<String>,
    ): Boolean {
        val accesses = member.accessors.flatMapTo(HashSet()) { accessMarks[it].orEmpty() }
        val conflictingAccess =
            JsonProperty.Access.READ_ONLY in accesses && JsonProperty.Access.WRITE_ONLY in accesses
        return member.accessors.any { it in marked } || conflictingAccess ||
            ownDefinitions.any {
                it.name in memberIgnoredNames || it.internalName in memberIgnoredNames || it.name in classIgnoredNames
            } ||
            names.any { it in classIgnoredNames }
    }

    private fun ignoreMarked(reading: DeserializationContext, vararg described: BeanDescription): Set<Member> {
        val introspector = reading.annotationIntrospector
        return described.flatMap { description ->
            description.classInfo.fields() + description.classInfo.memberMethods()
        }.filter { member -> attempt { introspector.hasIgnoreMarker(reading.config, member) } == true }
            .mapNotNullTo(HashSet()) { it.member }
    }

    private fun accessMarksOf(
        reading: DeserializationContext,
        vararg described: BeanDescription,
    ): Map<Member, Set<JsonProperty.Access>> {
        val introspector = reading.annotationIntrospector
        val marks = HashMap<Member, MutableSet<JsonProperty.Access>>()
        described.forEach { description ->
            (description.classInfo.fields() + description.classInfo.memberMethods()).forEach { annotated ->
                val access = attempt { introspector.findPropertyAccess(reading.config, annotated) }
                val member = annotated.member
                if (access != null && member != null) {
                    marks.getOrPut(member) { HashSet() } += access
                }
            }
        }
        return marks
    }

    private fun internalNamesOf(
        member: Carried,
        members: List<Carried>,
        ownDefinitions: List<BeanPropertyDefinition>,
    ): Set<String> {
        val names = ownDefinitions.mapTo(HashSet()) { it.internalName }
        if (names.isNotEmpty()) return names
        val hidden = members.any {
            it.name == member.name && it.declaring != member.declaring && member.declaring.isAssignableFrom(it.declaring)
        }
        return if (hidden) emptySet() else setOf(member.name)
    }

    private fun isBridging(
        writes: BeanDescription,
        reads: BeanDescription,
        written: Set<String>,
        read: Set<String>,
        members: List<Carried>,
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

    /** A member carrying a value given at construction or assigned after it; [read] reads a Kotlin `val`'s value. */
    private class Carried(
        val declaring: Class<*>,
        val name: String,
        val accessors: List<Member>,
        val transientField: Boolean = false,
        val read: ((Any) -> Any?)? = null,
    )

    private fun carriedOf(type: Class<*>): List<Carried> {
        val overridden = HashSet<String>()
        return generateSequence(type) { it.superclass }.takeWhile { !isPlatform(it) }.flatMap { level ->
            if (level.isAnnotationPresent(Metadata::class.java)) {
                val own = kotlinCarried(level, overridden).toList()
                overridden += level.kotlin.declaredMemberProperties.map { it.name }
                own.asSequence()
            } else {
                javaCarried(level)
            }
        }.toList()
    }

    private fun kotlinCarried(level: Class<*>, overridden: Set<String>): Sequence<Carried> {
        val ctorParams = attempt {
            level.kotlin.constructors.flatMap { it.parameters }.mapNotNullTo(HashSet()) { it.name }
        }.orEmpty()
        return level.kotlin.declaredMemberProperties.asSequence()
            .filter { it is KMutableProperty<*> || it.name in ctorParams }
            .filter { it.visibility == KVisibility.PRIVATE || it.name !in overridden }
            .mapNotNull { property ->
                val field = attempt { property.javaField } ?: return@mapNotNull null
                val getter = attempt { property.javaGetter }
                val setter = (property as? KMutableProperty<*>)?.let { attempt { it.javaSetter } }
                val accessors = listOfNotNull(field, getter, setter)
                val jvmFieldTransient = getter == null && Modifier.isTransient(field.modifiers)
                val read = property.takeIf { it !is KMutableProperty<*> }?.let { given ->
                    { target: Any -> given.apply { isAccessible = true }.getter.call(target) }
                }
                Carried(level, property.name, accessors, jvmFieldTransient, read)
            }
    }

    private fun javaCarried(level: Class<*>): Sequence<Carried> {
        val hasParameterizedCtor = level.declaredConstructors.any { it.parameterCount > 0 }
        return level.declaredFields.asSequence()
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .filter { !Modifier.isFinal(it.modifiers) || hasParameterizedCtor }
            .map { Carried(level, it.name, listOf(it)) }
    }

    private fun isPlatform(type: Class<*>): Boolean = WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
