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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.SubscriptionContext
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.id.IdGenerators
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The context of a projection's or a reactor's handler for one execution; its [queries] are [contextQueries]' of the
 * commit's tenant.
 */
@InternalWowApi
class ExecutionContext(
    override val executionId: ExecutionId,
    private val contextQueries: ContextQueries,
) : SubscriptionContext {
    /**
     * The context of the execution [executionId], without queries: internal test plumbing for invoking a projection or
     * reactor binding directly (domain module tests use `wow-test`).
     */
    constructor(executionId: ExecutionId) : this(executionId, ContextQueries.NONE)

    override val queries: SubscriptionQueries get() = contextQueries.of(executionId.ref.tenantId)

    override fun toString(): String = "ExecutionContext(executionId=$executionId)"
}

/**
 * The context of a saga's handler for one execution of the commit [event]. Each
 * execution, a retry included, gets a new one, and each command it derives is keyed by what it asks ([derivedId]):
 * its target, its command type and its business key, which a handler gives each of several commands of one type to one
 * target, and, for a handler of each event, its event ([DerivedRequests]). Handling the commit again derives the same
 * request for each command it derives again, in whatever order, which the kernel does not decide twice (it
 * deduplicates by request id). A domain module's tests build one to call a saga directly.
 *
 * Its schedules are commands too: [schedule] and [cancel] record the system commands
 * `wow.schedule.SetSchedule` and `wow.schedule.CancelSchedule` to their target, keyed with the other commands, the command they
 * schedule named by [commandTypes] and written by [codec]; [commandsOf] puts them after the returned ones.
 *
 * Its [ids] are the node's generators; a domain module's test gives fixed ones.
 *
 * Its synchronous [call]s go through [calls]: the node's client of the other contexts' command
 * gateways, an answer in a domain module's test. Its [queries] are [contextQueries]' of the commit's tenant.
 */
