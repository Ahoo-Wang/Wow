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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.schedule.ScheduledCommands
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import tools.jackson.core.JacksonException
import tools.jackson.core.util.ByteArrayBuilder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.ObjectWriter
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.io.OutputStream
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns events into what the log stores, and back. Events are named by the model, never by class name, so renaming
 * or moving a class does not orphan its history. States go into and come out of snapshots the same way.
 *
 * The default mapper is Wow's state mapper ([StateJson.mapper], of [me.ahoo.wow.spi.json.WowJson]'s configuration),
 * which keeps every JSON number exact: an untyped value reads a decimal as a [java.math.BigDecimal]. It also fills a
 * mutable state's read-only collections in place, and reads a set back in the order it was written, and a map in the
 * order the text has its keys, which a store may change.
 */
@InternalWowApi
class EventCodec(val mapper: JsonMapper = DEFAULT_MAPPER) {
    private val stateFingerprints = ConcurrentHashMap<Class<*>, String>()
    private val sensitivityFingerprints = ConcurrentHashMap<Class<*>, String>()
    private val factory = mapper.tokenStreamFactory()
    private val writers = ConcurrentHashMap<Class<*>, ObjectWriter>()
    private val readers = ConcurrentHashMap<Class<*>, ObjectReader>()
    private val treeReader: ObjectReader = mapper.reader()
    private val leftOutFields = LeftOutFields(mapper)
    private val negativeScales = NegativeScales(mapper)
    private val customInclusions = CustomInclusions(mapper)
    private val settledCommands = SettledCommands(::readerFor)
    private val verifiedBodies = ThreadLocal<IdentityHashMap<Any, String>>()

    /** The sizes of the states this codec writes and reads, which a state cache weighs them by. */
    val sizes: StateSizes = StateSizes()

    /** [event] as a record of [model]. */
    fun encode(model: AggregateModel<*>, event: Any): EventRecord {
        val type = model.eventType(event.javaClass)
        val body = consumeVerified(event) ?: writeJsonText(event)
        return EventRecord(type.name, type.revision, body)
    }

    private fun consumeVerified(event: Any): String? {
        val held = verifiedBodies.get() ?: return null
        val body = held.remove(event)
        if (held.isEmpty()) verifiedBodies.remove()
        return body
    }

    private fun rememberVerified(event: Any, body: String?) {
        if (body == null) return
        val held = verifiedBodies.get() ?: IdentityHashMap<Any, String>().also(verifiedBodies::set)
        held[event] = body
    }

    /**
     * [command] as a node it is forwarded to reads it, for its decision to be the same wherever it is sent from
     * ([SettledCommands]): one built in process with a decimal of negative scale holds the integer (#10418), as one
     * read from a request does already; every other is itself.
     */
    internal fun settledCommand(command: Command<*>): Command<*> = settledCommands.of(command)

    /**
     * [events], just decided, as their records give them back, for the state to evolve as every replay evolves it: an
     * event that holds a decimal of negative scale is read back from its JSON, which has the integer (#10418); every
     * other is itself. One that does not read back fails here, before anything is appended, and so does one holding a
     * value a filter of its class leaves out of the JSON and the read does not give back ([CustomInclusions]). One read
     * back is asked again: a filter may go by the scale, and it is the integer that the log stores.
     *
     * @throws Misuse.State when a filter would lose a value.
     */
    internal fun settledEvents(model: AggregateModel<*>, events: List<Any>): List<Any> {
        verifiedBodies.remove()
        return events.map { raw ->
            val (checked, checkedBody) = customInclusions.verifiedTextOf(raw)
            if (negativeScales.isIn(checked)) {
                val type = model.eventType(checked.javaClass)
                val body = checkedBody ?: writeJsonText(checked)
                val decoded = decode(model, EventRecord(type.name, type.revision, body))
                val (settled, settledBody) = customInclusions.verifiedTextOf(decoded)
                rememberVerified(settled, settledBody)
                settled
            } else {
                rememberVerified(checked, checkedBody)
                checked
            }
        }
    }

