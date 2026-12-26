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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.spi.truncateUtf16
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.net.http.HttpHeaders
import java.time.Instant
import java.time.ZonedDateTime
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.format.SignStyle
import java.time.temporal.ChronoField
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A problem a peer answered with (RFC 9457): its HTTP [status], its Wow [code] (none for one
 * that is only HTTP's, or a body that is no problem, such as a proxy's), its [detail], the command's [result] when it
 * had a ref, what a [retry] may do and after how long ([retryAfter], its `Retry-After`), and the aggregate's [version]
 * it answered: a rejection's, or the current one a state read of a minimum version was answered with
 * (`wow.query.min-version-not-reached`). A failure the client's transport met itself (no node reached, a connection
 * lost) is one too, of a catalog code, with that failure as its [cause].
 */
@InternalWowApi
class PeerProblem(
    val status: Int,
    val code: String?,
    val detail: String?,
    val result: CommandResult?,
    val retry: RetryAdvice,
    val retryAfter: Duration?,
    val version: Int? = null,
    val cause: Throwable? = null,
    /** The problem's `title`; null when it has none. */
    val title: String? = null,
    /** The problem's `violations`: the fields a request broke. */
    val violations: List<Violation> = emptyList(),
    /** The problem's other members, those RFC 9457 and Wow do not name, each by its name. */
    val extensions: Map<String, Any?> = emptyMap(),
    /** The answer's `WWW-Authenticate` challenges, every line; none when it had none. */
    val challenges: List<String> = emptyList(),
    /**
     * The [code] where the problem shows that a Wow service wrote it, at any status: below 500 [code] may be a
     * gateway's own, as on a 404 `NOT_FOUND` for a route it does not pass on, and this is null then, as it is where the
     * service passed on a peer's status alone (`http.404`) (#10541).
     */
    val serviceCode: String? = code,
    /**
     * Whether the problem carried a JSON object `result` that this client could not read (malformed or of a later
     * format): its outcome may have committed and never settles an earlier attempt unless
     * [FrameworkCodes.COMMAND_REQUEST_VOIDED] settles it alone.
     */
    val resultUnreadable: Boolean = false,
    private val suppressedFailures: List<Throwable> = emptyList(),
    /** Parsed `Wow-Freshness` header carried by this response (e.g. a `single` 404), else [ReadFreshness.UNKNOWN]. */
    val freshness: ReadFreshness = ReadFreshness.UNKNOWN,
) {
    /**
     * Whether the client sends a command answered so again itself, with its request id: never a 504, nor a gateway's
     * bare 5xx ([fromGateway]), nor an answer too large to read, which would be as large again. A wait that timed out
     * (`wow.wait.timeout`) keeps its [retry], which tells the caller that sending the command again with the same
     * request id is safe; whether it committed is unknown, so the caller decides, not the client.
     */
    val retriesCommand: Boolean
        get() = retry == RetryAdvice.SAME_REQUEST && status != GATEWAY_TIMEOUT && !fromGateway &&
            cause !is ResponseTooLargeException

    /**
     * Whether this is a 5xx other than 503 with a body that is no Wow problem, a gateway's own (an ingress's, a load
     * balancer's, a CDN's): it does not say whether the node behind the gateway took the request, nor whether it is
     * still running it (#6810).
     */
    internal val fromGateway: Boolean get() = code == null && status >= INTERNAL_ERROR && status != UNAVAILABLE

    /**
     * Whether the node refused the request before handling it, so another node of the peer may take it:
     * a 503 carrying Wow's own code of a node that is shutting down, starting, or on standby, or a 404
     * `wow.route.not-found` from a node that does not serve a reserved internal route yet during a rolling update.
     * A bare 503, or a gateway's, is no proof that nothing ran.
     */
    val refusedBeforeHandling: Boolean
        get() = (status == UNAVAILABLE && code in REFUSED_BEFORE_HANDLING) ||
            (status == NOT_FOUND && code == FrameworkCodes.ROUTE_NOT_FOUND)

    /**
     * Whether this answer says what came of an earlier attempt of its command, sent under the same request id: only one
     * from where the command was handled does (#10749), a [result] past [Stage.ACCEPTED], a 403 too, as the request id is
     * looked up there; so does one of a command a saga derived from it, at whatever hop, as the commit it was derived
     * from stands. Admission refuses a command before that, at `ACCEPTED`: an authorizer without looking the request id
     * up, a validator or a transformer once no commit was found that the caller may hear of (#10852, #10876), which an
     * attempt still running may yet make. An edge, a gateway or a route that threw answers without a result. Whatever
     * its status, such an answer speaks of this attempt alone, but for [FrameworkCodes.COMMAND_REQUEST_VOIDED], which
     * says that no attempt commits. A [retry] of the same request leaves the outcome open, as does a failure by a code,
     * a status or a stage of a newer peer. The TypeScript client holds the same table of answers
     * (`settled-commands.json`).
     */
    internal val tellsOutcome: Boolean get() = tells(code, retry, result)

    /**
     * Whether the attempt answered so may have been carried out itself: a readable [result] decides first; else
     * [FrameworkCodes.COMMAND_REQUEST_VOIDED] settles as not committed; else an unreadable object result
     * ([resultUnreadable]) leaves it open; else an outcome its service does not know or that outran the wait, a parked
     * subscription, a failure by a code of a newer peer, or a 5xx without a code of the service's. Any other answer
     * says that this attempt committed nothing: a refusal, a busy or closing node, a store out of reach, contended
     * writers. The other half of [tellsOutcome], in the same table.
     */
    internal val mayHaveCommitted: Boolean
        get() = when {
            result != null -> leavesOpen(code, result)
            code == FrameworkCodes.COMMAND_REQUEST_VOIDED -> false
            resultUnreadable -> true
            code in LEFT_OPEN -> true
            else -> status >= INTERNAL_ERROR && (serviceCode == null || isLater(code))
        }

    /**
     * Whether a query answered so is run again: a retry may get past it, a query repeating nothing; but a state read
     * below its minimum version, which the peer already waited for, is the caller's to wait for again
     * ([me.ahoo.wow.api.read.MinVersionNotReachedException]); and so is a gateway's bare 5xx ([fromGateway]):
     * a query that outran the gateway would run as long again.
     */
    val retriesQuery: Boolean
        get() = retry != RetryAdvice.NONE && code != FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED && !fromGateway

    /** This problem with [failure] attached as a suppressed failure on the exception [exception] creates (#11022). */
    internal fun suppressing(failure: Throwable): PeerProblem = PeerProblem(
        status = status,
        code = code,
        detail = detail,
        result = result,
        retry = retry,
        retryAfter = retryAfter,
        version = version,
        cause = cause,
        title = title,
        violations = violations,
        extensions = extensions,
        challenges = challenges,
        serviceCode = serviceCode,
        resultUnreadable = resultUnreadable,
        suppressedFailures = suppressedFailures + failure,
    )

    /**
     * The exception of this problem for [what] was asked: a [CommandRejectedException] for a command's rejection,
     * else a [WowProblemException] with its [violations], its code the service's ([serviceCode]), else the status alone
     * (`http.<status>`): a gateway's own [code] stays in the message, as whoever passes the exception on answers its
     * code as one of its own (#10541). Either names [requestId], the one a command was sent with (#10682). The message
     * of a failure the client met itself ([cause]) names no HTTP status: no peer answered with one.
     */
    fun exception(what: String, requestId: String? = null): RuntimeException {
        if (result?.status == CommandResult.Status.REJECTED) {
            return CommandRejectedException(result, requestId).apply { suppressedFailures.forEach(::addSuppressed) }
        }
        val how = if (cause == null) "was answered HTTP $status" else "ended as"
        val message = "$what $how${code?.let { " $it" }.orEmpty()}" +
            detail?.let { ": $it" }.orEmpty()
        return WowProblemException(
            serviceCode ?: "http.$status",
            status,
            retry,
            retryAfter,
            message,
            result,
            cause,
            violations,
            relayed = true,
            challenges = challenges,
            requestId = requestId,
        ).apply { suppressedFailures.forEach(::addSuppressed) }
    }

    @InternalWowApi
    companion object {
        internal const val NOT_FOUND: Int = 404
        const val TOO_MANY_REQUESTS: Int = 429
        internal const val INTERNAL_ERROR: Int = 500
        internal const val BAD_GATEWAY: Int = 502
        const val UNAVAILABLE: Int = 503
        const val GATEWAY_TIMEOUT: Int = 504

        /** The codes of a node that refused a request before handling it: shutting down, starting, or on standby. */
        private val REFUSED_BEFORE_HANDLING =
            setOf(FrameworkCodes.NODE_CLOSING, FrameworkCodes.NODE_STARTING, FrameworkCodes.NODE_STANDBY)

        /** The ends of a command, and the stages it is handled at, that this client knows: a newer peer's say nothing. */
        private val ENDED = setOf(CommandResult.Status.REJECTED, CommandResult.Status.FAILED)
        private val HANDLED = setOf(Stage.COMMITTED, Stage.HANDLED)

        /** The codes that leave a command open, or hold it back, and the stages up to its commit ([mayHaveCommitted]). */
        private val LEFT_OPEN =
            setOf(FrameworkCodes.COMMAND_UNKNOWN, FrameworkCodes.WAIT_TIMEOUT, FrameworkCodes.SUBSCRIPTION_PARKED)
        private val BEFORE_HANDLERS = setOf(Stage.ACCEPTED, Stage.COMMITTED)

        /** Whether [code] is a framework one this client does not know: a newer peer's. */
        private fun isLater(code: String?): Boolean =
            code != null && code.startsWith(FrameworkCodes.PREFIX) && code !in FrameworkErrors.BY_CODE

        private fun failedByLater(code: String?, result: CommandResult): Boolean =
            result.status == CommandResult.Status.FAILED && isLater(code)

        private fun leavesOpen(code: String?, result: CommandResult): Boolean =
            code in LEFT_OPEN || result.status !in ENDED || result.hop.stage !in BEFORE_HANDLERS ||
                result.commandId != result.correlationId || failedByLater(code, result)

        /** [PeerProblem.mayHaveCommitted] of a [result] a stream emits. */
        internal fun mayHaveCommitted(result: CommandResult): Boolean = leavesOpen(result.error?.code, result)

        /** Whether [result] is of a command that was past admission, or of one derived from its commit. */
        private fun pastAdmission(result: CommandResult): Boolean =
            result.hop.stage in HANDLED || result.commandId != result.correlationId

        private fun tells(code: String?, retry: RetryAdvice, result: CommandResult?): Boolean {
            if (code == FrameworkCodes.COMMAND_REQUEST_VOIDED) return true
            if (retry == RetryAdvice.SAME_REQUEST || result == null) return false
            return result.status in ENDED && pastAdmission(result) && !failedByLater(code, result)
        }

        /** [PeerProblem.tellsOutcome] of a [result] a stream emits: one past admission that succeeded, else as its problem. */
        internal fun tellsOutcome(result: CommandResult): Boolean {
            if (result.status == CommandResult.Status.SUCCEEDED) return result.hop.stage != Stage.ACCEPTED
            val code = result.error?.code
            return tells(code, FrameworkErrors.BY_CODE[code]?.retry ?: RetryAdvice.NONE, result)
        }

        /** The problem of the catalog [code] the client met itself, said as [detail], from [cause], [result] read. */
        fun of(code: String, detail: String, cause: Throwable, result: CommandResult? = null): PeerProblem {
            val error = checkNotNull(FrameworkErrors.BY_CODE[code]) { "$code is no code of the error catalog." }
            val retryAfter = error.retryAfter?.seconds
            return PeerProblem(error.status, code, detail, result, error.retry, retryAfter, cause = cause)
        }

        /**
         * The problem of a peer's answer, line, or event past the client's size bound (#7792), which the client does not
         * ask for again: a query's is a non-retryable 502; a command's says nothing of its outcome, which is unknown
         * (#10452).
         */
        internal fun tooLarge(kind: Exchange, failure: ResponseTooLargeException): PeerProblem {
            if (kind != Exchange.QUERY) {
                val unknown = "${failure.message} Whether the command committed is unknown."
                return of(FrameworkCodes.COMMAND_UNKNOWN, unknown, failure)
            }
            return PeerProblem(
                status = BAD_GATEWAY,
                code = FrameworkCodes.QUERY_FAILED,
                detail = failure.message,
                result = null,
                retry = RetryAdvice.NONE,
                retryAfter = null,
                cause = failure,
            )
        }
    }
}

