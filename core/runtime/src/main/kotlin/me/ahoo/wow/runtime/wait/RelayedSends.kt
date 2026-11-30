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
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.spi.observation.traceContext
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * The sends of a [WaitCoordinator]'s commands to a command topic, through a [CommandRelay] (the topic router's, or a
 * peer's), each within its wait's deadline ([sendThrough]).
 *
 * A send runs in the coordinator's [executions], apart from its waiter, and the deadline leaves it there (#7496): a
 * send may block its thread past any deadline, which no cancellation cuts short, as Kafka's producer does for up to
 * `max.block.ms` while it has no metadata for the topic or its buffer is full, and a peer's relay while it looks up the
 * topic's partitions. Joined, it would answer the wait that late and hold its registration all that time, until the
 * node's waits were all taken and it refused every command that waits. The send the deadline left is cancelled, and
 * ends once what blocks it returns; the command may be written all the same, which the answer says.
 */
internal class RelayedSends(private val clock: Clock, private val executions: CoroutineScope) {
    /**
     * Writes [command] to [relay]'s command topic with [wait] (the topic router, or a peer's topic);
     * null once the broker acknowledged it, else its result at ACCEPTED, FAILED: [ResultCodes.UNKNOWN] when the
     * send failed, the command perhaps written all the same, or [ResultCodes.WAIT_TIMEOUT] at [deadline]. Either way a
     * retry with the same request id is safe.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever the producer throws, the command may or may not be written.
    suspend fun sendThrough(
        relay: CommandRelay,
        command: Command<*>,
        function: FunctionInfo,
        wait: WaitContext?,
        deadline: Long,
    ): CommandResult? {
        val accepted = { reachedResult(command, function, Hop.accepted(command.ref.type.context), clock.millis()) }
        val sending = executions.async(currentCoroutineContext().traceContext) { relay.send(command, wait) }
        val sent = try {
            withTimeoutOrNull((deadline - clock.millis()).coerceAtLeast(0).milliseconds) { sending.await() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Command ${command.id} on ${command.ref} was not acknowledged on ${relay.topic}." }
            return accepted().failed(
                ResultCodes.UNKNOWN,
                "The command topic did not acknowledge the command; whether it was written is unknown. Retry it " +
                    "with the same request id.",
            )
        } finally {
            // Settled, or no longer waited for.
            sending.cancel()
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

    private companion object {
        /** The coordinator's, whose lines these were. */
        val logger = KotlinLogging.logger(WaitCoordinator::class.java.name)
    }
}