    /**
     * [state], evolved by the events a commit is about to append, as [replayedState] gives it: it fails, before anything
     * is appended, on a state holding a value a filter of its class leaves out of the JSON and the read does not give
     * back ([CustomInclusions]), which its snapshot would lose. One read back is asked again, as an event is
     * ([settledEvents]).
     *
     * @throws Misuse.State when a filter would lose a value.
     */
    internal fun <S : Any> settledState(model: AggregateModel<S>, state: S): S {
        customInclusions.requireHeld(state)
        val settled = replayedState(model, state)
        if (settled !== state) customInclusions.requireHeld(settled)
        return settled
    }

    /**
     * [state], evolved by the events of one stream, as its snapshot gives it back, so that a state cached, replayed and
     * loaded is decided on alike: one that holds a decimal of negative scale, which its sourcing computed
     * (`stripTrailingZeros()`), is read back from its JSON (#10418); every other is itself. So is one that does not
     * read back whole: no snapshot of it is gone on from either, and every node replays it to this.
     *
     * It refuses none: a history is read whatever filter its classes have had, and only what is committed on it is
     * asked ([settledState]).
     */
    internal fun <S : Any> replayedState(model: AggregateModel<S>, state: S): S {
        if (!negativeScales.isIn(state)) {
            return state
        }
        return try {
            decodeState(model, stateText(state))
        } catch (_: JacksonException) {
            state
        } catch (_: IllegalArgumentException) {
            state
        }
    }

    /**
     * The event [record] holds, read as [model]'s current schema of its type: a record of an older revision goes
     * through the type's upgrades one revision at a time, as a tree that keeps its numbers exact, and is then
     * read as a record of the current revision is; a record named by a former name is still found. A record of a
     * retired event fails, as one of a name the model does not know: skip it ([decodeUnlessRetired]).
     */
    fun decode(model: AggregateModel<*>, record: EventRecord): Any =
        read(model, record).let { if (it is PartlyRead) it.event else it }

    /**
     * The event [record] holds, as [decode] gives it, for a state to evolve: a [PartlyRead] that names the fields left
     * out, those its class does not know ([LeftOutFields]). Of a record of the current revision alone: what
     * an upgrade leaves over in an older one, most often the old name of a field it renamed, is not told, so a release
     * that reads such a field again raises the state's revision. A field the class names in `@JsonIgnoreProperties` is
     * not told either.
     */
    internal fun read(model: AggregateModel<*>, record: EventRecord): Any {
        val type = typeOf(model, record)
        if (record.revision == type.revision) {
            return leftOutFields.read(model, type, record.body)
        }
        // A tree of the Wow mapper keeps every number as written (WowJson): `2.50` reaches the event as `2.50`.
        var payload = treeReader.readTree(record.body)
        for (revision in record.revision until type.revision) {
            payload = type.upgrades.getValue(revision).upgrade(payload)
        }
        // Bound from its text, as a record of the current revision is, so the upgrade path reads every value the same
        // way, whatever nodes an upgrade put in the tree.
        return readerFor(type.type).readValue(writeJsonText(payload))
    }

    /** The type [model] reads [record] as, which knows its revision. */
    private fun typeOf(model: AggregateModel<*>, record: EventRecord): EventType {
        val type = model.eventType(record.name)
        if (record.revision > type.revision) {
            throw EventRevisionException(record.name, record.revision, type.revision)
        }
        return type
    }

    /**
     * The fields of [record] whose values [decode] loses without a word: those its class, or one it holds, neither knows nor
     * names in `@JsonIgnoreProperties` (`ignoreUnknown = true` names none). Unlike a load, which [read]s, it tells what an
     * upgrade leaves over in a record of an older revision too ([current]). It fails where [decode] does, and gives none
     * of a record whose name [model] retired ([decodeUnlessRetired]).
     *
     * Jackson does not tell two kinds: a value stored under a property its class computes, and, in a class read through
     * its constructor, a field beside an `@JsonUnwrapped` member.
     */
    fun unreadFields(model: AggregateModel<*>, record: EventRecord): Set<UnreadField> {
        val now = current(model, record) ?: return emptySet()
        return leftOutFields.unread(typeOf(model, now), now.body)
    }

