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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.spi.config.peerContextKey

/**
 * Sends the synchronous calls of a saga's execution to other contexts: the runtime's HTTP client on a
 * node, an answer of the test DSL in a domain module's test. [call] returns the target's result as it is, SUCCEEDED,
 * REJECTED or FAILED, and throws a [WowProblemException] ([failure]) when it reaches none;
 * [ExecutionSagaContext.call] turns the results that did not succeed into the handler's typed failures.
 */
@InternalWowApi
fun interface CommandCalls {
    suspend fun call(command: Command<*>): CommandResult

    @InternalWowApi
    companion object {
        /** The status of a call that failed without the target's: a bad gateway. */
        @Suppress("MayBeConst") // An interface's companion with a @JvmField property holds no const.
        @JvmField
        val FAILED_STATUS: Int = 502

        /**
         * A call that failed or reached no result, as the handler sees it: [result]'s error code, else
         * [FrameworkCodes.COMMAND_FAILED], or [FrameworkCodes.COMMAND_UNKNOWN] for a [result] of a status this node
         * does not know, with [status], the call's own whatever the code, retried with the same request id, so the
         * target decides it once; it names [requestId], as a client's exception does the id it sent.
         */
        @JvmStatic
        @JvmOverloads
        fun failure(
            message: String,
            cause: Throwable? = null,
            result: CommandResult? = null,
            status: Int = FAILED_STATUS,
            requestId: String? = null,
        ): WowProblemException = WowProblemException(
            when {
                result?.status == CommandResult.Status.UNKNOWN -> FrameworkCodes.COMMAND_UNKNOWN
                result?.status == CommandResult.Status.REJECTED && !result.isSettlingRejection() ->
                    FrameworkCodes.COMMAND_UNKNOWN
                else -> result?.error?.code ?: FrameworkCodes.COMMAND_FAILED
            },
            status,
            RetryAdvice.SAME_REQUEST,
            null,
            message,
            result,
            cause,
            violations = emptyList(),
            relayed = false,
            challenges = emptyList(),
            requestId = requestId,
        )

        /** No call client: every call fails, naming the configuration it lacks. */
        @JvmField
        val NONE: CommandCalls = CommandCalls { command ->
            throw failure(
                "No client calls ${command.ref.type.context} synchronously for ${command.id}: give the host its " +
                    "internal address, ${peerContextKey(command.ref.type.context)}.url.",
            )
        }
    }
}

/**
 * Whether this rejected [CommandResult] settles its command for an internal caller: answered inside the aggregate's
 * lane ([Stage.COMMITTED] or [Stage.HANDLED]), or [FrameworkCodes.COMMAND_REQUEST_VOIDED] at any hop. A rejection at
 * [Stage.ACCEPTED] or [Stage.UNKNOWN] is unproven and never settles an earlier attempt (#11185, #11059).
 */
@InternalWowApi
fun CommandResult.isSettlingRejection(): Boolean =
    status == CommandResult.Status.REJECTED && (
        hop.stage == Stage.COMMITTED ||
            hop.stage == Stage.HANDLED ||
            error?.code == FrameworkCodes.COMMAND_REQUEST_VOIDED
        )

/**
 * Whether this result, of a command that did not succeed, is the command's own and no further than its commit: at
 * [Stage.ACCEPTED] or [Stage.COMMITTED], its `commandId` its `correlationId`. A refusal there says that the command
 * committed nothing. Elsewhere the command has committed, or may have: a handler of its commit failed or refused, a
 * command a saga derived from it did, or a newer target names a stage this node does not know. That holds whatever the
 * error's code: a [FrameworkCodes.COMMAND_REQUEST_VOIDED] there speaks of the derived command's request.
 */
@InternalWowApi
fun CommandResult.endsBeforeCommit(): Boolean =
    commandId == correlationId && (hop.stage == Stage.ACCEPTED || hop.stage == Stage.COMMITTED)
