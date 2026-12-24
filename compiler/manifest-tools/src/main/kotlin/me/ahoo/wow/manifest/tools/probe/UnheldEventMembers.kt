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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Found
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.util.IgnorePropertiesUtil
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.probe.WrittenNode as Node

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
 * named in its class's `@JsonIgnoreProperties(allowGetters = true)`, or an `@JsonAnyGetter`'s map beside no
 * `@JsonAnySetter` (#9839, #10025); and when the property holding the object leaves it out by its own
 * `@JsonIgnoreProperties` or `@JsonIncludeProperties`. Beside a setter, a creator's parameter or an any-setter that may
 * read any member back, a member's own marks refuse it only where a round trip of an instance shows it lost (#10024).
 *
 * What `@JsonAppend` writes beside the properties is refused as well, where no any-setter reads it: the class's schema
 * then takes any name, so a field it loses could not be told from one it reads (#10338). So is a name one property reads
 * by its `@JsonAlias` where the class has a property of it, computed or not, gives it up or does not include it: such a
 * property is written beside the value it would replace, and of the rest Jackson 3.1 reads the value and 3.2 does not.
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
     * each class a probe could not round-trip told to [warn] for each event that holds it ([UnprobedClasses]).
     */
    fun problems(
        fragment: Manifest,
        types: Map<String, Class<*>>,
        models: WrittenModels,
        warn: (String) -> Unit,
    ): List<Found> = fragment.contexts.flatMap { context ->
        context.aggregates.flatMap { aggregate ->
            aggregate.events.flatMap { event ->
                types[Manifest.schemaKey(event.schema)]?.let { type ->
                    problems("${context.name}.${aggregate.name} event ${event.name} (${type.name})", type, models, warn)
                }.orEmpty()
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
            .flatMap { owner -> Judged(writing, reading, owner).let { it.unheld() + it.aliased() } + appendedOf(owner) }
            .map { (type, name, why) -> Found(label, type, name, why) }
            .plus(UnheldStateMembers.unheldOf(label, model, partly = true, warn))
            .distinctBy { it.type to it.name }
    }

    /** The names `@JsonAppend` writes of [owner] that nothing reads back. */
    private fun appendedOf(owner: Node.Object): List<Triple<Class<*>, String, Why>> =
        owner.open?.appended.orEmpty().takeIf { owner.anySetter == null }.orEmpty()
            .map { Triple(owner.type.rawClass, it, Why.APPENDED) }

    /** The failure of [problems]: each event's members, the cause and the ways out. */
    fun problem(found: List<Found>): String =
        "Events whose classes hold a value given at construction or assigned after it that Wow's JSON does not write " +
            "and read back: " + found.groupBy { it.label }.entries.joinToString("; ") { (label, members) ->
                "$label: ${members.joinToString(", ")}"
            } + ". The committing node evolves from the decided event object, while every replay reads the event " +
            "back from the log, where such a member is not, so the same command can decide one way on the committing " +
            "node and another after a replay. Have Wow's JSON write it and read it back (remove what ignores it or " +
            "marks it read-only), or derive it from what is written: a computed getter, a by lazy val, or a val with no " +
            "such mark its class computes from its constructor's arguments."

    /** The members of [owner]'s class, as the model holds it at its position, that its JSON does not hold. */
    private class Judged(
        writing: SerializationContext,
        private val reading: DeserializationContext,
        val owner: Node.Object
    ) {
        private val type = owner.type
        private val writes = writing.introspectBeanDescription(type)
        private val reads = reading.introspectBeanDescription(type)
        private val definitions = writes.findProperties() + reads.findProperties()
        private val written = owner.properties.filter { it.written }.mapTo(HashSet()) { it.internalName }
        private val read = owner.properties.filter { it.read != null }.mapTo(HashSet()) { it.internalName }
        private val heldProperties = owner.properties.filter { it.written && it.read != null }
        private val members = carriedOf(type)
        private val classIgnoredNames = attempt {
            reading.config.getDefaultPropertyIgnorals(type.rawClass, reads.classInfo).ignored
        }.orEmpty()
        private val includedNames = attempt {
            reading.config.getDefaultPropertyInclusions(type.rawClass, reads.classInfo).included
        }
        private val marked = ignoreMarked(reading, reads, writes)
        private val accessMarks = accessMarksOf(reading, reads, writes)
        private val unpairedAnyGetterName = owner.open?.anyGetter?.takeIf { owner.anySetter == null }

        /** Whether a bridge, an any-setter or a builder may read any member back. */
        private val readsAny = owner.open?.anyGetter != null && owner.anySetter != null ||
            isBridging(writes, reads, written, read, members) || isReadByBuilder(reading, reads)

        fun unheld(): List<Triple<Class<*>, String, Why>> = members.mapNotNull { member ->
            val ownDefinitions = definitions.filter { definition ->
                membersOf(definition).any { it.member in member.accessors }
            }
            val names = internalNamesOf(member, members, ownDefinitions)
            whyUnheld(member, ownDefinitions, names)?.let { Triple(member.declaring, member.name, it) }
        }

        /** The names a property lists as its `@JsonAlias` and the object, as its holder has it, does not leave to it. */
        fun aliased(): List<Triple<Class<*>, String, Why>> {
            // A computed one also as an unwrapped value writes it in its owner's place: an alias takes no prefix.
            val own = reads.findProperties().map { it.name } +
                owner.properties.filter { it.read == null }.map { it.name }
            val taken = JacksonReads.ignored(reads) + owner.holderReadIgnored + own
            val included = IgnorePropertiesUtil.combineNamesToInclude(includedNames, owner.holderIncluded)
            return JacksonReads.aliases(reads).values.flatten()
                .filter { IgnorePropertiesUtil.shouldIgnore(it, taken, included) }
                .map { Triple(type.rawClass, it, Why.ALIASED) }
        }

        private fun whyUnheld(member: Carried, ownDefinitions: List<BeanPropertyDefinition>, names: Set<String>): Why? {
            val isWritten = names.any { it in written }
            val isRead = names.any { it in read }
            val excludedOrIgnoredType =
                if (!isWritten) excludedOrIgnoredTypeWhy(member, ownDefinitions, names) else null
            return when {
                isWritten && isRead -> partialWhy(
                    member,
                    heldProperties.filter { it.internalName in names },
                    bridged = false,
                )
                unpairedAnyGetterName?.let { isAnyGetterOf(it, member.name, names) } == true -> Why.UNREAD
                excludedOrIgnoredType != null -> resolveWithBridge(member, excludedOrIgnoredType)
                isRead -> null
                else -> holderWhy(ownDefinitions, names, isWritten)
                    // Lost only where a round trip shows it, if something may read it back (#10024, #10175).
                    ?: ownWhy(member, ownDefinitions, names, isWritten)?.let { resolveWithBridge(member, it) }
            }
        }

        private fun resolveWithBridge(member: Carried, why: Why): Why? =
            if (!readsAny || isLostGiven(type, member)) why else partialWhy(member, heldProperties, bridged = true)

        private fun partialWhy(member: Carried, properties: List<Node.Property>, bridged: Boolean): Why? {
            if (properties.none(UnheldStateMembers::isPartiallyHeld)) return null
            return UnheldStateMembers.partialHoldWhy(member.roundTripSlot(), properties, bridged)
        }

        private fun excludedOrIgnoredTypeWhy(
            member: Carried,
            ownDefinitions: List<BeanPropertyDefinition>,
            names: Set<String>,
        ): Why? {
            if (UnheldStateMembers.isIgnoredType(reading, member.valueType)) return Why.IGNORED_TYPE
            val excluded = includedNames != null &&
                member.name !in includedNames &&
                names.none { it in includedNames } &&
                ownDefinitions.none { it.name in includedNames }
            return Why.EXCLUDED.takeIf { excluded }
        }

        /** Why [owner]'s holder leaves out a member (#10025): one Jackson makes no property of is not left out by it. */
        private fun holderWhy(
            ownDefinitions: List<BeanPropertyDefinition>,
            names: Set<String>,
            isWritten: Boolean
        ): Why? {
            if (ownDefinitions.isEmpty()) return null
            val wireNames = definitions.filter { it.internalName in names || it in ownDefinitions }
                .mapTo(HashSet()) { it.name }
            return UnheldStateMembers.holderUnheldWhy(owner, wireNames, isWritten)
        }

        /** Why [member]'s own marks or its class's ignorals leave it out (#9839, #10025). */
        private fun ownWhy(
            member: Carried,
            ownDefinitions: List<BeanPropertyDefinition>,
            names: Set<String>,
            isWritten: Boolean,
        ): Why? {
            val explicitlyIgnored = isExplicitlyIgnored(
                member = member,
                ownDefinitions = ownDefinitions,
                names = names,
                marked = marked,
                accessMarks = accessMarks,
                memberIgnoredNames = reads.ignoredPropertyNames,
                classIgnoredNames = classIgnoredNames,
            )
            return when {
                isWritten -> Why.UNREAD.takeIf {
                    isReadOnlyMarked(reading, writes, reads, names, member.accessors) || explicitlyIgnored
                }
                explicitlyIgnored -> Why.IGNORED
                member.transientField -> Why.TRANSIENT
                else -> null
            }
        }
    }

    /**
     * Whether a round trip shows that [member], given at construction (including superclass `val`s and Java fields), is
     * not read back. A mutable Kotlin `var` is probed by the state check ([UnheldStateMembers.unheldOf]).
     */
    private fun isLostGiven(type: JavaType, member: Carried): Boolean {
        val read = member.read ?: return false
        member.snapshotSlot?.let { slot ->
            StateSnapshotProbe.roundTrips(slot)?.let { return !it }
        }
        return StateSnapshotProbe.roundTripsGiven(
            type,
            member.name,
            read,
            matchByEffect = member.declaring != type.rawClass,
        ) == false
    }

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

    /**
     * A member carrying a value given at construction or assigned after it; [read] reads an immutable or Java field.
     */
    private class Carried(
        val declaring: Class<*>,
        val name: String,
        val valueType: Class<*>,
        val accessors: List<Member>,
        val transientField: Boolean = false,
        val read: ((Any) -> Any?)? = null,
        val snapshotSlot: StateSnapshotProbe.Slot? = null,
        val roundTripSlot: () -> StateRoundTripProbe.Slot? = { null },
    )

    private fun carriedOf(ownerType: JavaType): List<Carried> {
        val overridden = HashSet<String>()
        return generateSequence(ownerType.rawClass) { it.superclass }.takeWhile { !isPlatform(it) }.flatMap { level ->
            if (level.isAnnotationPresent(Metadata::class.java)) {
                val own = kotlinCarried(ownerType, level, overridden).toList()
                overridden += level.kotlin.declaredMemberProperties.map { it.name }
                own.asSequence()
            } else {
                javaCarried(ownerType, level)
            }
        }.toList()
    }

    private fun kotlinCarried(ownerType: JavaType, level: Class<*>, overridden: Set<String>): Sequence<Carried> {
        val levelBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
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
                val resolved = StateSnapshotProbe.resolveKType(property.returnType, levelBindings)
                    ?: StateJson.mapper.constructType(field.type)
                val read = { target: Any -> property.apply { isAccessible = true }.getter.call(target) }
                    .takeIf { property !is KMutableProperty<*> }
                val roundTripSlot: () -> StateRoundTripProbe.Slot? = read?.let { getter ->
                    {
                        GivenMemberProbe.givenSlot(
                            ownerType,
                            level,
                            property.name,
                            resolved,
                            property.returnType,
                            property.returnType.isMarkedNullable,
                            getter,
                        )
                    }
                } ?: { null }
                Carried(
                    level,
                    property.name,
                    resolved.rawClass,
                    accessors,
                    jvmFieldTransient,
                    read,
                    roundTripSlot = roundTripSlot,
                )
            }
    }

    private fun javaCarried(ownerType: JavaType, level: Class<*>): Sequence<Carried> {
        val levelBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
        val hasParameterizedCtor = level.declaredConstructors.any { it.parameterCount > 0 }
        return level.declaredFields.asSequence()
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .filter { !Modifier.isFinal(it.modifiers) || hasParameterizedCtor }
            .map { field ->
                val resolved = StateJson.mapper.typeFactory.resolveMemberType(field.genericType, levelBindings)
                val read: (Any) -> Any? = { target -> field.apply { isAccessible = true }.get(target) }
                val isFinal = Modifier.isFinal(field.modifiers)
                val snapshotSlot = if (isFinal) null else StateSnapshotProbe.javaSlot(ownerType, level, field)
                val roundTripSlot: () -> StateRoundTripProbe.Slot? = if (isFinal) {
                    {
                        GivenMemberProbe.givenSlot(
                            ownerType,
                            level,
                            field.name,
                            resolved,
                            null,
                            !field.type.isPrimitive,
                            read,
                        )
                    }
                } else {
                    { null }
                }
                Carried(
                    level,
                    field.name,
                    resolved.rawClass,
                    listOf(field),
                    read = read,
                    snapshotSlot = snapshotSlot,
                    roundTripSlot = roundTripSlot,
                )
            }
    }

    private fun isPlatform(type: Class<*>): Boolean = WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