    /**
     * [record] as [model] reads it now: under its type's current name, at its current revision, its
     * payload upgraded as [decode] upgrades it, but left a JSON text rather than bound to the class; null when [model]
     * retired its name. A record of a name [model] does not know, or of a revision newer than its
     * own, is left as stored.
     */
    fun current(model: AggregateModel<*>, record: EventRecord): EventRecord? {
        if (model.isRetired(record.name)) {
            return null
        }
        val type = model.findEventType(record.name) ?: return record
        if (record.revision > type.revision || record.revision == type.revision && record.name == type.name) {
            return record
        }
        var payload = treeReader.readTree(record.body)
        for (revision in record.revision until type.revision) {
            payload = type.upgrades.getValue(revision).upgrade(payload)
        }
        return EventRecord(type.name, type.revision, writeJsonText(payload))
    }

    /**
     * The event [record] holds, as [decode] reads it, or null when [model] retired its name
     * ([AggregateModel.isRetired]): a retired record is skipped, never decoded.
     */
    fun decodeUnlessRetired(model: AggregateModel<*>, record: EventRecord): Any? =
        if (model.isRetired(record.name)) null else decode(model, record)

    /** The events [records] hold, in order, as [decode] reads them, without those [model] retired. */
    fun decodeEvents(model: AggregateModel<*>, records: List<EventRecord>): List<Any> =
        records.mapNotNull { decodeUnlessRetired(model, it) }

    /**
     * The 0-based stored positions in [records] of the non-retired events [decodeEvents] returns, in order; null when
     * none of [records] was retired (every kept event sits at its decoded index).
     */
    fun positionsOf(model: AggregateModel<*>, records: List<EventRecord>): List<Int>? {
        if (records.none { model.isRetired(it.name) }) return null
        return records.indices.filterNot { model.isRetired(records[it].name) }
    }

    /**
     * [command], of the command type [type] a schedule sends to an aggregate of [target], as the JSON object the
     * schedule stores and its timer sends when it is due, read back by its type then: what the command's class reads,
     * each value as this codec (Wow's JSON) writes it, read as a tree so its numbers are exactly as written, and never a
     * write-only value. Every schedule a decide function or a processor sets goes through it ([ScheduledCommands.store];
     * [classOf] gives the class an aggregate type decides for a command type, for a command that is itself a schedule).
     * A command written as anything but an object is refused, and so is one that holds a write-only value that is not
     * null, or a value its stored command would otherwise lose: both are the code's mistakes ([Misuse.Argument]), told
     * when it schedules. One holding a value a filter of its class leaves out and the read does not give back is
     * refused as an event is ([CustomInclusions], [Misuse.State]): the log stores the command.
     */
    fun commandBody(
        target: AggregateType,
        type: String,
        command: Any,
        classOf: (AggregateType, String) -> Class<*>?,
    ): ObjectNode = when (val stored = ScheduledCommands.store(mapper, target, type, command, classOf)) {
        is ScheduledCommands.Stored -> stored.body

        // The code's mistake, never the caller's refusal: a decide function that schedules it fails its command.
        is ScheduledCommands.Refused ->
            if (stored.stateLoss) throw Misuse.State(stored.message) else throw Misuse.Argument(stored.message)
    }

    /** [state] as text, to tell whether something changed it, and as a snapshot holds it; its length is measured. */
    fun stateText(state: Any): String {
        val text = writeJsonText(state)
        sizes.record(state.javaClass, text.length)
        return text
    }

    /** [state] as a tree of the JSON [stateText] writes: a copy, keeping every number exact. */
    fun stateTree(state: Any): JsonNode = mapper.valueToTree(state)

    /**
     * [tree] read as a [type]: a state or an event another context published, into the subscriber's
     * own class, with no model of the publisher's aggregate to check it against.
     */
    fun <T : Any> decodeTree(tree: JsonNode, type: Class<T>): T = readerFor(type).readValue(tree)

    /**
     * [tree], a published record of the event [name], [upgrades]' class, at revision [found], upgraded to the class's revision
     * ([PeerUpgrades.upgrade], on a copy) and bound from its text, as [decode] reads an older record of the service's
     * own log, so the upgraded path reads every value the same way, whatever nodes an upgrade put in the tree.
     */
    fun decodeUpgraded(tree: JsonNode, found: Int, upgrades: PeerUpgrades, name: String = upgrades.type.name): Any =
        readerFor(upgrades.type).readValue(writeJsonText(upgrades.upgrade(tree, found, name)))

