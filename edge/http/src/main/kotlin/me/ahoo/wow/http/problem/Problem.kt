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

package me.ahoo.wow.http.problem

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.problemBytesResponse
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.web.reactive.function.server.ServerResponse
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An RFC 9457 problem as the public port writes it: `type` is `urn:wow:error:<code>`, the
 * extension members are [code], what a retry may do ([retry], with `Retry-After` when a retry may get past it), [violations],
 * the whole [result] of a command that has a ref, the aggregate's [version] the problem answered, and the [extensions]
 * of its rejection, each a member of its own name; one without a value, or with the name of a member above (`retry`
 * and `version` among them, even on a problem without one) or of RFC 9457's `instance`, is left out. A domain's
 * extensions, a rejection's or a service route refusal's, also leave out the names Wow keeps for members of its own
 * (`requestId`, `traceId`, `errors`; [domainExtensions]).
 *
 * An error answered before a command has a ref (401, a malformed header, a missing route, 406, 415) carries no
 * [result]. One that is only HTTP's (a missing route, 406, 415) has no Wow code: its type is `about:blank`, as RFC 9457
 * says of a problem that is the status alone.
 */
class Problem @InternalWowApi constructor(
    val status: Int,
    val title: String,
    val detail: String?,
    val code: String?,
    val violations: List<Violation> = emptyList(),
    val result: CommandResult? = null,
    val extensions: Map<String, Any?> = emptyMap(),
    retryAfter: Duration? = null,
    /**
     * The aggregate's version the problem answered, the one meaning of the `version` member: a rejection's (the
     * version its events reached, else the one the decision saw: the next `If-Match`; none for a creation's), or the
     * current version a state read below its minimum version was answered with; null for any other problem.
     */
    val version: Int? = null,
    retry: RetryAdvice? = null,
) {
    /**
     * What a retry may do, the `retry` member: as given, else as the error catalog declares it for [code]
     * ([FrameworkErrors.ALL]); none for a code the catalog does not list, a domain's among them.
     */
    val retry: RetryAdvice = retry ?: code?.let { FrameworkErrors.BY_CODE[it]?.retry } ?: RetryAdvice.NONE

    /**
     * How long after which the request may be retried, written as `Retry-After` (not a member of the body) when a
     * [retry] may get past it ([retryAfterHeader]): as given, else the catalog's for [code]; the type of
     * [me.ahoo.wow.api.problem.WowProblemException.retryAfter].
     */
    val retryAfter: Duration? = retryAfter
        ?: (code?.let { FrameworkErrors.BY_CODE[it]?.retryAfter } ?: FrameworkErrors.RETRY_AFTER_SECONDS)
            .seconds.takeIf { this.retry != RetryAdvice.NONE }

    /**
     * The `Retry-After` the response carries, in whole seconds rounded up (`Retry-After` takes no fraction): [retryAfter],
     * when a [retry] may get past the problem.
     */
    val retryAfterHeader: Long?
        get() = retryAfter?.let { ceil(it.inWholeMilliseconds / MILLIS_PER_SECOND).toLong() }
            .takeIf { retry != RetryAdvice.NONE }

    /** `urn:wow:error:<code>`, or `about:blank` without a code. */
    val type: String get() = code?.let { TYPE_PREFIX + it } ?: ABOUT_BLANK

    /** The members as written: those without a value are left out. */
    fun members(): Map<String, Any> = buildMap {
        put("type", type)
        put("title", title)
        put("status", status)
        detail?.let { put("detail", it) }
        code?.let { put("code", it) }
        put(RETRY, WireNames.of(retry))
        if (violations.isNotEmpty()) {
            put("violations", violations)
        }
        result?.let { put("result", it) }
        version?.let { put(VERSION, it) }
        extensions.forEach { (name, value) ->
            if (value != null && name !in this && name !in RESERVED) {
                put(name, value)
            }
        }
    }

    /** This problem as a response, with `Retry-After` when a retry may get past it ([retryAfterHeader]). */
    suspend fun respond(): ServerResponse = toResponse()

    /** Synchronous counterpart of [respond] for hot-path filters and pre-serialized responses. */
    internal fun toResponse(
        extraHeaderName: String? = null,
        extraHeaderValue: String? = null,
    ): ServerResponse {
        val retryAfterSeconds = retryAfterHeader
        return problemBytesResponse(
            statusCode = HttpStatusCode.valueOf(status),
            body = body(),
            extraHeaderName = if (retryAfterSeconds != null) HttpHeaders.RETRY_AFTER else null,
            extraHeaderValue = retryAfterSeconds?.toString(),
            secondHeaderName = extraHeaderName,
            secondHeaderValue = extraHeaderValue,
        )
    }

    /** The body [respond] writes: [members] as JSON, for a writer of its own status and headers. */
    fun body(): ByteArray = HttpJson.write(members())

    override fun equals(other: Any?): Boolean =
        this === other || other is Problem && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "Problem(" +
        "status=$status, title=$title, detail=$detail, code=$code, violations=$violations, result=$result, " +
        "extensions=$extensions, retryAfter=$retryAfter, version=$version, retry=$retry)"

    private fun valueFields(): List<Any?> = listOf(
        status,
        title,
        detail,
        code,
        violations,
        result,
        extensions,
        retryAfter,
        version,
        retry,
    )

    /** This Problem with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        status: Int = this.status,
        title: String = this.title,
        detail: String? = this.detail,
        code: String? = this.code,
        violations: List<Violation> = this.violations,
        result: CommandResult? = this.result,
        extensions: Map<String, Any?> = this.extensions,
        retryAfter: Duration? = this.retryAfter,
        version: Int? = this.version,
        retry: RetryAdvice = this.retry,
    ): Problem = Problem(status, title, detail, code, violations, result, extensions, retryAfter, version, retry)

    companion object {
        /** A Problem of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            status: Int,
            title: String,
            detail: String?,
            code: String?,
            violations: List<Violation> = emptyList(),
            result: CommandResult? = null,
            extensions: Map<String, Any?> = emptyMap(),
            retryAfter: Duration? = null,
            version: Int? = null,
        ): Problem = Problem(status, title, detail, code, violations, result, extensions, retryAfter, version)

        const val TYPE_PREFIX: String = "urn:wow:error:"

        private const val MILLIS_PER_SECOND = 1000.0
        const val ABOUT_BLANK: String = "about:blank"

        /** The member of the aggregate's version the problem answered ([version]). */
        const val VERSION: String = "version"

        /** The member of what a retry may do ([retry]). */
        const val RETRY: String = "retry"

        /** The names no extension takes, even on a problem without their member: every member a problem writes. */
        private val RESERVED: Set<String> = setOf(
            "type",
            "title",
            "status",
            "detail",
            "code",
            RETRY,
            "violations",
            "result",
            VERSION,
            INSTANCE,
        )

        /**
         * The names Wow keeps for members of its own besides [RESERVED]: CoSec's refusals, as Wow writes them, carry
         * `requestId` and `traceId` among their extensions, and `errors` is kept for Wow.
         */
        private val KEPT: Set<String> = setOf("requestId", "traceId", "errors")

        /**
         * A domain's [extensions], a rejection's or a service route refusal's, without the names a problem writes or
         * Wow keeps ([RESERVED], [KEPT]): a domain's value is never read as a member of Wow's.
         */
        internal fun domainExtensions(extensions: Map<String, Any?>): Map<String, Any?> =
            extensions.filterKeys { it !in RESERVED && it !in KEPT }

        /** RFC 9457's member that names the occurrence, which no extension takes. */
        private const val INSTANCE: String = "instance"

        /** A problem that is the HTTP [status] alone. */
        fun ofStatus(status: HttpStatus, detail: String? = null): Problem =
            Problem(status.value(), status.reasonPhrase, detail, null)

        /**
         * The problem a route answers an unexpected [failure] with: a store that is unavailable
         * is 503 `wow.storage.unavailable` with `Retry-After`, a body larger than the codecs take is 413, and anything
         * else a 500 that says nothing of its cause, which the route logs. Never Spring's bare error page.
         */
        fun ofFailure(failure: Throwable): Problem {
            if (causesOf(failure).any { it is StorageUnavailableException }) {
                val retryAfter = causesOf(failure)
                    .firstNotNullOfOrNull { (it as? StorageBusyException)?.retryAfter }
                    ?.takeIf { it >= 1.milliseconds }
                // The code's title, the same for every occurrence (RFC 9457), never the status's reason phrase.
                return Problem(
                    HttpStatus.SERVICE_UNAVAILABLE.value(),
                    FrameworkErrors.TITLES.getValue(FrameworkCodes.STORAGE_UNAVAILABLE),
                    STORAGE_UNAVAILABLE,
                    FrameworkCodes.STORAGE_UNAVAILABLE,
                    retryAfter = retryAfter,
                )
            }
            return tooLargeProblem(failure)
                ?: ofStatus(HttpStatus.INTERNAL_SERVER_ERROR, "The request failed with an unexpected error.")
        }

        private const val STORAGE_UNAVAILABLE: String = "The storage is unavailable."
    }
}

/**
 * The 413 problem of a request whose body is larger than the codecs take in memory
 * (`spring.http.codecs.max-in-memory-size`), when [failure] is that ([DataBufferLimitException], or caused
 * by one); null for any other failure.
 */
internal fun tooLargeProblem(failure: Throwable): Problem? =
    causesOf(failure).firstOrNull { it is DataBufferLimitException }?.let { tooLargeProblem() }

/** The 413 problem of a request whose body is larger than the codecs take, a problem of its status alone. */
internal fun tooLargeProblem(): Problem =
    Problem.ofStatus(HttpStatus.valueOf(CONTENT_TOO_LARGE), "The request body is larger than this server takes.")

private const val CONTENT_TOO_LARGE = 413

/**
 * Answers a request with [problem] from wherever it is found out, before the command has a ref; caught by the route
 * and written as its response.
 */
internal class ProblemException(
    val problem: Problem
) : RuntimeException(problem.detail ?: problem.title, null, false, false)
