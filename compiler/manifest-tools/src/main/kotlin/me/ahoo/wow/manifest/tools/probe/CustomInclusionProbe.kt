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

import com.fasterxml.jackson.annotation.JsonSubTypes
import me.ahoo.wow.manifest.tools.model.JacksonReads
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.hasContentReader
import me.ahoo.wow.manifest.tools.model.hasValueReader
import me.ahoo.wow.manifest.tools.model.membersOf
import me.ahoo.wow.manifest.tools.model.settablesOf
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import kotlin.reflect.KClass
import kotlin.reflect.full.companionObject
import kotlin.reflect.full.companionObjectInstance
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.isAccessible
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check of the filters that decide which values of a property, or which of its entries, Wow's JSON leaves out
 * (`@JsonInclude(CUSTOM)`): a value left out reads back as whatever the class gives the property when the JSON has none,
 * so a filter that leaves out any other value loses it, from the log, from a snapshot, and from a command each time a
 * node sends it on. A filter is code, so its answer is asked of it: each is made as Jackson makes it, and given the
 * values of the property the build can make, those a filter most often names first (the value of a new instance, null,
 * every constant of an enumeration and every subtype, the constants the value's class declares of itself, empty and zero
 * ones), then others. An instance holding each value it leaves out is written and read back.
 *
 * The value read back is compared field by field ([ProbeValueEquality.heldEqual]), never by an `equals`: one that passes
 * over a member would hide what is lost of it.
 *
 * It asks every member that carries a value, a `val` of a value object in a state among them, which the checks of a
 * state's assignable members ([UnheldStateMembers]) do not reach. Where no instance can be made, or the filter leaves out
 * none of the values made, the build is told so: the kernel asks the filter again of each value it is about to commit.
 */
internal object CustomInclusionProbe {
    /** A value a property is given, and which [kind] of value it is, as a refusal names it. */
    private class Candidate(val kind: String, val value: Any?)

    /** An instance holding a value of a [kind], which the filter [omitted] or not. */
    private class Trial(val kind: String, val instance: Any, val omitted: Boolean)

    /** What the trials show of a filter. */
    private sealed interface Verdict {
        data object Held : Verdict
        class Lost(val why: String) : Verdict
        class Undecided(val why: String) : Verdict
    }

    /** One filter as Jackson asks it: of a null once, when it is made, and of any other value by its `equals`. */
    private class Filter(private val instance: Any?, private val omitsNull: Boolean) {
        fun omits(value: Any?): Boolean = if (value == null) omitsNull else instance == value
    }

    private class Place(
        val owner: JavaType,
        val internalName: String,
        val filters: Node.CustomFilters,
        val members: List<AnnotatedMember>,
        val accessor: AnnotatedMember?,
        val command: Boolean,
        val customReader: Boolean = false,
        val propertyReader: ValueDeserializer<*>? = null,
    ) {
        val reader: JsonMapper get() = if (command) WowJson.mapper else StateJson.mapper
        val name: String get() = "${owner.rawClass.name}#$internalName"

        /** The member whose own `@JsonSubTypes` lists what its value, or what that contains, may be; null for none. */
        val listing: AnnotatedMember? get() = members.firstOrNull { it.getAnnotation(JsonSubTypes::class.java) != null }
    }

    /** Fails on each filter seen to lose a value, and tells [warn] of each that nothing could be seen of. */
    fun refuse(
        statesAndEvents: Collection<Class<*>>,
        commands: Collection<Class<*>>,
        models: WrittenModels,
        warn: (String) -> Unit,
    ) {
        val places = placesOf(statesAndEvents, command = false, models) + placesOf(commands, command = true, models)
        val lost = places.flatMap { place ->
            listOfNotNull(
                place.filters.value?.let { problemOf(place, it, content = false, warn) },
                place.filters.content?.let { problemOf(place, it, content = true, warn) },
            )
        }.distinct()
        check(lost.isEmpty()) { problem(lost) }
    }