    /**
     * The state [text] of a snapshot, read as [model]'s state class: a Jackson exception when it does not parse, an
     * [IllegalArgumentException] when the state read does not write back as the same JSON. A state that silently
     * dropped what it could not take back (a read-only property Jackson does not fill) would decide on lost data;
     * a computed property writes back the same and passes.
     *
     * The same JSON is the same value, not the same text ([sameJson]): a backend may give back the state it stores
     * normalised, PostgreSQL JSONB with its keys reordered and `1.0E10` as `10000000000`, and such a snapshot still
     * loads. A state whose value does not survive the round trip, a number its property cannot hold or a property it
     * cannot take back, is still refused.
     */
    fun <S : Any> decodeState(model: AggregateModel<S>, text: String): S {
        val state: S = readerFor(model.stateType).readValue(text)
        require(sameJson(treeReader.readTree(stateText(state)), treeReader.readTree(text))) {
            "A ${model.stateType.name} read from this text does not hold all of it."
        }
        return state
    }

    /**
     * The snapshot of [state], which folds [ref]'s event streams up to [version], none of their fields left out;
     * [scope] is the aggregate's, the scope of the last of them, and [firstEventTime] and [lastEventTime] are the
     * commit times of the first and the last. [appendId] is that of the last, by which the snapshot is told from one of
     * a history the log lost ([SnapshotRecord.appendId]). [deleted] and [schedules] are the aggregate's after them,
     * evolved by the lifecycle and schedule events; a state the kernel loaded holds them ([CachedState]). [operator]
     * and [firstOperator] are the operators of the last and the first of them.
     */
    fun <S : Any> snapshotOf(
        model: AggregateModel<S>,
        ref: AggregateRef,
        state: S,
        version: Int,
        scope: Scope,
        firstEventTime: Long,
        lastEventTime: Long,
        appendId: String,
        deleted: Boolean = false,
        operator: Operator? = null,
        firstOperator: Operator? = null,
        schedules: Map<String, ScheduleRule> = emptyMap(),
        epoch: Int = 0,
    ): SnapshotRecord = snapshotOf(
        model,
        ref,
        stateText(state),
        version,
        scope,
        firstEventTime,
        lastEventTime,
        appendId,
        deleted,
        operator,
        firstOperator,
        schedules,
        accessOf(model, state),
        leftOut = emptySet(),
        epoch = epoch,
    )

    /**
     * The snapshot of a state this codec already serialized as [stateText]: the shared state taken
     * when the stream at [version] committed, so it is not serialized again, and [access] its declared access
     * attributes in their stored form ([accessOf], [accessAfter]). [leftOut] names the fields of its events it was
     * computed without ([CachedState.leftOut]). The rest is as for the snapshot of a state object.
     */
    fun snapshotOf(
        model: AggregateModel<*>,
        ref: AggregateRef,
        stateText: String,
        version: Int,
        scope: Scope,
        firstEventTime: Long,
        lastEventTime: Long,
        appendId: String,
        deleted: Boolean = false,
        operator: Operator? = null,
        firstOperator: Operator? = null,
        schedules: Map<String, ScheduleRule> = emptyMap(),
        access: Map<String, Any?>,
        leftOut: Set<String>,
        epoch: Int = 0,
    ): SnapshotRecord {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        return SnapshotRecord(
            ref = ref,
            version = version,
            schemaFingerprint = stateSchemaFingerprint(model, leftOut),
            stateRevision = model.stateRevision,
            state = stateText,
            scope = scope,
            deleted = deleted,
            firstEventTime = firstEventTime,
            lastEventTime = lastEventTime,
            operator = operator,
            firstOperator = firstOperator,
            schedules = schedules,
            access = access,
            epoch = epoch,
            appendId = appendId,
        )
    }