/**
 * Reads problems as a Wow server writes them: what a retry may do is the problem's `retry` member, which every problem
 * carries (the error catalog's for its code when it lacks one), its wait the `Retry-After` it came with, else the
 * catalog's. A body that is no Wow problem (a proxy's, a gateway's) may be retried with the same request id when it is
 * a 503 or a 429, which nothing behind it handled, or any other 5xx: the gateway does not say whether the node behind
 * it took the request and committed it (a 502's node may have failed mid-answer, a 504's may still be running it), and
 * the same request id is safe either way, a command that did commit answered as the duplicate it is (#6810). Any other
 * status of such a body is [RetryAdvice.NONE].
 */
@InternalWowApi
object Problems {
    private const val MAX_DETAIL = 512

    /** The problem of a response of [status] with [headers] and [body], whatever its body holds. */
    fun read(status: Int, headers: HttpHeaders, body: ByteArray): PeerProblem {
        val node = try {
            ClientJson.mapper.readTree(body)?.takeIf { it.isObject }
        } catch (_: JacksonException) {
            null
        }
        val resultNode = node?.get("result")?.takeIf { it.isObject }
        val result = resultNode?.let(::resultOf)
        val resultUnreadable = resultNode != null && result == null
        val written = node?.let(::writtenCodeOf)
        // On a 5xx or a 429 a gateway's own code is none; at any other status it is what the body names.
        val undecided = status >= PeerProblem.INTERNAL_ERROR || status == PeerProblem.TOO_MANY_REQUESTS
        val code = written ?: node?.text("code").takeUnless { undecided }
        val retry = node?.text(RETRY)?.let { WireNames.entryOf<RetryAdvice>(it) }
            ?: code?.let { FrameworkErrors.BY_CODE[it]?.retry }
            ?: RetryAdvice.SAME_REQUEST.takeIf { code == null && undecided }
            ?: RetryAdvice.NONE
        val retryAfter = headers.firstValue(WowHeaders.RETRY_AFTER).orElse(null)?.let(::retryAfterOf)
            ?: code?.let { FrameworkErrors.BY_CODE[it]?.retryAfter?.seconds }
        return PeerProblem(
            status = status,
            code = code,
            // A body that is no problem, such as a proxy's, is its own detail; of a gateway's JSON, its own code is.
            detail = detailOf(node, body, code),
            result = result,
            retry = retry,
            retryAfter = retryAfter.takeIf { retry != RetryAdvice.NONE },
            version = node?.get("version")?.takeIf { it.isInt }?.asInt(),
            title = node?.text("title"),
            violations = node?.get("violations")?.takeIf { it.isArray }?.values()?.map(::violationOf).orEmpty(),
            extensions = node?.let(::extensionsOf).orEmpty(),
            challenges = headers.allValues("WWW-Authenticate"),
            serviceCode = written?.takeUnless(RELAYED_STATUS::matches),
            resultUnreadable = resultUnreadable,
            freshness = freshnessOf(headers),
        )
    }