class ExecutionSagaContext @InternalWowApi constructor(
    override val executionId: ExecutionId,
    private val event: StateEvent<*>,
    private val rawIds: Ids,
    private val commandTypes: CommandTypes,
    private val codec: EventCodec,
    private val calls: CommandCalls = CommandCalls.NONE,
    private val contextQueries: ContextQueries = ContextQueries.NONE,
    /** What the handler declares it sends; null for a context built outside its binding. */
    private val sends: SagaSends? = null,
) : SagaContext {
    /**
     * The context of the execution [executionId] of the commit [event], deriving its ids from [ids]: a domain module's
     * test calls a saga with it. It differs from the primary constructor in taking none of the node's collaborators
     * ([CommandTypes], [EventCodec], [CommandCalls], [ContextQueries], [SagaSends]), internal types the public API
     * cannot name.
     */
    constructor(executionId: ExecutionId, event: StateEvent<*>, ids: Ids = IdGenerators.DEFAULT) :
        this(executionId, event, ids, CommandTypes.SIMPLE_NAMES, EventCodec())

    init {
        require(event.ref == executionId.ref && event.version == executionId.version) {
            "Execution $executionId is not of the commit ${event.id}."
        }
    }

    /** The ids this handling draws, which no command it sends may name its target by ([SagaDerivation]). */
    private val drawn = DrawnIds(rawIds)

    override val ids: Ids get() = drawn

    /**
     * The commands are the commit's: its scope, the request facts that propagate ([RequestFacts.PROPAGATED]), its
     * operator, and a causation linking them to the commit (`ref@version`) and to the root command of the chain.
     */
    private val derivation = SagaDerivation(
        executionId,
        commandTypes,
        codec,
        calls,
        event.scope,
        RequestFacts.propagatedOf(event.headers),
        Causation(event.correlationId, event.id),
        event.operator,
        sends,
        drawn,
    ) { ref, type, key -> derivedIdOf(executionId, ref, type, key) }

    override val queries: SubscriptionQueries get() = contextQueries.of(executionId.ref.tenantId)

    /** Whether the handler called [aggregateIdsHandled], on a thread of its own when it is blocking. */
    @Volatile
    private var aggregateIdsScoped: Boolean = false

    /** The commands of [requests], in order, then those [schedule] and [cancel] recorded, in the order of the calls. */
    @InternalWowApi
    fun commandsOf(requests: List<CommandRequest<*>>): List<Command<*>> = derivation.commandsOf(requests)

    /** The commands of [requests] alone, in order, without draining scheduled commands ([invokeShared]). */
    internal fun deriveReturned(requests: List<CommandRequest<*>>): List<Command<*>> =
        derivation.deriveReturned(requests)

    /** Drains the scheduled commands recorded so far, in call order ([invokeShared]). */
    internal fun takeRecorded(): List<Command<*>> = derivation.takeRecorded()

    /** A sibling context with the same collaborators for a shared saga member ([ProcessorBinding.invoke]). */
    internal suspend fun invokeShared(binding: ProcessorBinding<*>, stateEvent: StateEvent<*>): List<Command<*>> =
        binding.invokeShared(
            contextName = executionId.context,
            event = stateEvent,
            ids = rawIds,
            commandTypes = commandTypes,
            codec = codec,
            calls = { calls },
            queries = contextQueries,
            dispatchBlocking = false,
        ).map { it.command }

    override fun schedule(key: String, rule: ScheduleRule, request: CommandRequest<*>) =
        derivation.schedule(key, rule, request)

    override fun cancelSchedule(key: String, target: AggregateRef) = derivation.cancel(key, target)

    override suspend fun call(request: CommandRequest<*>): CommandResult = derivation.call(request)

    @ExperimentalWowApi
    override fun aggregateIdsHandled() {
        aggregateIdsScoped = true
    }

    /** Whether the handler said it applied the tick's aggregate ids itself ([aggregateIdsHandled]). */
    @InternalWowApi
    fun isAggregateIdsHandled(): Boolean = aggregateIdsScoped

    /** [call] from the call of a handler of each event for the [event]-th event of the stream ([eachEvent]). */
    internal suspend fun call(request: CommandRequest<*>, event: Int): CommandResult = derivation.call(request, event)

    /** [schedule] from the call of a handler of each event for the [event]-th event of the stream ([eachEvent]). */
    internal fun schedule(key: String, rule: ScheduleRule, request: CommandRequest<*>, event: Int) =
        derivation.schedule(key, rule, request, event)

    /** [cancelSchedule] from the call of a handler of each event for the [event]-th event of the stream ([eachEvent]). */
    internal fun cancelSchedule(key: String, target: AggregateRef, event: Int) = derivation.cancel(key, target, event)

    /** Records that the call of a handler of each event for the [event]-th event returned [requests] ([eachEvent]). */
    internal fun returned(requests: Iterable<*>, event: Int) = derivation.returned(requests, event)

    companion object {
        /**
         * The id, and request id, of the command to [target] of [commandType] derived by [execution]: a name-based UUID
         * of the execution, the target (its id, [AggregateRef.UNASSIGNED] for a creation that leaves it to admission), the
         * command type and what tells it from the execution's others ([DerivedRequests]), stable across every execution
         * of the same commit by the same subscription, whatever else the handler derives:
         * - [requestId], the business key the request gives ([CommandRequest.requestId]), or `null` for the only
         *   command of its type to its target; one that holds an unpaired UTF-16 surrogate is refused, as a saga's is;
         * - [eventIndex], for a command of a handler of each event, the 0-based stored position in the commit of the
         *   event its call was for (counting earlier retired events, from the log or a published stream; equal to
         *   [me.ahoo.wow.api.subscribe.StateTypedEvent.eventIndex] when none were retired); `null` for a handler of
         *   the whole stream, a receipt's or a job's. Never negative.
         */
        @JvmStatic
        @JvmOverloads
        fun derivedId(
            execution: ExecutionId,
            target: AggregateRef,
            commandType: Class<*>,
            requestId: String? = null,
            eventIndex: Int? = null,
        ): String {
            require(eventIndex == null || eventIndex >= 0) { "An event's index is never negative." }
            require(requestId == null || !AggregateIds.hasLoneSurrogate(requestId)) {
                DerivedRequests.UNPAIRED_REQUEST_ID
            }
            val name = resolveDerivedName(target.type, commandType, CommandTypes.NONE)
            return derivedIdOf(execution, target, name, DerivedRequests.discriminatorOf(requestId, eventIndex))
        }

        /**
         * The id, and request id, of the [occurrence]-th schedule command (from 0) of [commandType], `wow.schedule.SetSchedule`
         * ([me.ahoo.wow.api.schedule.SetSchedule]) or `wow.schedule.CancelSchedule`, to [ref] for the schedule [key] derived by
         * [execution]: keyed by the schedule's key, whatever other schedules the execution sets or cancels and in
         * whatever order. [eventIndex] is as [derivedId]'s: the stored position of the event a handler of each event was
         * called for, whose occurrences are counted apart, or `null` for a handler of the whole stream, a receipt's or a
         * job's. It has no default, so no caller leaves it out unseen, and Java has no overload without [occurrence],
         * whose last argument, meant as one, would be read as the other. A [key] that holds an unpaired UTF-16
         * surrogate is refused, as a saga's is.
         */
        @JvmStatic
        fun scheduleId(
            execution: ExecutionId,
            ref: AggregateRef,
            commandType: Class<*>,
            key: String,
            occurrence: Int = 0,
            eventIndex: Int?,
        ): String {
            require(occurrence >= 0) { "An occurrence is never negative." }
            require(eventIndex == null || eventIndex >= 0) { "An event's index is never negative." }
            require(!AggregateIds.hasLoneSurrogate(key)) { DerivedRequests.UNPAIRED_KEY }
            val name = resolveDerivedName(ref.type, commandType, CommandTypes.NONE)
            return derivedIdOf(
                execution,
                ref,
                name,
                DerivedRequests.scheduled(key, DerivedRequests.occurrence(occurrence), eventIndex),
            )
        }

        private fun derivedIdOf(execution: ExecutionId, ref: AggregateRef, commandType: String, key: String): String =
            DerivedIds.idOf(
                DerivedIds.encoded(
                    DERIVED,
                    DerivedRequests.executionOf(execution),
                    DerivedRequests.keyOf(ref, commandType),
                    key,
                ),
            )

        /** What tells a saga's derived identity from a compensation's ([ExecutionReceiptContext.compensationId]). */
        private const val DERIVED = "derived"
    }
}

