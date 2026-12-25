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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.runtime.state.SerializedState
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.wait.subscriptionFunction
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration

/**
 * A subscription: a [name], a [filter] and exactly one handler. The checkpoint belongs to the
 * name, so one handler never shares a checkpoint with another; a replay or a blue-green rebuild is a new name
 * starting from the beginning.
 *
 * [startFrom] applies only when the subscription has no checkpoint yet in a partition. [decoder] turns a committed
 * stream into what the handler receives.
 *
 * When [models] are given, the filter's event names are resolved through them ([SubscriptionFilter.resolve]): an
 * event listed under its current name also matches the streams that stored it under a former one, and the other
 * way round.
 *
 * [kind] says what the handler is: it is reported as the [function] that handled a commit, and a wait
 * chain may continue only after a saga's hop. A saga reports what it did with each entry ([HandledEntry]:
 * the commands it derived, and the rejection that ended its hop), so it is made with [saga]; the constructor makes
 * every other kind.
 *
 * [context] is the bounded context the subscription belongs to: its filter's, except for a subscription that reads
 * another context's published stream, which belongs to the context that declares it. A wait's hop
 * names it in that context, and it signals as that context.
 *
 * A subscription that [coalesces] is handed only the latest of an aggregate's entries that wait together in its lane
 * (a batch): it keeps the latest of something per aggregate, so the earlier ones add nothing. Every entry of the
 * batch completes, and every non-copy entry is signalled, only once the latest is handled, so a wait on an earlier
 * version reaches its hop when what holds the later one is written (the snapshot subscription's merged writes).
 *
 * A projection's subscription made [batching] has a [runHandler] besides its handler: its lane hands it the run of an
 * aggregate's live entries waiting together, at most [maxRun], in version order, and each entry it answers done
 * completes and is signalled on its own. The entry a run failed at is handled alone, by the handler, as a retry is.
 *
 * A stream that only changes schedules, its events all the system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled`,
 * is the application's to see only as a position: its subscriptions pass it over like an entry
 * outside their filter. The built-in subscriptions ([builtIn], and the snapshot's [coalescing] one) take it, so the
 * timers are written, the snapshot keeps the aggregate's version and schedules, and the reservations it made are
 * confirmed.
 */