    /** Each property with a filter that is written and read back, once for each class and reader context. */
    private fun placesOf(
        roots: Collection<Class<*>>,
        command: Boolean,
        models: WrittenModels,
        underCustom: Boolean = false,
        seen: MutableSet<Class<*>> = HashSet(),
    ): List<Place> {
        val reader = if (command) WowJson.mapper else StateJson.mapper
        return roots.distinct().flatMap { root ->
            val model = models.of(root, StateJson.mapper, reader)
            val reached = ReachedObjects.readBackIn(model)
            val contexts = readerContextsOf(model, reached, reader, underCustom)
            reached.filterNot {
                Modifier.isAbstract(it.type.rawClass.modifiers) || UnheldStateMembers.isPlatform(it.type.rawClass)
            }.flatMap { owner ->
                val modes = contexts[owner]?.ifEmpty { null } ?: setOf(if (underCustom) Unit else null)
                modes.flatMap { mode ->
                    val custom = underCustom || mode != null
                    val direct = mode as? ValueDeserializer<*>
                    owner.properties.filter { it.customFilters != Node.CustomFilters.NONE }
                        .filter { (it.read != null || isCarriedWhole(owner, it)) && (it.written || command) }
                        .map { p ->
                            val acc = p.accessor ?: fieldOrGetterOf(p.members)
                            Place(owner.type, p.internalName, p.customFilters, p.members, acc, command, custom, direct)
                        } + listOfNotNull(anyGetterOf(owner, command, custom, direct))
                } + hiddenCommandPlacesOf(owner, command, models, underCustom || Unit in modes, seen)
            }
        }.distinctBy { Triple(it.owner, it.internalName, it.propertyReader ?: it.customReader) }
    }

    private fun hiddenCommandPlacesOf(
        owner: Node.Object,
        command: Boolean,
        models: WrittenModels,
        custom: Boolean,
        seen: MutableSet<Class<*>>,
    ): List<Place> {
        if (!command) return emptyList()
        val unmodelled = if (!owner.readsProperties) unmodelledOf(owner, models, custom, seen) else emptyList()
        val opaqueWriteOnly = owner.properties.filter { !it.written && it.node is Node.Declared }.flatMap { p ->
            placesOf(nestedClassesOf(p.node.type).filter(seen::add), true, models, true, seen)
        }
        return unmodelled + opaqueWriteOnly
    }

    private fun readerContextsOf(
        model: WrittenModel,
        reached: List<Node.Object>,
        reader: JsonMapper,
        underCustom: Boolean,
    ): Map<Node.Object, Set<Any?>> {
        val found = IdentityHashMap<Node.Object, LinkedHashSet<Any?>>()
        val queue = ArrayDeque<Pair<Node.Object, Any?>>()
        val wrapped = EnteredValues()
        addContext(model, model.root, null, if (underCustom) Unit else null, found, queue, wrapped)
        while (queue.isNotEmpty()) {
            val (owner, mode) = queue.removeFirst()
            val childBase: Any? = if (mode != null || !owner.readsProperties) Unit else null
            owner.properties.forEach { p ->
                addContext(model, p.node, p, propertyModeOf(reader, owner, p, childBase), found, queue, wrapped)
            }
            WrappedValues.readBackEntryOf(model, owner)?.let {
                addContext(model, it, null, childBase, found, queue, wrapped)
            }
        }
        reached.forEach { found.putIfAbsent(it, linkedSetOf(if (underCustom) Unit else null)) }
        return found
    }