    /**
     * The declared access attributes of [state], a state of [model] ([AggregateModel.accessOf]), in their stored form
     * ([AccessValues]): an enum by the JSON name this codec writes it under. Empty when [model] declares none, without
     * reading [state].
     */
    fun accessOf(model: AggregateModel<*>, state: Any): Map<String, Any?> {
        if (model.accessAttributes.isEmpty()) {
            return emptyMap()
        }
        @Suppress("UNCHECKED_CAST") // The state is the model's, as every caller holds it.
        return stored((model as AggregateModel<Any>).accessOf(state))
    }

    /** [declared], the values of declared access attributes ([AggregateModel.accessOf]), in their stored form. */
    internal fun stored(declared: Map<String, Any?>): Map<String, Any?> =
        if (declared.isEmpty()) emptyMap() else checkNotNull(AccessValues.of(mapper.valueToTree(declared)))

    /**
     * The values of [model]'s declared access attributes that [stored] holds in their stored form, as
     * [AggregateModel.accessOf] gives them: an enum by its constant, a number as its attribute's type, several values
     * as a set. An attribute [stored] lacks, or holds a value of another type in, has none.
     */
    internal fun declaredOf(model: AggregateModel<*>, stored: Map<String, Any?>): Map<String, Any?> =
        model.accessAttributes.associate { attribute ->
            val value = stored[attribute.name]
            attribute.name to try {
                when {
                    value == null -> null
                    attribute.multiple -> (value as Collection<*>).mapTo(LinkedHashSet()) {
                        mapper.convertValue(it, attribute.type)
                    }
                    else -> mapper.convertValue(value, attribute.type)
                }
            } catch (_: JacksonException) {
                null
            } catch (_: ClassCastException) {
                null
            }
        }

    /**
     * The declared access attributes after [stream], a stream of [model] that left the state [stateText]: the
     * stream's own when it holds [model]'s current ones (a stamp may have given it later ones, which are still the
     * aggregate's), else those of the state, decoded: a stream not stamped, or stamped before [model] declared what it
     * declares now.
     */
    fun accessAfter(model: AggregateModel<*>, stream: EventStreamRecord, stateText: String): Map<String, Any?> {
        val streamAccess = stream.access
        if (streamAccess != null && AccessValues.hasDeclaredNames(streamAccess, model.accessNames)) {
            return AccessValues.declared(streamAccess)
        }
        if (model.accessAttributes.isEmpty()) {
            return emptyMap()
        }
        return accessOf(model, readerFor(model.stateType).readValue(stateText))
    }

    private fun writerFor(type: Class<*>): ObjectWriter =
        writers[type] ?: writers.computeIfAbsent(type) { mapper.writerFor(it) }

    private fun readerFor(type: Class<*>): ObjectReader =
        readers[type] ?: readers.computeIfAbsent(type) { mapper.readerFor(it) }

    /**
     * Serializes [value] directly through Jackson's UTF-8 generator into a pooled [ByteArrayBuilder] and decodes the
     * UTF-8 bytes straight into a [String], avoiding UTF-16 `WriterBasedJsonGenerator` and `StringUTF16.compress` while
     * skipping intermediate byte-array copies whenever the JSON fits in the initial recycled segment.
     */
    private fun writeJsonText(value: Any): String {
        val writer = writerFor(value.javaClass)
        val recycler = factory._getBufferRecycler()
        val buffer = ByteArrayBuilder(recycler)
        try {
            writer.writeValue(buffer as OutputStream, value)
            val segmentLength = buffer.currentSegmentLength
            return if (buffer.size() == segmentLength) {
                String(buffer.currentSegment, 0, segmentLength, Charsets.UTF_8)
            } else {
                String(buffer.toByteArray(), Charsets.UTF_8)
            }
        } finally {
            buffer.release()
            recycler.releaseToPool()
        }
    }

    /**
     * Identifies the schema of [model]'s state as this codec's mapper serializes it ([StateJson.fingerprint]): a
     * snapshot written under another fingerprint is not read back; the state is replayed from the log instead
     * (03-snapshots.md §3). Computed once per state class.
     */
    fun stateSchemaFingerprint(model: AggregateModel<*>): String =
        stateFingerprints[model.stateType]
            ?: stateFingerprints.computeIfAbsent(model.stateType) { StateJson.fingerprint(it, mapper) }

