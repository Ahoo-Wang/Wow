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

package me.ahoo.wow.platform.console.relay

import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.manifest.FrameworkErrors
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono

/**
 * Public-API RFC 9457 `application/problem+json` builders for platform relays, preserving `Retry-After` headers
 * declared by [FrameworkErrors].
 */
object RelayProblems {
    /** Creates a [Problem] for a framework error [code] with its catalog status and title. */
    fun ofCode(code: String, detail: String, violations: List<Violation> = emptyList()): Problem {
        val error = FrameworkErrors.BY_CODE.getValue(code)
        val title = FrameworkErrors.TITLES.getValue(code)
        return Problem.of(error.status, title, detail, code, violations = violations)
    }

    /** Creates a status-only [Problem] with `type = about:blank`. */
    fun ofStatus(status: HttpStatus, detail: String): Problem = Problem.ofStatus(status, detail)

    /** Writes [problem] as an `application/problem+json` response, setting `Retry-After` when applicable. */
    fun respond(problem: Problem, extraHeaders: (HttpHeaders) -> Unit = {}): Mono<ServerResponse> {
        val builder = ServerResponse.status(problem.status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .headers { headers ->
                problem.retryAfterHeader?.let { headers.set(HttpHeaders.RETRY_AFTER, it.toString()) }
                extraHeaders(headers)
            }
        return builder.bodyValue(problem.body())
    }

    /** Answers a request with the catalog [Problem] for [code]. */
    fun respondCode(
        code: String,
        detail: String,
        violations: List<Violation> = emptyList(),
    ): Mono<ServerResponse> = respond(ofCode(code, detail, violations))

    /** Answers a request with a status-only [Problem] for [status]. */
    fun respondStatus(status: HttpStatus, detail: String): Mono<ServerResponse> =
        respond(ofStatus(status, detail))
}
