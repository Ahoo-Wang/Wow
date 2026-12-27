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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.executionExtras
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Deadline (epoch millis) after which a command still queued behind a busy aggregate lane or not yet forwarded over
 * the cluster channel is withdrawn rather than started (#11185), even without a [WaitContext] (and never shortened by
 * an upstream [WaitContext.deadline], #7787; a command whose lane is free runs per `ExecutorTest`).
 */
internal class ExecutionDeadline(val at: Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ExecutionDeadline>
}

/**
 * Fast path for a local non-streamed wait whose only hop is COMMITTED, plus detached ACCEPTED execution and
 * deadline-withdrawal helpers shared with [WaitCoordinator].
 */
internal class CommittedWaitFastPath(
    private val registry: WaitRegistry,
    private val router: CommandRouter,
    private val options: WaitOptions,
    private val clock: Clock,
    private val observer: Observer,
    private val deadlines: WaitDeadlines,
    private val executions: CoroutineScope,
    private val origin: Origin,
    private val executeHere: suspend (AggregateModel<*>, Command<*>, WaitContext?) -> Settlement,
    private val accepted: AcceptedCommands,
) {
    /**
     * Fast path for a local non-streamed wait whose only hop is COMMITTED: no subscription ever signals it, so it
     * reserves a slot in `registry` without a map entry, channel, [Grace], UUID generation, or `select {}` block,
     * while preserving exact [WaitOptions.maxRegistered], deadline, withdrawal, detached-execution, and observation
     * semantics.
     */
    suspend fun runCommittedOnly(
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
        if (settlement == null || isWithdrawn(settlement)) {
            val hop = Hop.accepted(context)
            observer.observed(ObservedEvent.WaitTimedOut(command.ref.type, hop.stage))
            return reachedResult(command, function, hop, clock.millis())
                .failed(ResultCodes.WAIT_TIMEOUT, waitTimedOutMessage(hop))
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
        val state = CommittedState()
        val expiry = deadlines.schedule((deadline - clock.millis()).coerceAtLeast(0)) {
            state.complete(COMMITTED_TIMED_OUT)
        }
        try {
            val job = executions.launch(currentCoroutineContext().executionExtras()) {
                val settlement = try {
                    if (wait.deadline <= clock.millis()) {
                        notStarted(model, command)
                    } else {
                        router.route(model, command, wait) { executeHere(model, command, wait) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!state.complete(CommittedFailure(failure))) {
                        logLateCommittedFailure(command, failure)
                    }
                    return@launch
                } catch (failure: Throwable) {
                    NodeFatals.recordIfFatal(coroutineContext, failure)
                    if (!state.complete(CommittedFailure(failure))) {
                        throw failure
                    }
                    return@launch
                }
                if (!state.complete(settlement)) {
                    logLateCommittedSettlement(command, settlement)
                }
            }
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    state.complete(CommittedFailure(cause))
                }
            }
            return suspendCancellableCoroutine { cont ->
                state.await(cont) { late -> handleLateCommitted(command, late) }
            }
        } finally {
            expiry.cancel(false)
        }
    }

    /**
     * Executes [command] in [scope] and [context], detached from any waiter (for ACCEPTED-only plans), retrying
     * transient failures and parking unrecovered ones as `skipOnly` entries via [accepted] (#10414).
     */
    fun launchDetached(
        model: AggregateModel<*>,
        command: Command<*>,
        scope: CoroutineScope,
        context: CoroutineContext,
    ) = scope.launch(context) {
        accepted.run(model, command) { router.route(model, command, null) { executeHere(model, command, null) } }
    }

    /**
     * The settlement of [command], whose wait's deadline passed before its execution was handed off: FAILED with
     * [ResultCodes.WAIT_TIMEOUT] at COMMITTED, nothing committed, as that of a command withdrawn from its lane's queue.
     */
    fun notStarted(model: AggregateModel<*>, command: Command<*>): Settlement =
        notStartedSettlement(model, command, clock, observer)

    internal fun handleLateCommitted(command: Command<*>, late: Any) {
        when (late) {
            is Settlement -> logLateCommittedSettlement(command, late)
            is CommittedFailure -> when (val cause = late.cause) {
                is CancellationException -> Unit
                is Exception -> logLateCommittedFailure(command, cause)
                else -> throw cause
            }
        }
    }

    private fun logLateCommittedFailure(command: Command<*>, failure: Exception) {
        logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
            "Command ${command.id} on ${command.ref} failed after its waiter had gone: " +
                "${FailureReasons.DEFAULT.reasonOf(failure)}."
        }
    }

    private fun logLateCommittedSettlement(command: Command<*>, settlement: Settlement) {
        val committed = settlement.committed
        logger.info {
            "Command ${command.id} on ${command.ref} settled ${committed.status} after its waiter had gone: " +
                (committed.error?.code ?: "version ${committed.version}")
        }
    }

    private companion object {
        val logger = KotlinLogging.logger(WaitCoordinator::class.java.name)
        const val COMMITTED_WAIT_ID = "committed"
    }
}

