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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.model.isAnyGetterOf
import me.ahoo.wow.manifest.tools.model.isReadByBuilder
import me.ahoo.wow.manifest.tools.model.isReadOnlyMarked
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check that a value a state's sourcing functions can assign, which the member itself declares Wow's JSON
 * leaves out, is refused (#9181): Wow's JSON writes a state in its snapshot, the state a node shares and a state event's
 * state, and reads it back from them, so such a member holds, in a state loaded from a snapshot, the value its class
 * gives on construction, not the one its events set, and a decide function reads that.
 *
 * Such a member is a Kotlin `var` with a backing field (a private one, a `lateinit` one, a `@JvmField` one, a delegated
 * one's delegate; not a property a subclass overrides) or a Java field neither static nor final, of the state's class
 * or of any object its JSON holds (a value object, an unwrapped member's class, a container's element, a polymorphic
 * value's branch, what a value class, a `@JsonValue` class or a converted value is written as, an any-getter's entry:
 * the state's model, [WrittenModel], and what is written in its values' place, [ReachedObjects]). It is refused when it
 * is itself explicitly ignored: an `@JsonIgnore` on its field or one of its accessors (as Jackson's introspection reads
 * it, a bundle or a mix-in included), its name in the class's `@JsonIgnoreProperties`, or a `@JvmField @Transient`
 * field; and when the model,
 * at the object's position, does not both write and read back any property Jackson makes of it (every definition its
 * field, getter or setter belongs to), as a snapshot round trip of an instance ([StateSnapshotProbe]) shows. Where
 * the build cannot decide by one (no instance of the class, or no value of the member's type, to probe), a transient
 * field a getter of its name writes and nothing reads back is refused (#10027), and a member Wow's JSON leaves out for a reason it does not declare itself is refused only when no property definition of Jackson's
 * reaches its field, getter or setter, none writes it under its name and nothing reads it back (#9838): inferring
 * more refused shapes whose snapshot round-trips, #9213. A member read and not written is [UnwrittenReads]'.
 *
 * Not refused, since the build cannot tell which member they set: the members of an object whose class, at any level,
 * has a property Wow's JSON writes and reads back through a setter or a creator's parameter of no field of its own,
 * or whose any-setter reads back its any-getter's entries; an ignored member among them is a known miss. A non-platform
 * bean object whose reader is a custom deserializer or converter (`Node.ReaderKind.CUSTOM`) is probed across a real
 * snapshot round trip and checked against its holder's ignorals/inclusions (#10389): any assignable member whose value
 * is lost is refused, and an uninstantiable class is warned of via [UnprobedClasses]. Not walked: a delegating creator
 * or what a wrapper read as another value is written as.
 */
internal object UnheldStateMembers {
    /** Why a member is not held: what Wow's JSON does with it. */
    enum class Why(val text: String) {
        IGNORED(
            "ignored explicitly: by its own @JsonIgnore or access marks, or its class's or its holder's " +
                "@JsonIgnoreProperties"
        ),
        TRANSIENT("a @JvmField @Transient field, which Jackson does not see"),
        IGNORED_TYPE("its type is marked @JsonIgnoreType, so Jackson leaves it out"),
        EXCLUDED("excluded by its class's or its holder's @JsonIncludeProperties"),
        UNREAD(
            "written by Wow's JSON and not read back (for example @JsonProperty(access = READ_ONLY), allowGetters, " +
                "transient getter, or unpaired @JsonAnyGetter)",
        ),
        UNSEEN("not seen by Jackson (for example a private var or field with no setter/creator reading it back)"),
        UNPROBED(
            "not seen by Jackson: no property of its class reaches it, nor any setter, creator or any-setter of the " +
                "class, and the build could not decide by a snapshot round trip (no instance of the class, or no " +
                "value of its type, to probe)",
        ),
        PARTIAL_INCLUDE("omitted for some values by @JsonInclude, whose snapshot reads back its construction value"),
        NULLS_HANDLING("skips or replaces null via @JsonSetter(nulls), whose snapshot reads back another value"),
        COLLECTION("a val whose mutable collection, map or array changes without a change in what Wow's JSON writes"),
    }

    /**
     * A member [name] of [type] in the state [label] that a snapshot does not hold, and [why]; for one the build could
     * not probe, its [valueType], whose values or whose owner's the probe could not make.
     */
    data class Found(
        val label: String,
        val type: Class<*>,
        val name: String,
        val why: Why,
        val valueType: Class<*>? = null,
    ) {
        override fun toString(): String = "${type.name}#$name${valueType?.let { ": ${it.name}" }.orEmpty()} (${why.text})"
    }

    /**
     * The members of the states of [fragment], of the classes [types] holds by schema key, no snapshot holds; each class
     * a probe could not round-trip told to [warn] once ([UnprobedClasses]).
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
                    val state = types[Manifest.schemaKey(aggregate.state.schema)] ?: return@forEach
                    val label = "${context.name}.${aggregate.name} state (${state.name})"
                    addAll(problems(label, state, models) { if (told.add(it)) warn(it) })
                }
            }
        }.distinctBy { listOf(it.label, it.type, it.name) }
    }

    /**
     * The members of [state], labelled [label], and of each object its JSON holds, that no snapshot holds: each object
     * at each position the model writes it (a holder's `@JsonIgnoreProperties` or `@JsonIncludeProperties` drops
     * properties there, a type argument of an ignored type there). With them, the vals of a mutable collection an
     * element is added to unseen ([UnheldCollections]).
     */
    fun problems(label: String, state: Class<*>, models: WrittenModels, warn: (String) -> Unit = {}): List<Found> {
        val model = models.of(state, StateJson.mapper, StateJson.mapper)
        return unheldOf(label, model, warn) +
            UnheldCollections.of(model, warn).map { (type, name) -> Found(label, type, name, Why.COLLECTION) }
    }

    /**
     * The members of each object [model] holds that a value of its class can be assigned after construction and that the
     * JSON of [label] does not hold, or leaves out for some values: a state's, and an event's ([UnheldEventMembers]).
     */
    fun unheldOf(label: String, model: WrittenModel, warn: (String) -> Unit): List<Found> {
        val writing = StateJson.mapper._serializationContext()
        val reading = StateJson.mapper._deserializationContext()
        // The classes whose members a probe was asked of: told to [warn] where it could not round-trip one.
        val probed = LinkedHashSet<JavaType>()
        val unprobedCustom = LinkedHashMap<JavaType, MutableSet<HeldMember>>()
        val found = ReachedObjects.readBackIn(model)
            .filter { (it.readsProperties || it.readerKind == Node.ReaderKind.CUSTOM) && !isPlatform(it.type.rawClass) }
            .flatMap { node ->
                val members = AssignableMembers.of(node.type)
                // A class read by a deserializer of its own is described only where it has a member to ask of.
                if (members.isEmpty() && !node.readsProperties) return@flatMap emptyList()
                Judged(
                    JudgedOwner(writing, reading, node),
                    members,
                    onProbed = { probed += node.type },
                    onUnprobed = { member -> unprobedCustom.getOrPut(node.type) { LinkedHashSet() } += member },
                ).unheld()
            }
        probed.forEach { type ->
            val classReason = UnprobedClasses.reasonOf(type)
            if (classReason != null) {
                warn(UnprobedClasses.warning(type, classReason))
            } else {
                unprobedCustom[type].orEmpty().forEach { member -> warn(unprobedCustomWarning(type, member)) }
            }
        }
        return found
            .map { (member, why) ->
                Found(label, member.declaring, member.name, why, member.valueType.takeIf { why == Why.UNPROBED })
            }
            // One member once, whatever its type at each position its owner is held at.
            .distinctBy { listOf(it.type, it.name, it.why) }
    }

    /** The failure of [problems]: each state's members, the cause and the ways out, a val's collection by its own. */
    fun problem(found: List<Found>): String {
        val (filled, assigned) = found.partition { it.why == Why.COLLECTION }
        val assignedProblem = assigned.takeIf { it.isNotEmpty() }?.let(::assignedProblem)
        return listOfNotNull(assignedProblem, filled.takeIf { it.isNotEmpty() }?.let(UnheldCollections::problem))
            .joinToString(" ")
    }

    private fun assignedProblem(found: List<Found>): String =
        "States whose classes hold a value a sourcing function can assign that Wow's JSON does not write and read " +
            "back: " + found.groupBy { it.label }.entries.joinToString("; ") { (label, members) ->
                "$label: ${members.joinToString(", ")}"
            } + ". A snapshot, the state a node shares and a state event's state hold what Wow's JSON writes and " +
            "reads back, so a state loaded from one holds the value such a member's class gives on construction, " +
            "not the one its events set, and a decide function reads that. Have Wow's JSON write it and read it " +
            "back (remove what ignores it), or make it a val, a by lazy val or a computed getter derived from the " +
            "members Wow's JSON writes."

    private fun unprobedCustomWarning(type: JavaType, member: HeldMember): String =
        "The build could not decide by a snapshot round trip whether ${type.rawClass.name}#${member.name} " +
            "(${member.valueType.name}) is preserved. Verify that snapshots preserve ${member.name}."

    /**
     * Which of [members], those of [owner]'s class a value can be assigned to, the object does not hold where the model
     * holds it. [onProbed] is told of each probe, so an uninstantiable class is warned of; [onUnprobed] of a member no
     * distinct sample can be made for, in a class read by a deserializer of its own.
     */
    private class Judged(
        private val owner: JudgedOwner,
        private val members: List<HeldMember>,
        private val onProbed: () -> Unit,
        private val onUnprobed: (HeldMember) -> Unit,
    ) {
        fun unheld(): List<Pair<HeldMember, Why>> {
            if (!owner.node.readsProperties) return judge(::whyCustomUnheld)
            // A setter or a creator's parameter of no field of its own, or an any-setter, may set any member.
            val bridged = owner.isBridging(members) || owner.entriesHeld
            return judge { member, own, names -> whyUnheld(member, own, names, bridged) }
        }

        /** Each member [why] gives a reason for, asked with its own property definitions and their internal names. */
        private fun judge(
            why: (member: HeldMember, own: List<BeanPropertyDefinition>, names: Set<String>) -> Why?,
        ): List<Pair<HeldMember, Why>> = members.mapNotNull { member ->
            val own = owner.definitionsOf(member)
            why(member, own, owner.internalNamesOf(member, members, own))?.let { member to it }
        }

        private fun whyUnheld(
            member: HeldMember,
            own: List<BeanPropertyDefinition>,
            names: Set<String>,
            bridged: Boolean,
        ): Why? {
            val isWritten = names.any { it in owner.written }
            val isRead = names.any { it in owner.read }
            val holderWhy = holderUnheldWhy(owner.node, owner.wireNamesOf(names, own).ifEmpty { names }, isWritten)
            return when {
                isWritten && isRead -> heldPartialWhy(member, names)
                owner.unpairedAnyGetter?.let { isAnyGetterOf(it, member.name, names) } == true -> Why.UNREAD
                // [UnwrittenReads]' to refuse, or a value a written property's setter sets again, or a back reference.
                isRead -> null
                holderWhy != null -> holderWhy
                else -> whyLeftOut(member, own, names, bridged)
            }
        }

        private fun heldPartialWhy(member: HeldMember, names: Set<String>): Why? {
            val properties = owner.heldProperties.filter { it.internalName in names }
            if (properties.any(PartialHolds::isPartiallyHeld)) onProbed()
            return PartialHolds.whyLost(member.roundTripSlot(), properties, bridged = false)
        }

        /**
         * Why an object whose reader is a custom deserializer or converter ([Node.ReaderKind.CUSTOM], #10389) does not
         * hold [member]: its holder leaves it out, or its value is lost across a snapshot round trip.
         */
        private fun whyCustomUnheld(
            member: HeldMember,
            own: List<BeanPropertyDefinition>,
            names: Set<String>,
        ): Why? {
            val isWritten = names.any { it in owner.written }
            val holderWhy = holderUnheldWhy(owner.node, owner.wireNamesOf(names, emptyList()), isWritten)
            if (holderWhy != null) return holderWhy
            onProbed()
            return when (member.snapshotSlot?.let(StateSnapshotProbe::roundTrips)) {
                true -> null
                false -> whyLost(member, own, names)
                null -> {
                    onUnprobed(member)
                    null
                }
            }
        }

        /** Why a [member] Wow's JSON does not both write and read is not held: as a round trip shows, where one can. */
        private fun whyLeftOut(
            member: HeldMember,
            own: List<BeanPropertyDefinition>,
            names: Set<String>,
            bridged: Boolean,
        ): Why? {
            val roundTrip = member.snapshotSlot?.let {
                onProbed()
                StateSnapshotProbe.roundTrips(it)
            }
            return when (roundTrip) {
                true -> PartialHolds.whyLost(member.roundTripSlot(), owner.heldProperties, bridged = true)
                false -> whyLost(member, own, names)
                null -> if (bridged) null else whyStaticallyUnheld(member, own, names)
            }
        }

        private fun whyLost(member: HeldMember, own: List<BeanPropertyDefinition>, names: Set<String>): Why =
            whyRoundTripLost(
                ignoredType = owner.isIgnoredType(member),
                excluded = owner.isExcluded(member, names),
                isWritten = names.any { it in owner.written },
                explicitlyIgnored = isExplicitlyIgnored(member, own, names),
                transientField = member.transientField,
            )

        private fun whyStaticallyUnheld(
            member: HeldMember,
            own: List<BeanPropertyDefinition>,
            names: Set<String>,
        ): Why? {
            val isWritten = names.any { it in owner.written }
            val explicitlyIgnored = isExplicitlyIgnored(member, own, names)
            return when {
                owner.isIgnoredType(member) -> Why.IGNORED_TYPE
                owner.isExcluded(member, names) -> Why.EXCLUDED
                isWritten && isMarkedUnread(member, names, explicitlyIgnored) -> Why.UNREAD
                !isWritten && explicitlyIgnored -> Why.IGNORED
                member.transientField -> Why.TRANSIENT
                // Nothing Jackson writes or reads reaches it, whatever value the class holds: lost, probed or not. One
                // written under its name may be read back into its field (WowJson), which only a round trip shows.
                !isWritten && isUnreached(member, own) -> Why.UNPROBED
                else -> null
            }
        }

        /**
         * Whether [member] is ignored by a mark of its own or by its class's ignorals. One access mark of its own is
         * enough: conflicting ones (a field's `READ_ONLY` beside its getter's `WRITE_ONLY`) make Jackson drop the
         * property (#9227).
         */
        private fun isExplicitlyIgnored(
            member: HeldMember,
            own: List<BeanPropertyDefinition>,
            names: Set<String>,
        ): Boolean = member.accessors.any { it in owner.ignoreMarked || it in owner.accessMarks } ||
            own.any { it.internalName in owner.reads.ignoredPropertyNames } ||
            names.any { it in owner.classIgnoredNames }

        /**
         * Whether a written [member] is marked as one nothing reads back: read-only, or, unless a builder sets it by
         * another name, by its class's ignorals or its field's own modifier.
         */
        private fun isMarkedUnread(member: HeldMember, names: Set<String>, explicitlyIgnored: Boolean): Boolean =
            isReadOnlyMarked(owner.reading, owner.writes, owner.reads, names, member.accessors) ||
                (explicitlyIgnored || isTransient(member)) && !isReadByBuilder(owner.reading, owner.reads)

        /**
         * Whether nothing of Jackson's reaches [member]: no property definition is its [own], none goes by its name
         * (Jackson joins a field to accessors of its name, a superclass's included), and its class is not read through
         * a builder, which may set any member.
         */
        private fun isUnreached(member: HeldMember, own: List<BeanPropertyDefinition>): Boolean = own.isEmpty() &&
            owner.definitions.none { it.internalName == member.name } && !isReadByBuilder(owner.reading, owner.reads)

        /** Whether [member]'s field is transient: Jackson makes no property of it, though a getter of its name writes it. */
        private fun isTransient(member: HeldMember): Boolean =
            member.accessors.any { it is Field && Modifier.isTransient(it.modifiers) }
    }

    /**
     * Why a holder property's contextual `@JsonIgnoreProperties` / `@JsonIncludeProperties` leaves a member unheld at
     * [owner]'s position (#9195), bypassing [StateSnapshotProbe], which round-trips [owner]'s class at the root without
     * the holder's annotations.
     */
    fun holderUnheldWhy(owner: Node.Object, wireNames: Set<String>, isWritten: Boolean): Why? = when {
        owner.holderIncluded != null && wireNames.none { it in owner.holderIncluded } -> Why.EXCLUDED
        wireNames.any { it in owner.holderReadIgnored || it in owner.holderWriteIgnored } ->
            if (isWritten) Why.UNREAD else Why.IGNORED
        else -> null
    }

    /** Why a round trip loses a member: the first of what is said of it that tells. */
    internal fun whyRoundTripLost(
        ignoredType: Boolean,
        excluded: Boolean,
        isWritten: Boolean,
        explicitlyIgnored: Boolean,
        transientField: Boolean,
    ): Why = when {
        ignoredType -> Why.IGNORED_TYPE
        excluded -> Why.EXCLUDED
        isWritten -> Why.UNREAD
        explicitlyIgnored -> Why.IGNORED
        transientField -> Why.TRANSIENT
        else -> Why.UNSEEN
    }

    internal fun isPlatform(type: Class<*>): Boolean = WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
