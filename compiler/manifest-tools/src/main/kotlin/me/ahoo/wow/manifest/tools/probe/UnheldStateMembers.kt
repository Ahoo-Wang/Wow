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
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter
import me.ahoo.wow.manifest.tools.probe.WrittenNode as Node

/**
 * The build's check that a value a state's sourcing functions can assign, which the member itself declares Wow's JSON
 * leaves out, is refused (#9181): Wow's JSON writes a state in its snapshot, the state a node shares and a state event's
 * state, and reads it back from them, so such a member holds, in a state loaded from a snapshot, the value its class
 * gives on construction, not the one its events set, and a decide function reads that.
 *
 * Such a member is a Kotlin `var` with a backing field (a private one, a `lateinit` one, a `@JvmField` one, a delegated
 * one's delegate; not a property a subclass overrides) or a Java field neither static nor final, of the state's class
 * or of any object its JSON holds (a value object, an unwrapped member's class, a container's element, a polymorphic
 * value's branch: the state's model, [WrittenModel]). It is refused when it is itself explicitly ignored: an
 * `@JsonIgnore` on its field or one of its accessors (as Jackson's introspection reads it, a bundle or a mix-in
 * included), its name in the class's `@JsonIgnoreProperties`, or a `@JvmField @Transient` field; and when the model,
 * at the object's position, does not both write and read back any property Jackson makes of it (every definition its
 * field, getter or setter belongs to), as a snapshot round trip of an instance ([StateSnapshotProbe]) shows. Where
 * the build cannot decide by one (no instance of the class, or no value of the member's type, to probe), a transient
 * field a getter of its name writes and nothing reads back is refused (#10027), and a member Wow's JSON leaves out for a reason it does not declare itself is refused only when no property definition of Jackson's
 * reaches its field, getter or setter, none writes it under its name and nothing reads it back (#9838): inferring
 * more refused shapes whose snapshot round-trips, #9213. A member read and not written is [UnwrittenReads]'.
 *
 * Not refused, since the build cannot tell which member they set: the members of an object whose class, at any level,
 * has a property Wow's JSON writes and reads back through a setter or a creator's parameter of no field of its own,
 * or whose any-setter reads back its any-getter's entries; an ignored member among them is a known miss. Not walked: a
 * class its reader reads whole (a delegating creator, a deserializer of its own).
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
        APPENDED("written by @JsonAppend and not read back: hold it in a property, or drop it"),
        ALIASED(
            "listed in another property's @JsonAlias, while its class has a property of that name, computed or not, " +
                "gives it up or does not include it, so a value stored under it is left out, or read in place of the " +
                "property's own: drop the alias, or have the class not name it itself (a getter kept for callers is " +
                "marked @JsonIgnore)",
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
        return unheldOf(label, model, partly = true, warn) +
            UnheldCollections.of(model, warn).map { (type, name) -> Found(label, type, name, Why.COLLECTION) }
    }

    /**
     * The members of each object [model] holds that a value of its class can be assigned after construction and that the
     * JSON of [label] does not hold: a state's, and an event's ([UnheldEventMembers]). With [partly], those it leaves out
     * for some values only as well.
     */
    fun unheldOf(label: String, model: WrittenModel, partly: Boolean, warn: (String) -> Unit): List<Found> {
        val writing = StateJson.mapper._serializationContext()
        val reading = StateJson.mapper._deserializationContext()
        // The classes whose members a probe was asked of: told to [warn] where it could not round-trip one.
        val probed = LinkedHashSet<JavaType>()
        val found = model.objects.filter { it.readsProperties && !isPlatform(it.type.rawClass) }
            .flatMap { owner -> unheld(writing, reading, owner, partly) { probed += owner.type } }
        probed.forEach { type -> UnprobedClasses.reasonOf(type)?.let { warn(UnprobedClasses.warning(type, it)) } }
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
        partly: Boolean,
        onProbed: () -> Unit,
    ): List<Pair<Assignable, Why>> {
        val type = owner.type
        val writes = writing.introspectBeanDescription(type)
        val reads = reading.introspectBeanDescription(type)
        val written = owner.properties.filter { it.written }.mapTo(HashSet()) { it.internalName }
        val read = owner.properties.filter { it.read != null }.mapTo(HashSet()) { it.internalName }
        // An any-setter reads back what an any-getter writes, from members the build cannot tell.
        val entriesHeld = owner.open?.anyGetter != null && owner.anySetter != null
        val members = assignableOf(type)
        // A setter or a creator's parameter of no field of its own anywhere in the object's class may set any member.
        val bridging = isBridging(writes, reads, written, read, members)
        val classIgnoredNames = attempt {
            reading.config.getDefaultPropertyIgnorals(type.rawClass, reads.classInfo).ignored
        }.orEmpty()
        val includedNames = attempt {
            reading.config.getDefaultPropertyInclusions(type.rawClass, reads.classInfo).included
        }
        val unpairedAnyGetterName = owner.open?.anyGetter?.takeIf { owner.anySetter == null }
        val marked = ignoreMarked(reading, reads, writes)
        val accessMarked = accessMarked(reading, reads, writes)
        val heldProperties = heldIn(owner, partly)
        return members.mapNotNull { member ->
            val definitionNames = definitionNamesOf(member, writes, reads)
            val names = internalNamesOf(member, members, definitionNames)
            val wireNames = wireNamesOf(member, names, writes, reads)
            val held = names.any { it in written } && names.any { it in read }
            val unpairedAnyGetter = unpairedAnyGetterName?.let { isAnyGetterOf(it, member.name, names) } == true
            val holderWhy = holderUnheldWhy(owner, wireNames, names.any { it in written })
            when {
                held -> heldProperties.filter { it.internalName in names }.let { properties ->
                    if (properties.any(::isPartiallyHeld)) onProbed()
                    partialHoldWhy(member, properties, bridged = false)?.let { member to it }
                }
                unpairedAnyGetter -> member to Why.UNREAD
                // [UnwrittenReads]' to refuse, or a value a written property's setter sets again, or a back reference.
                names.any { it in read } -> null
                holderWhy != null -> member to holderWhy
                else -> classifyUnheld(
                    onProbed,
                    reading,
                    writes,
                    reads,
                    member,
                    definitionNames,
                    names,
                    written,
                    bridging || entriesHeld,
                    classIgnoredNames,
                    includedNames,
                    marked,
                    accessMarked,
                    heldProperties,
                )
            }
        }
    }

    /** The properties [owner] writes and reads back, which may leave out some values; none where not asked [partly]. */
    private fun heldIn(owner: Node.Object, partly: Boolean): List<Node.Property> =
        if (partly) owner.properties.filter { it.written && it.read != null } else emptyList()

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

    /** Wire names Jackson assigns to [member] (from definitions owning its accessors or [names]), else [names]. */
    private fun wireNamesOf(
        member: Assignable,
        names: Set<String>,
        writes: BeanDescription,
        reads: BeanDescription,
    ): Set<String> = (writes.findProperties() + reads.findProperties())
        .filter { def -> def.internalName in names || membersOf(def).any { it.member in member.accessors } }
        .mapTo(HashSet()) { it.name }
        .ifEmpty { names }

    @Suppress("LongParameterList")
    private fun classifyUnheld(
        onProbed: () -> Unit,
        reading: DeserializationContext,
        writes: BeanDescription,
        reads: BeanDescription,
        member: Assignable,
        definitionNames: Set<String>,
        names: Set<String>,
        written: Set<String>,
        hasBridge: Boolean,
        classIgnoredNames: Set<String>,
        includedNames: Set<String>?,
        marked: Set<Member>,
        accessMarked: Set<Member>,
        heldProperties: List<Node.Property>,
    ): Pair<Assignable, Why>? {
        val explicitlyIgnored = member.accessors.any { it in marked || it in accessMarked } ||
            definitionNames.any { it in reads.ignoredPropertyNames } ||
            names.any { it in classIgnoredNames }
        val isWritten = names.any { it in written }
        val excluded = includedNames != null && member.name !in includedNames && names.none { it in includedNames }
        val ignoredType = isIgnoredType(reading, member.valueType)
        val roundTrip = member.snapshotSlot?.let {
            onProbed()
            StateSnapshotProbe.roundTrips(it)
        }
        val why = when (roundTrip) {
            true -> partialHoldWhy(member, heldProperties, bridged = true)
            false -> whyRoundTripLost(ignoredType, excluded, isWritten, explicitlyIgnored, member.transientField)
            null -> whyStaticallyUnheld(
                hasBridge,
                ignoredType,
                excluded,
                isWritten,
                explicitlyIgnored,
                member.transientField,
                isReadOnlyMarked(reading, writes, reads, names, member.accessors),
                // Its class's ignorals or its field's own modifier say so, unless a builder sets it by another name.
                writtenUnread = (explicitlyIgnored || isTransient(member)) && !isReadByBuilder(reading, reads),
                unreached = isUnreached(reading, writes, reads, member, definitionNames),
            )
        }
        return why?.let { member to it }
    }

    private fun whyRoundTripLost(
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

    @Suppress("LongParameterList")
    private fun whyStaticallyUnheld(
        hasBridge: Boolean,
        ignoredType: Boolean,
        excluded: Boolean,
        isWritten: Boolean,
        explicitlyIgnored: Boolean,
        transientField: Boolean,
        readOnlyMarked: Boolean,
        writtenUnread: Boolean,
        unreached: Boolean,
    ): Why? = when {
        hasBridge -> null
        ignoredType -> Why.IGNORED_TYPE
        excluded -> Why.EXCLUDED
        isWritten && (readOnlyMarked || writtenUnread) -> Why.UNREAD
        !isWritten && explicitlyIgnored -> Why.IGNORED
        transientField -> Why.TRANSIENT
        // Nothing Jackson writes or reads reaches it, whatever value the class holds: lost, probed or not. One written
        // under its name may be read back into its field (WowJson), which only a round trip shows.
        !isWritten && unreached -> Why.UNPROBED
        else -> null
    }

    /**
     * Whether nothing of Jackson's reaches [member]: no property definition owns its field, getter or setter
     * ([definitionNames]), none goes by its name (Jackson joins a field to accessors of its name, a superclass's
     * included), and its class is not read through a builder, which may set any member.
     */
    private fun isUnreached(
        reading: DeserializationContext,
        writes: BeanDescription,
        reads: BeanDescription,
        member: Assignable,
        definitionNames: Set<String>,
    ): Boolean = definitionNames.isEmpty() &&
        (writes.findProperties() + reads.findProperties()).none { it.internalName == member.name } &&
        !isReadByBuilder(reading, reads)

    /** Whether [member]'s field is transient: Jackson makes no property of it, though a getter of its name writes it. */
    private fun isTransient(member: Assignable): Boolean =
        member.accessors.any { it is Field && Modifier.isTransient(it.modifiers) }

    internal fun isIgnoredType(reading: DeserializationContext, valueType: Class<*>): Boolean = attempt {
        val annotated = reading.config.classIntrospectorInstance()
            .introspectClassAnnotations(reading.constructType(valueType))
        reading.annotationIntrospector.isIgnorableType(reading.config, annotated)
    } == true

    /** Whether [property] is written or read for some values only, which the round-trip probe checks. */
    internal fun isPartiallyHeld(property: Node.Property): Boolean =
        property.suppressed !in UNSUPPRESSED || property.contentSuppressed !in UNSUPPRESSED ||
            property.nullHandling != Node.NullHandling.SET || property.contentNullHandling != Node.NullHandling.SET

    private val UNSUPPRESSED = setOf(Node.Suppressed.NEVER, Node.Suppressed.CUSTOM)

    private fun partialHoldWhy(
        member: Assignable,
        properties: List<Node.Property>,
        bridged: Boolean,
    ): Why? = partialHoldWhy(member.roundTripSlot, properties, bridged)

    /**
     * Checks whether a held or bridged member loses values omitted by `@JsonInclude` (value or content) or
     * skipped/replaced by `@JsonSetter(nulls / contentNulls = SKIP / AS_EMPTY)` when round-tripped through
     * [StateJson.mapper] (#9212, #9291, #9320, #10175).
     */
    internal fun partialHoldWhy(
        slot: StateRoundTripProbe.Slot?,
        properties: List<Node.Property>,
        bridged: Boolean,
    ): Why? {
        if (slot == null) return null
        val suppressedModes = properties.asSequence()
            .map { it.suppressed }
            .filter { it != Node.Suppressed.NEVER && it != Node.Suppressed.CUSTOM }
            .distinct()
        if (suppressedModes.any { StateRoundTripProbe.losesSuppressed(slot, it) }) {
            return Why.PARTIAL_INCLUDE
        }
        val contentSuppressedModes = properties.asSequence()
            .map { it.contentSuppressed }
            .filter { it != Node.Suppressed.NEVER && it != Node.Suppressed.CUSTOM }
            .distinct()
        if (contentSuppressedModes.any {
                StateRoundTripProbe.losesContentSuppressed(slot, it, fallbackWhenUninstantiable = !bridged)
            }
        ) {
            return Why.PARTIAL_INCLUDE
        }
        val nullModes = properties.asSequence()
            .map { it.nullHandling }
            .filter { it != Node.NullHandling.SET }
            .distinct()
        if (nullModes.any { StateRoundTripProbe.losesNull(slot, it, fallbackWhenUninstantiable = !bridged) }) {
            return Why.NULLS_HANDLING
        }
        val contentNullModes = properties.asSequence()
            .map { it.contentNullHandling }
            .filter { it != Node.NullHandling.SET }
            .distinct()
        if (contentNullModes.any {
                StateRoundTripProbe.losesContentNull(slot, it, fallbackWhenUninstantiable = !bridged)
            }
        ) {
            return Why.NULLS_HANDLING
        }
        return null
    }

    /**
     * The Java members of the class Jackson's introspection finds an ignoral marker on (`@JsonIgnore`, in a bundle or a
     * mix-in as well): its fields and its methods, as the reader's and the writer's descriptions hold them.
     */
    private fun ignoreMarked(reading: DeserializationContext, vararg described: BeanDescription): Set<Member> {
        val introspector = reading.annotationIntrospector
        return described.flatMap { description ->
            description.classInfo.fields() + description.classInfo.memberMethods()
        }.filter { member -> attempt { introspector.hasIgnoreMarker(reading.config, member) } == true }
            .mapNotNullTo(HashSet()) { it.member }
    }

    /**
     * The Java members of the class carrying an explicit `READ_ONLY` or `WRITE_ONLY` access marker, so conflicting
     * access marks (e.g. field `READ_ONLY` + getter `WRITE_ONLY`) that cause Jackson to drop the property are still
     * attributed to the member itself (#9227).
     */
    private fun accessMarked(reading: DeserializationContext, vararg described: BeanDescription): Set<Member> {
        val introspector = reading.annotationIntrospector
        return described.flatMap { description ->
            description.classInfo.fields() + description.classInfo.memberMethods()
        }.filter { member ->
            val access = attempt { introspector.findPropertyAccess(reading.config, member) }
            access == JsonProperty.Access.READ_ONLY || access == JsonProperty.Access.WRITE_ONLY
        }.mapNotNullTo(HashSet()) { it.member }
    }

    /**
     * The internal names of Jackson property definitions that directly own one of [member]'s field, getter, or setter.
     */
    private fun definitionNamesOf(
        member: Assignable,
        writes: BeanDescription,
        reads: BeanDescription,
    ): Set<String> = (writes.findProperties() + reads.findProperties()).filter { definition ->
        membersOf(definition).any { it.member in member.accessors }
    }.mapTo(HashSet()) { it.internalName }

    /**
     * The internal names of every property Jackson makes of [member]: [definitionNames], or with none, the member's own
     * name, by which Jackson joins a field it does not use (a transient one) to the accessors it does, unless a member
     * of a subclass of [members] goes by that name and hides it.
     */
    private fun internalNamesOf(
        member: Assignable,
        members: List<Assignable>,
        definitionNames: Set<String>,
    ): Set<String> {
        if (definitionNames.isNotEmpty()) return definitionNames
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
    private class Assignable(
        val declaring: Class<*>,
        val name: String,
        val valueType: Class<*>,
        val accessors: List<Member>,
        val transientField: Boolean = false,
        val snapshotSlot: StateSnapshotProbe.Slot? = null,
        val roundTripSlot: StateRoundTripProbe.Slot? = null,
    )

    /**
     * [ownerType]'s members assignable after construction, its own and its supertypes', each level read as it is
     * written with type parameters resolved against [ownerType]. A Kotlin property a subclass overrides is not one:
     * its accessors dispatch to the override, so nothing assigns its field.
     */
    private fun assignableOf(ownerType: JavaType): List<Assignable> {
        val overridden = HashSet<String>()
        return generateSequence(ownerType.rawClass) { it.superclass }.takeWhile { !isPlatform(it) }.flatMap { level ->
            if (level.isAnnotationPresent(Metadata::class.java)) {
                val own = kotlinAssignable(ownerType, level, overridden).toList()
                overridden += level.kotlin.declaredMemberProperties.map { it.name }
                own.asSequence()
            } else {
                javaAssignable(ownerType, level)
            }
        }.toList()
    }

    private fun kotlinAssignable(ownerType: JavaType, level: Class<*>, overridden: Set<String>): Sequence<Assignable> {
        val levelBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
        return level.kotlin.declaredMemberProperties.asSequence()
            .filterIsInstance<KMutableProperty<*>>()
            .filter { it.visibility == KVisibility.PRIVATE || it.name !in overridden }
            .mapNotNull { property ->
                val field = attempt { property.javaField } ?: return@mapNotNull null
                val getter = attempt { property.javaGetter }
                val accessors = listOfNotNull(field, getter, attempt { property.javaSetter })
                // A `@JvmField` property has no getter; `@Transient` makes its field transient.
                val jvmFieldTransient = getter == null && Modifier.isTransient(field.modifiers)
                val valueType = StateSnapshotProbe.resolveKType(property.returnType, levelBindings)?.rawClass
                    ?: field.type
                val mutableProperty = property as? KMutableProperty1<*, *>
                val snapshotSlot = mutableProperty?.let { StateSnapshotProbe.kotlinSlot(ownerType, level, it, field) }
                val roundTripSlot = mutableProperty?.let { StateRoundTripProbe.kotlinSlot(ownerType, level, it, field) }
                Assignable(level, property.name, valueType, accessors, jvmFieldTransient, snapshotSlot, roundTripSlot)
            }
    }

    private fun javaAssignable(ownerType: JavaType, level: Class<*>): Sequence<Assignable> {
        val levelBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
        return level.declaredFields.asSequence()
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers) }
            .map {
                val valueType = StateJson.mapper.typeFactory.resolveMemberType(it.genericType, levelBindings).rawClass
                Assignable(
                    level,
                    it.name,
                    valueType,
                    listOf(it),
                    snapshotSlot = StateSnapshotProbe.javaSlot(ownerType, level, it),
                    roundTripSlot = StateRoundTripProbe.javaSlot(ownerType, level, it),
                )
            }
    }

    internal fun isPlatform(type: Class<*>): Boolean = WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
