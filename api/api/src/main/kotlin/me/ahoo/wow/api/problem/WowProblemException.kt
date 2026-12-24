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

package me.ahoo.wow.api.problem

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Violation
import kotlin.time.Duration

/**
 * A request Wow did not carry out for a reason of its code: the [code] (`wow.command.busy`, `wow.storage.unavailable`,
 * `wow.query.invalid`, ...), the HTTP [status] it is answered with (problem+json), the command's [result] when it had
 * one, what a retry may do ([retry], after [retryAfter]), as the error catalog says of the code, and the fields the
 * request broke ([violations]), each with its path, code and message. The same failure is the same exception in
 * process and over HTTP: each boundary maps its own errors to it once.
 */
class WowProblemException @InternalWowApi constructor(
    val code: String,
    val status: Int,
    val retry: RetryAdvice,
    val retryAfter: Duration?,
    message: String,
    val result: CommandResult?,
    cause: Throwable?,
    /**
     * The fields the request broke, a problem's `violations`: a peer's answer's, as the client read it, or those an
     * application's [ProblemMapper] gives; none by default.
     */
    val violations: List<Violation>,
    /**
     * Whether this problem came from a downstream peer's HTTP answer rather than being raised locally by this service.
     */
    @InternalWowApi
    val relayed: Boolean,
    /**
     * The `WWW-Authenticate` challenges of a peer's HTTP answer, every line, as the client read them (RFC 9110: a 401
     * carries at least one), so whoever answers its own caller with this problem can send them on; none for a local
     * problem.
     */
    @InternalWowApi
    val challenges: List<String>,
    /**
     * The request id (`Wow-Request-Id`) of the command this answers, as the client sent it over HTTP, whether the
     * request named it or the client drew it: a retry with [RetryAdvice.SAME_REQUEST] names it. The [result]'s may be
     * another, that of a command a saga derived.
     *
     * Null for a command that did not go over HTTP (in process, or through a peer's command topic), where the
     * [result] tells the id only when it speaks of the command itself; and for a query or a saga's call. A command not
     * sent, as the Manifest that describes its peer could not be read, has the one its request named, else null.
     *
     * One that starts with `wow:` is derived, for a command that a service route or a decide function sent without
     * one. The peer refuses a request that names it (400): repeat the whole call or decision under its own request
     * id (`Wow-Request-Id`), which derives this one again. Under a new one it sends another command, and both may
     * commit.
     */
    val requestId: String? = null,
) : RuntimeException(message, cause) {
    /** A local problem raised by this service (not [relayed] from a downstream peer's HTTP answer). */
    @JvmOverloads
    constructor(
        code: String,
        status: Int,
        retry: RetryAdvice,
        retryAfter: Duration?,
        message: String,
        result: CommandResult? = null,
        cause: Throwable? = null,
        violations: List<Violation> = emptyList(),
    ) : this(code, status, retry, retryAfter, message, result, cause, violations, relayed = false, challenges = emptyList())

    /** Whether a retry may get past it ([RetryAdvice.NONE] is not). */
    val retryable: Boolean get() = retry != RetryAdvice.NONE
}

/**
 * What a retry of a request answered with an error may do, as the error catalog declares it for the error's code and
 * every problem carries it (`retry`, with `Retry-After` when a retry may get past it). On the wire, lower-kebab:
 * `none`, `same-request`, `new-request`.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class RetryAdvice {
    /** A retry fails alike: the request, or the state it meets, must change first. */
    NONE,

    /**
     * Send it again with the same request id (`Wow-Request-Id`): a command that did commit is then answered as the
     * duplicate it is, so a retry never commits it twice.
     */
    SAME_REQUEST,

    /** Send it again as it is, a new request: nothing was done that a retry could repeat. */
    NEW_REQUEST,
}
