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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventType
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.runtime.state.SerializedState
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.subscription.EntryDecoder
import me.ahoo.wow.runtime.subscription.ExternalSink
import me.ahoo.wow.runtime.subscription.RecordBudget
import me.ahoo.wow.runtime.subscription.RunEntry
import me.ahoo.wow.runtime.subscription.RunHandled
import me.ahoo.wow.runtime.subscription.SinkPreparation
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.observation.trace
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The subscription that writes the commits of one aggregate [type] to a [sink]:
 * a subscription like any other, named [name], so it runs on each partition's owner, checkpoints, retries, parks
 * and signals as every subscription does; the sink only writes.
 *
 * - **What it writes**: one [StateEventRecord] per commit, in version order per aggregate: the stream's facts, its
 *   events at their current revision (an event stored at an older revision or under a former name is upgraded
 *   through the model), and the aggregate's state after the commit and deleted mark. The state is
 *   left out when [includeState] is false: the sink is given the stream without it, published so or for a store's
 *   event search, and does not ask for it ([me.ahoo.wow.spi.sink.StateSink]); the deleted mark is written either way.
 * - **Every commit** ([everyCommit], the transport sink's): a commit whose events the model all retired is written as
 *   a record that holds none, and a commit that only changes schedules with its schedule events, as a commit that
 *   holds others is, so an aggregate's versions on its state topic are contiguous from its first record. A store's
 *   sink writes nothing for the first and does not take the second: its readers query it, they follow no versions.
 * - **Published** ([published], the transport sink's): the record goes to other contexts on the state topic, so its
 *   headers leave out the client's address and `User-Agent` ([RequestFacts.REMOTE_IP], [RequestFacts.USER_AGENT]),
 *   personal data that stays with the service the request reached and its log; the application ([RequestFacts.APP_ID])
 *   and the host's request facts go on. A store's sink, the service's own, keeps the log's headers.
 * - **The state**: read through the context's shared decoder ([EntryDecoder.stateEvents]) by [reader], whose name
 *   must be [name], so the sink is one of the context's state consumers: the view the executor took when the stream
 *   committed, else the nearest view or snapshot evolved with the log's tail, else the log replayed. It is mapped to
 *   the published form, a JSON tree with its schema's fingerprint ([PublishedState]).
 * - **Masks**: with [masks], the state and each event's body are masked as the masks give them before the sink writes
 *   them, parsed for it: a write-only property removed, and what the schema does not describe left out, as a read
 *   leaves it out (#7827); a state or a body whose schema masks and leaves out nothing (one of no structure) is written
 *   as the codec's text, unparsed, and so is one its mask changed nothing of, parsed for the mask alone. Without them,
 *   every value is written as it was committed.
 * - **Transport**: the entry's trace goes with the record, the trace of the sink's handling instead when it is
 *   observed, and so does its wait context, which names the node the wait started on by service and node id alone,
 *   never its internal address (#7856). A
 *   [published] record carries the wait only while a reader of the stream may answer it (#7808): the wait is not past
 *   its deadline, and the hop its entry waits for next is a subscription of another context than the stream's, or
 *   names no context. A wait that goes on or ended in the stream's own context, or is past its deadline, is left out.
 *   A store's sink keeps the entry's wait. The entry's reservations stay in the context.
 * - **Imported history**: an entry migrate-data imported from 9.x, at or before the context's cut-over, is written
 *   marked [StateEventRecord.imported], so a peer's saga or reactor passes over it and its projection takes it.
 * - **At least once**: an entry is done, and the checkpoint may pass it, only once [Sink.write]
 *   returned, which is once the records are durable (the broker acknowledged them). A crash, a retry or an old owner
 *   beside the new one writes a record again; a reader drops it by [StateEventRecord.id].
 * - **Batches**: a sink of [Sink.maxBatch] above 1 is handed runs: the subscription is a batching one
 *   ([Subscription.batching]), whose lane hands [writeRun] the run of an aggregate's entries waiting together, at
 *   most [Sink.maxBatch]; each entry's record is built in its own observation, and the runs of all lanes waiting
 *   together, of every partition, are written with one [Sink.write] ([SinkWrites], one per sink, one write in flight
 *   by default, or [TopicSink.writesInFlight] and [TopicSink.catchUpWritesInFlight] for a [TopicSink]),
 *   no sooner than [Sink.minWriteInterval] after the previous one started unless [Sink.maxBatch] records wait, or
 *   the records built leave no room in the [budget] for another. A run answers how many of its entries are done: those
 *   whose records are durable, and those that have none. A sink of [Sink.maxBatch] 1 is handed one record a call, its
 *   entries handled one by one.
 * - **Bounded in bytes**: with [budget], the records of every partition, those of parked entries retried among them,
 *   share one bound from before each is built until it is written (#10807). Each is weighed as it is built; a run with
 *   no room for its next record writes those it has and ends early ([RunHandled.more]); and a paced write starts early
 *   once the records built leave no room for another ([RecordBudget.pressured]). What the sink makes of the records to
 *   write them is not counted.
 * - **History**: with [history], of a [me.ahoo.wow.spi.sink.MarkingSink], the sink's destination names each commit
 *   before its record is written ([SinkHistory.before]), and never one the sink writes nothing of.
 */
internal class SinkSubscription(
    val name: String,
    val type: AggregateType,
    private val sink: Sink,
    private val reader: SharedStateReader,
    private val includeState: Boolean = true,
    private val masks: RecordMasks?,
    startFrom: StartFrom = StartFrom.BEGINNING,
    private val everyCommit: Boolean = false,
    private val published: Boolean = false,
    private val clock: Clock = Clock.systemUTC(),
    private val history: SinkHistory? = null,
    /** What it does once a retry handled what a parking held back ([Subscription.afterRetry]): a Sink that stamps. */
    afterRetry: (suspend (AggregateRef) -> Unit)? = null,
    /** This node's current access claim epoch for [type], used when this sink derives access itself. */
    private val accessEpochOf: (AggregateType) -> Int = { 0 },
    /** What bounds the bytes the records hold ([SinkHeap]); null for no bound. */
    budget: RecordBudget? = null,
) {
    private val model: AggregateModel<*> = reader.modelOf(type)
    private val codec = reader.codec
    private val stateMask: ((JsonNode) -> JsonNode?)? = masks?.state
    private val stateConforms: Boolean =
        stateMask != null && checkNotNull(masks).stateConforms(model.stateType, codec.mapper)
    private val eventMasks = ConcurrentHashMap<String, EventMask>()

    init {
        require(
            reader.reader == name
        ) { "The sink $name reads the shared states as ${reader.reader}, not as itself." }
        require(!sink.minWriteInterval.isPositive() || sink.maxBatch > 1) {
            "The sink $sink of $name paces its writes (minWriteInterval ${sink.minWriteInterval}) but takes one " +
                "record a write: only a batching sink (maxBatch above 1) is paced."
        }
        require(history == null || sink.maxBatch == 1) {
            "The sink $sink of $name names the commits it writes, one a call, but takes ${sink.maxBatch} records a write."
        }
    }

    /** The batched writes of a sink of [Sink.maxBatch] above 1, of all its partitions; null for a sink of 1. */
    private val writes: SinkWrites? = if (sink.maxBatch > 1) {
        val committers = if (sink is TopicSink) sink.writesInFlight else 1
        val catchUp = if (sink is TopicSink) sink.catchUpWritesInFlight else 1
        SinkWrites(
            sink,
            sink.maxBatch,
            sink.minWriteInterval,
            committers = committers,
            catchUp = catchUp,
            budget = budget,
        )
    } else {
        null
    }

    private val externalSink: ExternalSink =
        ExternalSink(history, (sink as? PreparableSink)?.let(::SinkPreparation), budget)

    /** The subscription to register: of [type]'s streams only, every event of them. */
    val subscription: Subscription = if (writes == null) {
        Subscription.sink(
            name = name,
            filter = SubscriptionFilter(type.context, setOf(type.name)),
            startFrom = startFrom,
            decoder = EntryDecoder.stateEvents(reader, decodeEvents = false),
            takesEventless = everyCommit,
            externalSink = externalSink,
            afterRetry = afterRetry,
            handler = ::write,
        )
    } else {
        Subscription.batching(
            name = name,
            filter = SubscriptionFilter(type.context, setOf(type.name)),
            maxRun = sink.maxBatch,
            minRunInterval = sink.minWriteInterval,
            paced = sink.toString(),
            startFrom = startFrom,
            decoder = EntryDecoder.stateEvents(reader, decodeEvents = false),
            takesEventless = everyCommit,
            externalSink = externalSink,
            afterRetry = afterRetry,
            runHandler = ::writeRun,
            handler = ::write,
        )
    }

    private suspend fun write(entry: SubscribedEntry) {
        val record = recordOf(entry) ?: return
        history?.before(entry)
        sink.write(listOf(record))
    }

    /**
     * Writes [run]'s records, each built in its entry's observation, with the runs waiting in its lane; how many of its
     * entries are done. An entry whose record cannot be built fails there, after the records before it are written. The
     * run ends early at an entry its attempt's grant has no room for, beside the records before it, once those are
     * written; its first entry has the room the attempt entered with.
     */
    @Suppress("TooGenericExceptionCaught") // A record that cannot be built is its entry's failure.
    private suspend fun writeRun(run: List<RunEntry>): RunHandled {
        val grant = currentCoroutineContext()[RecordBudget.Grant]
        val records = ArrayList<StateEventRecord>(run.size)
        // The run's index of the entry each record is of.
        val owners = IntArray(run.size)
        var ownerCount = 0
        var built = run.size
        var unbuilt: Throwable? = null
        var more = false
        for (index in run.indices) {
            if (index > 0 && grant?.next() == false) {
                built = index
                more = true
                break
            }
            val item = run[index]
            val record = try {
                if (item.context === EmptyCoroutineContext) {
                    recordOf(item.entry)
                } else {
                    withContext(item.context) { recordOf(item.entry) }
                }
            } catch (failure: Throwable) {
                Fatals.fatalIn(failure)?.let { throw it }
                currentCoroutineContext().ensureActive()
                grant?.built(0L)
                built = index
                unbuilt = failure
                break
            }
            if (record != null) {
                records += record
                owners[ownerCount++] = index
            }
        }
        val written = checkNotNull(writes) { "A sink of maxBatch 1 runs no run." }.write(records, grant)
        val failure = written.failure ?: return RunHandled(built, unbuilt, more)
        Fatals.fatalIn(failure)?.let { throw it }
        return RunHandled(owners[written.done], failure)
    }

    /**
     * The record of [entry], its events at their current names and revisions without those the model retired, one that
     * followed a retired event with its stored position. When every event of the stream is retired: a record that holds
     * none for a sink of [everyCommit], else null: nothing is written, and the sink moves past it. The grant of the
     * attempt that builds it, if any, is told what it weighs.
     */
    internal suspend fun recordOf(entry: SubscribedEntry): StateEventRecord? {
        val grant = currentCoroutineContext()[RecordBudget.Grant]
        val stream = entry.stream
        val positions = codec.positionsOf(model, stream.events)
        if ((positions?.isEmpty() ?: stream.events.isEmpty()) && !everyCommit) {
            grant?.built(0L)
            return null
        }
        val view = entry.state()
        val streamAccess = stream.access
        // A stream without the model's attributes is written with those of the state after it, as of its own version: a
        // Sink that stamps follows it as any commit, whether the log's stamps reached it before it was read or not. Not
        // with those of a state that lacks a field of its events, which a node that knows it may derive others from: a
        // Sink would stamp them over the history. The stream is then written with what it holds, or bare.
        val derives = (streamAccess == null || !AccessValues.hasDeclaredNames(streamAccess, model.accessNames)) &&
            (view.leftOut.isEmpty() || model.accessAttributes.isEmpty())
        val access = if (derives) {
            AccessValues.ofStream(codec.accessAfter(model, stream, view.state), stream.scope)
        } else {
            streamAccess
        }
        val accessVersion = if (derives) stream.version else stream.accessVersion
        val accessEpoch = if (derives) accessEpochOf(type) else stream.accessEpoch
        val payloads = payloadsOf(stream.events, positions, entry.imported, view.hasLocalEvents(stream.events))
        val state = if (includeState) stateOf(view) else null
        grant?.built(weightOf(view, state, stream.events, positions, payloads))
        return StateEventRecord(
            ref = stream.ref,
            version = stream.version,
            commandId = stream.commandId,
            requestId = stream.requestId,
            commandType = stream.commandType,
            commitTime = stream.commitTime,
            events = payloads,
            state = state,
            scope = stream.scope,
            deleted = view.deleted,
            access = access,
            causation = stream.causation,
            headers = if (published) stripClientFacts(stream.headers) else stream.headers,
            operator = stream.operator,
            transport = transportOf(entry.transport, currentCoroutineContext().trace),
            imported = entry.imported,
            accessVersion = accessVersion,
            accessEpoch = accessEpoch,
            appendId = stream.appendId,
        )
    }

    /**
     * What the record of [stored] events at [positions] (all when null), whose [payloads] it holds, and of [view],
     * whose [state] it holds, takes in memory: an estimate by the lengths of the texts at hand, so nothing is
     * serialized or copied for it.
     */
    private fun weightOf(
        view: SerializedState,
        state: PublishedState?,
        stored: List<EventRecord>,
        positions: List<Int>?,
        payloads: List<StateEventPayload>,
    ): Long {
        var weight = RECORD_BYTES
        if (state != null) {
            weight += weightOf(view.state, state.stateText)
        }
        for (index in payloads.indices) {
            val source = stored[positions?.get(index) ?: index]
            weight += weightOf(source.body, payloads[index].bodyText)
        }
        return weight
    }

    /** What a value held as [text] weighs, or, as a tree, null, by the [source] text it was parsed from. */
    private fun weightOf(source: String, text: String?): Long =
        if (text != null) text.length * TEXT_BYTES else source.length * TREE_BYTES

    /** The payloads of the [stored] events at [positions], those the model keeps; of all of them when null. */
    private fun payloadsOf(
        stored: List<EventRecord>,
        positions: List<Int>?,
        imported: Boolean,
        localEvents: Boolean,
    ): List<StateEventPayload> = when {
        positions != null -> positions.mapIndexed { at, position ->
            payloadOf(stored[position], imported, localEvents, position.takeIf { it != at })
        }
        stored.isEmpty() -> emptyList()
        stored.size == 1 -> listOf(payloadOf(stored[0], imported, localEvents))
        else -> stored.map { payloadOf(it, imported, localEvents) }
    }

    /**
     * The published state of [view]: its text is the codec's own, written as it is and parsed only by a sink that reads
     * the tree, unless the type's states are masked, which parses it to mask it. When [SerializedState.stateEncodedByCodec]
     * proves the text came from this node's [codec] for the model's current state class and [stateConforms] proves the
     * mask changes nothing for that class, the tree parse is skipped while keeping the exact bytes. Its fingerprint
     * tells the fields the state was computed without, as its snapshot's does; beside it goes what the model's state
     * class declares sensitive ([PublishedState.sensitivityFingerprint]), whatever is masked here.
     */
    private fun stateOf(view: SerializedState): PublishedState {
        val version = view.version
        val text = view.state
        val fingerprint = codec.stateSchemaFingerprint(model, view.leftOut)
        val sensitivity = codec.stateSensitivityFingerprint(model)
        val mask = stateMask ?: return PublishedState.ofText(version, fingerprint, text, sensitivity)
        if (view.stateEncodedByCodec && stateConforms) {
            return PublishedState.ofText(version, fingerprint, text, sensitivity)
        }
        val masked = mask(TREE_READER.readTree(text))
            ?: return PublishedState.ofText(version, fingerprint, text, sensitivity)
        return PublishedState.of(version, fingerprint, masked, sensitivity)
    }

    private fun stripClientFacts(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) {
            return headers
        }
        for (fact in CLIENT_FACTS) {
            if (headers.containsKey(fact)) {
                return headers - CLIENT_FACTS
            }
        }
        return headers
    }

    /**
     * [record] at its event type's current name and revision: as stored when it is, upgraded through the model else.
     * Its text is the codec's own, the stored payload as Wow's mapper wrote it, so it is published as it is and parsed
     * only by a sink that reads the tree, unless the event's bodies are masked, which parses it to mask it. An
     * [imported] commit's payload is the one text this node's codec did not write (migrate-data's, from 9.x): it is
     * parsed here, so a text that is not JSON fails its entry and is never written into an envelope.
     */
    private fun payloadOf(
        record: EventRecord,
        imported: Boolean,
        localEvents: Boolean,
        index: Int? = null,
    ): StateEventPayload {
        val current = model.eventType(record.name)
        val upgraded = record.name != current.name || record.revision != current.revision
        val text = if (upgraded) {
            codec.encode(model, codec.decode(model, record)).body
        } else {
            record.body
        }
        val resolved = masks?.let { eventMaskOf(current, it) }
        val mask = resolved?.mask
        val bypass = mask == null || ((upgraded || localEvents) && resolved.conforms)
        if (!imported && bypass) {
            return StateEventPayload.ofText(current.name, current.revision, text, index)
        }
        val payload = TREE_READER.readTree(text)
        val masked = mask?.invoke(payload)
        if (!imported && masked == null) {
            return StateEventPayload.ofText(current.name, current.revision, text, index)
        }
        return StateEventPayload(current.name, current.revision, masked ?: payload, index)
    }

    private fun eventMaskOf(current: EventType, masks: RecordMasks): EventMask {
        val name = current.name
        return eventMasks[name] ?: eventMasks.computeIfAbsent(name) {
            val mask = masks.event(it)
            val conforms = mask != null && masks.eventConforms(it, current.type, codec.mapper)
            EventMask(mask, conforms)
        }
    }

    /**
     * What of [transport] goes with the record: the trace, the one the sink writes in ([current]) when it has one, and
     * the wait context, which a [published] record carries only when a reader of the stream may answer it
     * ([answeredByReaders]); null when neither.
     */
    private fun transportOf(transport: Transport?, current: Map<String, String>): Transport? {
        val trace = current.ifEmpty { transport?.trace.orEmpty() }
        val wait = transport?.wait?.takeIf { !published || answeredByReaders(it) }
        if (wait == null && trace.isEmpty()) {
            return null
        }
        if (transport != null && wait === transport.wait && trace === transport.trace) {
            return transport
        }
        return Transport(wait, trace)
    }

    /**
     * Whether a reader of the published stream may answer [wait], as far as the wait itself and [type]'s context tell:
     * it is not past its deadline by the node's [clock], the one its intake compares the deadline with, and the hop its
     * entry waits for next ([WaitContext.nextHandled]) is a subscription of another context than [type]'s, the only
     * kind that reads a published stream (one of [type]'s own context reads the log), or names no context, which a
     * reader takes as its own. The publisher reads no contract of the other context: its copy may be older than the
     * context, and says what was declared, not what reads the topic today. A HANDLED hop comes at most once a command,
     * so the hops after it are of the commands a saga derives, which carry them on.
     */
    private fun answeredByReaders(wait: WaitContext): Boolean {
        val hop = wait.nextHandled ?: return false
        return !wait.expiredAt(clock.millis()) && hop.context != type.context
    }

    override fun toString(): String = "SinkSubscription($name)"

    private class EventMask(val mask: ((JsonNode) -> JsonNode?)?, val conforms: Boolean)

    private companion object {
        /** The request facts of where a request came from, which a published record leaves out: the client's. */
        val CLIENT_FACTS: Set<String> = RequestFacts.STANDARD - RequestFacts.PROPAGATED

        val TREE_READER: ObjectReader = WowJson.mapper.reader()

        /** What a record weighs beside its state and its events' bodies: its facts, headers and transport. */
        const val RECORD_BYTES = 1_024L

        /** What a character of a value held as text weighs, as in a shared view; ASCII text takes half of it. */
        const val TEXT_BYTES = 2L

        /**
         * What a character of the text a tree was parsed from weighs in the tree. Measured with Jackson 3.2: 6.3 to 6.5
         * for the objects of an order and its lines, 1 to 2 for long texts, 12 to 14 for arrays of small values.
         */
        const val TREE_BYTES = 8L
    }
}