/**
 * What a saga's handler derives in one execution [executionId], whatever it handles (a commit, a receipt, a tick): each
 * command to its [derivedTarget], keyed by what it asks ([idOf] of its target, its command type and what
 * [DerivedRequests] tells it apart by), with the execution's [scope] unless the request names its target scope,
 * [headers], [causation] and [operator]. Handling the same thing again derives the same request for each command it
 * derives again, in whatever order, which the kernel does not decide twice.
 *
 * Its schedules are commands too: [schedule] and [cancel] record the system commands `wow.schedule.SetSchedule` and
 * `wow.schedule.CancelSchedule` to their target, keyed by the schedule's key rather than their order
 * ([DerivedRequests.nextScheduled]), and by the event of the call in a handler of each event, the command they
 * schedule named by [commandTypes] and written by [codec]; [commandsOf] puts them after the returned ones. Its synchronous [call]s go through [calls]. With [sends], the
 * handler's declarations ([SagaSends]), each command it returns, schedules or calls is one of them, or the handling
 * fails ([UndeclaredSendException]); a context built outside a handler's binding, as a domain module's test builds
 * one, has none.
 *
 * No command it derives, schedules, cancels or calls names its target by an id the handling drew from its context's
 * `ids` ([drawn]): handling the same thing again draws other ids, so such a command would be another request to
 * another aggregate every time, which no redelivery leaves safe. One that does fails the handling unrecoverable
 * ([Misuse.Argument]), naming the two ways that are safe. An id drawn into a command's body is not checked:
 * its request id is the same, and its target answers it with the first commit. A business key
 * ([CommandRequest.requestId]) or a schedule's key that holds an unpaired UTF-16 surrogate fails the handling alike: it
 * would share its request id with another key ([DerivedRequests]).
 */
