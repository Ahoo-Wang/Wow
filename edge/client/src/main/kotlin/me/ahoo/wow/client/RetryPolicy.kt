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

package me.ahoo.wow.client

import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.manifest.FrameworkErrors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

/**
 * How often a client sends a request again that a peer answered with a problem a retry may get past,
 * each time after the `Retry-After` the peer answered with, else after [backoff] doubled at each attempt (capped at
 * `maxOf(maxRetryAfter, backoff)` when [maxRetryAfter] is positive):
 *
 * - a 429 (`wow.command.busy`, `wow.query.busy`), when its `Retry-After` is at most [maxRetryAfter]; a peer that asks
 *   for a longer wait is not retried, its problem is the caller's;
 * - a command's problem that keeps the request id (`wow.command.unknown`, `wow.storage.unavailable`,
 *   `wow.node.closing`, `wow.node.starting`, `wow.command.contended`, ...): sent again with the same
 *   `Wow-Request-Id`, so the peer answers a command that did commit as the duplicate it is;
 * - a connection that could not be made: nothing was sent.
 *
 * Never a 504 (`wow.wait.timeout`, whose command may have committed and goes on; `wow.query.timeout`), nor a
 * gateway's bare 5xx other than a 503 (whether its node took the request is unknown: the caller's to send again, with
 * the same request id), nor an answer too large to read, nor any other problem. At most [maxAttempts] attempts in all;
 * 1 never retries ([NONE]).
 */
@Poko
class RetryPolicy private constructor(
    val maxAttempts: Int,
    val maxRetryAfter: Duration,
    val backoff: Duration,
) {
    init {
        require(maxAttempts >= 1) { "A request is attempted at least once." }
        require(!maxRetryAfter.isNegative()) { "The longest Retry-After honored is not negative." }
        require(backoff.isPositive()) { "The backoff of a retry is positive." }
    }

    /**
     * How long to wait before attempt [attempt] + 1 (the first retry after attempt 1), [retryAfter] the peer asked for;
     * null when no attempt is left or the peer asked for longer than [maxRetryAfter]. Without [retryAfter], [backoff]
     * doubles at each attempt and is capped at `maxOf(maxRetryAfter, backoff)` when [maxRetryAfter] is positive (so
     * `maxRetryAfter == Duration.ZERO` refuses peer `Retry-After` without collapsing backoff to zero, and a positive
     * `maxRetryAfter` below `backoff` never drops below the initial [backoff]).
     */
    internal fun delayBefore(attempt: Int, retryAfter: Duration?): Duration? = when {
        attempt >= maxAttempts -> null
        retryAfter != null -> retryAfter.takeIf { it <= maxRetryAfter }
        else -> {
            val wait = backoff * (1 shl (attempt - 1).coerceAtMost(MAX_SHIFT))
            if (maxRetryAfter.isPositive()) wait.coerceAtMost(maxOf(maxRetryAfter, backoff)) else wait
        }
    }

    companion object {
        private const val MAX_SHIFT = 10

        /**
         * The error catalog's defaults, which the TypeScript client's resumes share: five attempts, a `Retry-After` of
         * up to 5 seconds honored, 200 milliseconds doubled without one ([FrameworkErrors.RETRY_ATTEMPTS],
         * [FrameworkErrors.RETRY_MAX_WAIT_SECONDS], [FrameworkErrors.RETRY_BACKOFF_MILLIS]).
         */
        @JvmField
        val DEFAULT: RetryPolicy = RetryPolicy(
            FrameworkErrors.RETRY_ATTEMPTS,
            FrameworkErrors.RETRY_MAX_WAIT_SECONDS.seconds,
            FrameworkErrors.RETRY_BACKOFF_MILLIS.milliseconds,
        )

        /** One attempt: every problem is the caller's. */
        @JvmField
        val NONE: RetryPolicy = RetryPolicy(1, Duration.ZERO, 200.milliseconds)

        /** A policy of the given bounds; each left out is as in [DEFAULT]. */
        @JvmStatic
        @JvmOverloads
        fun of(
            maxAttempts: Int = DEFAULT.maxAttempts,
            maxRetryAfter: Duration = DEFAULT.maxRetryAfter,
            backoff: Duration = DEFAULT.backoff,
        ): RetryPolicy = RetryPolicy(maxAttempts, maxRetryAfter, backoff)

        /** A policy of the given bounds, its times given as [java.time.Duration]s. */
        @JvmStatic
        fun of(maxAttempts: Int, maxRetryAfter: java.time.Duration, backoff: java.time.Duration): RetryPolicy =
            RetryPolicy(maxAttempts, maxRetryAfter.toKotlinDuration(), backoff.toKotlinDuration())
    }
}
