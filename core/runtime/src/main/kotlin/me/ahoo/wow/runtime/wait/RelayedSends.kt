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
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * The sends of a [WaitCoordinator]'s commands to a command topic, through a [CommandRelay] (the topic router's, or a
 * peer's), each within its wait's deadline ([sendThrough]).
 */
internal class RelayedSends(private val clock: Clock) {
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
        val sent = try {
            withTimeoutOrNull((deadline - clock.millis()).coerceAtLeast(0).milliseconds) { relay.send(command, wait) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Command ${command.id} on ${command.ref} was not acknowledged on ${relay.topic}." }
            return accepted().failed(
                ResultCodes.UNKNOWN,
                "The command topic did not acknowledge the command; whether it was written is unknown. Retry it " +
                    "with the same request id.",
            )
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