    private fun addContext(
        model: WrittenModel,
        node: Node,
        prop: Node.Property?,
        mode: Any?,
        found: MutableMap<Node.Object, LinkedHashSet<Any?>>,
        queue: ArrayDeque<Pair<Node.Object, Any?>>,
        wrapped: EnteredValues,
    ) {
        val nested = if (mode is ValueDeserializer<*>) Unit else mode
        when (node) {
            is Node.Bean -> recordContext(model.objectOf(node), mode, found, queue)
            is Node.Object -> recordContext(node, mode, found, queue)
            is Node.Array -> addContext(model, node.element, prop, nested, found, queue, wrapped)
            is Node.Map -> addContext(model, node.value, prop, nested, found, queue, wrapped)
            is Node.Reference -> addContext(model, node.content, prop, nested, found, queue, wrapped)
            is Node.Union -> node.branches.forEach { addContext(model, it.node, prop, nested, found, queue, wrapped) }
            is Node.Declared -> if (wrapped.enter(node) && WrappedValues.isReadBack(node, prop)) {
                WrappedValues.insideOf(model, node)?.let { addContext(model, it, null, nested, found, queue, wrapped) }
            }
            else -> Unit
        }
    }

    private fun recordContext(
        owner: Node.Object,
        mode: Any?,
        found: MutableMap<Node.Object, LinkedHashSet<Any?>>,
        queue: ArrayDeque<Pair<Node.Object, Any?>>,
    ) {
        if (found.getOrPut(owner, ::LinkedHashSet).add(mode)) queue += owner to mode
    }

    private fun propertyModeOf(reader: JsonMapper, owner: Node.Object, p: Node.Property, base: Any?): Any? {
        if (base != null) return Unit
        if (p.members.none { hasValueReader(it) || hasContentReader(it) }) return null
        if (p.node !is Node.Bean || p.members.none(::hasValueReader)) return Unit
        val t = owner.type
        return attempt {
            val b = reader._deserializationContext().findRootValueDeserializer(t) as? BeanDeserializerBase
            settablesOf(b, t, emptySet(), null).firstOrNull { it.name == p.name }?.valueDeserializer
        } ?: Unit
    }

    private fun anyGetterOf(o: Node.Object, cmd: Boolean, custom: Boolean, direct: ValueDeserializer<*>?): Place? {
        val name = o.open?.anyGetter ?: return null
        val mapper = if (cmd) WowJson.mapper else StateJson.mapper
        val getter = attempt { JacksonReads.writing(mapper, o.type).findAnyGetter() } ?: return null
        val cfg = mapper.serializationConfig()
        val inc = attempt { cfg.annotationIntrospector.findPropertyInclusion(cfg, getter) }
        val filters = Node.CustomFilters.of(inc).takeIf { it != Node.CustomFilters.NONE } ?: return null
        return Place(o.type, name, filters, listOf(getter), getter, cmd, custom, direct)
    }

    private fun unmodelledOf(o: Node.Object, models: WrittenModels, custom: Boolean, seen: MutableSet<Class<*>>): List<Place> {
        val modelled = o.properties.mapTo(HashSet()) { it.name }
        val described = attempt { JacksonReads.reading(WowJson.mapper, o.type).findProperties() }.orEmpty()
        val extras = attempt { CommandBodyJson.inclusions(o.type) }.orEmpty().filterKeys { it !in modelled }
        val direct = extras.mapValues { (_, inc) -> Node.CustomFilters.of(inc) }
            .filterValues { it != Node.CustomFilters.NONE }
            .map { (name, filters) ->
                val def = described.firstOrNull { it.name == name }
                val members = def?.let(::membersOf).orEmpty()
                Place(o.type, def?.internalName ?: name, filters, members, fieldOrGetterOf(members), true, custom)
            }
        val nested = extras.keys.flatMap { name ->
            val type = described.firstOrNull { it.name == name }?.primaryType ?: return@flatMap emptyList()
            placesOf(nestedClassesOf(type).filter(seen::add), true, models, true, seen)
        }
        return direct + nested
    }

    private fun nestedClassesOf(t: JavaType): List<Class<*>> = when {
        t.isContainerType || t.isReferenceType -> listOfNotNull(t.contentType).flatMap(::nestedClassesOf)
        t.rawClass.isPrimitive || UnheldStateMembers.isPlatform(t.rawClass) ->
            t.bindings.typeParameters.flatMap(::nestedClassesOf)
        else -> listOf(t.rawClass) + t.bindings.typeParameters.flatMap(::nestedClassesOf)
    }

