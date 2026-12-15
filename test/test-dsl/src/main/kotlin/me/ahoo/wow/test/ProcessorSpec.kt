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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ContextQueries
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionCodes
import me.ahoo.wow.kernel.SagaMemberBinding
import me.ahoo.wow.kernel.schedule.JobState
import me.ahoo.wow.spi.state.StateEventPayload
import kotlin.reflect.KClass

/**
 * The full type name of [command] as its receipts carry it, `<context>.<aggregate>.<name>`: the name is its class's
 * `@Name`, or its simple name.
 */
fun commandTypeOf(command: Command<*>): String {
    val type = command.body.javaClass
    return "${command.ref.type}.${type.getAnnotation(Name::class.java)?.value ?: type.simpleName}"
}

/**
 * The rejection of [command] with [code] and [message], as the runtime hands it to the `@OnRejected` handler of the
 * saga whose execution [executionId] derived the command: for [ProcessorSpec.whenRejected]. It carries the command's
 * scope, and no version, as a node's receipt does when it knows none; a test that hands one with the version its target
 * rejected at builds it with `CommandReceipt.Rejected(…, version = …)`.
 */
fun rejectedReceipt(
    command: Command<*>,
    executionId: ExecutionId,
    code: String,
    message: String = code,
    commandType: String = commandTypeOf(command),
): CommandReceipt.Rejected<Any> = CommandReceipt.Rejected(
    commandId = command.id,
    commandType = commandType,
    ref = command.ref,
    error = ErrorInfo(code, message),
    causation = command.causation ?: Causation(command.id, command.id),
    executionId = executionId,
    operator = command.operator,
    // As a node's receipt (DerivedCommands.Rejected.toReceipt): the scope its compensations are derived in.
    scope = command.scope,
    headers = RequestFacts.propagatedOf(command.headers),
)

/**
 * The success receipt of [command], committed on the aggregate [aggregateId] at [version] ([duplicate] when its
 * target had already committed the request), as the runtime hands it to the `@OnCommitted` handler of the saga whose
 * execution [executionId] derived the command: for [ProcessorSpec.whenCommitted].
 */
fun committedReceipt(
    command: Command<*>,
    executionId: ExecutionId,
    version: Int = 1,
    aggregateId: String = command.ref.id,
    duplicate: Boolean = false,
    commandType: String = commandTypeOf(command),
): CommandReceipt.Committed<Any> {
    val ref = command.ref.copy(id = aggregateId)
    val causation = command.causation ?: Causation(command.id, command.id)
    val type = command.ref.type
    val result = CommandResult(
        commandId = command.id,
        requestId = command.requestId,
        correlationId = causation.correlationId,
        ref = ref,
        hop = Hop.committed(type.context),
        function = FunctionInfo(FunctionKind.COMMAND, type.context, type.name, commandType.substringAfterLast('.')),
        status = CommandResult.Status.SUCCEEDED,
        version = version,
        duplicate = duplicate,
        signalTime = 0L,
    )
    return CommandReceipt.Committed(
        commandId = command.id,
        commandType = commandType,
        ref = ref,
        version = version,
        result = result,
        causation = causation,
        executionId = executionId,
        operator = command.operator,
        scope = command.scope,
        headers = RequestFacts.propagatedOf(command.headers),
    )
}

/**
 * Calls the [handlers] of one processor of [kind] as the runtime would, one commit or receipt at a time.
 *
 * Scenarios that share a prefix [fork] from it, at the current point or after a handling from inside its checks
 * ([ProcessorExpectations.fork]): the fork starts on a copy of what the specification holds, the
 * executions that derived each command, so a rejection or receipt in it goes back to the right handler, and how
 * calls are answered. A processor keeps no state between handlings, so that is all a fork copies: the fakes a
 * projection or reactor writes to are the test's own, shared by the forks.
 */