internal val COMMITTED_TIMED_OUT = Any()

internal class CommittedFailure(val cause: Throwable)

/**
 * Single-use rendezvous between a `COMMITTED`-only execution, its deadline timer, and its waiting continuation.
 * Guarded by its own uncontended monitor so cancellation, completion, and timeout transitions are atomic.
 */
internal class CommittedState {
    private var cont: CancellableContinuation<Settlement?>? = null
    private var result: Any? = null
    private var closed = false

    fun await(cont: CancellableContinuation<Settlement?>, onLate: (Any) -> Unit) {
        val immediate = synchronized(this) {
            if (!cont.isActive) {
                closed = true
                return@synchronized result.also { result = null }
            }
            val existing = result
            if (existing != null) {
                closed = true
                result = null
                return@synchronized existing
            }
            this.cont = cont
            null
        }
        if (immediate == null) {
            cont.invokeOnCancellation {
                synchronized(this) {
                    if (this.cont === cont) {
                        this.cont = null
                        closed = true
                    }
                }
            }
            return
        }
        if (!cont.isActive) {
            onLate(immediate)
            return
        }
        resume(cont, immediate)
    }

    fun complete(outcome: Any): Boolean {
        val waiter = synchronized(this) {
            if (closed || result != null) return false
            val waiting = cont
            if (waiting == null) {
                result = outcome
                return true
            }
            cont = null
            closed = true
            waiting
        }
        if (!waiter.isActive) {
            return false
        }
        resume(waiter, outcome)
        return outcome === COMMITTED_TIMED_OUT ||
            outcome is CommittedFailure && outcome.cause is CancellationException ||
            !waiter.isCancelled
    }

    private fun resume(cont: CancellableContinuation<Settlement?>, outcome: Any) {
        when (outcome) {
            COMMITTED_TIMED_OUT -> cont.resume(null)
            is CommittedFailure -> cont.resumeWithException(outcome.cause)
            is Settlement -> cont.resume(outcome)
        }
    }
}

/**
 * The message of a wait that timed out at [hop]: the command's outcome is known once it reached COMMITTED, however
 * the wait learned it (its own settlement, or a signal of the node that ran it); before, it is not.
 */
internal fun waitTimedOutMessage(hop: Hop): String = if (hop.stage >= Stage.COMMITTED) {
    "The wait timed out after reaching $hop."
} else {
    "The wait timed out at $hop, before the command's outcome was known."
}

/**
 * Hands [settlement] to this wait at [now]: the hops reached at once, then its commit; the deadline's end if withdrawn.
 */
internal fun Waiting.offer(settlement: Settlement, now: Long) {
    if (isWithdrawn(settlement)) {
        // Withdrawn because the deadline passed: the wait ends as the deadline ends it,
        // whichever of the lane's timer and the deadline thread fired first.
        expire(now, ::waitTimedOutMessage)
        return
    }
    // The later hops it reached at once first: a duplicate's commit then ends the wait (WaitState). As one, so the
    // hop that the commit lets apply is not held for its grace in between.
    val reached = settlement.reached
    when (reached.size) {
        0 -> offer(settlement.committed)
        1 -> offerPair(reached[0], settlement.committed)
        else -> offerAll(reached + settlement.committed)
    }
}

/**
 * Whether [settlement] is a command withdrawn because its wait's deadline passed before it ran or before it was
 * forwarded: FAILED with [ResultCodes.WAIT_TIMEOUT] at COMMITTED, nothing committed.
 */
internal fun isWithdrawn(settlement: Settlement): Boolean =
    settlement.committed.status == CommandResult.Status.FAILED &&
        settlement.committed.error?.code == ResultCodes.WAIT_TIMEOUT

/**
 * The settlement of [command] whose wait's deadline passed before its execution was handed off: FAILED with
 * [ResultCodes.WAIT_TIMEOUT] at COMMITTED, nothing committed, as that of a command withdrawn from its lane's queue.
 */
internal fun notStartedSettlement(
    model: AggregateModel<*>,
    command: Command<*>,
    clock: Clock,
    observer: Observer,
): Settlement {
    waitLogger.debug {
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

private val waitLogger = KotlinLogging.logger(WaitCoordinator::class.java.name)