@InternalWowApi
class Subscription private constructor(
    val name: String,
    filter: SubscriptionFilter,
    val startFrom: StartFrom,
    val decoder: EntryDecoder,
    models: Collection<AggregateModel<*>>,
    val kind: FunctionKind,
    private val handler: EntryHandler?,
    internal val unitHandler: (suspend (SubscribedEntry) -> Unit)? = null,
    internal val coalesces: Boolean = false,
    /** The most entries a run of a subscription made [batching] holds. */
    internal val maxRun: Int = 1,
    /** What runs a run of an aggregate's entries, for a subscription made [batching]; null for any other. */
    internal val runHandler: RunHandler? = null,
    /**
     * The least time between two writes of a subscription made [batching], whose runs wait up to it within their
     * handler's timeout ([SubscriptionRuntime] refuses one more than half that timeout); zero for any other.
     */
    internal val minRunInterval: Duration = Duration.ZERO,
    /** What paces the writes ([minRunInterval]), named in a refusal: the sink and its setting. */
    internal val paced: String? = null,
    /** Whether every entry is the subscription's, whatever its filter: one of a topic of commands or receipts. */
    private val takesAll: Boolean = false,
    /** Whether a stream that only changes schedules is the subscription's: a built-in one's. */
    private val takesEventless: Boolean = false,
    /** The bounded context the subscription belongs to: its filter's, unless it reads another context's stream. */
    val context: String = filter.context,
    /**
     * The handler's own in-process retry budget (`@Retry`), under the host's for this subscription and
     * over its global one ([SubscriptionOptions.retryOf]); null when the handler gives none.
     */
    val retry: HandlerRetry? = null,
    /**
     * The hops a wait names for this subscription's handling of an aggregate of a type, none when no hop does: its
     * [name] alone when not given (a snapshot store's subscription answers the `snapshot` hop for the types whose own
     * store it is and the `queryable` hop for those whose queries read it).
     */
    private val answers: ((AggregateType) -> Set<String>)? = null,
    /** What the subscription does as the runtime stops some of its partitions; nothing when not given. */
    internal val stops: SubscriptionStops? = null,
    /**
     * What the subscription does once it parked an entry's aggregate, after its retries, the ledger holding it: the
     * command intake answers the wait of the command it gave up on. Quick, and never throwing; nothing when not given.
     */
    internal val parked: (suspend (SourcedEntry, Throwable) -> Unit)? = null,
    /**
     * What the subscription does with each entry its aggregate's park holds, passed over until the parked entry is
     * retried or skipped: the command intake answers the wait of a command held so (#7324). Quick, and never throwing;
     * nothing when not given.
     */
    internal val held: (suspend (SourcedEntry) -> Unit)? = null,
    /**
     * Whether a [me.ahoo.wow.kernel.HandlingRejectedException] parked by this subscription is marked
     * [me.ahoo.wow.api.ledger.Recoverable.UNRECOVERABLE] so it is never retried automatically: true for a context's
     * receipts subscription (`wow.receipts.<context>`), whose remaining parked rejections (a compensation's, or one
     * whose deriving handler cannot be parked) wait for an operator's skip or a release (#7456).
     */
    internal val rejectionsUnrecoverable: Boolean = false,
    /**
     * The former standalone member names (`processor.member`) of a shared ordered saga subscription: valid `handled`
     * hops answered by this subscription, and the former subscriptions whose checkpoints and parked entries this
     * subscription takes over when it starts without its own checkpoint in a partition.
     */
    internal val memberNames: List<String> = emptyList(),
    /** What the subscription has as one that writes to an external sink; null for any other. */
    internal val externalSink: ExternalSink? = null,
    /**
     * What the subscription does for an aggregate once a retry handled the entries its parking held back, before the
     * parking goes: it may have read them long before. One that fails leaves the aggregate parked, as an entry's
     * failure does. Nothing when not given.
     */
    internal val afterRetry: (suspend (AggregateRef) -> Unit)? = null,
) {
    /**
     * With a [handler] that reports nothing of what it did: a saga, which reports what it derived, is made with [saga].
     * The private constructor takes an [EntryHandler] that reports it, and the modes only the runtime's own
     * subscriptions take.
     */
    constructor(
        name: String,
        filter: SubscriptionFilter,
        startFrom: StartFrom = StartFrom.BEGINNING,
        decoder: EntryDecoder = EntryDecoder.RECORDS,
        models: Collection<AggregateModel<*>> = emptyList(),
        kind: FunctionKind = FunctionKind.PROJECT,
        context: String = filter.context,
        retry: HandlerRetry? = null,
        handler: suspend (SubscribedEntry) -> Unit,
    ) : this(
        name,
        filter,
        startFrom,
        decoder,
        models,
        kind.also { require(it != FunctionKind.SAGA) { "A saga reports what it derived: make it with saga()." } },
        handler = null,
        unitHandler = handler,
        context = context,
        retry = retry,
    )

    val filter: SubscriptionFilter = filter.resolve(models)

    /**
     * The function a result names when this subscription handled a commit: of the subscription's own [context], which
     * a wait's hop names and the signal's source is, even when it reads another context's stream.
     */
    val function: FunctionInfo = subscriptionFunction(kind, context, name)

    /** The subscription by its [context] and [name]: how the host's configuration and the operator name it. */
    val id: SubscriptionId get() = SubscriptionId(context, name)

    init {
        require(name.isNotBlank()) { "A subscription needs a name." }
        require(context.isNotBlank()) { "A subscription belongs to a context." }
        require(kind != FunctionKind.COMMAND) { "A subscription handles commits, not commands." }
    }

    /** The names a wait's hop gives this subscription for an aggregate of [type]; none when no hop names it. */
    internal fun hopsOf(type: AggregateType): Set<String> = answers?.invoke(type) ?: named

    /** Whether a wait hop naming [hopSubscription] for [type] is answered by this subscription. */
    internal fun answersHop(type: AggregateType, hopSubscription: String): Boolean {
        val custom = answers
        if (custom != null) {
            return hopSubscription in custom(type)
        }
        return if (memberNames.isEmpty()) hopSubscription == name else hopSubscription in named
    }

    private val named: Set<String> = (listOf(name) + memberNames).toSet()

    /** Whether a lane runs its live entries together: a subscription that [coalesces] or is made [batching]. */
    internal val runsTogether: Boolean get() = coalesces || runHandler != null

    /** Handles [entry]; returns what it did: a saga's derived commands and the rejection that ended its hop. */
    internal suspend fun handle(entry: SubscribedEntry): HandledEntry {
        val unit = unitHandler
        if (unit != null) {
            unit(entry)
            return HandledEntry.NOTHING
        }
        return checkNotNull(handler).handle(entry)
    }

    /**
     * Whether [stream] is this subscription's to handle: its [filter] matches it, or it takes every entry. The entry of
     * an undecodable message ([UndecodableMessage]) is taken by the aggregate it names, whatever events it held; that of
     * a published record that holds no event ([RetiredOnly]) by none, nor is that of a [PassedOverMessage] by any.
     */
    internal fun takes(stream: EventStreamRecord): Boolean = when {
        PassedOverMessage.isPassedOver(stream) -> false
        takesAll -> true
        UndecodableMessage.isUndecodable(stream) -> filter.copy(events = emptySet()).matches(stream)
        RetiredOnly.isRetiredOnly(stream) -> false
        else -> filter.matches(stream) && (takesEventless || hasNonScheduleEvent(stream.events))
    }

    private fun hasNonScheduleEvent(events: List<me.ahoo.wow.spi.log.EventRecord>): Boolean {
        for (i in 0 until events.size) {
            if (events[i].name !in Schedules.EVENTS) {
                return true
            }
        }
        return false
    }

    override fun toString(): String = "Subscription($name)"

    @InternalWowApi
    companion object {
        /**
         * A saga: [handler] returns what it did with the entry ([HandledEntry]): the ids of the commands it derived,
         * and the rejection of one of them that it handled. A wait whose chain
         * continues after this saga's hop then waits for each of them, or ends at the hop with the rejection; the saga
         * passes the entry's wait context on to them ([me.ahoo.wow.spi.wait.WaitContext.derived]) when it executes
         * them.
         */
        fun saga(
            name: String,
            filter: SubscriptionFilter,
            startFrom: StartFrom = StartFrom.BEGINNING,
            decoder: EntryDecoder = EntryDecoder.RECORDS,
            models: Collection<AggregateModel<*>> = emptyList(),
            context: String = filter.context,
            retry: HandlerRetry? = null,
            memberNames: List<String> = emptyList(),
            handler: suspend (SubscribedEntry) -> HandledEntry,
        ): Subscription = Subscription(
            name,
            filter,
            startFrom,
            decoder,
            models,
            FunctionKind.SAGA,
            EntryHandler { handler(it) },
            context = context,
            retry = retry,
            memberNames = memberNames,
        )

        /**
         * A subscription that [coalesces]: [handler] gets the latest entry of each aggregate's batch only. A wait's
         * hop names it as [answers] says for an aggregate's type, by its [name] when not given.
         */
        internal fun coalescing(
            name: String,
            filter: SubscriptionFilter,
            kind: FunctionKind,
            decoder: EntryDecoder = EntryDecoder.RECORDS,
            answers: ((AggregateType) -> Set<String>)? = null,
            stops: SubscriptionStops? = null,
            handler: suspend (SubscribedEntry) -> Unit,
        ): Subscription = Subscription(
            name,
            filter,
            StartFrom.BEGINNING,
            decoder,
            emptyList(),
            kind,
            handler = null,
            unitHandler = handler,
            coalesces = true,
            takesEventless = true,
            answers = answers,
            stops = stops,
        )

        /**
         * A sink's subscription, a [FunctionKind.SYSTEM] one, whose lane hands [runHandler] the run of an aggregate's
         * live entries waiting together, at most [maxRun], in version order; [handler] handles an entry alone: an
         * operator's retry, a parked retry, and the entry a run failed at. A run answers how many of its entries are
         * done, never a rejection or derived commands, so only a sink, which writes as a projection does, batches.
         *
         * A run is one attempt within the handler's timeout ([HandlerRetry.timeout], else the host's), so [maxRun] is
         * sized for a run to fit it: a run that times out costs the timeout, then moves one entry alone.
         */
        internal fun batching(
            name: String,
            filter: SubscriptionFilter,
            maxRun: Int,
            minRunInterval: Duration = Duration.ZERO,
            paced: String? = null,
            startFrom: StartFrom = StartFrom.BEGINNING,
            decoder: EntryDecoder = EntryDecoder.RECORDS,
            models: Collection<AggregateModel<*>> = emptyList(),
            context: String = filter.context,
            retry: HandlerRetry? = null,
            takesEventless: Boolean = false,
            externalSink: ExternalSink = ExternalSink(),
            afterRetry: (suspend (AggregateRef) -> Unit)? = null,
            runHandler: RunHandler,
            handler: suspend (SubscribedEntry) -> Unit,
        ): Subscription {
            require(maxRun >= 1) { "A run holds at least one entry, not $maxRun." }
            return Subscription(
                name, filter, startFrom, decoder, models, FunctionKind.SYSTEM,
                handler = null, unitHandler = handler, maxRun = maxRun, runHandler = runHandler,
                minRunInterval = minRunInterval, paced = paced, context = context, retry = retry,
                takesEventless = takesEventless, externalSink = externalSink, afterRetry = afterRetry,
            )
        }

        /**
         * A sink's subscription, of the [FunctionKind.SYSTEM] kind, that writes one entry a call: [takesEventless]
         * when it publishes every commit (the transport sink's), the streams that change only schedules among them.
         */
        internal fun sink(
            name: String,
            filter: SubscriptionFilter,
            startFrom: StartFrom,
            decoder: EntryDecoder,
            takesEventless: Boolean,
            externalSink: ExternalSink = ExternalSink(),
            afterRetry: (suspend (AggregateRef) -> Unit)? = null,
            handler: suspend (SubscribedEntry) -> Unit,
        ): Subscription = Subscription(
            name,
            filter,
            startFrom,
            decoder,
            emptyList(),
            FunctionKind.SYSTEM,
            handler = null,
            unitHandler = handler,
            takesEventless = takesEventless,
            externalSink = externalSink,
            afterRetry = afterRetry,
        )

        /**
         * A built-in subscription of the log (the `reservation`, `timers`, and `wow.access` ones): it takes the streams
         * that change only schedules too, from the beginning of the log. When [runHandler] is given, live entries of one
         * aggregate wait together in runs of at most [maxRun].
         */
        internal fun builtIn(
            name: String,
            filter: SubscriptionFilter,
            kind: FunctionKind,
            handler: suspend (SubscribedEntry) -> Unit,
            afterRetry: (suspend (AggregateRef) -> Unit)? = null,
            maxRun: Int = 1,
            runHandler: RunHandler? = null,
        ): Subscription = Subscription(
            name,
            filter,
            StartFrom.BEGINNING,
            EntryDecoder.RECORDS,
            emptyList(),
            kind,
            handler = null,
            unitHandler = handler,
            maxRun = maxRun,
            runHandler = runHandler,
            takesEventless = true,
            afterRetry = afterRetry,
        )

        /**
         * A subscription of the messages of a topic of commands or receipts: it takes every
         * entry its source reads, whatever aggregate it names, and [handler] gets the message as
         * [SubscribedEntry.message]. It starts from the beginning of the topic, so every message is taken, unless
         * [start] says otherwise. [handler] says what it did with the entry ([HandledEntry.unrecorded]).
         */
        internal fun messages(
            name: String,
            context: String,
            start: StartFrom = StartFrom.BEGINNING,
            parked: (suspend (SourcedEntry, Throwable) -> Unit)? = null,
            held: (suspend (SourcedEntry) -> Unit)? = null,
            rejectionsUnrecoverable: Boolean = false,
            handler: suspend (SubscribedEntry) -> HandledEntry,
        ): Subscription = Subscription(
            name,
            SubscriptionFilter(context),
            start,
            EntryDecoder.RECORDS,
            emptyList(),
            FunctionKind.SYSTEM,
            EntryHandler(handler),
            takesAll = true,
            parked = parked,
            held = held,
            rejectionsUnrecoverable = rejectionsUnrecoverable,
        )
    }
}

