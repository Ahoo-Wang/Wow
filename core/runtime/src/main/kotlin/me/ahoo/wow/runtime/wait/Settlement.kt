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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.isSettlingRejection
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock

/**
 * Writes the commands admitted on a node to a command topic instead of executing them there: the topic router's
 * or a peer context's. The target's intake executes them.
 */
@InternalWowApi
interface CommandRelay {
    /** The command topic, as a failure names it. */
    val topic: String

    /** Writes [command] with [wait] and the trace it is sent in, and waits for the broker; throws when it did not ack. */
    suspend fun send(command: Command<*>, wait: WaitContext?)
}

/**
 * What executing a command reached at once: its [committed] result, at its COMMITTED hop, or at ACCEPTED when its
 * partition's owner refused a body it does not read, then the later hops it [reached] without waiting for a
 * subscription. The hops after them are signalled to the wait's origin.
 * [outcome] is the kernel's when this node executed the command; null when another node did and replied, or when the
 * executor did not take it.
 */
@InternalWowApi
data class Settlement(
    val committed: CommandResult,
    val reached: List<CommandResult> = emptyList(),
    val outcome: CommandOutcome? = null,
    /**
     * What failed the handling of a [ResultCodes.FAILED] or [ResultCodes.HISTORY_INCOMPLETE] command here, the call it
     * made that did not end with a final answer ([ResultCodes.UNKNOWN] with no [outcome]: the command itself committed
     * nothing), or the store that refused it ([ResultCodes.STORAGE_UNAVAILABLE]): for this node's logs, ledger and
     * failure classification only.
     */
    val cause: Throwable? = null,
) {
    /** What made [committed] FAILED, when this node knows it: the handling's [cause], or an unknown append's. */
    val failure: Throwable? get() = cause ?: (outcome as? CommandOutcome.Unknown)?.cause

    /** The rejection [committed] ends with, when it is a settling REJECTED (a proven business outcome). */
    val rejection: Rejection?
        get() = committed.error?.takeIf { committed.isSettlingRejection() }
            ?.let { Rejection(it.code, it.message, it.extensions) }

    /** Whether [committed] is an unproven REJECTED (before the lane, not `wow.command.request-voided`). */
    internal val unprovenRejection: Boolean
        get() = committed.status == CommandResult.Status.REJECTED && !committed.isSettlingRejection()

    /**
     * Whether [committed] is FAILED, [CommandResult.Status.UNKNOWN], or an unproven REJECTED: a technical failure or
     * unproven admission refusal (or an unknown status from a newer owner), which is never a success and never a final
     * business rejection.
     */
    val failed: Boolean
        get() = committed.status == CommandResult.Status.FAILED ||
            committed.status == CommandResult.Status.UNKNOWN ||
            unprovenRejection
}

/**
 * What a command is answered without running: [outcome], the commit or the rejection its request committed, by
 * [function], the function that decided it. Admission knows it when a request's transformer makes something else of it
 * by now ([WaitCoordinator.answer], #10876).
 */
internal class KnownAnswer(val outcome: CommandOutcome, val function: FunctionInfo)

/**
 * The backpressure [command] met when this settlement says the node refused it as busy ([ResultCodes.BUSY], here or
 * on its partition's owner): what the node's own sources throw instead of a technical failure. Never of a status this
 * node does not know, whatever error came with it: busy says that the command was not taken (#10379).
 */
internal fun Settlement.busyOf(command: Command<*>): CommandBusyException? =
    committed.error?.takeIf { committed.status == CommandResult.Status.FAILED && it.code == ResultCodes.BUSY }?.let {
        CommandBusyException(command.ref, command.id, it.message)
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
    if (settlement.reached.isEmpty()) {
        offer(settlement.committed)
    } else {
        offerAll(settlement.reached + settlement.committed)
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
