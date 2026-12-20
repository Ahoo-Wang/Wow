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

package me.ahoo.wow.http.command

import io.github.oshai.kotlinlogging.KotlinLogging
import io.netty.util.AsciiString
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.EntityTags
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.spi.truncateUtf16
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerRequest
import java.net.InetSocketAddress
import kotlin.time.Duration

/**
 * Reads the Wow headers of a request; a header that does not parse is answered as a problem
 * before the command has a ref: `wow.wait.invalid` for the wait, `wow.request.malformed` for `Wow-Scope` and
 * `If-Match`, headers of the request's on any route, and `wow.command.malformed` for `Wow-Call`, a header of the
 * command's (as admission refuses its request id, blank or under `wow:`).
 *
 * [publicPort] is whether the requests come to the public port, the one port whose commands carry the client's address
 * and `User-Agent` ([facts]), unless [clientFacts] is off: on the internal port the peer is a service
 * of the cluster, not the client.
 *
 * [targetOf] is where a request names its target, when not in `Wow-Scope`: a peer's read names it in its root
 * (`Wow-Call`, [me.ahoo.wow.http.PeerRoots]), which [target] and [queryTarget] then answer.
 */
internal class RequestHeaders(
    private val statuses: ErrorStatuses,
    private val publicPort: Boolean = false,
    private val clientFacts: Boolean = true,
    private val targetOf: ((ServerRequest) -> TargetScope?)? = null,
) {
    /**
     * The wait plan of `Wow-Wait` and `Wow-Wait-Timeout`; null when neither is given (the default plan, within the
     * node's default timeout). A plan given without a timeout waits [defaultTimeout], the node's.
     */
    fun wait(request: ServerRequest, defaultTimeout: Duration): WaitPlan? =
        wait(request.header(WowHeaders.WAIT), request.header(WowHeaders.WAIT_TIMEOUT), defaultTimeout)

    /** Parses [plan] (`Wow-Wait`) and [timeout] (`Wow-Wait-Timeout`) into a [WaitPlan] within [defaultTimeout]. */
    fun wait(plan: String?, timeout: String?, defaultTimeout: Duration): WaitPlan? {
        val trimmedPlan = plan?.trim()
        val trimmedTimeout = timeout?.trim()
        if (trimmedPlan == null && trimmedTimeout == null) {
            return null
        }
        return try {
            val parsed = trimmedPlan?.let(WaitHeader::parse) ?: WaitPlan.DEFAULT
            parsed.within(trimmedTimeout?.let(WaitHeader::parseTimeout) ?: defaultTimeout)
        } catch (invalid: IllegalArgumentException) {
            throw problem(FrameworkCodes.WAIT_INVALID, invalid.message ?: "The wait does not parse.")
        }
    }

    /**
     * The target scope of `Wow-Scope`, or null without it; one that does not parse, or names several tenants (a query
     * route's alone, [queryTarget]), is [FrameworkCodes.REQUEST_MALFORMED], on every route: a header of the request's,
     * not of its command, query or call. With [targetOf], the target it gives instead.
     */
    fun target(request: ServerRequest): TargetScope? =
        if (targetOf != null) targetOf(request) else targetFromLines(request.lines(WowHeaders.SCOPE))

    /**
     * What `Wow-Scope` names on a query route, or null without it: a target scope, or the tenants of a
     * cross-tenant query; one that does not parse is [FrameworkCodes.REQUEST_MALFORMED]. With [targetOf], the target it
     * gives instead, which names no tenants to read across.
     */
    fun queryTarget(request: ServerRequest): ScopeHeader.QueryTarget? = if (targetOf != null) {
        targetOf(request)?.let { ScopeHeader.QueryTarget(it, crossTenant = null) }
    } else {
        scope(request, ScopeHeader::parseQuery)
    }

    /** Parses combined `Wow-Scope` lines into a single-tenant [TargetScope], or throws 400 `wow.request.malformed`. */
    fun targetFromLines(combined: String?): TargetScope? = parseScope(combined, ScopeHeader::parse)

    /**
     * Parses combined `Wow-Scope` lines with query syntax (including multi-tenant targets), or throws 400
     * `wow.request.malformed`.
     */
    fun queryTargetFromLines(combined: String?): ScopeHeader.QueryTarget? =
        parseScope(combined, ScopeHeader::parseQuery)

    private fun <T> scope(request: ServerRequest, parse: (String) -> T): T? =
        parseScope(request.lines(WowHeaders.SCOPE), parse)

    private fun <T> parseScope(combined: String?, parse: (String) -> T): T? = combined?.let {
        try {
            parse(it)
        } catch (invalid: IllegalArgumentException) {
            // ScopeHeader names what does not parse in every refusal of its own.
            throw problem(FrameworkCodes.REQUEST_MALFORMED, invalid.message!!)
        }
    }

    /**
     * The expected version of `If-Match` ([EntityTags.ifMatch]), null without it, for a command of [context] that
     * [creates] its aggregate or not:
     *
     * - The version its strong tags name: a state read's tag (`"3-…"`) or the version alone (`"3"`), the same version
     *   however many tags name it. Tags naming two versions or more are [FrameworkCodes.REQUEST_MALFORMED]: a command
     *   takes one expected version.
     * - Tags that name no version (weak, or not a version) never match: 412 [FrameworkCodes.AGGREGATE_VERSION_MISMATCH].
     * - `*` on a command that creates its aggregate is 412 too: there is none yet. On any other command `*` adds no
     *   condition, and a missing aggregate is refused as not found, as without it.
     * - A header that does not parse is [FrameworkCodes.REQUEST_MALFORMED].
     */
    fun expectedVersion(request: ServerRequest, context: String, creates: Boolean): Int? =
        expectedVersion(request.lines(WowHeaders.IF_MATCH), context, creates)

    /** Parses combined `If-Match` lines [value] for a command of [context] that [creates] its aggregate or not. */
    fun expectedVersion(value: String?, context: String, creates: Boolean): Int? {
        if (value == null) return null
        return when (val match = EntityTags.ifMatch(value, creates)) {
            is EntityTags.IfMatch.Version -> match.version
            EntityTags.IfMatch.Unconditional -> null
            is EntityTags.IfMatch.Refused -> throw if (match.malformed) {
                problem(FrameworkCodes.REQUEST_MALFORMED, match.detail)
            } else {
                precondition(context, match.detail)
            }
        }
    }

    /**
     * The synchronous call of `Wow-Call`. On the public port ([internal] false) a request that carries
     * it is answered 403 `wow.auth.forbidden` whatever its credential: a call is taken on the internal port alone.
     * On the internal port every request is a call: one without it, or from a caller that is not a
     * [service][Caller.service] identity, is answered 403 too. One that does not parse is a problem with
     * [FrameworkCodes.COMMAND_MALFORMED]; null on the public port without it.
     *
     * A call's wait context goes on only when its origin is a node of the calling service: the target
     * resolves that origin and sends the wait's signals to it, so a caller must not point them at another
     * service's nodes, this one's among them. A wait of another
     * origin is dropped, logged, and the rest of the call kept ([CallContext.withoutWait]): the command runs, and the
     * waiter, if any, times out instead of seeing its signals.
     */
    fun call(request: ServerRequest, caller: Caller, internal: Boolean): CallContext? {
        val value = request.header(WowHeaders.CALL)
        val refusal = when {
            !internal && value != null ->
                "${WowHeaders.CALL} is taken on the internal port alone, never on the public one."

            !internal -> return null
            value == null || !caller.service ->
                "The internal port takes only a service identity's call with ${WowHeaders.CALL}."

            else -> null
        }
        refusal?.let { throw problem(FrameworkCodes.AUTH_FORBIDDEN, it) }
        val call = parseCall(checkNotNull(value))
        val wait = call.wait ?: return call
        val service = CallPermits.serviceOf(caller)
        if (wait.origin.service == service) {
            return call
        }
        logger.warn {
            "Dropped the wait ${wait.waitId} of call ${call.commandId} from service $service: its origin is a node " +
                "of service ${wait.origin.service}, not of the caller's."
        }
        return call.withoutWait()
    }

    private fun parseCall(value: String): CallContext = try {
        CallHeaders.parse(value)
    } catch (invalid: IllegalArgumentException) {
        throw problem(FrameworkCodes.COMMAND_MALFORMED, invalid.message ?: "${WowHeaders.CALL} does not parse.")
    }

    /**
     * The request id of `Wow-Request-Id`, or else of the first other header of [names] the request carries, not
     * blank: the ones an integration adds ([me.ahoo.wow.http.WowHttpOptions.requestIdHeaders]); null without any.
     */
    fun requestId(request: ServerRequest, names: List<String> = listOf(WowHeaders.REQUEST_ID)): String? =
        requestId(names) { request.header(it) }

    /** Reads the request id from `Wow-Request-Id` first, then the first non-empty header in [names]. */
    inline fun requestId(names: List<String>, firstHeader: (String) -> String?): String? {
        firstHeader(WowHeaders.REQUEST_ID)?.let { return it }
        for (i in names.indices) {
            val name = names[i]
            if (name == WowHeaders.REQUEST_ID) continue
            val value = firstHeader(name)
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    /**
     * The request facts [names] lists that [request] carries, as named in [names], and, on the public port, the standard
     * request facts ([RequestFacts]) the edge records itself, as 9.x's header appenders wrote them:
     * [RequestFacts.USER_AGENT], the request's `User-Agent`, when it has one, and [RequestFacts.REMOTE_IP], the address
     * literal of the request's remote address (never a host name, which a reverse DNS lookup would block the event loop
     * for; an unresolved address as it was given), when the server knows it. [RequestFacts.APP_ID] is not the edge's:
     * admission derives it from the caller, as for every request ([CallerAdmission.factsOf]).
     *
     * The remote address is the server's: the connection's peer or, when the host trusts a proxy in front of it, the
     * client that proxy forwarded for. `X-Forwarded-For` and `Forwarded` are never read here: 9.x took the first
     * `X-Forwarded-For` entry as it came, which any client can forge. Trusting a proxy is the host's decision, made
     * where its server is configured: Spring Boot's `server.request.header.forwarded.strategy` (`web-server` or
     * `framework`) rewrites the remote address from the forwarded headers before the routes see the request; the Wow
     * host makes it `web-server` unless the application sets it.
     *
     * Each fact is cut to [MAX_FACT_LENGTH] characters: a fact lands in the immutable log, so no client
     * makes an entry grow with a header of its choosing.
     *
     * No request sets a standard fact itself (the trust boundary): none of them can be listed, in any case
     * ([me.ahoo.wow.http.WowHttpOptions] refuses one), a name that is one of them is not copied whoever passes it, on
     * either port, and on the internal port, whose peer is a service of the cluster,
     * neither the address nor the `User-Agent` is recorded. A command forwarded to its owner over the cluster channel
     * keeps the facts the edge recorded.
     */
    fun facts(request: ServerRequest, names: Set<String>): Map<String, String> =
        facts(names, request.remoteAddress().orElse(null)) { request.header(it) }

    /** Collects listed [names] and standard client facts from [firstHeader] (already trimmed) and [remoteAddress]. */
    fun facts(
        names: Set<String>,
        remoteAddress: InetSocketAddress?,
        firstHeader: (String) -> String?,
    ): Map<String, String> {
        val collectClient = publicPort && clientFacts
        if (names.isEmpty() && !collectClient) {
            return emptyMap()
        }
        var map: MutableMap<String, String>? = null
        if (names.isNotEmpty()) {
            map = appendListedFacts(names, firstHeader)
        }
        if (collectClient) {
            map = appendClientFacts(remoteAddress, firstHeader, map)
        }
        return map ?: emptyMap()
    }

    private fun appendListedFacts(
        names: Set<String>,
        firstHeader: (String) -> String?,
    ): MutableMap<String, String>? {
        var map: MutableMap<String, String>? = null
        for (name in names) {
            if (isStandardFact(name)) continue
            val value = firstHeader(name) ?: continue
            val target = map ?: LinkedHashMap<String, String>(names.size + CLIENT_FACT_SLOTS).also { map = it }
            target[name] = value.truncateUtf16(MAX_FACT_LENGTH)
        }
        return map
    }

    private fun appendClientFacts(
        remoteAddress: InetSocketAddress?,
        firstHeader: (String) -> String?,
        existing: MutableMap<String, String>?,
    ): MutableMap<String, String>? {
        var map = existing
        val userAgent = firstHeader(HttpHeaders.USER_AGENT)
        if (!userAgent.isNullOrEmpty()) {
            val target = map ?: LinkedHashMap<String, String>(CLIENT_FACT_SLOTS).also { map = it }
            target[RequestFacts.USER_AGENT] = userAgent.truncateUtf16(MAX_FACT_LENGTH)
        }
        if (remoteAddress != null) {
            val ip = remoteAddress.address?.hostAddress ?: remoteAddress.hostString
            val target = map ?: LinkedHashMap<String, String>(CLIENT_FACT_SLOTS).also { map = it }
            target[RequestFacts.REMOTE_IP] = ip.truncateUtf16(MAX_FACT_LENGTH)
        }
        return map
    }

    private fun isStandardFact(name: String): Boolean =
        RequestFacts.STANDARD.any { it.equals(name, ignoreCase = true) }

    private fun problem(code: String, detail: String) = ProblemException(statuses.problemOf(code, detail))

    /** The 412 of an `If-Match` no version of the aggregate can meet. */
    private fun precondition(context: String, detail: String): ProblemException {
        val code = FrameworkCodes.AGGREGATE_VERSION_MISMATCH
        val status = statuses.status(code, context, ifMatch = true)
        return ProblemException(Problem(status, statuses.title(code, context, status), detail, code))
    }

    private fun ServerRequest.header(name: String): String? = headers().firstHeader(name)?.trim()

    /**
     * The lines of the list header [name] as one, joined by commas: a dictionary (`Wow-Scope`, RFC 8941 §3.2) or a
     * list (`If-Match`, RFC 9110 §5.3) given in several lines is the one its lines make. Null without it.
     */
    private fun ServerRequest.lines(name: String): String? = joinLines(headers().header(name))

    companion object {
        private val logger = KotlinLogging.logger {}
        private const val CLIENT_FACT_SLOTS = 4

        /** The most characters of one request fact a command records; the rest is cut off. */
        const val MAX_FACT_LENGTH: Int = CallerAdmission.MAX_FACT_LENGTH

        /** Joins multi-line dictionary/list header [values] by commas, trimming each line; null when empty. */
        fun joinLines(values: List<String>): String? = when (values.size) {
            0 -> null
            1 -> values[0].trim()
            else -> values.joinToString(", ") { it.trim() }
        }
    }
}

/**
 * The media types a public route answers in, as the request's `Accept` weighs them (RFC 9110 §12.5.1): a type's
 * quality is that of the most specific range that includes it, `q=0` refusing it, and 0 when no range includes it.
 */
internal object Negotiation {
    private val ANSWERED = listOf(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON)
    private val ANSWERED_WITH_STREAM = listOf(
        MediaType.APPLICATION_JSON,
        MediaType.APPLICATION_PROBLEM_JSON,
        MediaType.TEXT_EVENT_STREAM,
    )
    private const val APPLICATION_JSON_UTF8 = "application/json;charset=utf-8"
    private const val APPLICATION_JSON_UTF8_SPACED = "application/json; charset=utf-8"

    /**
     * Single-pass negotiation for routes that may answer JSON or server-sent events: validates `Accept` (throwing 406
     * when unacceptable) and returns whether the client asked for server-sent events (when [allowEventStream] is true),
     * fast-pathing absent, `application/json`, wildcard-all, and `text/event-stream` headers without parsing
     * `MediaType` lists.
     */
    fun negotiateEventStream(
        request: ServerRequest,
        allowEventStream: Boolean,
        alsoEventStream: Boolean = true,
    ): Boolean {
        val acceptHeaders = request.headers().header(HttpHeaders.ACCEPT)
        if (acceptHeaders.isEmpty()) return false
        if (acceptHeaders.size == 1) {
            val raw = acceptHeaders[0]
            if (isPlainJsonOrAny(raw)) return false
            if (raw.equals(MediaType.TEXT_EVENT_STREAM_VALUE, ignoreCase = true)) {
                if (!alsoEventStream) throw notAcceptable(ANSWERED)
                return allowEventStream
            }
        }
        val parsed = accept(request)
        val eventStream = allowEventStream && wantsEventStream(parsed)
        checkAcceptable(parsed, alsoEventStream)
        return eventStream
    }

    /**
     * Whether the client asked for server-sent events: it names `text/event-stream` itself, not through a wildcard,
     * and weighs it above zero and no lower than JSON.
     */
    fun wantsEventStream(request: ServerRequest): Boolean {
        val acceptHeaders = request.headers().header(HttpHeaders.ACCEPT)
        if (acceptHeaders.isEmpty()) return false
        if (acceptHeaders.size == 1) {
            val raw = acceptHeaders[0]
            if (isPlainJsonOrAny(raw)) return false
            if (raw.equals(MediaType.TEXT_EVENT_STREAM_VALUE, ignoreCase = true)) return true
        }
        return wantsEventStream(accept(request))
    }

    /** Fails with 406 when the client accepts none of the JSON types [alsoEventStream] or event stream. */
    fun checkAcceptable(request: ServerRequest, alsoEventStream: Boolean) {
        val acceptHeaders = request.headers().header(HttpHeaders.ACCEPT)
        if (acceptHeaders.isEmpty()) return
        if (acceptHeaders.size == 1) {
            val raw = acceptHeaders[0]
            if (isPlainJsonOrAny(raw)) return
            if (raw.equals(MediaType.TEXT_EVENT_STREAM_VALUE, ignoreCase = true)) {
                if (alsoEventStream) return
                throw notAcceptable(ANSWERED)
            }
        }
        checkAcceptable(accept(request), alsoEventStream)
    }

    internal fun isPlainJsonOrAny(raw: CharSequence): Boolean =
        AsciiString.contentEqualsIgnoreCase(raw, MediaType.APPLICATION_JSON_VALUE) ||
            AsciiString.contentEquals(raw, MediaType.ALL_VALUE)

    internal fun isFastJsonContentType(raw: CharSequence): Boolean =
        AsciiString.contentEqualsIgnoreCase(raw, MediaType.APPLICATION_JSON_VALUE) ||
            AsciiString.contentEqualsIgnoreCase(raw, APPLICATION_JSON_UTF8) ||
            AsciiString.contentEqualsIgnoreCase(raw, APPLICATION_JSON_UTF8_SPACED)

    private fun wantsEventStream(accept: List<MediaType>): Boolean {
        if (accept.none { it.equalsTypeAndSubtype(MediaType.TEXT_EVENT_STREAM) }) return false
        val stream = quality(accept, MediaType.TEXT_EVENT_STREAM)
        return stream > 0 && stream >= quality(accept, MediaType.APPLICATION_JSON)
    }

    private fun checkAcceptable(accept: List<MediaType>, alsoEventStream: Boolean) {
        val answered = if (alsoEventStream) ANSWERED_WITH_STREAM else ANSWERED
        for (i in answered.indices) {
            if (quality(accept, answered[i]) > 0) return
        }
        throw notAcceptable(answered)
    }

    private fun notAcceptable(answered: List<MediaType>): ProblemException = ProblemException(
        Problem.ofStatus(HttpStatus.NOT_ACCEPTABLE, "The route answers in ${answered.joinToString()}."),
    )

    /**
     * Fails with 415 when the request body is given as another type than JSON, `application/json` or an
     * `application/<name>+json` type (any parameters, such as `charset`), or is given with no `Content-Type` at all;
     * [what] names what the body is. A range (any type, or any subtype of `application`) is no type, and a
     * `+json` suffix under another top-level type (`image/x+json`) is no JSON body. The 415 is the defence against a
     * cross-site request, which a browser sends without a preflight only as a simple type or with no type, so a
     * missing header is no way past it. A request without a body (no `Content-Length` above zero, no
     * `Transfer-Encoding`, which Netty also gives an HTTP/2 stream that carries data) needs no `Content-Type`, unless
     * [typeRequired]: a `POST` that executes a command or a service route takes `application/json` with no body too
     * (#7331). `POST` is the one method of a side effect a browser sends cross-site without a preflight, and it sends
     * it with no type when there is no body, which the route would read as an empty object.
     */
    fun checkJsonBody(request: ServerRequest, what: String = "A command", typeRequired: Boolean = false) {
        val raw = request.headers().firstHeader(HttpHeaders.CONTENT_TYPE)
            ?: return checkUntyped(request, what, typeRequired)
        if (isFastJsonContentType(raw)) {
            return
        }
        val type = contentType(request) ?: return checkUntyped(request, what, typeRequired)
        val json = type.type == MediaType.APPLICATION_JSON.type &&
            (type.subtype == MediaType.APPLICATION_JSON.subtype || type.subtype.endsWith(JSON_SUFFIX))
        if (!json) {
            throw ProblemException(
                Problem.ofStatus(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "$what is sent as application/json or application/*+json, not $type.",
                ),
            )
        }
    }

    private const val JSON_SUFFIX = "+json"

    /** The request's `Content-Type`, null without one; 415 when it does not parse. */
    private fun contentType(request: ServerRequest): MediaType? = try {
        request.headers().contentType().orElse(null)
    } catch (_: InvalidMediaTypeException) {
        throw ProblemException(Problem.ofStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content-Type does not parse."))
    }

    /**
     * Fails with 415 when [request], which gives no `Content-Type`, announces a body, or whatever it announces when the
     * type is [required]; [what] names what it is.
     */
    private fun checkUntyped(request: ServerRequest, what: String, required: Boolean) {
        if (required || hasBody(request)) {
            throw ProblemException(
                Problem.ofStatus(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "$what is sent with Content-Type application/json or application/*+json; none was given.",
                ),
            )
        }
    }

    /** Whether [request] announces a body: a `Content-Length` above zero, or a `Transfer-Encoding`. */
    private fun hasBody(request: ServerRequest): Boolean {
        val headers = request.headers()
        val length = headers.contentLength()
        return (length.isPresent && length.asLong > 0) || headers.header(HttpHeaders.TRANSFER_ENCODING).isNotEmpty()
    }

    /** The quality [accept] gives [type]: 1 without `Accept`, else that of the most specific range including it. */
    private fun quality(accept: List<MediaType>, type: MediaType): Double {
        if (accept.isEmpty()) return 1.0
        var best: MediaType? = null
        for (i in accept.indices) {
            val candidate = accept[i]
            if (candidate.includes(type) && (best == null || SPECIFICITY.compare(candidate, best) > 0)) {
                best = candidate
            }
        }
        return best?.qualityValue ?: 0.0
    }

    /** A range's specificity: a concrete type above a subtype wildcard, above the full wildcard; then its parameters. */
    private val SPECIFICITY: Comparator<MediaType> = compareBy<MediaType>(
        { if (it.isWildcardType) 0 else if (it.isWildcardSubtype) 1 else 2 },
        { range -> range.parameters.keys.count { it != "q" } },
    )

    private fun accept(request: ServerRequest): List<MediaType> = try {
        request.headers().accept()
    } catch (_: InvalidMediaTypeException) {
        throw ProblemException(Problem.ofStatus(HttpStatus.NOT_ACCEPTABLE, "Accept does not parse."))
    }
}
