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

import kotlinx.coroutines.TimeoutCancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.StorageTimeoutException
import kotlin.time.Duration

/**
 * A command's decision did not finish in time, and the command committed nothing: its decide function and after hooks
 * ran past their bound (the aggregate type's `decide-timeout`, [DecideSlot]) and were ended ([bounded]); a store stopped
 * one of their statements at its time limit, or a query they made ran out of its time ([FrameworkCodes.QUERY_TIMEOUT],
 * in process or from a peer); a call one of them bounded with `withTimeout` did not answer in time; or the state to
 * decide on, a long history, did not load within `wow.log.read-timeout` while the log kept answering ([load], #10696).
 * The caller is answered `wow.command.decide-timeout` (504): nothing was committed, so the same request may be sent
 * again, though what the decision did outside the log (a call to another system) may have been done. A subscription
 * retries it, then parks it, as any failure; the command intake takes one its bound ended for its aggregate's own
 * failure.
 *
 * Never the caller's own cancellation, which the kernel lets through as it is (#8484).
 */
@InternalWowApi
class DecideTimeoutException private constructor(
    message: String,
    cause: Throwable?,
    /** Whether the decision's bound ended it: it hung, rather than met a time limit of what it called. */
    val bounded: Boolean,
) : RuntimeException(message, cause) {
    @InternalWowApi
    companion object {
        /** The decision of [command] ran its [timeout] and was ended. */
        fun bound(command: Class<*>, timeout: Duration): DecideTimeoutException = DecideTimeoutException(
            "The decide function and after hooks of ${command.simpleName} ran past their bound of $timeout and were " +
                "ended; the command committed nothing. A decision that legitimately runs longer is given its " +
                "aggregate's decide-timeout.",
            null,
            bounded = true,
        )

        /** A store stopped a statement of [command]'s [function] at its time limit ([cause]). */
        fun store(command: Class<*>, function: String, cause: StorageTimeoutException): DecideTimeoutException =
            DecideTimeoutException(
                "A store stopped a statement of the $function of ${command.simpleName} at its time limit; the " +
                    "command committed nothing.",
                cause,
                bounded = false,
            )

        /** A query of [command]'s [function] ran out of its time ([cause], [FrameworkCodes.QUERY_TIMEOUT]). */
        fun query(command: Class<*>, function: String, cause: WowProblemException): DecideTimeoutException =
            DecideTimeoutException(
                "A query of the $function of ${command.simpleName} ran out of its time; the command committed " +
                    "nothing.",
                cause,
                bounded = false,
            )

        /**
         * A call [command]'s [function] bounded with `withTimeout` did not answer in time ([cause]) while its caller
         * still waited.
         */
        fun own(command: Class<*>, function: String, cause: TimeoutCancellationException): DecideTimeoutException =
            DecideTimeoutException(
                "The $function of ${command.simpleName} was cancelled by a timeout of its own while its caller " +
                    "waits: ${cause.message}. A call it bounds with withTimeout that does not answer in time fails " +
                    "the command; catch the TimeoutCancellationException to answer otherwise.",
                cause,
                bounded = false,
            )

        /**
         * Loading [ref]'s state for a command ran past `wow.log.read-timeout` ([timeout]) at version [reached] while
         * the log was still answering (#10696). Carries no cause: the underlying overrun is a
         * [me.ahoo.wow.spi.StorageUnavailableException], which [FailureClassification] would otherwise classify as
         * systemic.
         */
        fun load(ref: AggregateRef, reached: Int, timeout: Duration): DecideTimeoutException = DecideTimeoutException(
            "Loading the state of $ref ran past wow.log.read-timeout ($timeout) at version $reached while the log " +
                "was answering; the command committed nothing.",
            cause = null,
            bounded = false,
        )

        /** [thrown], a failure of [command]'s [function], as a decision that did not finish in time; null if not. */
        fun of(thrown: Throwable, command: Class<*>, function: String): DecideTimeoutException? = when {
            thrown is StorageTimeoutException -> store(command, function, thrown)
            thrown is WowProblemException && thrown.code == FrameworkCodes.QUERY_TIMEOUT ->
                query(command, function, thrown)
            else -> null
        }
    }
}