    /** [stateSchemaFingerprint] of a state computed without the fields [leftOut] names, which it then tells. */
    fun stateSchemaFingerprint(model: AggregateModel<*>, leftOut: Set<String>): String =
        LeftOutFields.mark(stateSchemaFingerprint(model), leftOut)

    /**
     * Identifies what [model]'s state class declares `@Sensitive` or write-only, and by which masks
     * ([StateJson.sensitivityFingerprint]): what a published state tells beside [stateSchemaFingerprint], which stays
     * the same when only that changes. Computed once per state class.
     */
    fun stateSensitivityFingerprint(model: AggregateModel<*>): String =
        sensitivityFingerprints[model.stateType]
            ?: sensitivityFingerprints.computeIfAbsent(model.stateType) { StateJson.sensitivityFingerprint(it, mapper) }

    /**
     * Whether the state of [snapshot], one of [model], was computed without a field of its events that this node does
     * not leave out itself: this node computes another state from the log.
     */
    fun lacksFields(model: AggregateModel<*>, snapshot: SnapshotRecord): Boolean =
        LeftOutFields.namesOf(snapshot.schemaFingerprint).any { !leftOutFields.leavesOut(model, it) }

    /**
     * The fields the state of [snapshot], one of [model] that this node goes on from, lacks for this node too: the
     * snapshot's, but those a class gives up by name ([LeftOutFields.carriedOn]).
     */
    internal fun leftOutOf(model: AggregateModel<*>, snapshot: SnapshotRecord): Set<String> =
        leftOutFields.carriedOn(model, LeftOutFields.namesOf(snapshot.schemaFingerprint))

    /** The description [stateSchemaFingerprint] hashes. */
    internal fun stateShape(stateType: Class<*>): String = StateJson.shape(stateType, mapper)

    /**
     * Whether [left] and [right] hold the same JSON value: objects by field whatever their key order, arrays element
     * by element, numbers by numeric value whatever their form or scale, so `1.0E10` is `10000000000` and `2.50` is
     * `2.5`. A backend may normalise how a number is written (PostgreSQL JSONB writes no exponent, MongoDB may hold it
     * as a Decimal128) but not its value, and a state only needs its value back. Everything else compares as
     * Jackson's nodes do.
     */
    internal fun sameJson(left: JsonNode, right: JsonNode): Boolean = when {
        left.isNumber && right.isNumber -> left.decimalValue().compareTo(right.decimalValue()) == 0
        left.isObject && right.isObject -> left.size() == right.size() &&
            left.properties().all { (name, value) -> right.get(name)?.let { sameJson(value, it) } == true }

        left.isArray && right.isArray -> left.size() == right.size() &&
            (0 until left.size()).all { sameJson(left.get(it), right.get(it)) }

        else -> left == right
    }

    private companion object {
        val DEFAULT_MAPPER: JsonMapper = StateJson.mapper
    }
}

/**
 * A stored event [name] at revision [found], newer than revision [known] this node's model reads, as an older node
 * meets during a rolling upgrade (#11074). Its aggregate's own recoverable failure ([AggregateOwnFailure]): classified
 * recoverable before any handler `@Retry` list or application classifier, and never counted toward a partition pause,
 * so the aggregate parks and retries automatically once the node upgrades while the rest of the partition continues.
 */
@InternalWowApi
class EventRevisionException(val name: String, val found: Int, val known: Int) :
    IllegalStateException("$name revision $found is newer than revision $known this model reads."),
    AggregateOwnFailure

/**
 * A stored event [name] that [aggregate]'s model does not know (and has not retired), as an older node meets during a
 * rolling upgrade when a newer node introduces an event (#11074). Its aggregate's own recoverable failure
 * ([AggregateOwnFailure]): classified recoverable before any handler `@Retry` list or application classifier, and never
 * counted toward a partition pause, so the aggregate parks and retries automatically once the node upgrades.
 */
@InternalWowApi
class UnknownEventException(val aggregate: AggregateType, val name: String) :
    IllegalArgumentException("$aggregate has no event named $name."),
    AggregateOwnFailure