/** What a subscription runs for an entry: it returns what it did with it. */
internal fun interface EntryHandler {
    suspend fun handle(entry: SubscribedEntry): HandledEntry
}

/**
 * What a subscription's handler did with an entry, as its hop reports it: the ids of the commands a
 * saga [derived], and the [rejection] of one of them, a business outcome the saga handled:
 * the entry is done with, and the wait at the hop ends REJECTED with it instead of going on.
 *
 * [unrecorded]: the entry ended with nothing written that a handling of it again would meet, so that handling may
 * decide it otherwise once its aggregate changed: a command the intake rejected, or that changed nothing (#7803). The
 * entry completes, and its aggregate's lane takes its next entry only once the checkpoint stored has passed it
 * ([SubscriptionWorker]), so the entry is never handled again behind a later entry of its aggregate. Only a
 * subscription that runs each entry alone (not [Subscription.runsTogether]) holds its lane so.
 */
@InternalWowApi
data class HandledEntry(
    val derived: List<String> = emptyList(),
    val rejection: ErrorInfo? = null,
    val unrecorded: Boolean = false,
) {
    @InternalWowApi
    companion object {
        /** Handled, nothing derived. */
        @JvmField
        val NOTHING: HandledEntry = HandledEntry()

        /** Handled, its outcome recorded nowhere a handling of it again would meet ([unrecorded]). */
        @JvmField
        val UNRECORDED: HandledEntry = HandledEntry(unrecorded = true)
    }
}

