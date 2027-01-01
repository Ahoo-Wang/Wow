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
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isAnyGetterOf
import me.ahoo.wow.manifest.tools.model.isReadByBuilder
import me.ahoo.wow.manifest.tools.model.isReadOnlyMarked
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Found
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Modifier
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check that an event holds nothing its JSON does not hold (#9188): the committing node evolves from
 * the decided event object, while every replay reads the event back from the log, where an ignored member is not, so
 * the same command can decide one way on the committing node and another after a replay or on another node.
 *
 * Such a member carries a value given at construction or assigned after it: a Kotlin `var` with a backing field, a
 * Kotlin `val` with a backing field whose name is a parameter of a constructor of its class, or a Java non-static field
 * (non-final, or final in a class with a parameterized constructor), on the event's class or any object its JSON holds
 * (a value object, an unwrapped member's class, a container's element, a polymorphic value's branch, what a value class,
 * a `@JsonValue` class or a converted value is written as, an any-getter's entry: the event's [WrittenModel] and
 * [ReachedObjects]). It is refused when Wow's JSON neither writes nor reads any property Jackson makes of it and the
 * member itself is explicitly ignored (`@JsonIgnore` on its field or accessors, in a bundle or mix-in as well; its name
 * in the class's `@JsonIgnoreProperties`; or a `@JvmField @Transient` field), and, as the state's check refuses one
 * ([UnheldStateMembers]), when Wow's JSON writes it and never reads it back: marked `@JsonProperty(access = READ_ONLY)`,
 * named in its class's `@JsonIgnoreProperties(allowGetters = true)`, or an `@JsonAnyGetter`'s map beside no
 * `@JsonAnySetter` (#9839, #10025); and when the property holding the object leaves it out by its own
 * `@JsonIgnoreProperties` or `@JsonIncludeProperties`. Beside a setter, a creator's parameter or an any-setter that may
 * read any member back, a member's own marks refuse it only where a round trip of an instance shows it lost (#10024).
 *
 * A member assigned after construction is held to the state's check as well (#10001), by a round trip of an instance
 * where the build can make one and with that check's exemptions: one Jackson does not see, one its class's
 * `@JsonIncludeProperties` leaves out and one of an `@JsonIgnoreType` type are lost on a replay as those are. A
 * non-platform bean object whose reader is a custom deserializer or converter (`Node.ReaderKind.CUSTOM`) is probed by
 * a real round trip and checked against its holder's ignorals/inclusions (#10389), refusing any carried member lost on
 * replay and warning via [UnprobedClasses] when no instance can be built or probed. Computed getters, `by lazy`
 * properties and non-constructor body `val`s are derived and accepted; a member read and not written is
 * [UnwrittenReads]'.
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
    ): List<Found> = eventsOf(fragment, types).flatMap { (label, event) -> problems(label, event, models, warn) }

    /**
     * The members of [event], labelled [label], and of each object its JSON holds, that the log does not hold: those
     * given at construction or assigned after it that their own marks say it does not, then those assigned after
     * construction a state's snapshot would not hold (#10001).
     */
    fun problems(label: String, event: Class<*>, models: WrittenModels, warn: (String) -> Unit = {}): List<Found> {
        val model = models.of(event, StateJson.mapper, StateJson.mapper)
        val writing = StateJson.mapper._serializationContext()
        val reading = StateJson.mapper._deserializationContext()
        val told = HashSet<String>()
        val warnOnce = { warning: String -> if (told.add(warning)) warn(warning) }
        // The classes a probe could not decide on a member of: told to [warn] where it could not round-trip one.
        val unprobed = LinkedHashSet<JavaType>()
        val undecidedCustom = LinkedHashMap<JavaType, MutableSet<Pair<String, Class<*>>>>()
        val own = ReachedObjects.readBackIn(model)
            .filter {
                (it.readsProperties || it.readerKind == Node.ReaderKind.CUSTOM) &&
                    !UnheldStateMembers.isPlatform(it.type.rawClass)
            }
            .flatMap { owner ->
                Judged(
                    JudgedOwner(writing, reading, owner),
                    onUnprobed = { unprobed += owner.type },
                    onFallback = { memberName -> warnOnce(fallbackWarning(owner.type, memberName)) },
                    onUndecided = { memberName, valueType ->
                        unprobed += owner.type
                        undecidedCustom.getOrPut(owner.type) { LinkedHashSet() } += memberName to valueType
                    },
                ).unheld()
            }
            .map { (type, name, why) -> Found(label, type, name, why) }
        unprobed.forEach { type ->
            val classReason = UnprobedClasses.reasonOf(type)
            if (classReason != null) {
                warnOnce(UnprobedClasses.warning(type, classReason))
            } else {
                undecidedCustom[type].orEmpty().forEach { (name, valueType) ->
                    warnOnce(undecidedWarning(type, name, valueType))
                }
            }
        }
        return own
            .plus(UnheldStateMembers.unheldOf(label, model, warnOnce))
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
            "marks it read-only), or derive it from what is written: a computed getter, a by lazy val, or a val with no " +
            "such mark its class computes from its constructor's arguments."

    private fun fallbackWarning(type: JavaType, memberName: String): String =
        "The build could not verify ${type.rawClass.name}#$memberName by a snapshot round trip: its custom reader " +
            "mapped synthetic probe values to a fallback constant. Verify that the event log preserves $memberName."

    private fun undecidedWarning(type: JavaType, memberName: String, valueType: Class<*>): String =
        "The build could not decide by a snapshot round trip whether ${type.rawClass.name}#$memberName " +
            "(${valueType.name}) is preserved. Verify that the event log preserves $memberName."

    /**
     * What a round trip through a custom reader shows of a member: [Fallback] where what it reads back may be a constant
     * the reader maps a probe's value to, which is a loss where another member survives.
     */
    private sealed interface CustomOutcome {
        data object Survived : CustomOutcome
        class Undecided(val member: HeldMember) : CustomOutcome
        class Lost(val member: HeldMember, val why: Why) : CustomOutcome
        class Fallback(val member: HeldMember, val why: Why) : CustomOutcome
    }

    /** The members of [owner]'s class, as the model holds it at its position, that its JSON does not hold. */
    private class Judged(
        private val owner: JudgedOwner,
        private val onUnprobed: () -> Unit,
        private val onFallback: (String) -> Unit,
        private val onUndecided: (String, Class<*>) -> Unit,
    ) {
        private val members = carriedOf(owner.type)

        /** Whether a bridge, an any-setter or a builder may read any member back. */
        private val readsAny =
            owner.entriesHeld || owner.isBridging(members) || isReadByBuilder(owner.reading, owner.reads)

        fun unheld(): List<Triple<Class<*>, String, Why>> = if (owner.node.readerKind == Node.ReaderKind.CUSTOM) {
            unheldCustom()
        } else {
            members.mapNotNull { member ->
                val own = owner.definitionsOf(member)
                whyUnheld(member, own, owner.internalNamesOf(member, members, own))
                    ?.let { Triple(member.declaring, member.name, it) }
            }
        }

        private fun unheldCustom(): List<Triple<Class<*>, String, Why>> {
            val outcomes = members.mapNotNull(::probeCustomMember)
            val anySurvived = outcomes.any { it is CustomOutcome.Survived }
            return outcomes.mapNotNull { outcome ->
                when (outcome) {
                    is CustomOutcome.Lost -> Triple(outcome.member.declaring, outcome.member.name, outcome.why)
                    is CustomOutcome.Fallback -> if (anySurvived) {
                        Triple(outcome.member.declaring, outcome.member.name, outcome.why)
                    } else {
                        onFallback(outcome.member.name)
                        null
                    }
                    is CustomOutcome.Undecided -> {
                        onUndecided(outcome.member.name, outcome.member.valueType)
                        null
                    }
                    CustomOutcome.Survived -> null
                }
            }
        }

        private fun probeCustomMember(member: HeldMember): CustomOutcome? {
            val read = member.read ?: return null
            if (member.snapshotSlot != null) return null
            val own = owner.definitionsOf(member)
            val names = owner.internalNamesOf(member, members, own)
            holderWhy(own, names)?.let { return CustomOutcome.Lost(member, it) }
            val matchByEffect = member.declaring != owner.type.rawClass
            fun survives(lenient: Boolean): Boolean? =
                StateSnapshotProbe.roundTripsGiven(owner.type, member.name, read, matchByEffect, lenient)
            return when (survives(lenient = false)) {
                true -> CustomOutcome.Survived
                null -> CustomOutcome.Undecided(member)
                false -> {
                    val why = customLostWhy(member, own, names)
                    if (survives(lenient = true) == null) {
                        CustomOutcome.Fallback(member, why)
                    } else {
                        CustomOutcome.Lost(member, why)
                    }
                }
            }
        }

        private fun customLostWhy(member: HeldMember, own: List<BeanPropertyDefinition>, names: Set<String>): Why =
            UnheldStateMembers.whyRoundTripLost(
                ignoredType = owner.isIgnoredType(member),
                excluded = isExcluded(member, own, names),
                isWritten = isWritten(names),
                explicitlyIgnored = isExplicitlyIgnored(member, own, names),
                transientField = member.transientField,
            )

        private fun whyUnheld(member: HeldMember, own: List<BeanPropertyDefinition>, names: Set<String>): Why? {
            val isWritten = isWritten(names)
            val isRead = names.any { it in owner.read }
            val excludedOrIgnoredType = if (!isWritten) excludedOrIgnoredTypeWhy(member, own, names) else null
            return when {
                isWritten && isRead -> partialWhy(
                    member,
                    owner.heldProperties.filter { it.internalName in names },
                    bridged = false,
                )
                owner.unpairedAnyGetter?.let { isAnyGetterOf(it, member.name, names) } == true -> Why.UNREAD
                excludedOrIgnoredType != null -> resolveWithBridge(member, excludedOrIgnoredType)
                isRead -> null
                else ->
                    holderWhy(own, names)
                        // Lost only where a round trip shows it, if something may read it back (#10024, #10175).
                        ?: ownWhy(member, own, names)?.let { resolveWithBridge(member, it) }
            }
        }

        private fun isWritten(names: Set<String>): Boolean = names.any { it in owner.written }

        private fun resolveWithBridge(member: HeldMember, why: Why): Why? {
            if (!readsAny) return why
            val readBack = isReadBack(owner.type, member)
            if (readBack == null) onUnprobed()
            return if (readBack == false) why else partialWhy(member, owner.heldProperties, bridged = true)
        }

        private fun partialWhy(member: HeldMember, properties: List<Node.Property>, bridged: Boolean): Why? {
            if (properties.none(PartialHolds::isPartiallyHeld)) return null
            val slot = member.roundTripSlot()
            if (slot?.roundTripsAsBuilt() != true) onUnprobed()
            return PartialHolds.whyLost(slot, properties, bridged)
        }

        private fun excludedOrIgnoredTypeWhy(
            member: HeldMember,
            own: List<BeanPropertyDefinition>,
            names: Set<String>,
        ): Why? = when {
            owner.isIgnoredType(member) -> Why.IGNORED_TYPE
            isExcluded(member, own, names) -> Why.EXCLUDED
            else -> null
        }

        /** Whether the class's inclusions leave [member] out, by the names of its [own] properties in the JSON too. */
        private fun isExcluded(member: HeldMember, own: List<BeanPropertyDefinition>, names: Set<String>): Boolean =
            owner.isExcluded(member, names) && own.none { it.name in owner.includedNames.orEmpty() }

        /** Why [owner]'s holder leaves out a member (#10025): one Jackson makes no property of is not left out by it. */
        private fun holderWhy(own: List<BeanPropertyDefinition>, names: Set<String>): Why? {
            if (own.isEmpty()) return null
            return UnheldStateMembers.holderUnheldWhy(owner.node, owner.wireNamesOf(names, own), isWritten(names))
        }

        /** Why [member]'s own marks or its class's ignorals leave it out (#9839, #10025). */
        private fun ownWhy(member: HeldMember, own: List<BeanPropertyDefinition>, names: Set<String>): Why? {
            val explicitlyIgnored = isExplicitlyIgnored(member, own, names)
            return when {
                isWritten(names) -> Why.UNREAD.takeIf {
                    isReadOnlyMarked(owner.reading, owner.writes, owner.reads, names, member.accessors) ||
                        explicitlyIgnored
                }
                explicitlyIgnored -> Why.IGNORED
                member.transientField -> Why.TRANSIENT
                else -> null
            }
        }

        /**
         * Whether [member] is ignored by a mark of its own or by its class's ignorals. One access mark is no such mark:
         * [ownWhy] reads a read-only one where the member is written; only both together make Jackson drop the property.
         */
        private fun isExplicitlyIgnored(
            member: HeldMember,
            own: List<BeanPropertyDefinition>,
            names: Set<String>,
        ): Boolean {
            val accesses = member.accessors.flatMapTo(HashSet()) { owner.accessMarks[it].orEmpty() }
            val conflictingAccess =
                JsonProperty.Access.READ_ONLY in accesses && JsonProperty.Access.WRITE_ONLY in accesses
            val ignoredNames = owner.reads.ignoredPropertyNames
            return member.accessors.any { it in owner.ignoreMarked } || conflictingAccess ||
                own.any {
                    it.name in ignoredNames || it.internalName in ignoredNames || it.name in owner.classIgnoredNames
                } ||
                names.any { it in owner.classIgnoredNames }
        }
    }

    /**
     * Whether a round trip shows that [member], given at construction (including superclass `val`s and Java fields), is
     * read back; `null` where none can tell. A mutable Kotlin `var` is probed by the state check
     * ([UnheldStateMembers.unheldOf]).
     */
    private fun isReadBack(type: JavaType, member: HeldMember): Boolean? {
        val read = member.read ?: return null
        return member.snapshotSlot?.let(StateSnapshotProbe::roundTrips) ?: StateSnapshotProbe.roundTripsGiven(
            type,
            member.name,
            read,
            matchByEffect = member.declaring != type.rawClass,
        )
    }

    /** The members of [ownerType]'s class carrying a value given at construction or assigned after it. */
    internal fun carriedOf(ownerType: JavaType): List<HeldMember> = HeldMember.of(
        ownerType,
        ofKotlin = { level, overridden -> kotlinCarried(ownerType, level, overridden) },
        ofJava = { level -> javaCarried(ownerType, level) },
    )

    private fun kotlinCarried(ownerType: JavaType, level: Class<*>, overridden: Set<String>): Sequence<HeldMember> {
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
                HeldMember(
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

    private fun javaCarried(ownerType: JavaType, level: Class<*>): Sequence<HeldMember> {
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
                HeldMember(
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
}