    private fun fieldOrGetterOf(members: List<AnnotatedMember>): AnnotatedMember? =
        members.firstOrNull { it is AnnotatedField } ?: members.firstOrNull { it is AnnotatedMethod && it.parameterCount == 0 }

    /** Whether [property] of an [owner] read as a whole is a carried member (not a computed getter). */
    private fun isCarriedWhole(owner: Node.Object, property: Node.Property): Boolean {
        if (owner.readsProperties) return false
        val accessors = property.members.mapTo(HashSet()) { it.member }
        val held = AssignableMembers.of(owner.type) + UnheldEventMembers.carriedOf(owner.type)
        return held.any { member ->
            member.name == property.internalName || member.accessors.any { it in accessors }
        }
    }

    private fun problemOf(
        place: Place,
        filter: Node.CustomFilter,
        content: Boolean,
        warn: (String) -> Unit,
    ): String? {
        val named = "${place.name} (${if (content) "contentFilter" else "valueFilter"} ${nameOf(filter)})"
        return when (val verdict = judge(place, filter, content)) {
            Verdict.Held -> null
            is Verdict.Lost -> "$named: ${verdict.why}"
            is Verdict.Undecided -> {
                warn(
                    "The build could not tell whether an @JsonInclude(CUSTOM) filter loses a value: $named, since " +
                        "${verdict.why}. Verify that it leaves out only the value the class gives the property when " +
                        "the JSON has none; a commit that would lose another is refused when it is made.",
                )
                null
            }
        }
    }

    private fun nameOf(filter: Node.CustomFilter): String = filter.type?.name ?: "none, which leaves out null"

    private fun problem(lost: List<String>): String =
        "@JsonInclude(CUSTOM) filters that leave out a value the class does not give back: ${lost.joinToString("; ")}. " +
            "The log, a snapshot and a command sent on hold what Wow's JSON writes, so a value left out reads back as " +
            "the one the class gives the property when the JSON has none. Have the filter leave out only that one, " +
            "make the value it leaves out the property's default, or write the property always."

    private fun judge(place: Place, filter: Node.CustomFilter, content: Boolean): Verdict {
        // Without a valueFilter class, Jackson's BeanPropertyWriter omits nothing (neither null nor any value).
        if (!content && filter.type == null) return Verdict.Held
        val asked = filterOf(filter, content) ?: return Verdict.Undecided("the build could not make the filter")
        val slot = slotOf(place)?.takeIf { it.baseline() != null }
            ?: return Verdict.Undecided("the build could not make an instance of ${place.owner.rawClass.name}")
        val trials = try {
            if (content) contentTrials(place, slot, asked) else valueTrials(place, slot, asked)
        } catch (failed: FilterFailedException) {
            return Verdict.Lost("its equals fails on ${failed.kind} (${failed.cause?.javaClass?.simpleName})")
        }
        return verdictOf(place, slot, trials)
            .takeUnless { it == Verdict.Held && place.customReader && place.propertyReader == null }
            ?: Verdict.Undecided("a holding property reads ${place.owner.rawClass.name} with its own deserializer")
    }

    private fun verdictOf(place: Place, slot: StateRoundTripProbe.Slot, trials: List<Trial>): Verdict {
        var readAny = false
        var checkedOmitted = false
        var unwrittenOmitted = false
        var unread: Trial? = null
        for (trial in trials) {
            val json = DeclaredTypeFidelity.writeValue(place.command, place.owner, trial.instance, place.reader)
                .getOrNull()
            if (json == null) {
                if (trial.omitted) unwrittenOmitted = true
                continue
            }
            val back = readBack(place, json)
            if (back == null) {
                if (trial.omitted && unread == null) unread = trial
                continue
            }
            readAny = true
            val isHeld = ProbeValueEquality.heldEqual(
                attempt { slot.read(back) },
                attempt { slot.read(trial.instance) },
            )
            if (trial.omitted) {
                if (!isHeld) return Verdict.Lost("it leaves out ${trial.kind}, which reads back as another")
                checkedOmitted = true
            }
        }
        return summarizeVerdict(trials, readAny, checkedOmitted, unwrittenOmitted, unread)
    }