internal class SagaDerivation(
    private val executionId: ExecutionId,
    private val commandTypes: CommandTypes,
    private val codec: EventCodec,
    private val calls: CommandCalls,
    private val scope: Scope,
    private val headers: Map<String, String>,
    private val causation: Causation,
    private val operator: Operator?,
    private val sends: SagaSends?,
    private val drawn: DrawnIds,
    private val idOf: (AggregateRef, String, String) -> String,
) {
    private val derived = DerivedRequests(executionId.subscription)

    /**
     * The events whose calls of a handler of each event returned each request, in the order they returned it
     * ([returned]): one request object several calls return is one request per call.
     */
    private val events = IdentityHashMap<CommandRequest<*>, ArrayDeque<Int>>()

    private val recorded: MutableList<Command<*>> = Collections.synchronizedList(ArrayList())

    private val tenantId: String get() = executionId.ref.tenantId

    /** The commands of [requests], in order, then those [schedule] and [cancel] recorded, in the order of the calls. */
    fun commandsOf(requests: List<CommandRequest<*>>): List<Command<*>> =
        deriveReturned(requests) + synchronized(recorded) { recorded.toList() }

    /** The commands of [requests] alone, in order, checking `@Sends(derives)`. */
    fun deriveReturned(requests: List<CommandRequest<*>>): List<Command<*>> {
        requests.forEach { sends?.checkDerives(executionId.subscription, it.command.javaClass) }
        return requests.map(::commandOf)
    }

    /** Returns and clears the scheduled commands recorded so far, in call order. */
    fun takeRecorded(): List<Command<*>> = synchronized(recorded) {
        if (recorded.isEmpty()) emptyList() else recorded.toList().also { recorded.clear() }
    }

    /**
     * Records that the call of a handler of each event for the [event]-th event of the stream returned [requests]: they
     * are told apart from the other calls' by that event, whose order is the stream's ([DerivedRequests.inEvent]).
     */
    fun returned(requests: Iterable<*>, event: Int) {
        synchronized(events) {
            requests.forEach { if (it is CommandRequest<*>) events.getOrPut(it) { ArrayDeque() }.addLast(event) }
        }
    }

    private fun commandOf(
        request: CommandRequest<*>,
        event: Int? = synchronized(events) { events[request]?.removeFirstOrNull() },
    ): Command<*> {
        val target = request.derivedTarget(executionId.subscription, tenantId, commandTypes)
        val type = resolveDerivedName(target.type, request.command.javaClass, commandTypes)
        return derive(
            target,
            request.command,
            type,
            derived.next(target, type, request.requestId, event, request.command.javaClass.name),
            request.expectedVersion,
            request.targetScope?.scope,
        )
    }

    /** The command of [body] to [ref], its id [idOf] the target, its stable [commandType] and its [discriminator]. */
    private fun derive(
        ref: AggregateRef,
        body: Any,
        commandType: String,
        discriminator: String,
        expectedVersion: Int? = null,
        targetScope: Scope? = null,
    ): Command<*> {
        requireUse(!ref.isAssigned || !drawn.drew(ref.id)) { drawnTarget(ref, body) }
        val id = idOf(ref, commandType, discriminator)
        return Command(
            id = id,
            requestId = id,
            ref = ref,
            body = body,
            expectedVersion = expectedVersion,
            scope = targetScope ?: scope,
            headers = headers,
            causation = causation,
            operator = operator,
        )
    }

    fun schedule(key: String, rule: ScheduleRule, request: CommandRequest<*>, event: Int? = null) {
        ScheduleSlots.problemOf(key, rule)?.let { throw Misuse.Argument("$it ${ScheduleSlots.FROM_INPUT}") }
        request.requestId?.let { DerivedRequests.requireRequestId(it) }
        val command = request.command
        sends?.checkSchedules(executionId.subscription, command.javaClass)
        // The saga's own mistakes, unrecoverable (Misuse), as a decide function's schedule finds them (#6795).
        requireUse(request.expectedVersion == null) {
            "${executionId.subscription} schedules ${command.javaClass.name} with an expected version: the " +
                "target runs a scheduled command at its due time, against its version then."
        }
        val target = request.derivedTarget(executionId.subscription, tenantId, commandTypes)
        val type = commandTypes.nameOf(target.type, command.javaClass) ?: throw Misuse.Argument(
            "${executionId.subscription} schedules ${command.javaClass.name} for $target, a command no Manifest of the " +
                "service or its peers names.",
        )
        // A CommandRequest holds no SetSchedule, so a processor never schedules a schedule.
        val body = SetSchedule(key, rule, type, codec.commandBody(target.type, type, command, commandTypes::classOf))
        val derivedType = resolveDerivedName(target.type, body.javaClass, commandTypes)
        recorded += derive(
            target,
            body,
            derivedType,
            derived.nextScheduled(target, derivedType, key, event, request.requestId),
            targetScope = request.targetScope?.scope,
        )
    }

    private fun drawnTarget(ref: AggregateRef, body: Any): String =
        "${executionId.subscription} sends ${body.javaClass.name} to $ref, an aggregate whose id it drew from " +
            "SagaContext.ids in this handling: handling the commit again draws another id, so the command would be " +
            "another request to another aggregate each time. Name the target by an id computed from what is handled " +
            "(the source aggregate's id, a business key of the event, or SagaContext.ids.deterministic), or derive the " +
            "creation without an id and send the commands that follow it from the @OnCommitted handler of its receipt, " +
            "which names the aggregate it created."

    fun cancel(key: String, target: AggregateRef, event: Int? = null) {
        DerivedRequests.requireScheduleKey(key)
        val body = CancelSchedule(key)
        val derivedType = resolveDerivedName(target.type, body.javaClass, commandTypes)
        recorded += derive(target, body, derivedType, derived.nextScheduled(target, derivedType, key, event))
    }

    /**
     * Calls the command of [request] through [calls]: its result when it succeeded; a [CommandRejectedException]
     * when the target refused it, a [WowProblemException] retried with the same request id when it failed
     * there or answered a status this node does not know (a newer target's); [calls] throws one when it reaches no
     * result.
     */
    suspend fun call(request: CommandRequest<*>, event: Int? = null): CommandResult {
        sends?.checkCalls(executionId.subscription, request.command.javaClass)
        val command = commandOf(request, event)
        val result = calls.call(command)
        throw when (result.status) {
            CommandResult.Status.SUCCEEDED -> return result
            CommandResult.Status.REJECTED -> CommandRejectedException(result)
            CommandResult.Status.FAILED -> CommandCalls.failure(
                "The call of ${command.id} on ${command.ref} failed: ${result.error?.code} ${result.error?.message}",
                result = result,
            )
            // A status of a target newer than this node says neither that it committed nor that it failed: retried.
            CommandResult.Status.UNKNOWN -> CommandCalls.failure(
                "The call of ${command.id} on ${command.ref} answered a status this node does not know: whether it " +
                    "committed is unknown.",
                result = result,
            )
        }
    }
}

