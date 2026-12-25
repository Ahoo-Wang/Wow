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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.selects.select
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.health.asyncRecorded
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.traceContext
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The commands that inherit a wait instead of starting one: a saga's derived commands, a timer's, an intake's, and
 * another context's synchronous call ([forward], [call]), with the [signal]s they send to the node that waits. The
 * [WaitCoordinator] runs them through its delegates.
 *
 * A call's execution runs in [executions], the coordinator's supervised scope, which this type only launches in: the
 * coordinator joins, counts and cancels it ([WaitCoordinator.join], [WaitCoordinator.executing],
 * [WaitCoordinator.close]).
 */
internal class InheritedWaits(
    private val router: CommandRouter,
    private val local: LocalExecution,
    private val signals: SignalSender,
    private val directory: SubscriptionDirectory,
    private val deadlines: WaitDeadlines,
    private val options: WaitOptions,
    private val clock: Clock,
    private val observer: Observer,
    private val executions: CoroutineScope,
) {
    /**
     * Executes [command], derived on the way of a wait (by a saga, or later sent from another context), or sent by a
     * timer, on [model]'s aggregate with the [wait] context it inherited, and signals its results to the waiting node:
     * ACCEPTED when the context waits for it, then COMMITTED, or the rejection, then the later hop it reached at once.
     * Without a context, or past its deadline, it only executes.
     *
     * A technical failure ([Settlement.failed]: busy, contended, an unknown outcome, a store unavailable, the node
     * closing) is not signalled: it is not the command's outcome, since its source runs it again (a saga's handling,
     * an intake's, a call's saga, each retried), and a signal would end the wait the retry's commit then answers. The
     * wait learns what the retry does (its commit; a saga's failure at its own hop once the saga parks), or times out
     * at the last hop it reached.
     *
     * It is routed as an admitted command is ([router]): to the owner of its
     * partition, degrading to this node, so the owner's state cache sees every commit of its partitions. A saga's
     * subscription runs on the owner of the partition of the entry it handles, which is not the derived command's
     * partition in general.
     *
     * One whose answer is [known] is neither routed nor executed: the same is signalled, by that answer.
     *
     * Returns the [Settlement]: its [Settlement.outcome] is the kernel's when this node executed it.
     */
    suspend fun forward(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext?,
        known: KnownAnswer? = null,
    ): Settlement {
        if (wait == null || wait.deadline <= clock.millis() || !arrived(command, wait)) {
            return settle(model, command, null, known)
        }
        val function = known?.function ?: commandFunction(model, command)
        val context = command.ref.type.context
        val leading = wait.remaining.takeWhile { it.stage != Stage.HANDLED }
        leading.firstOrNull { it.stage == Stage.ACCEPTED }?.let { accepted ->
            signal(wait, reachedResult(command, function, accepted, clock.millis()))
        }
        // Signalling ACCEPTED suspends: if the wait ended while it was sent, execute without the wait on both held and
        // forwarded partitions, as a command that arrived past its deadline does (#8945).
        if (wait.deadline <= clock.millis()) {
            return settle(model, command, null, known)
        }
        val settlement = settle(model, command, wait, known)
        if (settlement.failed) {
            return settlement
        }
        val hop = leading.firstOrNull { it.stage == Stage.COMMITTED } ?: Hop.committed(context)
        // The owner's refusal of a body it does not read stays at ACCEPTED: it looked no request id up (#10749).
        val committed = settlement.committed.let { if (it.hop.stage == Stage.ACCEPTED) it else it.copyWith(hop = hop) }
        // A command that changed nothing, or a duplicate whose subscription is past it: no entry signals them. A
        // duplicate's goes before its commit, which ends its wait ([WaitState]); the waiting node buffers it until
        // then. They go together, so that across nodes the commit cannot overtake the hop (#7324).
        val results =
            if (committed.duplicate) settlement.reached + committed else listOf(committed) + settlement.reached
        signalAll(wait, results)
        return settlement
    }

    /** Settles [command] by its [known] answer, else routes and executes it, with [wait]. */
    private suspend fun settle(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext?,
        known: KnownAnswer?,
    ): Settlement = if (known != null) {
        local.settled(command, known.function, wait, known.outcome)
    } else {
        router.route(model, command, wait) { local.execute(model, command, wait) }
    }

    /**
     * Executes [command], a synchronous call another context's saga made, unless its answer is [known], as [forward]
     * does with the call's [wait] context, and returns its result at COMMITTED, the target's answer to the call:
     *
     * - The execution runs in this coordinator's supervised scope and execution context, apart from the caller, as a
     *   waited command's does ([WaitCoordinator.stream]): an HTTP request that is cancelled (its client gave up, its
     *   connection closed) does not cancel the command half-way through its commit, and a stopping node joins it
     *   ([WaitCoordinator.join]). It runs in the caller's trace.
     * - Its plan's timeout bounds it: the timeout the call states, else the admission's default wait timeout, at most
     *   the maximum ([WaitOptions.defaultTimeout], [WaitOptions.maxTimeout]). A command whose outcome is not known by
     *   then is answered FAILED with [ResultCodes.WAIT_TIMEOUT] at ACCEPTED and goes on executing, its outcome logged:
     *   the calling saga retries with the same request id, which the kernel deduplicates.
     */
    suspend fun call(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext?,
        known: KnownAnswer? = null,
    ): CommandResult {
        val timeout = minOf(command.wait.timeout, options.maxTimeout)
        val deadline = CompletableDeferred<Unit>()
        val expiry = deadlines.schedule(timeout.inWholeMilliseconds) { deadline.complete(Unit) }
        val taken = AtomicBoolean()
        val execution: Deferred<Settlement> = executions.asyncRecorded(currentCoroutineContext().traceContext) {
            forwardReporting(model, command, wait, taken, known)
        }
        try {
            val settlement = select {
                execution.onAwait { it }
                deadline.onAwait { null }
            } ?: if (taken.compareAndSet(false, true)) null else execution.await()
            return settlement?.committed ?: reachedResult(
                command,
                known?.function ?: commandFunction(model, command),
                Hop.accepted(command.ref.type.context),
                clock.millis(),
            ).failed(
                ResultCodes.WAIT_TIMEOUT,
                "The call timed out after $timeout, before the command's outcome was known. Retry it with the same " +
                    "request id.",
            ).also { observer.observed(ObservedEvent.WaitTimedOut(command.ref.type, Stage.ACCEPTED)) }
        } catch (cancelled: CancellationException) {
            taken.set(true)
            throw cancelled
        } finally {
            expiry.cancel(false)
        }
    }

    /** [forward]s [command]; logs its outcome when its caller has gone ([taken] already set). */
    @Suppress("TooGenericExceptionCaught") // What the execution throws is the caller's, or logged once it has gone.
    private suspend fun forwardReporting(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext?,
        taken: AtomicBoolean,
        known: KnownAnswer?,
    ): Settlement {
        val settlement = try {
            forward(model, command, wait, known)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (!taken.compareAndSet(false, true)) {
                logger.warn(failure) { "Call ${command.id} on ${command.ref} failed after its caller had gone." }
            }
            throw failure
        }
        if (!taken.compareAndSet(false, true)) {
            val committed = settlement.committed
            logger.info {
                "Call ${command.id} on ${command.ref} settled ${committed.status} after its caller had gone: " +
                    (committed.error?.toString() ?: "version ${committed.version}")
            }
        }
        return settlement
    }

    /**
     * Checks the hops of [wait] that [command] reaches on this node, of its context: the node that
     * started the wait may have let them through without knowing the context, so a wrong one is found only here. A
     * wait whose next hops name another context is not followed (false): it times out at the last hop it reached,
     * as does one whose next subscription this context does not have; this logs why.
     */
    private fun arrived(command: Command<*>, wait: WaitContext): Boolean {
        val context = command.ref.type.context
        val leading = wait.remaining.takeWhile { it.stage != Stage.HANDLED }
        leading.firstOrNull { it.context != null && it.context != context }?.let { elsewhere ->
            logger.warn {
                "Wait ${wait.waitId} of ${wait.origin.node} expects hop $elsewhere, but ${command.id} is a command of " +
                    "context $context: the wait is not followed, and times out at the hop it reached last."
            }
            return false
        }
        val handled = wait.remaining.getOrNull(leading.size)
        val subscription = handled?.subscription
        if (subscription != null && handled.context == context && neverHandles(context, subscription)) {
            logger.warn {
                "Wait ${wait.waitId} of ${wait.origin.node} names hop $handled, a subscription context $context does " +
                    "not have, or has only as a reader of another context's published streams: it is never reached, " +
                    "and the wait times out at the hop it reached last."
            }
        }
        return true
    }

    /**
     * Whether [subscription] of [context] never handles a command of [context]: the node does not know it, or knows
     * it only as a sourced subscription ([SourcedHops]), which reads another context's published streams.
     */
    private fun neverHandles(context: String, subscription: String): Boolean =
        directory.kindOf(context, subscription) == null ||
            (directory as? SourcedHops)?.isSourcedOnly(context, subscription) == true

    /**
     * Signals [results] to the node that waits on [wait], together and in their order ([SignalSender.sendAll]), best
     * effort: a failure is logged and the waiter times out.
     */
    @Suppress("TooGenericExceptionCaught") // A signal is best effort: whatever fails, the command's results stand.
    private suspend fun signalAll(wait: WaitContext, results: List<CommandResult>) {
        try {
            signals.sendAll(wait.origin, results.map { WaitSignal(waitId = wait.waitId, result = it) }, wait.deadline)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) {
                "Failed to signal wait ${wait.waitId} at ${results.last().hop}; the waiter will time out."
            }
        }
    }

    /**
     * Signals [result] to the node that waits on [wait], best effort: a failure is logged and the waiter times out.
     * Besides the commands it executes, the receipts of a context's sagas signal their hops through it.
     */
    @Suppress("TooGenericExceptionCaught") // A signal is best effort: whatever fails, the command's result stands.
    suspend fun signal(wait: WaitContext, result: CommandResult) {
        try {
            signals.send(wait.origin, WaitSignal(waitId = wait.waitId, result = result), wait.deadline)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to signal wait ${wait.waitId} at ${result.hop}; the waiter will time out." }
        }
    }

    private companion object {
        // The lines moved from the coordinator keep its logger's name.
        val logger = KotlinLogging.logger(WaitCoordinator::class.java.name)
    }
}
