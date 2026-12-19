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

package me.ahoo.wow.runtime.wait

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.traceContext
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Runs commands and waits for their chains.
 *
 * On the node a command arrives at, [execute] and [stream] check its wait plan, register the wait in [registry],
 * execute the command with a wait context naming this node, and answer once the chain is complete, has failed, or the
 * timeout runs out:
 *
 * - ACCEPTED and COMMITTED are reached here, from the kernel's outcome; a HANDLED hop by a signal from the
 *   subscription it names, which finds the wait context on the log entry.
 * - The results the decide function put come with the command's commit, at COMMITTED, from this node's
 *   execution or the owner's forward reply; each later hop's result of that command carries them, whichever node's
 *   subscription signalled it, so the default wait ends with them at the snapshot (see [WaitState]). A later hop
 *   whose signal comes before its command's commit waits for that commit, for [HOLD_GRACE_MILLIS] at most: one whose
 *   commit does not reach the wait by then is answered as reached, as it would have been at once.
 * - A rejection or failure ends the wait at once. A command that changed nothing reaches its later hops at once:
 *   there is no entry for a subscription to handle.
 * - A duplicate request cannot be signalled again: its later hops happened, or will, under the first
 *   request's wait. A HANDLED hop of this context that ends the chain is checked from the subscription's checkpoint
 *   and the failure ledger ([SubscriptionDirectory.hasHandled]); otherwise the wait stops at COMMITTED, `duplicate`.
 * - On timeout the answer is FAILED with [ResultCodes.WAIT_TIMEOUT] at the last hop reached. The deadline covers the
 *   whole wait, the command's execution included: the command is routed and executed in a supervised
 *   scope this coordinator owns, so a wait that times out before the command's outcome is known answers at ACCEPTED
 *   while the execution goes on, not cancelled half-way through a commit. Its outcome is then only logged; a retry
 *   with the same request id finds it, as the kernel deduplicates by request id. A command withdrawn because the
 *   deadline passed while it waited in its lane, before it was forwarded or before its execution was handed off ends
 *   the wait the same way, whichever noticed the deadline first.
 * - The deadline is the wait's, not its caller's: the runtime's own deadline thread ([deadlines]) ends the wait when
 *   it passes, whatever the caller's coroutine context. A caller's own timers, such as a WebFlux handler's, run in
 *   `Dispatchers.Unconfined` on kotlinx's one `DefaultExecutor` thread, which also runs inline whatever such a
 *   timer resumes, so one held-up continuation there would hold every such deadline up. The wait itself runs in
 *   this coordinator's execution context, so neither the signals nor the deadline run its caller's code.
 * - A plan the runtime cannot follow is rejected before the command runs ([ResultCodes.WAIT_INVALID]), including an
 *   explicit snapshot hop for an aggregate without a snapshot subscription; only the default plan
 *   ([me.ahoo.wow.api.result.WaitPlan.DEFAULT]) waits for COMMITTED there instead.
 *
 * [forward] runs a command derived on the way, such as by a saga, with the wait context it inherited: it sends the
 * command's own results to the waiting node through [signals] instead of answering them.
 *
 * Which subscriptions a chain may name, and their kinds, come from [directory], until the Manifest gives them.
 *
 * Where the command runs is [router]'s choice: here, through [executeHere], or on its partition's
 * owner, which executes it with the same wait context and replies with its [Settlement]; either way the wait goes
 * on here, and the later hops are signalled here.
 *
 * The commands of the types [topicRouter] routes take the topic router instead: the
 * command is written to its context's command topic, with the wait context, and the wait reaches ACCEPTED once the
 * broker acknowledged it, durable from then on; the owner of its log partition executes it from the topic
 * ([me.ahoo.wow.runtime.command.CommandIntake]) and signals its COMMITTED result and the later hops here, as for a
 * saga's command. A broker that does not acknowledge it before the deadline ends the wait at ACCEPTED, FAILED, even
 * while the producer cannot hand it over at all ([RelayedSends]). Only the commands admitted here take it: [forward]
 * routes a saga's, an intake's and a timer's command as before, since the intake that reads the topic forwards what it
 * reads.
 *
 * The executions, and the sends to a command topic, outlive their waits, so a node that stops [join]s them before it
 * closes its executor, then [close]s the coordinator.
 */