    /**
     * The Wow code of a problem's body, its `code`, else the one its `type` names, where the body shows that a Wow
     * service wrote it: it is a framework one, or stands beside a `type` of Wow's or a `retry`, which every problem of a
     * Wow service carries. Any other is a gateway's own word, which says nothing of what the service did (#10541), as
     * the TypeScript client's `serviceCode` has it. CoSec's own problems carry neither and are taken for a gateway's,
     * its refusals before any route among them: the same request id is safe either way.
     */
    private fun writtenCodeOf(node: JsonNode): String? {
        val named = node.text("type")?.takeIf { it.startsWith(TYPE_PREFIX) }?.removePrefix(TYPE_PREFIX)
        val code = node.text("code") ?: named
        return code.takeIf {
            named != null || code?.startsWith(FrameworkCodes.PREFIX) == true || node.text(RETRY) != null
        }
    }

    /**
     * The members of [node] that RFC 9457 and Wow do not name. One with a number whose exponent writes out more digits
     * than a store holds (`1e200000`), which no Wow service writes, is left out: the problem keeps its code and result.
     */
    private fun extensionsOf(node: JsonNode): Map<String, Any?> = buildMap {
        node.properties().filter { it.key !in MEMBERS }.forEach { (name, value) ->
            try {
                put(name, ClientJson.mapper.treeToValue(value, Any::class.java))
            } catch (_: JacksonException) {
                return@forEach
            }
        }
    }