    private fun readBack(place: Place, json: String): Any? = when (val deser = place.propertyReader) {
        null -> DeclaredTypeFidelity.readValue(place.owner, json, place.reader).getOrNull()
        else -> attempt {
            place.reader.createParser(json).use {
                it.nextToken()
                deser.deserialize(it, place.reader._deserializationContext())
            }
        }
    }

    private fun summarizeVerdict(
        trials: List<Trial>,
        readAny: Boolean,
        checkedOmitted: Boolean,
        unwrittenOmitted: Boolean,
        unread: Trial?,
    ): Verdict = when {
        trials.none { it.omitted } ->
            Verdict.Undecided("the filter leaves out none of the values the build can make")
        unread != null -> if (readAny) {
            Verdict.Lost("it leaves out ${unread.kind}, and the class does not read without it")
        } else {
            Verdict.Undecided("Wow's JSON reads back no instance the build makes of its class")
        }
        unwrittenOmitted || !checkedOmitted ->
            Verdict.Undecided("Wow's JSON could not write an instance holding a value the filter leaves out")
        else -> Verdict.Held
    }

    private fun valueTrials(place: Place, slot: StateRoundTripProbe.Slot, filter: Filter): List<Trial> {
        val current = slot.baseline()?.let { attempt { slot.read(it) } }
        return candidatesOf(slot.valueType, slot.nullable, current, place.listing).mapNotNull { candidate ->
            val instance = attempt { slot.make(candidate.value) } ?: return@mapNotNull null
            // As the writer reads it: the JVM gives a value class's property as what that holds.
            val written = place.accessor?.let { accessor ->
                attempt {
                    accessor.fixAccess(true)
                    accessor.getValue(instance)
                }
            } ?: attempt { slot.read(instance) }
            Trial(candidate.kind, instance, filter.asked(candidate.kind, written))
        }
    }

    private fun contentTrials(place: Place, slot: StateRoundTripProbe.Slot, filter: Filter): List<Trial> =
        StateRoundTripProbe.contentsOf(slot) { type, nullable ->
            candidatesOf(type, nullable, current = null, place.listing).map { it.kind to it.value }
        }.mapNotNull { (kind, item, container) ->
            attempt { slot.make(container) }?.let { Trial("an entry that is $kind", it, filter.asked(kind, item)) }
        }

    /** A filter's `equals` that fails on a value of a [kind], which the commit that writes one would fail on. */
    private class FilterFailedException(val kind: String, cause: Exception) : RuntimeException(cause)

    @Suppress("TooGenericExceptionCaught") // The filter is the domain's: it fails as it likes.
    private fun Filter.asked(kind: String, value: Any?): Boolean = try {
        omits(value)
    } catch (failure: Exception) {
        throw FilterFailedException(kind, failure)
    }

    /** The filter Jackson makes of [filter], whatever its visibility; null where it cannot make it. */
    private fun filterOf(filter: Node.CustomFilter, content: Boolean): Filter? {
        val type = filter.type ?: return Filter(null, omitsNull = content)
        val writing = StateJson.mapper._serializationContext()
        return attempt {
            val instance: Any? = writing.includeFilterInstance(null, type)
            val omitsNull = if (instance == null) content else writing.includeFilterSuppressNulls(instance)
            Filter(instance, omitsNull)
        }
    }

    /** How the build makes an instance of [place]'s class holding a value of its property, and reads it; null for none. */
    private fun slotOf(place: Place): StateRoundTripProbe.Slot? {
        val accessors = place.members.mapTo(HashSet()) { it.member }
        val held = AssignableMembers.of(place.owner) + UnheldEventMembers.carriedOf(place.owner)
        val own = held.filter { member -> member.accessors.any { it in accessors } }
            .ifEmpty { held.filter { it.name == place.internalName } }
        return own.firstNotNullOfOrNull { it.roundTripSlot() }
    }