/**
 * The streams a subscription handles: those of one bounded [context], of the [aggregates] named (every aggregate of
 * the context when empty), of the aggregates whose id is in [ids] (any id when empty: a job's subscription reads its
 * job's instances alone), holding at least one event whose stored name is in [events] (any event when empty).
 * Event names are the names the log stores (`context.aggregate.Event`). Without models a renamed event must be listed
 * under its former names too; [resolve] adds them from the models. With [known], the event names the models know, a
 * stream holding an event named outside them matches too: only decoding can tell whether a newer model's event is one
 * of [events]', so it is handed on, as an unfiltered subscription would hand it. An entry outside the filter still
 * moves the checkpoint, its state never read.
 */
@InternalWowApi
data class SubscriptionFilter(
    val context: String,
    val aggregates: Set<String> = emptySet(),
    val events: Set<String> = emptySet(),
    val ids: Set<String> = emptySet(),
    val known: Set<String> = emptySet(),
) {
    init {
        require(context.isNotBlank()) { "A subscription filter needs a context." }
    }

    fun matches(stream: EventStreamRecord): Boolean {
        val type = stream.ref.type
        if (type.context != context) {
            return false
        }
        if (aggregates.isNotEmpty() && type.name !in aggregates) {
            return false
        }
        if (ids.isNotEmpty() && stream.ref.id !in ids) {
            return false
        }
        if (events.isEmpty()) {
            return true
        }
        val list = stream.events
        val checkUnknown = known.isNotEmpty()
        for (i in 0 until list.size) {
            val name = list[i].name
            if (name in events || checkUnknown && name !in known) {
                return true
            }
        }
        return false
    }

    /**
     * This filter with each listed event name widened to every name its event type has among [models] of the
     * filter's context: the current name and the former ones (aliases), so a rename on either side keeps matching.
     * A name no model knows stays as it is.
     */
    fun resolve(models: Collection<AggregateModel<*>>): SubscriptionFilter {
        if (events.isEmpty()) {
            return this
        }
        val inContext = models.filter {
            it.type.context == context && (aggregates.isEmpty() || it.type.name in aggregates)
        }
        if (inContext.isEmpty()) {
            return this
        }
        val resolved = events.flatMapTo(LinkedHashSet()) { name ->
            val types = inContext.mapNotNull { it.findEventType(name) }
            listOf(name) + types.flatMap { it.aliases + it.name }
        }
        return copy(events = resolved)
    }
}