@WowTestDsl
class ProcessorSpec internal constructor(
    val handlers: List<ProcessorBinding<*>>,
    /** The kind of the processor's handlers: a saga's, a projection's or a reactor's. */
    internal val kind: FunctionKind,
    /** The specification a fork copies ([fork]); null for a new specification. */
    origin: ProcessorSpec? = null,
    /** Where the steps report when the specification is a tree of tests ([sagaSpecTests]); null otherwise. */
    private val tree: TestTree? = null,
    /** Aggregate types fixed to a tenant for this specification (`wow.aggregates.[<context>.<aggregate>].tenant`). */
    fixedTenants: Map<AggregateType, String> = emptyMap(),
) {
    /**
     * A specification of [handlers], of the [kind] given, without a fork origin or a test tree; a test builds one
     * with `sagaSpec` or the other processor DSLs.
     */
    internal constructor(
        handlers: List<ProcessorBinding<*>>,
        kind: FunctionKind,
        fixedTenants: Map<AggregateType, String> = emptyMap(),
    ) : this(handlers, kind, null, null, fixedTenants)

    /**
     * Assigns a command whose ref a handler leaves out its aggregate type, as the service would:
     * from the Manifest fragments and the peer contracts on the test's class path.
     */
    private val commandTypes: ClassPathCommandTypes = origin?.commandTypes ?: ClassPathCommandTypes.of()

    /** Calls the handlers as the runtime does, with what they derived and how their calls and reads are answered. */
    private val handling: ProcessorHandling =
        ProcessorHandling(kind, commandTypes, origin?.handling, fixedTenants) { aggregates.map { it.model } }

    /** The aggregates [givenAggregate] gave, which [whenEvent] of events commits on: a fork advances copies of its own. */
    private val aggregates: MutableList<GivenAggregate<*>> =
        origin?.aggregates?.mapTo(ArrayList()) { it.copy() } ?: ArrayList()

    private var forkName: String? = null
    private var forks = 0

    /**
     * Answers each synchronous call a saga's handler makes with what [answer] returns for its command,
     * as the target's command gateway would: [committedResult] (the default, at version 1), [rejectedResult], which
     * the handler gets as a [me.ahoo.wow.api.client.CommandRejectedException], or [failedResult], a
     * [me.ahoo.wow.api.problem.WowProblemException]; [answer] may also throw one, as a target that is down does.
     */
    fun answerCalls(answer: (Command<*>) -> CommandResult) {
        handling.answerWith(answer)
    }

    /**
     * Fixes the tenant of [type] to [tenantId] for this saga specification (`wow.aggregates.[<context>.<aggregate>].tenant`),
     * as the runtime admits a saga's derived commands and calls: a command to [type] that names no other tenant than
     * the execution's lands in [tenantId], while one naming another tenant fails the specification as
     * [FrameworkCodes.COMMAND_MALFORMED].
     */
    fun fixedTenant(type: AggregateType, tenantId: String) {
        require(kind == FunctionKind.SAGA) { "Only a saga specification applies fixed tenants to derived commands." }
        handling.fixTenant(type, tenantId)
    }

    /**
     * Serves the handlers' reads (`context.queries`) from [queries], the read side of the test, as a node serves them
     * ([ContextQueries.of]): a node's API (an engine over states the test gives) pins the tenant of the commit a handler
     * handles as trusted code, reading the whole tenant; a fake (a stub, a mock) serves the reads [QueryApi.of] a
     * caller of that tenant, the trusted ones [NodeQueryApi.trusted]. Without it, a handler that reads fails.
     */
    fun givenQueries(queries: NodeQueryApi) {
        handling.serve(ContextQueries.of(queries))
    }

    init {
        require(handlers.isNotEmpty()) { "A processor specification needs the processor's handlers." }
        require(handlers.map { it.processor }.distinct().size == 1) {
            "The handlers are of several processors (${handlers.map { it.processor }.distinct()}): " +
                "give the specification one processor's, from its generated <processor>Handlers function."
        }
        handlers.forEach { require(it.kind == kind) { "$it is not a $kind handler." } }
    }

    /** The processor's name. */
    val processor: String = handlers.first().processor

    /**
     * Runs [block] on a copy of the specification as it is now, so that several scenarios share a prefix:
     * what [block] does stays in the fork, and the specification goes on from where it was. A failure in the
     * fork names it ([name]); in a tree of tests ([sagaSpecTests]) the fork is a container named by it. Nothing before
     * the fork runs again.
     */
    fun fork(name: String = "", block: ProcessorSpec.() -> Unit) {
        val label = name.ifBlank { "fork ${++forks}" }
        val path = forkName?.let { "$it > $label" } ?: label
        val fork: (TestTree?) -> ProcessorSpec = { branch ->
            ProcessorSpec(handlers, kind, this, branch).also {
                it.forkName = path
            }
        }
        runFork(tree, label, path, fork, block)
    }

    /**
     * The aggregate [id] of [model], in [tenantId] (its fixed tenant when configured, else [DEFAULT_TENANT]), at the
     * state and version its [history] leaves it in, one commit per event, in [scope]: the aggregate whose next commit
     * [whenEvent] of events hands over. The model replays the history, so the state is the one the aggregate's own
     * sourcing builds; a peer's view state the processor reads without its model is built by hand with [stateEvent].
     */
    fun <S : Any> givenAggregate(
        model: AggregateModel<S>,
        id: String,
        vararg history: Any,
        tenantId: String = handling.fixedTenantOf(model.type) ?: DEFAULT_TENANT,
        scope: Scope = Scope.NONE,
    ): GivenAggregate<S> = givenAggregate(model, model.type.ref(tenantId, id), *history, scope = scope)

    /** The aggregate [ref] of [model] at the state and version its [history] leaves it in, as [givenAggregate] does. */
    fun <S : Any> givenAggregate(
        model: AggregateModel<S>,
        ref: AggregateRef,
        vararg history: Any,
        scope: Scope = Scope.NONE,
    ): GivenAggregate<S> {
        handling.fixedTenantOf(model.type)?.let { fixed ->
            require(ref.tenantId == fixed) {
                "The type ${ref.type} is fixed to tenant $fixed: its aggregate ${ref.id} is in it, not in ${ref.tenantId}."
            }
        }
        return GivenAggregate(model, ref, history.toList(), scope).also { aggregates += it }
    }

    /**
     * Hands the commit of [events] on [on] after its history, the next version in the state they evolve it to, to
     * each handler that reads it, as [whenEvent] of a [StateEvent] does. [on] is the aggregate [givenAggregate] gave,
     * by default the only one; [by] is the class of the command that committed the events, which names the commit's
     * command type as the model does (`eshop-ordering.order.SubmitOrder`), [headers] its request facts and [operator]
     * its operator, as an aggregate's [AggregateSpec.whenCommand] names them.
     */
    fun whenEvent(
        vararg events: Any,
        on: GivenAggregate<*>? = null,
        by: KClass<*>? = null,
        headers: Map<String, String> = emptyMap(),
        operator: Operator? = null,
        handler: String? = null,
        expect: ProcessorExpectations.() -> Unit = {},
    ) {
        val commit = given(on).commit(events.toList(), by, headers, operator)
        deliver("whenEvent(${commit.describe()})", commit, handler, expect)
    }

    /**
     * Hands the latest commit of [on] (by default the only aggregate given) that [whenEvent] handed over to its
     * handlers again, as a subscription does that hands each commit at least once: after a retry or a rebalance, say.
     * A handler that is idempotent does the same again, or nothing.
     */
    fun whenRedelivered(
        on: GivenAggregate<*>? = null,
        handler: String? = null,
        expect: ProcessorExpectations.() -> Unit = {},
    ) {
        val commit = given(on).handed(null)
        deliver("whenRedelivered(${commit.describe()} @${commit.version})", commit, handler, expect)
    }

    /**
     * Hands the commit of [on] (by default the only aggregate given) at [version], one [whenEvent] handed over before
     * later ones, to its handlers again, out of order: an older commit arriving after newer ones, as another
     * partition's lag or a replay delivers it. A handler that keeps the newest version leaves what the later commits
     * wrote.
     */
    fun whenDeliveredLate(
        version: Int,
        on: GivenAggregate<*>? = null,
        handler: String? = null,
        expect: ProcessorExpectations.() -> Unit = {},
    ) {
        val aggregate = given(on)
        require(version < aggregate.version) {
            "${aggregate.ref} is at version ${aggregate.version}: a commit delivered late is an older one."
        }
        val commit = aggregate.handed(version)
        deliver("whenDeliveredLate(${commit.describe()} @$version)", commit, handler, expect)
    }

    /** This specification's own copy of the aggregate [on] names, or the only one given when [on] is null. */
    private fun given(on: GivenAggregate<*>?): GivenAggregate<*> {
        if (on != null) {
            return aggregates.firstOrNull { it.ref == on.ref } ?: throw IllegalArgumentException(
                "${on.ref} is not an aggregate this specification gave: givenAggregate gives it.",
            )
        }
        return aggregates.singleOrNull() ?: throw IllegalArgumentException(
            if (aggregates.isEmpty()) {
                "No aggregate is given: givenAggregate gives the aggregate whose commit whenEvent hands over."
            } else {
                "Several aggregates are given (${aggregates.map { it.ref }}): name the one committing with `on`."
            },
        )
    }

    /**
     * Hands [event] to each handler that reads it, as its subscription would: those that name its aggregate type in
     * `aggregates`, or that name none and take its state type (or `StateEvent<*>`), but a handler of one event type
     * skips a commit without an event of it ([ProcessorBinding.skips]), as the runtime's does. A commit each of them
     * skips is handled by none ([ProcessorExpectations.expectHandledBy] of no handler); one no handler reads fails, as a
     * mistake of the test. [handler] names the only one to call instead, by its function name (`onOrderCreated`),
     * its subscription name (`OrderSaga.onOrderCreated`), or a member's name of a shared subscription to call that
     * member alone. [expect] checks what they did. An exception a handler throws
     * fails the specification, unless [expect] checks it ([ProcessorExpectations.expectError],
     * [ProcessorExpectations.expectRetried], [ProcessorExpectations.expectParked]).
     */
    fun whenEvent(
        event: StateEvent<*>,
        handler: String? = null,
        expect: ProcessorExpectations.() -> Unit = {},
    ) = deliver("whenEvent(${event.describe()})", event, handler, expect)

    /**
     * Hands each separate subscription of the saga [commits] in version order, interleaves the subscriptions in every
     * order the runtime allows, and checks the command sequences each target aggregate can receive in [expect].
     *
     * Each [ProcessorBinding] of [handlers] is one independent subscription: a shared ordered subscription
     * (`@OnEvent(subscription = "…")`) keeps its members in commit order within one subscription, whereas separate
     * subscriptions have no order between them. Only the saga's own derived commands and synchronous calls are judged;
     * no target aggregate is run.
     */
    fun whenCommitsInterleaved(
        vararg commits: StateEvent<*>,
        expect: InterleavingExpectations.() -> Unit = {},
    ) = whenCommitsInterleaved(commits.toList(), expect)

    /** Hands each separate subscription [commits] in version order and checks their allowed interleavings in [expect]. */
    fun whenCommitsInterleaved(
        commits: List<StateEvent<*>>,
        expect: InterleavingExpectations.() -> Unit = {},
    ) = step(tree, "whenCommitsInterleaved(${commits.joinToString { it.describe() }})") {
        require(kind == FunctionKind.SAGA) {
            "Only a saga derives commands whose order across subscriptions can interleave."
        }
        require(commits.isNotEmpty()) { "Interleaving requires at least one commit." }
        val lastVersion = HashMap<AggregateRef, Int>()
        commits.forEach { commit ->
            val previous = lastVersion.put(commit.ref, commit.version)
            if (previous != null) {
                require(commit.version > previous) {
                    "Commits of ${commit.ref} must be in strictly increasing version order: " +
                        "saw version ${commit.version} after $previous."
                }
            }
        }
        val isolated = ProcessorHandling(kind, commandTypes, handling) { aggregates.map { it.model } }
        val inOrder = LinkedHashMap<AggregateRef, MutableList<Command<*>>>()
        val streams = LinkedHashMap<Pair<Int, AggregateRef>, MutableMap<AggregateRef, MutableList<Command<*>>>>()
        commits.forEach { commit ->
            val subscribers = handlers.withIndex().filter { subscribes(it.value, commit) }.ifEmpty {
                throw AssertionError(
                    "No handler of $processor reads ${commit.ref.type} with the state ${commit.state?.javaClass?.name}: " +
                        "the handlers are ${handlers.map { it.function }}.",
                )
            }
            subscribers.filterNot { it.value.skips(commit.events) }.forEach { (index, handler) ->
                val handled = isolated.handle(listOf(handler), commit).getOrThrow()
                val emitted = handled.calls + handled.commands
                val perTarget = streams.getOrPut(index to commit.ref) { LinkedHashMap() }
                emitted.forEach { command ->
                    inOrder.getOrPut(command.ref) { ArrayList() } += command
                    perTarget.getOrPut(command.ref) { ArrayList() } += command
                }
            }
        }
        val streamsByTarget = LinkedHashMap<AggregateRef, MutableList<List<Command<*>>>>()
        streams.values.forEach { perTarget ->
            perTarget.forEach { (target, commands) ->
                streamsByTarget.getOrPut(target) { ArrayList() } += commands
            }
        }
        val perTarget = Interleaver.compute(inOrder, streamsByTarget)
        InterleavingExpectations(inOrder, perTarget).expect()
    }

    /** Hands [event] to its handlers, or to [handler], as [whenEvent] does: the step [name]. */
    private fun deliver(
        name: String,
        event: StateEvent<*>,
        handler: String?,
        expect: ProcessorExpectations.() -> Unit,
    ) = step(tree, name) {
        val selected = if (handler == null) {
            // A stream no handler subscribes to is a mistake of the test; one each subscriber skips, a handling of none.
            handlers.filter { subscribes(it, event) }.ifEmpty {
                throw AssertionError(
                    "No handler of $processor reads ${event.ref.type} with the state ${event.state?.javaClass?.name}: " +
                        "the handlers are ${handlers.map { it.function }}.",
                )
            }.filterNot { it.skips(event.events) }.map { it to it.name }
        } else {
            listOf(select(handler))
        }
        val called = selected.map { it.first }
        val names = selected.map { it.second }
        val call = { handling.handle(called, event) }
        val result = call()
        verify(ProcessorExpectations(names, result, call, this, handling.failingRetry), expect)
    }

    /**
     * Hands the rejection of [command] with [code] and [message] to the saga's `@OnRejected` handler of it, as the
     * runtime does for a command a handler derived and its target refused. [command] is one
     * this specification derived ([ProcessorExpectations.commands]), so the rejection goes back to the execution that
     * derived it; [commandType] is its full type name ([commandTypeOf] by default). [expect] checks the compensating
     * commands. When the saga has no handler of that rejection, or [command] is one a receipt handler derived (a
     * compensation, which does not compensate itself), the runtime parks the aggregate at once, so [expect] checks
     * [ProcessorExpectations.expectParked].
     *
     * [code] is a code the target may answer: one its context's contract declares, the generated
     * `<Context>Contract.<Aggregate>.Errors` constant, or its local name, which the target's type qualifies; or a
     * framework code ([me.ahoo.wow.api.result.FrameworkCodes]). Another code fails, listing the target's; when the
     * target's contract is not on the test's class path, the code is not checked and a warning says so.
     */
    fun whenRejected(
        command: Command<*>,
        code: String,
        message: String = code,
        commandType: String = commandTypeOf(command),
        expect: ProcessorExpectations.() -> Unit = {},
    ) = step(tree, "whenRejected(${command.body.javaClass.simpleName}, $code)") {
        val execution = handling.executionOf(command.id) ?: throw IllegalArgumentException(
            "${command.id} is not a command this specification derived: hand over rejectedReceipt(command, " +
                "executionId, code) instead, with the execution that derived it.",
        )
        val qualified = checkedCode(code, command.ref.type)
        val rejected = rejectedReceipt(command, execution, qualified, message, commandType)
        reject(rejected, command.body.javaClass.kotlin, expect)
    }

    /** [code], qualified with [target] when it is a local name, once [target] or the framework may answer it. */
    private fun checkedCode(code: String, target: AggregateType): String {
        val qualified = RejectionCodes.qualify(code, target)
        if (qualified in FrameworkCodes.ALL) return qualified
        val declared = commandTypes.errorsOf(target)
        if (declared == null) {
            logger.warn { "No contract of ${target.context} is on the class path: the code $qualified is not checked." }
            return qualified
        }
        require(qualified in declared) {
            "${target.context} declares no rejection code $qualified: its codes are ${declared.sorted()}, beside the " +
                "framework's (FrameworkCodes)."
        }
        return qualified
    }

    /**
     * Hands [rejected], the rejection of a command of [command] that the saga's handler named by its
     * [CommandReceipt.Rejected.executionId] derived, to the saga's `@OnRejected` handler of it, as the runtime does: build it
     * with [rejectedReceipt]. [expect] checks the compensating commands, or, when the saga has no handler of that
     * rejection, the park ([ProcessorExpectations.expectParked]).
     */
    fun whenRejected(
        rejected: CommandReceipt.Rejected<*>,
        command: KClass<*>,
        expect: ProcessorExpectations.() -> Unit = {},
    ) = step(tree, "whenRejected(${command.simpleName}, ${rejected.error.code})") { reject(rejected, command, expect) }

    private fun reject(rejected: CommandReceipt.Rejected<*>, command: KClass<*>, expect: ProcessorExpectations.() -> Unit) {
        require(kind == FunctionKind.SAGA) { "Only a saga takes the rejections of the commands it derived." }
        val subscription = rejected.executionId.subscription
        val saga = handlers.firstOrNull { it.matchesSubscription(subscription) }
        if (saga == null) {
            // A command a receipt handler derived: as the runtime does, its rejection goes to no handler (a compensation
            // does not compensate itself), and parks the aggregate at once.
            val receipting = handlers.firstOrNull { handler ->
                (handler.rejections.map { it.name } + handler.commits.map { it.name }).contains(subscription)
            } ?: throw IllegalArgumentException(
                "$subscription, which derived ${rejected.commandId}, is not a handler of $processor.",
            )
            parked(rejected, receipting, expect)
            return
        }
        // As the runtime does: a rejection no @OnRejected handler takes parks the aggregate at once.
        val onRejected = saga.rejectionHandlerOf(command.java) ?: return parked(rejected, saga, expect)
        val call = { handling.reject(onRejected, rejected) }
        verify(ProcessorExpectations(listOf(onRejected.name), call(), call, this, retryOf(saga, rejected)), expect)
    }

    /** The handling [rejected] parks: no handler takes it, so the aggregate parks at once, as [saga]'s. */
    private fun parked(
        rejected: CommandReceipt.Rejected<*>,
        saga: ProcessorBinding<*>,
        expect: ProcessorExpectations.() -> Unit
    ) {
        val parked = Result.failure<Handled>(
            HandlingRejectedException(
                rejected.error,
                "The derived command ${rejected.commandId} on ${rejected.ref} was rejected: " +
                    "${rejected.error.code} ${rejected.error.message}",
            ),
        )
        verify(ProcessorExpectations(emptyList(), parked, { parked }, this, saga.retry), expect)
    }

    /**
     * Hands the success receipt of [command] to the saga's `@OnCommitted` handler of it, as the runtime does once a
     * command a handler derived is committed, in the saga's context or another. [command] is one this
     * specification derived ([ProcessorExpectations.commands]), so the receipt goes back to the execution that derived
     * it. It was committed on the aggregate [aggregateId] (the target's, for a creation that named none)
     * at [version], [duplicate] when the target had already committed its request; [commandType] is its full
     * type name ([commandTypeOf] by default). [expect] checks the commands the handler derives; it fails when the saga
     * has no handler of that receipt.
     */
    fun whenCommitted(
        command: Command<*>,
        version: Int = 1,
        aggregateId: String = command.ref.id,
        duplicate: Boolean = false,
        commandType: String = commandTypeOf(command),
        expect: ProcessorExpectations.() -> Unit = {},
    ) = step(tree, "whenCommitted(${command.body.javaClass.simpleName})") {
        val execution = handling.executionOf(command.id) ?: throw IllegalArgumentException(
            "${command.id} is not a command this specification derived: hand over committedReceipt(command, " +
                "executionId) instead, with the execution that derived it.",
        )
        val committed = committedReceipt(command, execution, version, aggregateId, duplicate, commandType)
        commit(committed, command.body.javaClass.kotlin, expect)
    }

    /**
     * Hands [committed], the success receipt of a command of [command] that the saga's handler named by its
     * [CommandReceipt.Committed.executionId] derived, to the saga's `@OnCommitted` handler of it, as the runtime does: build
     * it with [committedReceipt]. [expect] checks the commands the handler derives; it fails when the saga has no
     * handler of that receipt.
     */
    fun whenCommitted(
        committed: CommandReceipt.Committed<*>,
        command: KClass<*>,
        expect: ProcessorExpectations.() -> Unit = {},
    ) = step(tree, "whenCommitted(${command.simpleName})") { commit(committed, command, expect) }

    private fun commit(committed: CommandReceipt.Committed<*>, command: KClass<*>, expect: ProcessorExpectations.() -> Unit) {
        require(kind == FunctionKind.SAGA) { "Only a saga takes the receipts of the commands it derived." }
        val subscription = committed.executionId.subscription
        val saga = handlers.firstOrNull { it.matchesSubscription(subscription) } ?: throw IllegalArgumentException(
            "$subscription, which derived ${committed.commandId}, is not a handler of $processor.",
        )
        val onCommitted = saga.committedHandlerOf(command.java) ?: throw AssertionError(
            "$processor has no @OnCommitted handler of the receipts of ${command.qualifiedName}.",
        )
        val call = { handling.commit(onCommitted, committed) }
        verify(ProcessorExpectations(listOf(onCommitted.name), call(), call, this, retryOf(saga, committed)), expect)
    }

    /**
     * The retry budget of the handling of [receipt] by [saga]'s receipt handler, as the runtime gives it: the saga's
     * `@Retry` for a receipt of its own context's command, which its own subscription handles; none for one of another
     * context's, which that context's receipts subscription (`wow.receipts.<context>`) handles with no handler retry.
     */
    private fun retryOf(saga: ProcessorBinding<*>, receipt: CommandReceipt<*>): HandlerRetry? =
        saga.retry.takeIf { receipt.ref.type.context == receipt.executionId.context }

    /**
     * Hands each of [events] to the handlers that read it, in order, as [whenEvent] does, and checks what they did
     * together in [expect]: the commands of every handling, in order. [ScheduleSpec] hands the ticks of a time step so.
     */
    internal fun whenEvents(events: List<StateEvent<*>>, expect: ProcessorExpectations.() -> Unit) {
        val called = events.map { event -> event to handlers.filter { reads(it, event) } }
        val call = {
            runCatchingAll {
                val handled = called.map { (event, readers) -> handling.handle(readers, event).getOrThrow() }
                Handled(handled.flatMap { it.commands }, handled.flatMap { it.calls })
            }
        }
        val names = called.flatMap { (_, readers) -> readers.map { it.name } }.distinct()
        // The budget of the job's handler that threw, its @Retry, as the runtime retries it.
        verify(ProcessorExpectations(names, call(), call, this, handling.failingRetry), expect)
    }

    private fun verify(expectations: ProcessorExpectations, expect: ProcessorExpectations.() -> Unit) {
        expectations.expect()
        expectations.verify()
    }

    private fun select(handler: String): Pair<ProcessorBinding<*>, String> {
        handlers.firstOrNull { it.function == handler || it.name == handler }?.let { return it to it.name }
        handlers.forEach { shared ->
            findMember(shared, handler)?.let { return it }
        }
        val available = handlers.flatMap { binding ->
            if (binding.isShared) {
                listOf(binding.function) + binding.members.map { it.function }
            } else {
                listOf(binding.function)
            }
        }
        throw IllegalArgumentException(
            "$processor has no handler $handler: its handlers are $available.",
        )
    }

    private fun <S> findMember(shared: ProcessorBinding<S>, handler: String): Pair<ProcessorBinding<*>, String>? {
        val member = shared.members.firstOrNull { it.function == handler || it.name == handler } ?: return null
        return soloMemberBinding(shared, member) to member.name
    }

    /** Wraps [member] of [shared] so only [member] runs, keeping its exact execution id, event indices and receipts. */
    private fun <S> soloMemberBinding(
        shared: ProcessorBinding<S>,
        member: SagaMemberBinding<S, *>,
    ): ProcessorBinding<S> {
        val unused = SagaMemberBinding.of<S, UnusedMemberEvent>(
            processor = shared.processor,
            function = UNUSED_MEMBER_NAME,
            eventType = UnusedMemberEvent::class.java,
        ) { _, _ -> emptyList() }
        return ProcessorBinding.sharedSaga(
            processor = shared.processor,
            subscription = shared.function,
            stateType = shared.stateType,
            members = listOf(member, unused),
            startFrom = shared.startFrom,
            rejections = shared.rejections,
            aggregates = shared.aggregates,
            nullableState = shared.nullableState,
            retry = shared.retry,
            commits = shared.commits,
            context = shared.context,
        )
    }

    private object UnusedMemberEvent

    private fun ProcessorBinding<*>.matchesSubscription(subscription: String): Boolean =
        name == subscription || members.any { it.name == subscription }

    /** The commands of one handling, the schedules it set or cancelled among them, and the commands it [calls]. */
    internal data class Handled(val commands: List<Command<*>>, val calls: List<Command<*>> = emptyList())

    private companion object {
        const val UNUSED_MEMBER_NAME = "\$unused-member\$"
        val logger = KotlinLogging.logger {}

        /** The events of [this], by name, for a step's test. */
        fun StateEvent<*>.describe(): String =
            events.joinToString { (it as? StateEventPayload)?.name ?: it.javaClass.simpleName }

        /**
         * Whether [handler]'s subscription hands it [event], as the runtime's does: one it [subscribes] to, and not a
         * stream without an event of the handler's type ([ProcessorBinding.skips]).
         */
        fun reads(handler: ProcessorBinding<*>, event: StateEvent<*>): Boolean =
            subscribes(handler, event) && !handler.skips(event.events)

        /** Whether [handler] subscribes to [event]'s stream: its aggregate or its state; a job's handler its job's ticks. */
        fun subscribes(handler: ProcessorBinding<*>, event: StateEvent<*>): Boolean {
            val job = handler.job
            if (job != null) {
                return (event.state as? JobState)?.job == job.name
            }
            if (handler.aggregates.isNotEmpty()) {
                return event.ref.type.toString() in handler.aggregates
            }
            val type = handler.stateType ?: return true
            val state = event.state ?: return handler.nullableState
            return type.isInstance(state)
        }
    }
}