@InternalWowApi
class WaitCoordinator(
    private val executor: Executor,
    private val registry: WaitRegistry,
    private val directory: SubscriptionDirectory,
    private val signals: SignalSender,
    origin: Origin,
    /** The tuning of the waits started here. */
    val options: WaitOptions = WaitOptions(),
    internal val clock: Clock = Clock.systemUTC(),
    private val waitIds: () -> String = GlobalIdGenerator.UUID_V7::next,
    private val router: CommandRouter = CommandRouter.LOCAL,
    private val executionContext: CoroutineContext = Dispatchers.Default,
    /** The topic router of the context's types configured for it; none by default. */
    private val topicRouter: TopicRouter? = null,
    /** Sees the commands refused before the kernel and the waits that time out. */
    private val observer: Observer = Observer.NONE,
    /** Ends the waits at their deadlines: the runtime's deadline threads, unless a test holds them. */
    private val deadlines: WaitDeadlines = WaitDeadlines.SHARDED,
) {
    /** Where the commands of [stream] execute, apart from their waits. */
    private val executions = CoroutineScope(SupervisorJob() + executionContext)

    /** This node, as wait contexts name it: its service and node id, never its internal address (#7856). */
    val origin: Origin = origin

    /** What this node answers for a command it runs itself. */
    private val local = LocalExecution(executor, directory, observer, clock) { origin }

    /** The sends of the commands a command topic takes, within their waits' deadlines. */
    private val relayed = RelayedSends(clock, executions, registry, options.maxRegistered, observer)

    /** The commands that inherit a wait instead of starting one, run in [executions]. */
    private val inherited =
        InheritedWaits(router, local, signals, directory, deadlines, options, clock, observer, executions)

    /**
     * The commands executing, or sent to a command topic, in this coordinator's scope, their waits ended or not; of the
     * sends, those whose waits ended are also counted for the node, and bounded ([WaitRegistry.sendsLeft]).
     */
    val executing: Int get() = executions.coroutineContext.job.children.count()

    /**
     * Waits until no command executes in this coordinator's scope: those whose waits ended before their outcome was
     * known settle normally, their outcome logged, and a send its wait left ends when the broker answers or the
     * producer gives up, its failure logged. The caller bounds it; it does not stop new executions.
     */
    suspend fun join() {
        while (true) {
            val running = executions.coroutineContext.job.children.toList()
            if (running.isEmpty()) {
                return
            }
            running.joinAll()
        }
    }

    /** Cancels what still executes in this coordinator's scope; a stopping node calls it after [join]. */
    fun close() {
        executions.cancel()
    }

    /**
     * Executes [command] on [model]'s aggregate and returns the result it ends its wait with: the last one [stream]
     * would emit. It runs in this coordinator's execution context as [stream] does, without the channel and producer
     * coroutine a flow moved to another context takes: a caller that wants the final result only pays
     * for that.
     */
    suspend fun execute(model: AggregateModel<*>, command: Command<*>): CommandResult = withContext(executionContext) {
        val relay = topicRouter?.takeIf { it.routes(command.ref.type) }?.relayOf(model)
        val function = commandFunction(model, command)
        if (relay == null) {
            val checked = checkPlan(command)
            if (checked is WaitChain && checked.isCommittedOnly) {
                return@withContext runCommittedOnly(model, command, function, checked)
            }
            var last: CommandResult? = null
            runChecked(model, command, function, null, null, checked) { last = it }
            return@withContext checkNotNull(last) { "The wait of ${command.id} ended without a result." }
        }
        var last: CommandResult? = null
        run(model, command, function, relay, null) { last = it }
        checkNotNull(last) { "The wait of ${command.id} ended without a result." }
    }

    /**
     * Executes [command] on [model]'s aggregate and emits a result for each hop of its wait plan as it is reached, one
     * per command: a hop after a saga's emits one result for each command the saga derived, as each one reaches it,
     * in the order they arrive, and is complete with the last of them. The command is executed when
     * the flow is collected.
     *
     * - The flow completes after the final result, the last one emitted: the last hop's last command, a saga hop that
     *   derived nothing before the plan's last hop (marked [CommandResult.chainEnded], with the hops not reached as
     *   [CommandResult.pending]), the first failure or rejection of any command on the chain (emitted
     *   at once, with nothing after it), a duplicate stopped at its last known hop, or a timeout
     *   ([ResultCodes.WAIT_TIMEOUT], at the last hop completed). A plan rejected at admission emits only that
     *   rejection, at ACCEPTED.
     * - A plan whose only hop is ACCEPTED still runs the command before the flow completes; [accept] answers it at
     *   once instead.
     * - The timeout bounds the execution too: a command whose outcome is not known by the deadline ends
     *   the wait at ACCEPTED, timed out, and goes on executing in this coordinator's scope, as does one whose
     *   collector cancels the flow first; its outcome is logged. The deadline does not depend on the collector's
     *   context, and the flow runs in this coordinator's execution context, handing its results to the collector.
     * - Outcomes are results, never errors: the flow fails only when the execution itself throws while it is waited
     *   for, and is cancelled with its collector. Either way the wait is unregistered, and later signals for it are
     *   dropped.
     * - Collected with a [StreamedWait] in its context, an event stream's, the flow tells it once the command is
     *   accepted, emits each result as its hop is reached while the command still executes (a plan that names
     *   ACCEPTED emits it at once), and ends a wait whose execution throws after that with a FAILED result instead
     *   of failing (#6817). Without one, the command settles before the first result is emitted.
     */
    fun stream(model: AggregateModel<*>, command: Command<*>): Flow<CommandResult> = flow {
        run(model, command, currentCoroutineContext()[StreamedWait]) { emit(it) }
    }.flowOn(executionContext)

    /**
     * Sends [command], admitted here for an aggregate of another service's context (a peer's), to
     * its context's command topic through [relay], and emits a result for each hop of its wait plan as it is reached,
     * as the topic router's commands do: ACCEPTED once the broker acknowledged it, durable from then
     * on; the target's intake executes it and signals its COMMITTED result here. [function] names the command in the
     * results this node makes. The command's plan has only ACCEPTED and COMMITTED hops of its context: admission
     * refuses any other.
     */
    fun relay(command: Command<*>, function: FunctionInfo, relay: CommandRelay): Flow<CommandResult> = flow {
        run(null, command, function, relay, currentCoroutineContext()[StreamedWait]) { emit(it) }
    }.flowOn(executionContext)

    /** Sends [command] as [relay] does and returns the result its wait ends with: the last one [relay] would emit. */
    suspend fun executeRelayed(command: Command<*>, function: FunctionInfo, relay: CommandRelay): CommandResult =
        withContext(executionContext) {
            var last: CommandResult? = null
            run(null, command, function, relay, null) { last = it }
            checkNotNull(last) { "The wait of ${command.id} ended without a result." }
        }

    /**
     * Sends [command], whose plan has only an ACCEPTED hop, as [relay] does, and returns its result at ACCEPTED once
     * the broker acknowledged it; FAILED at ACCEPTED when it did not within the plan's timeout
     * ([RelayedSends.sendThrough]).
     */
    suspend fun acceptRelayed(command: Command<*>, function: FunctionInfo, relay: CommandRelay): CommandResult {
        require(command.wait.isAcceptedOnly) { "Only a plan whose only hop is ACCEPTED is answered at once." }
        val deadline = clock.millis() + minOf(command.wait.timeout, options.maxTimeout).inWholeMilliseconds
        return relayed.sendThrough(relay, command, function, null, deadline)
            ?: reachedResult(command, function, Hop.accepted(command.ref.type.context), clock.millis())
    }

    /** Why [command]'s wait plan cannot be followed by this coordinator; null when it can. */
    internal fun validatePlan(command: Command<*>): String? = (checkPlan(command) as? WaitChain.Invalid)?.reason

    private fun checkPlan(command: Command<*>): CheckedPlan =
        WaitChain.of(command.wait, command.ref.type, directory, options.maxHops, options.unknownContexts)

    /** [emit], counting a timeout the wait ends with. */
    private suspend fun observed(command: Command<*>, result: CommandResult, emit: suspend (CommandResult) -> Unit) {
        if (result.error?.code == ResultCodes.WAIT_TIMEOUT) {
            observer.observed(ObservedEvent.WaitTimedOut(command.ref.type, result.hop.stage))
        }
        emit(result)
    }

    /** Runs [command]'s wait as [stream] describes, handing each result to [emit]; the caller picks the context. */
    private suspend fun run(
        model: AggregateModel<*>,
        command: Command<*>,
        streamed: StreamedWait?,
        results: suspend (CommandResult) -> Unit,
    ) {
        val relay = topicRouter?.takeIf { it.routes(command.ref.type) }?.relayOf(model)
        run(model, command, commandFunction(model, command), relay, streamed, results)
    }

    /**
     * Runs [command]'s wait, handing each result to [emit]: through [relay] when there is one (the topic router's
     * command topic, or a peer's), else executed on [model]'s aggregate, routed by [router]. [streamed] is an event
     * stream's, null for any other caller, whose wait runs as before #6817.
     */
    private suspend fun run(
        model: AggregateModel<*>?,
        command: Command<*>,
        function: FunctionInfo,
        relay: CommandRelay?,
        streamed: StreamedWait?,
        results: suspend (CommandResult) -> Unit,
    ) {
        val checked = checkPlan(command)
        if (isDirectCommitted(relay, streamed, checked)) {
            results(runCommittedOnly(checkNotNull(model), command, function, checked as WaitChain))
            return
        }
        runChecked(model, command, function, relay, streamed, checked, results)
    }

    private fun isDirectCommitted(relay: CommandRelay?, streamed: StreamedWait?, checked: CheckedPlan): Boolean =
        relay == null && streamed == null && checked is WaitChain && checked.isCommittedOnly

    @Suppress("LongMethod") // One wait from admission to its end, the command topic's branch included.
    private suspend fun runChecked(
        model: AggregateModel<*>?,
        command: Command<*>,
        function: FunctionInfo,
        relay: CommandRelay?,
        streamed: StreamedWait?,
        checked: CheckedPlan,
        results: suspend (CommandResult) -> Unit,
    ) {
        val emit: suspend (CommandResult) -> Unit = { observed(command, it, results) }
        val context = command.ref.type.context
        val chain = when (checked) {
            is WaitChain.Invalid -> {
                observer.observed(ObservedEvent.Refused(command.ref.type, ResultCodes.WAIT_INVALID))
                emit(admissionRejected(command, function, ResultCodes.WAIT_INVALID, checked.reason, clock.millis()))
                return
            }

            is WaitChain -> checked
        }
        val timeout = minOf(command.wait.timeout, options.maxTimeout)
        val deadline = clock.millis() + timeout.inWholeMilliseconds
        val waitId = waitIds()
        // A hold for a commit ends at its grace, or at the deadline when that comes first (WaitState.holders).
        val grace = Grace(deadlines, deadline, clock)
        val waiting = registry.register(waitId, chain.hops, command.id, options.maxRegistered, grace)
        if (waiting == null) {
            // Over the node's waits: refused before it runs, as a busy node refuses it.
            observer.observed(ObservedEvent.Refused(command.ref.type, ResultCodes.BUSY))
            emit(
                reachedResult(command, function, Hop.accepted(context), clock.millis()).failed(
                    ResultCodes.BUSY,
                    "The node holds the ${options.maxRegistered} waits it allows at once; the command was not run. " +
                        "Retry it later.",
                ),
            )
            return
        }
        var expiry: Future<*>? = null
        try {
            if (relay != null) {
                // A command topic: ACCEPTED once durable; the owner signals the rest.
                val remaining = chain.hops.dropWhile { it.stage == Stage.ACCEPTED }
                val wait = WaitContext(waitId, origin, remaining, deadline).takeIf { remaining.isNotEmpty() }
                relayed.sendThrough(relay, command, function, wait, deadline)?.let { failed ->
                    // The owner ran it and told this wait so: the command was written, whatever the broker answered.
                    // The wait goes on with what it was told, its deadline ending it at the last hop reached.
                    if (!waiting.heard) {
                        emit(failed)
                        return
                    }
                    logger.info {
                        "Command ${command.id} on ${command.ref} was not acknowledged on ${relay.topic}, but its " +
                            "owner signalled its wait: it was written."
                    }
                }
                streamed?.accepted()
                waiting.offer(reachedResult(command, function, Hop.accepted(context), clock.millis()))
                expiry = expireAt(deadline, waiting)
                for (result in waiting.results) {
                    emit(waiting.carry(result))
                }
                return
            }
            streamed?.accepted()
            waiting.offer(reachedResult(command, function, Hop.accepted(context), clock.millis()))
            // Once ACCEPTED is reached: a timeout answers at the last hop reached.
            expiry = expireAt(deadline, waiting)
            val wait = WaitContext(waitId, origin, chain.hops, deadline)
            val executed = checkNotNull(model)
            if (streamed == null) {
                settle(executed, command, wait, waiting)?.let { settled(it, waiting) }
                // Until the wait ends: with its final result, or with the timeout its deadline put there.
                for (result in waiting.results) {
                    emit(waiting.carry(result))
                }
                return
            }
            coroutineScope {
                // An event stream's: settled apart from its results, which are handed on as their hops are reached
                // (#6817). Started undispatched, the execution starts here, and the drain once settling suspends.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    settleStreamed(executed, command, function, wait, waiting)
                }
                for (result in waiting.results) {
                    emit(waiting.carry(result))
                }
            }
        } finally {
            expiry?.cancel(false)
            registry.remove(waitId)
        }
    }

    /**
     * Ends [waiting] with a timeout at [deadline], through [deadlines], apart from the waiter, at the last hop it
     * reached ([timedOut]). Whether or not the wait had ended, its [deadline passes][Waiting.deadlinePassed].
     */
    private fun expireAt(deadline: Long, waiting: Waiting): Future<*> =
        deadlines.schedule((deadline - clock.millis()).coerceAtLeast(0)) { waiting.expire(clock.millis(), ::timedOut) }

    /**
     * The message of a wait that timed out at [hop]: the command's outcome is known once it reached COMMITTED, however
     * the wait learned it (its own settlement, or a signal of the node that ran it); before, it is not.
     */
    private fun timedOut(hop: Hop): String = if (hop.stage >= Stage.COMMITTED) {
        "The wait timed out after reaching $hop."
    } else {
        "The wait timed out at $hop, before the command's outcome was known."
    }

    /**
     * Whether [settlement] is a command withdrawn because its wait's deadline passed before it ran
     * or before it was forwarded: FAILED with [ResultCodes.WAIT_TIMEOUT] at COMMITTED, nothing
     * committed.
     */
    private fun withdrawn(settlement: Settlement): Boolean =
        settlement.committed.status == CommandResult.Status.FAILED &&
            settlement.committed.error?.code == ResultCodes.WAIT_TIMEOUT

    /**
     * Accepts [command], whose wait plan has only an ACCEPTED hop ([isAcceptedOnly], a chain that is always valid),
     * and returns its result at ACCEPTED at once. The command is routed and executed in [scope], apart
     * from the caller, with no wait context, so nothing is signalled about it; its outcome is only logged. Not durable:
     * a node that stops before running it loses it.
     *
     * A command of a type [topicRouter] routes is durable instead: it is answered at ACCEPTED
     * once the broker acknowledged it on its context's command topic, and FAILED at ACCEPTED when the broker did not
     * within its wait's timeout; the owner of its log partition executes it from there.
     */
    suspend fun accept(model: AggregateModel<*>, command: Command<*>, scope: CoroutineScope): CommandResult {
        require(command.wait.isAcceptedOnly) { "Only a plan whose only hop is ACCEPTED is answered at once." }
        val function = commandFunction(model, command)
        val hop = Hop.accepted(command.ref.type.context)
        val topic = topicRouter?.takeIf { it.routes(command.ref.type) }
        if (topic == null) {
            // In the admission's trace, which the detached execution continues.
            scope.launch(currentCoroutineContext().traceContext) { runDetached(model, command) }
            return reachedResult(command, function, hop, clock.millis())
        }
        val deadline = clock.millis() + minOf(command.wait.timeout, options.maxTimeout).inWholeMilliseconds
        return relayed.sendThrough(topic.relayOf(model), command, function, null, deadline)
            ?: reachedResult(command, function, hop, clock.millis())
    }

    @Suppress("TooGenericExceptionCaught") // Nobody waits for a detached command: whatever fails is logged.
    private suspend fun runDetached(model: AggregateModel<*>, command: Command<*>) {
        try {
            val settlement = router.route(model, command, null) { executeHere(model, command, null) }
            val committed = settlement.committed
            when (committed.status) {
                CommandResult.Status.SUCCEEDED -> Unit
                // A business rejection is an outcome, not an incident.
                CommandResult.Status.REJECTED ->
                    logger.debug { "Detached command ${command.id} on ${command.ref} was rejected: ${committed.error}" }

                else -> logger.info {
                    "Detached command ${command.id} on ${command.ref} ended ${committed.status}: ${committed.error}"
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Detached command ${command.id} on ${command.ref} failed." }
        }
    }

    /** As [settled], for an event stream: an execution that throws ends it ([StreamedWait]), a fatal one fails it. */
    @Suppress("TooGenericExceptionCaught") // Whatever the execution threw, a streamed wait ends with a result.
    private suspend fun settleStreamed(
        model: AggregateModel<*>,
        command: Command<*>,
        function: FunctionInfo,
        wait: WaitContext,
        waiting: Waiting,
    ) {
        val settlement = try {
            settle(model, command, wait, waiting)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (NodeFatals.isFatal(failure)) throw failure
            logger.warn(failure) { "Command ${command.id} on ${command.ref} failed after it was accepted." }
            waiting.offer(failedAfterAcceptance(command, function, failure, clock.millis()))
            return
        }
        settlement?.let { settled(it, waiting) }
    }

    /** Hands [settlement] to [waiting]: the hops reached at once, then its commit; the deadline's end if withdrawn. */
    private fun settled(settlement: Settlement, waiting: Waiting) {
        if (withdrawn(settlement)) {
            // Withdrawn because the deadline passed: the wait ends as the deadline ends it,
            // whichever of the lane's timer and the deadline thread fired first.
            waiting.expire(clock.millis(), ::timedOut)
            return
        }
        // The later hops it reached at once first: a duplicate's commit then ends the wait (WaitState). As one, so the
        // hop that the commit lets apply is not held for its grace in between.
        val reached = settlement.reached
        when (reached.size) {
            0 -> waiting.offer(settlement.committed)
            1 -> waiting.offerPair(reached[0], settlement.committed)
            else -> waiting.offerAll(reached + settlement.committed)
        }
    }

    /**
     * Routes and executes [command] in [executions] and returns its settlement, or null when [waiting]'s deadline
     * passes first. The execution is cancelled neither then nor with the caller: of the waiter giving up and the
     * execution finishing, whichever comes second learns it from [AtomicBoolean.compareAndSet] failing, and when the
     * execution finishes second, it logs its outcome.
     */
    private suspend fun settle(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext,
        waiting: Waiting,
    ): Settlement? {
        val taken = AtomicBoolean()
        val execution: Deferred<Settlement> = executions.async(currentCoroutineContext().traceContext) {
            routeReporting(model, command, wait, taken)
        }
        try {
            val settlement = select {
                execution.onAwait { it }
                waiting.deadlinePassed.onAwait { null }
            }
            return settlement ?: if (taken.compareAndSet(false, true)) null else execution.await()
        } catch (cancelled: CancellationException) {
            taken.set(true)
            throw cancelled
        }
    }

    /**
     * Routes and executes [command]; logs its outcome when its waiter has gone ([taken] already set). The hand-off to
     * [executions] is a suspension: past the wait's deadline the command is not started, but withdrawn
     * ([notStarted]), as one still waiting in its lane at the deadline is.
     */
    @Suppress("TooGenericExceptionCaught") // What the execution throws is the waiter's, or logged once it has gone.
    private suspend fun routeReporting(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext,
        taken: AtomicBoolean,
    ): Settlement {
        val settlement = try {
            if (wait.deadline <= clock.millis()) {
                notStarted(model, command)
            } else {
                router.route(model, command, wait) { executeHere(model, command, wait) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!taken.compareAndSet(false, true)) {
                logger.warn(failure) { "Command ${command.id} on ${command.ref} failed after its waiter had gone." }
            }
            throw failure
        }
        if (!taken.compareAndSet(false, true)) {
            val committed = settlement.committed
            logger.info {
                "Command ${command.id} on ${command.ref} settled ${committed.status} after its waiter had gone: " +
                    (committed.error?.toString() ?: "version ${committed.version}")
            }
        }
        return settlement
    }

    /**
     * The settlement of [command], whose wait's deadline passed before its execution was handed off: FAILED with
     * [ResultCodes.WAIT_TIMEOUT] at COMMITTED, nothing committed, as that of a command withdrawn from its lane's queue.
     */
    private fun notStarted(model: AggregateModel<*>, command: Command<*>): Settlement {
        logger.debug {
            "Command ${command.id} on ${command.ref} was not started: its wait ended before its execution was " +
                "handed off. It is withdrawn."
        }
        observer.observed(ObservedEvent.Refused(command.ref.type, ResultCodes.WAIT_TIMEOUT))
        val function = commandFunction(model, command)
        val hop = Hop.committed(command.ref.type.context)
        return Settlement(
            reachedResult(command, function, hop, clock.millis()).failed(
                ResultCodes.WAIT_TIMEOUT,
                "The wait timed out before command ${command.id} on ${command.ref} started; it was withdrawn, not " +
                    "executed.",
            ),
        )
    }

    /**
     * Executes [command] on [model]'s aggregate on this node, with the [wait] context it arrived with, and settles what
     * it reaches at once ([LocalExecution.execute]).
     */
    suspend fun executeHere(model: AggregateModel<*>, command: Command<*>, wait: WaitContext?): Settlement =
        local.execute(model, command, wait)

    /**
     * Executes [command], derived on the way of a wait (by a saga, or later sent from another context), or sent by a
     * timer, with the [wait] context it inherited, and signals its results to the waiting node
     * ([InheritedWaits.forward]).
     */
    suspend fun forward(model: AggregateModel<*>, command: Command<*>, wait: WaitContext?): Settlement =
        inherited.forward(model, command, wait)

    /** Executes [command], a synchronous call another context's saga made, and answers it ([InheritedWaits.call]). */
    suspend fun call(model: AggregateModel<*>, command: Command<*>, wait: WaitContext?): CommandResult =
        inherited.call(model, command, wait)

    /** Signals [result] to the node that waits on [wait], best effort ([InheritedWaits.signal]). */
    suspend fun signal(wait: WaitContext, result: CommandResult) = inherited.signal(wait, result)

    /**
     * Fast path for a local non-streamed wait whose only hop is COMMITTED: no subscription ever signals it, so it
     * reserves a slot in [registry] without a map entry, channel, [Grace], UUID generation, or `select {}` block,
     * while preserving exact [WaitOptions.maxRegistered], deadline, withdrawal, detached-execution, and observation
     * semantics.
     */
    private suspend fun runCommittedOnly(
        model: AggregateModel<*>,
        command: Command<*>,
        function: FunctionInfo,
        chain: WaitChain,
    ): CommandResult {
        val context = command.ref.type.context
        if (!registry.tryReserve(options.maxRegistered)) {
            observer.observed(ObservedEvent.Refused(command.ref.type, ResultCodes.BUSY))
            return reachedResult(command, function, Hop.accepted(context), clock.millis()).failed(
                ResultCodes.BUSY,
                "The node holds the ${options.maxRegistered} waits it allows at once; the command was not run. " +
                    "Retry it later.",
            )
        }
        val settlement = try {
            val timeout = minOf(command.wait.timeout, options.maxTimeout)
            val deadline = clock.millis() + timeout.inWholeMilliseconds
            val wait = WaitContext(COMMITTED_WAIT_ID, origin, chain.hops, deadline)
            settleCommittedOnly(model, command, wait, deadline)
        } finally {
            registry.releaseReservation()
        }
        if (settlement == null || withdrawn(settlement)) {
            val hop = Hop.accepted(context)
            observer.observed(ObservedEvent.WaitTimedOut(command.ref.type, hop.stage))
            return reachedResult(command, function, hop, clock.millis()).failed(ResultCodes.WAIT_TIMEOUT, timedOut(hop))
        }
        return settlement.committed
    }

    @Suppress("TooGenericExceptionCaught") // Whatever the execution throws is the waiter's, or logged once it has gone.
    private suspend fun settleCommittedOnly(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext,
        deadline: Long,
    ): Settlement? {
        val state = AtomicReference<Any?>(null)
        val expiry = deadlines.schedule((deadline - clock.millis()).coerceAtLeast(0)) {
            completeCommittedTimeout(state)
        }
        try {
            val job = executions.launch(currentCoroutineContext().traceContext) {
                val settlement = try {
                    if (wait.deadline <= clock.millis()) {
                        notStarted(model, command)
                    } else {
                        router.route(model, command, wait) { executeHere(model, command, wait) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!completeCommittedFailure(state, failure)) {
                        logLateCommittedFailure(command, failure)
                    }
                    return@launch
                } catch (failure: Throwable) {
                    if (!completeCommittedFailure(state, failure)) {
                        throw failure
                    }
                    return@launch
                }
                if (!completeCommittedResult(state, settlement)) {
                    logLateCommittedSettlement(command, settlement)
                }
            }
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    completeCommittedFailure(state, cause)
                }
            }
            return awaitCommittedState(command, state)
        } finally {
            expiry.cancel(false)
        }
    }

    private fun logLateCommittedFailure(command: Command<*>, failure: Exception) {
        logger.warn(failure) { "Command ${command.id} on ${command.ref} failed after its waiter had gone." }
    }

    private fun logLateCommittedSettlement(command: Command<*>, settlement: Settlement) {
        val committed = settlement.committed
        logger.info {
            "Command ${command.id} on ${command.ref} settled ${committed.status} after its waiter had gone: " +
                (committed.error?.toString() ?: "version ${committed.version}")
        }
    }

    private suspend fun awaitCommittedState(command: Command<*>, state: AtomicReference<Any?>): Settlement? =
        suspendCancellableCoroutine { cont ->
            var cur = state.get()
            while (cur !== COMMITTED_DONE) {
                if (!cont.isActive) {
                    if (consumeCancelledCommittedState(command, state, cur)) {
                        return@suspendCancellableCoroutine
                    }
                } else if (deliverActiveCommittedState(state, cont, cur)) {
                    return@suspendCancellableCoroutine
                }
                cur = state.get()
            }
        }

    private fun deliverActiveCommittedState(
        state: AtomicReference<Any?>,
        cont: CancellableContinuation<Settlement?>,
        cur: Any?,
    ): Boolean = when (cur) {
        null -> state.compareAndSet(null, cont).also { installed ->
            if (installed) {
                cont.invokeOnCancellation { state.compareAndSet(cont, COMMITTED_DONE) }
            }
        }

        COMMITTED_TIMED_OUT -> state.compareAndSet(COMMITTED_TIMED_OUT, COMMITTED_DONE).also { won ->
            if (won) cont.resume(null)
        }

        is CommittedFailure -> state.compareAndSet(cur, COMMITTED_DONE).also { won ->
            if (won) cont.resumeWithException(cur.cause)
        }

        is Settlement -> state.compareAndSet(cur, COMMITTED_DONE).also { won ->
            if (won) cont.resume(cur)
        }

        else -> true
    }

    private fun consumeCancelledCommittedState(
        command: Command<*>,
        state: AtomicReference<Any?>,
        cur: Any?,
    ): Boolean {
        if (!state.compareAndSet(cur, COMMITTED_DONE)) {
            return false
        }
        when (cur) {
            is Settlement -> logLateCommittedSettlement(command, cur)
            is CommittedFailure -> when (val cause = cur.cause) {
                is CancellationException -> Unit
                is Exception -> logLateCommittedFailure(command, cause)
                else -> throw cause
            }
        }
        return true
    }

    private fun completeCommittedTimeout(state: AtomicReference<Any?>) {
        var cur = state.get()
        while (cur === null || cur is CancellableContinuation<*>) {
            if (cur === null) {
                if (state.compareAndSet(null, COMMITTED_TIMED_OUT)) return
            } else if (state.compareAndSet(cur, COMMITTED_DONE)) {
                @Suppress("UNCHECKED_CAST")
                val cont = cur as CancellableContinuation<Settlement?>
                if (cont.isActive) {
                    cont.resume(null)
                }
                return
            }
            cur = state.get()
        }
    }

    private fun completeCommittedResult(state: AtomicReference<Any?>, settlement: Settlement): Boolean {
        var cur = state.get()
        while (cur === null || cur is CancellableContinuation<*>) {
            if (cur === null) {
                if (state.compareAndSet(null, settlement)) return true
            } else if (state.compareAndSet(cur, COMMITTED_DONE)) {
                @Suppress("UNCHECKED_CAST")
                val cont = cur as CancellableContinuation<Settlement?>
                if (!cont.isActive) {
                    return false
                }
                cont.resume(settlement)
                return !cont.isCancelled
            }
            cur = state.get()
        }
        return false
    }

    private fun completeCommittedFailure(state: AtomicReference<Any?>, failure: Throwable): Boolean {
        val box = CommittedFailure(failure)
        var cur = state.get()
        while (cur === null || cur is CancellableContinuation<*>) {
            if (cur === null) {
                if (state.compareAndSet(null, box)) return true
            } else if (state.compareAndSet(cur, COMMITTED_DONE)) {
                @Suppress("UNCHECKED_CAST")
                val cont = cur as CancellableContinuation<Settlement?>
                if (!cont.isActive) {
                    return false
                }
                cont.resumeWithException(failure)
                return failure is CancellationException || !cont.isCancelled
            }
            cur = state.get()
        }
        return false
    }

    private class CommittedFailure(val cause: Throwable)

    private companion object {
        val logger = KotlinLogging.logger {}
        const val COMMITTED_WAIT_ID = "committed"
        val COMMITTED_TIMED_OUT = Any()
        val COMMITTED_DONE = Any()
    }
}

/** This router's relay of [model]'s commands. */
private fun TopicRouter.relayOf(model: AggregateModel<*>): CommandRelay = object : CommandRelay {
    override val topic: String get() = this@relayOf.topic

    override suspend fun send(command: Command<*>, wait: WaitContext?) = this@relayOf.send(model, command, wait)
}

/** Whether this plan's only hop is ACCEPTED: the caller is answered at admission. */
internal val WaitPlan.isAcceptedOnly: Boolean get() = hops.size == 1 && hops.single().stage == Stage.ACCEPTED