/**
 * What a handler receives: one committed [stream] (its ref, version, scope and events), at its log [position], with
 * its [events] as the subscription's [EntryDecoder] read them and the [transport] metadata appended with it.
 *
 * [SubscriptionRuntime.retry] hands over the same [position] and [transport] as the tail: it reads the aggregate's
 * entries by version with [me.ahoo.wow.spi.log.EventLog.readEntries]. [position] is null only for an entry made by
 * hand. A handler that needs an idempotency key uses (`ref`, `version`).
 *
 * An entry made by [EntryDecoder.stateEvents] also reads the aggregate's [state] after the stream, when its handler
 * asks for it: a handler that does not need it (the snapshot subscription, when the store already holds the version)
 * never rebuilds it.
 *
 * An entry read from another context's published topic carries the record it was read as, [published]: the state after
 * the stream (null when the upstream publishes without it) and the events as published. [stream] holds the same facts;
 * [position] is then the record's partition and its offset plus one.
 *
 * An entry of a topic of commands or receipts carries the [message] it was read as: the command
 * the context's intake executes, or the receipt of a command another context rejected. Its [stream] only names the
 * aggregate whose lane it runs in; nothing was committed.
 *
 * [imported] marks history migrate-data imported from 9.x: a log entry at or before the context's cut-over
 * ([me.ahoo.wow.spi.subscription.ImportCutover]), or a record a peer published as imported. 9.x already acted on it.
 *
 * [replayed] marks an entry handled after the fact: imported history, one committed before the runtime started, or a
 * parked aggregate's retry's, which [retried] marks alone: no checkpoint to come hands that one over again.
 */