/**
 * The context a handler of [kind] gets for the execution of [event] by the subscription [subscription]: its
 * [ExecutionId] is (context, subscription, aggregate, version); a saga's takes its ids from [ids], names the commands it
 * schedules by [commandTypes] and writes with [codec] (the node's: one per execution would build its caches each time),
 * makes its synchronous calls through [calls] and sends what [sends] declares; every handler reads through [queries].
 */
@InternalWowApi
fun contextOf(
    kind: FunctionKind,
    context: String,
    subscription: String,
    event: StateEvent<*>,
    ids: Ids = IdGenerators.DEFAULT,
    commandTypes: CommandTypes = CommandTypes.SIMPLE_NAMES,
    calls: CommandCalls = CommandCalls.NONE,
    queries: ContextQueries = ContextQueries.NONE,
    sends: SagaSends? = null,
    codec: EventCodec,
): SubscriptionContext {
    val execution = ExecutionId(context, subscription, event.ref, event.version)
    return when (kind) {
        FunctionKind.PROJECT, FunctionKind.REACT -> ExecutionContext(execution, queries)
        FunctionKind.SAGA ->
            ExecutionSagaContext(execution, event, ids, commandTypes, codec, calls, queries, sends)
        else -> throw IllegalArgumentException("A $kind handler is not a processor's.")
    }
}
