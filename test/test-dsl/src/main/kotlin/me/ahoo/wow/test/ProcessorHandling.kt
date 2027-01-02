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

package me.ahoo.wow.test

import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.SubscriptionContext
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.BlockingDispatcher
import me.ahoo.wow.kernel.CallRejectedHandlingException
import me.ahoo.wow.kernel.CommandCalls
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ContextQueries
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.MemberCallRejectedException
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.awaitChildren
import me.ahoo.wow.kernel.cancellationOf
import me.ahoo.wow.kernel.committedContextOf
import me.ahoo.wow.kernel.contextOf
import me.ahoo.wow.kernel.failureOf
import me.ahoo.wow.kernel.invokeShared
import me.ahoo.wow.kernel.rejectionContextOf
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.tenant.TenantConflictException
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.test.ProcessorSpec.Handled
import tools.jackson.core.JacksonException
import kotlin.time.Duration

/**
 * Calls the handlers of one processor of [kind] for a [ProcessorSpec] as the runtime would, one commit or receipt
 * at a time: each with a fresh context, its calls answered and its reads served as the specification says, and
 * each command it derives kept with the execution that derived it, so that a rejection or receipt of one goes back
 * to it. A fork's handling starts on a copy of [origin]'s. Its commands are named as a node's context names them, by
 * the [models] the specification is given first, then by the contracts on the class path ([commandTypes]).
 */