@InternalWowApi
data class SubscribedEntry(
    val stream: EventStreamRecord,
    val position: LogPosition?,
    val events: List<Any>,
    val transport: Transport? = null,
    private val states: SharedStateReader? = null,
    val published: StateEventRecord? = null,
    val message: Any? = null,
    val imported: Boolean = false,
    val replayed: Boolean = false,
    val retried: Boolean = false,
) {
    val ref: AggregateRef get() = stream.ref
    val version: Int get() = stream.version

    /** The state after the stream ([SharedStateReader.read]): only an entry decoded by [EntryDecoder.stateEvents]. */
    suspend fun state(): SerializedState = reader().read(stream)

    /** The state after the stream, from [snapshot], the aggregate's snapshot the handler already loaded, if any. */
    internal suspend fun state(snapshot: SnapshotRecord?): SerializedState = reader().read(stream, snapshot)

    private fun reader(): SharedStateReader =
        checkNotNull(states) { "The entry ${stream.ref}@${stream.version} was not decoded with its state." }

    // The events named by their classes: they hold the domain's data.
    override fun toString(): String =
        "SubscribedEntry(stream=$stream, position=$position, events=${events.map { it.javaClass.name }}, " +
            "transport=$transport, published=$published, message=$message, imported=$imported, " +
            "replayed=$replayed, retried=$retried)"
}

/**
 * Turns a committed stream into the entry a handler receives. It runs inside the handler's retries, so a stream
 * that cannot be decoded is retried and then parks its aggregate like a failing handler.
 *
 * The post-commit state (`StateEvent`) comes with [stateEvents], the decoder every state consumer
 * of a context shares: the same code, not the same result. Each subscription decodes an entry's events
 * itself, as each reader decodes a shared state afresh: the events are the application's classes, which may be mutable
 * (a Java bean, a Kotlin class with a `var`), so one decoded instance handed to every processor would let one handler's
 * change reach the others. The snapshot subscription and the sinks take the stored records and decode
 * no event; what a processor's subscription decodes is that processor's alone.
 */
@InternalWowApi
fun interface EntryDecoder {
    suspend fun decode(stream: EventStreamRecord, position: LogPosition?, transport: Transport?): SubscribedEntry

    @InternalWowApi
    companion object {
        /** Hands over the stored [me.ahoo.wow.spi.log.EventRecord]s as they are, for sinks and generic handlers. */
        val RECORDS: EntryDecoder = EntryDecoder { stream, position, transport ->
            SubscribedEntry(stream, position, stream.events, transport)
        }

        /**
         * Decodes each event into its class through [codec] and the model of the stream's aggregate among
         * [models], upgrading older revisions on the way, and leaves out the events the model retired.
         * A stream of an aggregate with no model fails to decode.
         */
        fun models(models: Collection<AggregateModel<*>>, codec: EventCodec = EventCodec()): EntryDecoder {
            val byType: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
            return EntryDecoder { stream, position, transport ->
                val model = checkNotNull(byType[stream.ref.type]) { "No model of ${stream.ref.type} to decode with." }
                SubscribedEntry(stream, position, codec.decodeEvents(model, stream.events), transport)
            }
        }

        /**
         * The decoder of the state consumers: each event decoded into its class through
         * [states]' codec and models, upgraded on the way, the events the model retired left out
         * (unless [decodeEvents] is false: the stored records are handed over, all of them), and the aggregate's state
         * after the stream read through [states] when the handler asks for it ([SubscribedEntry.state]): the
         * context's shared view, else the nearest view or snapshot evolved with the log's tail, else the log
         * replayed. Each subscription decodes the events afresh, so no handler sees another's instances (see
         * [EntryDecoder]).
         */
        fun stateEvents(states: SharedStateReader, decodeEvents: Boolean = true): EntryDecoder =
            EntryDecoder { stream, position, transport ->
                val events = if (decodeEvents) {
                    val model = states.modelOf(stream.ref.type)
                    states.codec.decodeEvents(model, stream.events)
                } else {
                    stream.events
                }
                SubscribedEntry(stream, position, events, transport, states)
            }
    }
}