    /**
     * The values of [type] a filter is asked of, [current] being the one a new instance holds (null for none) and
     * [listing] the property's member that lists subtypes itself, null for none.
     */
    private fun candidatesOf(
        type: JavaType,
        nullable: Boolean,
        current: Any?,
        listing: AnnotatedMember?,
    ): List<Candidate> = buildList {
        val raw = type.rawClass
        if (current != null) add(Candidate("the value of a new instance", current))
        if (nullable) add(Candidate("null", null))
        if (raw.isEnum) {
            addAll(raw.enumConstants.map { Candidate("an enum constant", it) })
        } else {
            addAll(subtypesOf(type, listing))
        }
        addAll(constantsOf(raw))
        addAll(StateRoundTripProbe.defaultsOf(type).map { Candidate("an empty or zero value", it) })
        addAll(othersThan(type, current))
    }

    /**
     * A value of each class a [type] is written as beside itself, which the type names or the property's member
     * [listing] does, and the constants each names.
     */
    private fun subtypesOf(type: JavaType, listing: AnnotatedMember?): List<Candidate> {
        val leaves = DeclaredTypeSamples.subtypeLeaves(type.rawClass, listing, emptyList())
        // What a container's property lists is of its content, not of the container.
        return leaves.filter { type.rawClass.isAssignableFrom(it) }.flatMap { leaf ->
            val sample = attempt { leaf.kotlin.objectInstance }
                ?: DeclaredTypeSamples.sample(DeclaredTypeSamples.specialize(type, leaf), depth = 1)?.value
            listOfNotNull(sample).map { Candidate("a subtype instance", it) } + constantsOf(leaf)
        }
    }

    /** Values of [type] other than [current]: two plain ones, one made anew, and [current] with one part changed. */
    private fun othersThan(type: JavaType, current: Any?): List<Candidate> {
        val plain = listOf(false, true).mapNotNull { DeclaredTypeVariants.cleanScalar(type.rawClass, it) } +
            listOfNotNull(attempt { StateSnapshotProbe.distinctForJavaType(type, current, 0) })
        return plain.map { Candidate("a value other than the default", it) } +
            DeclaredTypeLeafVariants.leafVariants(type, current, 0).variants.map { variant ->
                val member = variant.memberName?.let { " in $it alone" }.orEmpty()
                Candidate("a value that differs from the default$member", variant.value)
            }
    }

    /**
     * The values of [raw] that it names itself, in a static field or in its companion object (`EMPTY`), which a filter
     * often names: a companion's `val` is a static field of its class, but a value class's holds no more than its value.
     */
    private fun constantsOf(raw: Class<*>): List<Candidate> {
        if (raw.isEnum || raw.isPrimitive || UnheldStateMembers.isPlatform(raw)) return emptyList()
        val statics = raw.declaredFields.filter { Modifier.isStatic(it.modifiers) && raw.isAssignableFrom(it.type) }
            .mapNotNull { field ->
                attempt { field.takeIf { it.trySetAccessible() }?.get(null) }
            }
        return (statics + companionConstantsOf(raw)).map { Candidate("a declared constant", it) }
    }

    private fun companionConstantsOf(raw: Class<*>): List<Any> {
        if (!raw.isAnnotationPresent(Metadata::class.java)) return emptyList()
        val companion = attempt { raw.kotlin.companionObjectInstance } ?: return emptyList()
        return attempt { raw.kotlin.companionObject?.declaredMemberProperties }.orEmpty()
            .filter { (it.returnType.classifier as? KClass<*>)?.java == raw }
            .mapNotNull { property ->
                attempt {
                    property.isAccessible = true
                    property.getter.call(companion)
                }
            }
    }
}