internal class ProcessorHandling(
    private val kind: FunctionKind,
    private val commandTypes: ClassPathCommandTypes,
    origin: ProcessorHandling?,
    initialFixedTenants: Map<AggregateType, String> = emptyMap(),
    private val models: () -> Collection<AggregateModel<*>>,
) {
    /** The codec a handler's state is decoded with, as a node's view is. */
    private val codec = EventCodec()

    /** The JSON a handler's state and events are decoded from, as a store gives it back. */
    private val stored = StoredForm(codec)

    /** How the handlers' commands are named: [commandTypes], those of the given models by their models first. */
    private val named: CommandTypes = commandTypes.withModels(models)

    /** The fixed tenants applied to derived commands and calls, as the runtime's [TenantPolicy] applies them. */
    private val fixedTenants: MutableMap<AggregateType, String> =
        LinkedHashMap(origin?.fixedTenants ?: initialFixedTenants)

    private var tenants: TenantPolicy = TenantPolicy.fixed(fixedTenants)

    /** Fixes the tenant of [type] to [tenantId] from now on ([ProcessorSpec.fixedTenant]). */
    fun fixTenant(type: AggregateType, tenantId: String) {
        val next = LinkedHashMap(fixedTenants).apply { put(type, tenantId) }
        tenants = TenantPolicy.fixed(next)
        fixedTenants[type] = tenantId
    }

    /** The fixed tenant of [type], or null when none is configured. */
    fun fixedTenantOf(type: AggregateType): String? = tenants.fixedTenant(type)

    /** The executions that derived each command, by command id: a rejection of one goes back to its saga. */
    private val derivedBy: MutableMap<String, ExecutionId> = HashMap(origin?.derivedBy.orEmpty())

    /**
     * The ids every handling's context draws from, counted on across the specification: a node's generators draw new
     * ids for each handling, so handling a commit again draws others. A fork goes on from its origin's count.
     */
    private val ids: SequentialIds = origin?.ids?.copy() ?: SequentialIds()

    /** How the targets answer the saga's synchronous calls. */
    private var answer: (Command<*>) -> CommandResult = origin?.answer ?: { committedResult(it) }

    /** What the handlers read through their context's queries; none until [ProcessorSpec.givenQueries]. */
    private var queries: ContextQueries = origin?.queries ?: ContextQueries.NONE

    /** Answers the saga's synchronous calls with [answer] from now on ([ProcessorSpec.answerCalls]). */
    fun answerWith(answer: (Command<*>) -> CommandResult) {
        this.answer = answer
    }

    /** Serves the handlers' reads from [queries] from now on ([ProcessorSpec.givenQueries]). */
    fun serve(queries: ContextQueries) {
        this.queries = queries
    }

    /** The execution that derived the command [commandId]; null when no handling of this specification did. */
    fun executionOf(commandId: String): ExecutionId? = derivedBy[commandId]

    /** The retry budget of the handler whose handling threw last; null when none threw or it gives none. */
    val failingRetry: HandlerRetry? get() = failing?.retry

    /** The handler whose handling threw last, whose retry budget [ProcessorExpectations.expectParked] reads. */
    private var failing: ProcessorBinding<*>? = null

    fun handle(called: List<ProcessorBinding<*>>, commit: StateEvent<*>): Result<Handled> = runCatchingAll {
        val commands = ArrayList<Command<*>>()
        val calls = ArrayList<Command<*>>()
        failing = null
        called.forEach { handler ->
            failing = handler
            val event = ownCopy(handler, commit)
            val acting = event.ref.tenantId
            val rejectedCalls = LinkedHashMap<String, Command<*>>()
            val answering = CommandCalls { command ->
                val admitted = command.admitted(acting)
                calls += admitted
                answer(admitted).also { result ->
                    if (result.status == CommandResult.Status.REJECTED) {
                        rejectedCalls[result.commandId] = admitted
                    }
                }
            }
            // The call's rejection is handed over within the attempt, its time the attempt's, as a node does.
            commands += if (handler.isShared) {
                handleShared(handler, event, answering, rejectedCalls)
            } else {
                handleSingle(handler, event, answering, rejectedCalls)
            }
        }
        failing = null
        Handled(commands, calls)
    }

    private fun handleShared(
        handler: ProcessorBinding<*>,
        event: StateEvent<*>,
        answering: CommandCalls,
        rejectedCalls: Map<String, Command<*>>,
    ): List<Command<*>> = runBlocking {
        attempt(handler, event) {
            try {
                handler.invokeShared(
                    contextName = handler.context ?: event.ref.type.context,
                    event = event,
                    ids = ids,
                    commandTypes = named,
                    codec = codec,
                    calls = { answering },
                    queries = queries,
                ).map { entry ->
                    entry.command.admitted(event.ref.tenantId).also { derivedBy[it.id] = entry.executionId }
                }
            } catch (rejected: MemberCallRejectedException) {
                callRejected(
                    handler,
                    rejected.rejected,
                    rejectedCalls[rejected.rejected.result.commandId],
                    rejected.executionId,
                )
            }
        }
    }

    private fun handleSingle(
        handler: ProcessorBinding<*>,
        event: StateEvent<*>,
        answering: CommandCalls,
        rejectedCalls: Map<String, Command<*>>,
    ): List<Command<*>> {
        val context = contextOf(
            handler.kind,
            handler.context ?: event.ref.type.context,
            handler.name,
            event,
            ids,
            named,
            answering,
            queries,
            handler.sends,
            codec = codec,
        )
        return runBlocking {
            attempt(handler, event) {
                try {
                    call(handler, event, context).map {
                        it.admitted(
                            event.ref.tenantId
                        ).also { admitted -> derivedBy[admitted.id] = context.executionId }
                    }
                } catch (rejected: CommandRejectedException) {
                    if (kind != FunctionKind.SAGA) throw rejected
                    // The compensations its @OnRejected handler derived, kept with that handler's execution
                    // (reject), as a node keeps them: their own rejection parks, a compensation not compensated.
                    callRejected(
                        handler,
                        rejected,
                        rejectedCalls[rejected.result.commandId],
                        context.executionId,
                    )
                }
            }
        }
    }

    /**
     * [commit] as a node hands it to [handler]: its state decoded from its JSON on the handler's first read
     * (`SubscriptionBindings.stateEventOf` / `SubscriptionBindings.publishedStateEventOf`), and its events decoded from
     * their JSON (#9863), so each handler reads a copy of its own, without what the JSON does not keep (`@JsonIgnore`,
     * a computed field, a number's own class in a map), its maps in the order a store gives them ([StoredForm]). A given
     * aggregate's model decodes a commit of [handler]'s own context, even for `StateEvent<*>`, as a node decodes the
     * log's records; otherwise the state is written to its JSON text and decoded into [handler]'s state type, or left
     * as the JSON tree for a foreign `StateEvent<*>` handler (#10046) (an own-context `StateEvent<*>` without a given
     * model still decodes as the state's class). A commit without a state keeps none, its events still copied. A state
     * or an event that cannot be written, or an event that cannot be read back, fails the specification ([survived]).
     */
    private fun ownCopy(handler: ProcessorBinding<*>, commit: StateEvent<*>): StateEvent<*> {
        val state = commit.state
        val foreign = handler.context != null && handler.context != commit.ref.type.context
        val model = if (foreign) {
            null
        } else {
            models().firstOrNull {
                it.type == commit.ref.type && (state == null || it.stateType.isInstance(state))
            }
        }
        val events = commit.events.map { ownCopy(model, it) }
        // Written now, read on the handler's first read: what the state is at this commit, not after a later one.
        val decode: () -> Any? = if (state == null) {
            { null }
        } else {
            val text = survived("state", state) { stored.of(codec.stateText(state)) }
            val stateType = handler.stateType
            when {
                model != null -> {
                    { codec.decodeState(model, text) }
                }
                stateType != null -> {
                    { codec.decodeTree(codec.mapper.readTree(text), stateType) }
                }
                foreign -> {
                    { codec.mapper.readTree(text) }
                }
                else -> {
                    { codec.decodeTree(codec.mapper.readTree(text), state.javaClass) }
                }
            }
        }
        val positions = events.indices.map(commit::positionOf).takeIf { list -> list.indices.any { list[it] != it } }
        return StateEvent.deferred(
            commit.ref,
            commit.version,
            commit.commandId,
            commit.requestId,
            commit.commandType,
            commit.commitTime,
            events,
            commit.scope,
            commit.causation,
            commit.headers,
            commit.operator,
            positions,
            decode,
        )
    }

    /** [event] decoded from its JSON as a node decodes it: by [model] when it declares the event, else as its class. */
    private fun ownCopy(model: AggregateModel<*>?, event: Any): Any {
        // An event the spec gives that its aggregate's model does not declare is decoded as its class.
        val declaring = model?.takeIf { runCatching { it.eventType(event.javaClass) }.isSuccess }
        return survived("event", event) {
            if (declaring != null) {
                codec.decode(declaring, stored.of(codec.encode(declaring, event)))
            } else {
                codec.decodeTree(codec.mapper.readTree(stored.of(codec.stateText(event))), event.javaClass)
            }
        }
    }

    /**
     * What [copy] makes of [value], the commit's [what]; a [value] that cannot be written to its JSON or read back
     * fails the specification, naming its class and the member, since a node hands a handler only what it decoded.
     */
    private fun <T> survived(what: String, value: Any, copy: () -> T): T = try {
        copy()
    } catch (failure: JacksonException) {
        val member = failure.path.joinToString("") { reference ->
            when {
                reference.propertyName != null -> ".${reference.propertyName}"
                reference.index >= 0 -> "[${reference.index}]"
                else -> ""
            }
        }.removePrefix(".").ifEmpty { "(the $what)" }
        throw AssertionError(
            "The $what ${value.javaClass.name} does not survive its JSON at $member: a node hands each processor " +
                "handler the $what decoded from its JSON, so this specification decodes it too." +
                failure.originalMessage?.let { " $it" }.orEmpty(),
            failure,
        )
    }

    /**
     * One attempt of [handler]'s [handling] of [event], as the runtime's subscription makes it: cancelled once it runs
     * longer than its `@Retry(timeout)` (a blocking call's thread interrupted), a failed attempt
     * ([HandlerTimeoutException]) the runtime retries, then parks. The time is real: a timeout on virtual time would
     * fire while a blocking handler's thread still runs.
     */
    private suspend fun attempt(
        handler: ProcessorBinding<*>,
        event: StateEvent<*>,
        handling: suspend () -> List<Command<*>>,
    ): List<Command<*>> {
        val timeout = handler.retry?.timeout?.takeUnless { it.isInfinite() } ?: return handling()
        return within(timeout, handling)
            ?: throw HandlerTimeoutException(handler.name, event.ref, event.version, timeout)
    }

    /** Calls [handler] with [event] and [context]: on a virtual thread when it is `@Blocking`, as a node does. */
    private suspend fun call(
        handler: ProcessorBinding<*>,
        event: StateEvent<*>,
        context: SubscriptionContext,
    ): List<Command<*>> = if (handler.blocking) {
        BlockingDispatcher.interruptible { handler.invoke(event, context) }
    } else {
        handler.invoke(event, context)
    }

    /**
     * [call], and the coroutines it launched on its context, within [timeout]; null once it ran out. A failure leaves
     * as [call], or one of them, threw it, as the runtime's attempt does ([awaitChildren], [failureOf]).
     */
    @Suppress("TooGenericExceptionCaught") // Rethrown as it is, whatever it is.
    private suspend fun <T> within(timeout: Duration, call: suspend () -> T): T? {
        var attempt: Job? = null
        var timedOut = false
        return try {
            withTimeoutOrNull(timeout) {
                val job = coroutineContext.job
                attempt = job
                try {
                    val result = call()
                    awaitChildren(job)
                    result
                } catch (failure: Throwable) {
                    // Read while the scope runs: once it ended, it names what it ended with, not what cancelled it.
                    timedOut = cancellationOf(job) is TimeoutCancellationException
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            val ended = attempt?.let { failureOf(it, failure) } ?: failure
            if (!Fatals.isFatal(ended)) {
                currentCoroutineContext().ensureActive()
                // Whatever a handler cancelled by its timeout, or a coroutine it launched, threw, wrapping the
                // cancellation say, the timeout wins.
                if (timedOut) return null
            }
            throw ended
        }
    }

    /**
     * As the runtime does: the rejection of the call [command] a saga's [handler] let through goes to the saga's
     * `@OnRejected` handler of the command, whose commands the aborted handling is left with; without one, or for a
     * rejection of no call of the handling, the aggregate parks at once ([CallRejectedHandlingException]).
     */
    private suspend fun callRejected(
        handler: ProcessorBinding<*>,
        rejected: CommandRejectedException,
        command: Command<*>?,
        execution: ExecutionId,
    ): List<Command<*>> {
        val type = command?.body?.javaClass ?: throw CallRejectedHandlingException(rejected)
        val onRejected = handler.rejectionHandlerOf(type) ?: throw CallRejectedHandlingException(rejected)
        val receipt = CommandReceipt.Rejected<Any>(
            commandId = command.id,
            commandType = named.nameOf(command.ref.type, type) ?: type.name,
            ref = command.ref,
            error = rejected.error,
            causation = checkNotNull(command.causation) { "A called command carries its causation." },
            executionId = execution,
            operator = command.operator,
            scope = command.scope,
            headers = RequestFacts.propagatedOf(command.headers),
            version = rejected.result.version,
        )
        return rejecting(onRejected, receipt).commands
    }

    fun reject(handler: RejectionBinding<*>, rejected: CommandReceipt.Rejected<*>): Result<Handled> =
        runCatchingAll { runBlocking { rejecting(handler, rejected) } }

    private suspend fun rejecting(handler: RejectionBinding<*>, rejected: CommandReceipt.Rejected<*>): Handled {
        val calls = ArrayList<Command<*>>()
        val acting = rejected.executionId.ref.tenantId
        val context = rejectionContextOf(handler, rejected, ids, named, queries, answering(calls, acting), codec)
        val derived = receipt(handler.blocking) { handler.invoke(rejected, context) }.map {
            it.admitted(acting).also { admitted -> derivedBy[admitted.id] = context.executionId }
        }
        return Handled(derived, calls)
    }

    fun commit(handler: CommittedBinding<*>, committed: CommandReceipt.Committed<*>): Result<Handled> =
        runCatchingAll {
            val calls = ArrayList<Command<*>>()
            val acting = committed.executionId.ref.tenantId
            val context =
                committedContextOf(handler, committed, ids, named, queries, answering(calls, acting), codec)
            val derived = runBlocking { receipt(handler.blocking) { handler.invoke(committed, context) } }.map {
                it.admitted(acting).also { admitted -> derivedBy[admitted.id] = context.executionId }
            }
            Handled(derived, calls)
        }

    /**
     * A receipt handler's commands, as the runtime takes them: on a virtual thread when it is [blocking], interrupted
     * when the attempt it runs in is cancelled; a call's rejection it lets through goes to no handler (a compensation
     * does not compensate itself) but parks the aggregate at once ([CallRejectedHandlingException]).
     */
    private suspend fun receipt(blocking: Boolean, handle: suspend () -> List<Command<*>>): List<Command<*>> = try {
        if (blocking) BlockingDispatcher.interruptible { handle() } else handle()
    } catch (rejected: CommandRejectedException) {
        throw CallRejectedHandlingException(rejected)
    }

    /** The calls of a receipt's handler: answered by [answer], each recorded into [calls]. */
    private fun answering(calls: MutableList<Command<*>>, acting: String): CommandCalls = CommandCalls { command ->
        val admitted = command.admitted(acting)
        calls += admitted
        answer(admitted)
    }

    /**
     * This command, a saga sent or called, as the service admits it: one that names no aggregate is refused where its
     * contract routes it by an id alone ([ClassPathCommandTypes.needsAggregateId]), as admission refuses it on the
     * node, so the specification fails where the service would, and does not pass on an aggregate the send never
     * reaches; one that names an aggregate id admission refuses ([AggregateIds.refused]) is refused as malformed; and
     * its tenant is resolved by [tenants] ([TenantPolicy.tenantOf]) for [acting], landing in its type's fixed tenant
     * or refused as [FrameworkCodes.COMMAND_MALFORMED] when it names another.
     */
    private fun Command<*>.admitted(acting: String): Command<*> {
        if (ref.isAssigned) {
            AggregateIds.refused(ref.id)?.let { refused ->
                error("The saga sends ${body.javaClass.name}, which the service refuses as malformed: $refused")
            }
        }
        check(ref.isAssigned || !commandTypes.needsAggregateId(body.javaClass)) {
            "The saga sends ${body.javaClass.name} naming no ${ref.type} to act on, which the service refuses: only " +
                "a command that creates its aggregate, one its body names the aggregate of (@AggregateId), or one " +
                "a transformer addresses (@Unaddressed) may leave its id out. Name the aggregate: " +
                "command.toCommandRequest(id)."
        }
        val tenantId = try {
            tenants.tenantOf(ref.type, ref.tenantId, acting)
        } catch (conflict: TenantConflictException) {
            error(
                "The saga sends ${body.javaClass.name}, which the service refuses as " +
                    "${FrameworkCodes.COMMAND_MALFORMED}: ${conflict.message}",
            )
        }
        return if (tenantId == ref.tenantId) this else copyWith(ref = ref.type.ref(tenantId, ref.id))
    }
}

internal inline fun <T> runCatchingAll(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (
    @Suppress("TooGenericExceptionCaught") // Whatever the handler throws, expectError checks it.
    failure: Exception,
) {
    Result.failure(failure)
}
