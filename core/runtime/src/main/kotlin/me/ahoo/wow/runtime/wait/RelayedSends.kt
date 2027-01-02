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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.health.asyncRecorded
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.traceContext
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * The sends of a [WaitCoordinator]'s commands to a command topic, through a [CommandRelay] (the topic router's, or a
 * peer's), each within its wait's deadline ([sendThrough]).
 *
 * A send runs in the coordinator's [executions], apart from its waiter, and the deadline leaves it there (#7496): a
 * send may block past its wait's deadline (up to `max.block.ms` on Kafka when metadata is missing or the buffer is
 * full, or while a peer's relay looks up partitions), and the wait leaves it running rather than cancelling it so the
 * broker outcome is not masked as a cancellation. Joined, it would answer the wait that late and hold its registration
 * all that time, until the node's waits were all taken and it refused every command that waits.
 *
 * A send its wait left, at the deadline or with its caller, runs on to its own end, as an execution its waiter left
 * does: the command may be written all the same, which the answer says, and a failure is logged, the client's own
 * give-up included. Cancelled, it would end as a cancellation whatever the broker did. The node reserves a permit for
 * each send before starting it ([WaitRegistry.sendsInFlight]) and holds at most [maxInFlight] in flight at once, the
 * waits' own limit: at it, a command for a command topic is answered at once as busy and starts no send, while a
 * command that goes to no topic is not affected. Without that pre-send reservation, a broker that stalls would let
 * concurrent callers (including `ACCEPTED`-only waits that register no wait) exceed the node's ceiling.
 */
internal class RelayedSends(
    private val clock: Clock,
    private val executions: CoroutineScope,
    private val registry: WaitRegistry,
    /** The most sends to command topics the node holds in flight at once ([WaitOptions.maxRegistered]). */
    private val maxInFlight: Int,
    private val observer: Observer,
) {
    /**
     * Writes [command] to [relay]'s command topic with [wait] (the topic router, or a peer's topic);
     * null once the broker acknowledged it, else its result at ACCEPTED, FAILED: [ResultCodes.UNKNOWN] when the
     * send failed, the command perhaps written all the same, or [ResultCodes.WAIT_TIMEOUT] at [deadline]. Either way a
     * retry with the same request id is safe. [ResultCodes.BUSY] at once, with no send started, when the node already
     * holds [maxInFlight] sends in flight.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever the producer throws, the command may or may not be written.
    suspend fun sendThrough(
        relay: CommandRelay,
        command: Command<*>,
        function: FunctionInfo,
        wait: WaitContext?,
        deadline: Long,
    ): CommandResult? {
        currentCoroutineContext().ensureActive()
        val accepted = { reachedResult(command, function, Hop.accepted(command.ref.type.context), clock.millis()) }
        if (!registry.tryAcquireSend(maxInFlight)) {
            observer.observed(ObservedEvent.Refused(command.ref.type, ResultCodes.BUSY))
            return accepted().failed(
                ResultCodes.BUSY,
                "The node holds the $maxInFlight sends to command topics it allows in flight, the broker not having " +
                    "answered them; the command was not sent. Retry it later.",
            )
        }
        val sending = startPermittedSend(relay, command, wait)
        var waiterLeft = false
        val sent = try {
            withTimeoutOrNull((deadline - clock.millis()).coerceAtLeast(0).milliseconds) { sending.await() }
                .also { if (it == null) waiterLeft = true }
        } catch (cancelled: CancellationException) {
            if (!sending.isCompleted) {
                waiterLeft = true
            }
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                "Command ${command.id} on ${command.ref} was not acknowledged on ${relay.topic}: " +
                    "${FailureReasons.DEFAULT.reasonOf(failure)}."
            }
            return accepted().failed(
                ResultCodes.UNKNOWN,
                "The command topic did not acknowledge the command; whether it was written is unknown. Retry it " +
                    "with the same request id.",
            )
        } finally {
            if (waiterLeft) {
                logFailureAfterWait(sending, command, relay)
            }
        }
        return if (sent == null) {
            accepted().failed(
                ResultCodes.WAIT_TIMEOUT,
                "The wait timed out at ACCEPTED, before the command topic ${relay.topic} acknowledged the command.",
            )
        } else {
            null
        }
    }

    @Suppress("TooGenericExceptionCaught") // Releases the reserved permit on any synchronous launch failure.
    private suspend fun startPermittedSend(
        relay: CommandRelay,
        command: Command<*>,
        wait: WaitContext?,
    ): Deferred<Unit> {
        val released = AtomicBoolean(false)
        val releasePermit: (Throwable?) -> Unit = {
            if (released.compareAndSet(false, true)) {
                registry.releaseSend()
            }
        }
        return try {
            executions.asyncRecorded(currentCoroutineContext().traceContext) { relay.send(command, wait) }
                .also { it.invokeOnCompletion(releasePermit) }
        } catch (failure: Throwable) {
            releasePermit(failure)
            throw failure
        }
    }

    /** Logs [sending]'s failure once it ends after its wait left it: nobody else reads it. */
    private fun logFailureAfterWait(sending: Deferred<Unit>, command: Command<*>, relay: CommandRelay) {
        sending.invokeOnCompletion { failure ->
            if (failure != null && failure !is CancellationException) {
                logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                    "Command ${command.id} on ${command.ref} was not acknowledged on ${relay.topic}, after its wait " +
                        "had ended: ${FailureReasons.DEFAULT.reasonOf(failure)}."
                }
            }
        }
    }

    private companion object {
        /** The coordinator's, whose lines these were. */
        val logger = KotlinLogging.logger(WaitCoordinator::class.java.name)
    }
}

/** This router's relay of [model]'s commands. */
internal fun TopicRouter.relayOf(model: AggregateModel<*>): CommandRelay = object : CommandRelay {
    override val topic: String get() = this@relayOf.topic

    override suspend fun send(command: Command<*>, wait: WaitContext?) = this@relayOf.send(model, command, wait)
}