    private fun violationOf(node: JsonNode): Violation =
        Violation.of(node.text("path").orEmpty(), node.text("code").orEmpty(), node.text("message").orEmpty())

    /** The problem the `error` event of a streamed list holds: its members, the status among them. */
    internal fun ofMembers(data: String): PeerProblem {
        val status = try {
            ClientJson.mapper.readTree(data)?.get("status")?.takeIf { it.isNumber }?.asInt()
        } catch (_: JacksonException) {
            null
        }
        return read(status ?: PeerProblem.INTERNAL_ERROR, EMPTY_HEADERS, data.toByteArray())
    }

    private const val RETRY = "retry"

    /** The prefix of a problem's `type` that names a Wow code. */
    private const val TYPE_PREFIX = "urn:wow:error:"

    /** What a service writes for a peer's answer without a code ([PeerProblem.exception]): its status alone. */
    private val RELAYED_STATUS = Regex("""http\.\d{3}""")

    /** The members RFC 9457 and Wow name; every other one is an extension. */
    private val MEMBERS = setOf(
        "type", "title", "status", "detail", "code", RETRY, "violations", "result", "version", "instance",
    )
    private val EMPTY_HEADERS: HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }

    private fun detailOf(node: JsonNode?, body: ByteArray, code: String?): String? = if (node != null) {
        node.text("detail") ?: node.text("code").takeIf { code == null }
    } else {
        body.decodeToString().truncateUtf16(MAX_DETAIL).takeIf { it.isNotBlank() }
    }

    private fun resultOf(node: JsonNode): CommandResult? = CommandResults.readOrNull(node)

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.asString()

    /**
     * Largest `Retry-After` delay-seconds accepted: `Number.MAX_SAFE_INTEGER / 1000`, aligned with TypeScript
     * `parseRetryAfter` so neither client saturates to `Duration.INFINITE` or overflows safe millisecond integers (#9348).
     */
    private const val MAX_DELAY_SECONDS = 9_007_199_254_740L

    private const val TWO_DIGITS = 2
    private const val FOUR_DIGITS = 4
    private val WEEKDAY_NAMES: Map<Long, String> = mapOf(
        1L to "Mon",
        2L to "Tue",
        3L to "Wed",
        4L to "Thu",
        5L to "Fri",
        6L to "Sat",
        7L to "Sun",
    )
    private val MONTH_NAMES: Map<Long, String> = mapOf(
        1L to "Jan",
        2L to "Feb",
        3L to "Mar",
        4L to "Apr",
        5L to "May",
        6L to "Jun",
        7L to "Jul",
        8L to "Aug",
        9L to "Sep",
        10L to "Oct",
        11L to "Nov",
        12L to "Dec",
    )

    /**
     * Strict RFC 1123 HTTP-date parser aligned with TypeScript `parseRetryAfter`: optional day name, 1-2 digit day,
     * month name, 4-digit year, 2-digit hour and minute with optional 2-digit seconds, and `GMT` or a 4-digit numeric
     * offset (`±HHMM`, within `±18:00`, no seconds), case-insensitively. Unlike [DateTimeFormatter.RFC_1123_DATE_TIME]
     * (which enables lenient parsing), this rejects impossible calendar dates (`31 Apr`), `24:00:00`, 1-digit time
     * fields, 5-digit years, and numeric offsets with seconds (`+010001`) or without minutes (`+01`) (#9349, #9398).
     */
    private val HTTP_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .parseStrict()
        .optionalStart()
        .appendText(ChronoField.DAY_OF_WEEK, WEEKDAY_NAMES)
        .appendLiteral(", ")
        .optionalEnd()
        .appendValue(ChronoField.DAY_OF_MONTH, 1, TWO_DIGITS, SignStyle.NOT_NEGATIVE)
        .appendLiteral(' ')
        .appendText(ChronoField.MONTH_OF_YEAR, MONTH_NAMES)
        .appendLiteral(' ')
        .appendValue(ChronoField.YEAR, FOUR_DIGITS, FOUR_DIGITS, SignStyle.NOT_NEGATIVE)
        .appendLiteral(' ')
        .appendValue(ChronoField.HOUR_OF_DAY, TWO_DIGITS)
        .appendLiteral(':')
        .appendValue(ChronoField.MINUTE_OF_HOUR, TWO_DIGITS)
        .optionalStart()
        .appendLiteral(':')
        .appendValue(ChronoField.SECOND_OF_MINUTE, TWO_DIGITS)
        .optionalEnd()
        .appendLiteral(' ')
        .appendOffset("+HHMM", "GMT")
        .toFormatter()
        .withResolverStyle(ResolverStyle.STRICT)
        .withChronology(IsoChronology.INSTANCE)

    /** A `Retry-After` (RFC 9110): delay seconds (`1*DIGIT`), or an HTTP date, as the time left until it; null when neither. */
    internal fun retryAfterOf(value: String, now: Instant = Instant.now()): Duration? {
        val trimmed = value.trim()
        if (trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' }) {
            return trimmed.toLongOrNull()?.takeIf { it <= MAX_DELAY_SECONDS }?.seconds
        }
        return try {
            val at = ZonedDateTime.parse(trimmed, HTTP_DATE_FORMATTER).toInstant()
            (at.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(0).milliseconds
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
