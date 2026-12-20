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

import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.util.AsciiString
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.PublicRequests
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.verifyCaller
import me.ahoo.wow.http.ops.refuseConfinedJobCommand
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.web.reactive.function.server.ServerRequest
import java.net.InetSocketAddress
import java.util.TreeMap
import io.netty.handler.codec.http.HttpHeaders as NettyHttpHeaders

/**
 * Transport-neutral view of request headers shared by WebFlux ([SpringHeaderView]) and direct Reactor Netty
 * ([NettyHeaderView]). Accepts [CharSequence] keys so cached [AsciiString] constants avoid per-lookup hashing and
 * `String` allocations on the Netty fast path while reusing the cached `String` inside [AsciiString.toString] on
 * Spring WebFlux.
 */
internal interface HeaderView {
    /** First value of [name] (case-insensitive), untrimmed, or null when absent. */
    fun first(name: CharSequence): String?

    /** All values of [name] (case-insensitive), empty when absent. */
    fun all(name: CharSequence): List<String>

    /** Combined comma-joined trimmed lines of [name], or null when absent. */
    fun joined(name: CharSequence): String? = RequestHeaders.joinLines(all(name))
}

/** [HeaderView] over Reactor Netty's [NettyHttpHeaders]. */
internal class NettyHeaderView(
    private val headers: NettyHttpHeaders,
) : HeaderView {
    override fun first(name: CharSequence): String? = headers.get(name)

    override fun all(name: CharSequence): List<String> = headers.getAll(name)

    override fun joined(name: CharSequence): String? =
        if (!headers.contains(name)) null else RequestHeaders.joinLines(headers.getAll(name))
}

/** [HeaderView] over Spring WebFlux's [ServerRequest.Headers]. */
internal class SpringHeaderView(
    private val headers: ServerRequest.Headers,
) : HeaderView {
    override fun first(name: CharSequence): String? = headers.firstHeader(name.toString())

    override fun all(name: CharSequence): List<String> = headers.header(name.toString())
}

/**
 * Header-level admission state verified before reading the request body on the direct Reactor Netty path.
 */
internal class AdmittedCommandHeaders(
    val caller: Caller,
    val scopeLines: String?,
    val parsedScope: ScopeHeader.QueryTarget?,
    val expectedVersion: Int?,
    val hasIfMatch: Boolean,
)

/**
 * Transport-neutral public command admission core shared by WebFlux ([CommandHandler]) and direct Reactor Netty
 * ([FastCommandHandler]): single source of truth for `Wow-*` header screening, caller verification, `Wow-Scope`
 * syntax validation after auth, cross-scope job command checks, `If-Match` parsing, `Content-Length` enforcement,
 * W3C trace extraction, and [ServerCommandRequest] construction.
 */
internal class PublicCommandAdmission(
    private val gateway: CommandGateway,
    private val statuses: ErrorStatuses,
    private val requestHeaders: RequestHeaders,
    private val options: WowHttpOptions,
) {
    private val spaceHeaderAscii = AsciiString.cached(options.spaceHeader)
    private val knownWowIndex: Map<CharSequence, Int> = buildKnownWowIndex(options)

    /**
     * Single-pass fast-path screener over Reactor Netty [headers]: returns `true` only when every `Wow-*` header is
     * accepted on the public port (and not duplicated), `Accept` / `Content-Type` match the plain JSON fast path,
     * `DELETE` does not announce a body without a JSON `Content-Type`, and an operational command carries no
     * `If-Match`. Any other request returns `false` so Reactor Netty delegates to WebFlux.
     */
    fun screenFastPath(headers: NettyHttpHeaders, isPost: Boolean, operational: Boolean): Boolean {
        var seenWowMask = 0L
        var acceptCount = 0
        var contentTypeCount = 0
        var hasBodyOnDelete = false
        val iterator = headers.iteratorCharSequence()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val name = entry.key
            val value = entry.value
            when {
                startsWithWowPrefix(name) -> {
                    seenWowMask = checkWowHeader(headers, name, seenWowMask)
                    if (seenWowMask == REJECTED_MASK) return false
                }
                AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.ACCEPT) -> {
                    if (!isSingleAllowed(acceptCount++, value, Negotiation::isPlainJsonOrAny)) return false
                }
                AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.CONTENT_TYPE) -> {
                    if (!isSingleAllowed(contentTypeCount++, value, Negotiation::isFastJsonContentType)) return false
                }
                !isPost && announcesBodyOnDelete(name, value) -> hasBodyOnDelete = true
                operational && AsciiString.contentEqualsIgnoreCase(name, IF_MATCH) -> return false
            }
        }
        return contentTypeCount > 0 || (!isPost && !hasBodyOnDelete)
    }

    /** Verifies [caller] on the public port using the exact same rules as WebFlux's `Authenticator`. */
    fun verifyPublicCaller(caller: Caller?, headers: HeaderView): Caller = verifyCaller(
        caller = caller,
        spaceHeaderValue = headers.first(spaceHeaderAscii),
        statuses = statuses,
        internalPort = false,
        platformRoles = options.platformRoles,
    )

    /**
     * Performs all header-level public command admission checks before the request body is read:
     * 1. Caller authentication and authorization (401/403).
     * 2. `Wow-Scope` syntax validation once the caller is authenticated (400).
     * 3. Cross-scope reach check for jobs that run for every tenant (403).
     * 4. `If-Match` version parsing (400/412).
     * 5. Declared `Content-Length` enforcement against [maxInMemorySize] (413).
     */
    fun admitDirect(
        caller: Caller?,
        headers: HeaderView,
        target: CommandTarget,
        aggregateId: String?,
        maxInMemorySize: Int,
    ): AdmittedCommandHeaders {
        val verifiedCaller = verifyPublicCaller(caller, headers)
        val scopeLines = headers.joined(WOW_SCOPE)
        val parsedScope = requestHeaders.queryTargetFromLines(scopeLines)
        statuses.refuseConfinedJobCommand(gateway, target, target.id ?: aggregateId, verifiedCaller)
        val ifMatchLines = headers.joined(IF_MATCH)
        val expectedVersion = requestHeaders.expectedVersion(ifMatchLines, target.context, target.creates)
        checkContentLength(headers, maxInMemorySize)
        return AdmittedCommandHeaders(
            caller = verifiedCaller,
            scopeLines = scopeLines,
            parsedScope = parsedScope,
            expectedVersion = expectedVersion,
            hasIfMatch = ifMatchLines != null,
        )
    }

    /** Builds a [ServerCommandRequest] for the direct Reactor Netty path from [admitted] headers and [bodyBytes]. */
    fun buildDirectCommand(
        target: CommandTarget,
        aggregateId: String?,
        admitted: AdmittedCommandHeaders,
        headers: HeaderView,
        remoteAddress: InetSocketAddress?,
        bodyBytes: ByteArray,
    ): ServerCommandRequest {
        val parsedScope = admitted.parsedScope
        val targetScope = when {
            parsedScope == null -> null
            parsedScope.crossTenant == null -> parsedScope.targetScope
            else -> requestHeaders.targetFromLines(admitted.scopeLines)
        }
        return buildCommand(
            target = target,
            aggregateId = aggregateId,
            caller = admitted.caller,
            headers = headers,
            remoteAddress = remoteAddress,
            expectedVersion = admitted.expectedVersion,
            bodyBytes = bodyBytes,
            targetScope = targetScope,
        )
    }

    /**
     * Assembles a [ServerCommandRequest] from transport-neutral [headers], [remoteAddress], and [bodyBytes], shared
     * by both WebFlux ([CommandHandler]) and direct Reactor Netty ([FastCommandHandler]).
     */
    fun buildCommand(
        target: CommandTarget,
        aggregateId: String?,
        caller: Caller,
        headers: HeaderView,
        remoteAddress: InetSocketAddress?,
        expectedVersion: Int?,
        bodyBytes: ByteArray,
        targetScope: TargetScope?,
        call: CallContext? = null,
    ): ServerCommandRequest {
        val requestId = requestHeaders.requestId(options.requestIdHeaders) { headers.first(it)?.trim() }
        val facts = requestHeaders.facts(options.requestFacts, remoteAddress) { headers.first(it)?.trim() }
        val wait = requestHeaders.wait(
            headers.first(WOW_WAIT),
            headers.first(WOW_WAIT_TIMEOUT),
            gateway.defaultWaitTimeout(target.context),
        )
        return ServerCommandRequest(
            context = target.context,
            aggregate = target.aggregate,
            command = target.command,
            body = CommandBody.Bytes(if (bodyBytes.isEmpty()) EMPTY_BODY else bodyBytes),
            caller = caller,
            aggregateId = target.id ?: aggregateId,
            targetScope = targetScope,
            requestId = requestId,
            expectedVersion = expectedVersion,
            headers = facts,
            wait = wait,
            trace = traceOf(headers),
            call = call,
            // A request id the calling service's client derived, which its root marks (#7692).
            frameworkRequestId = call?.request?.frameworkRequestId == true,
        )
    }

    private inline fun isSingleAllowed(
        previousCount: Int,
        value: CharSequence,
        predicate: (CharSequence) -> Boolean,
    ): Boolean = previousCount == 0 && predicate(value)

    private fun announcesBodyOnDelete(name: CharSequence, value: CharSequence): Boolean = when {
        AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.CONTENT_LENGTH) -> isPositiveOrInvalidLength(value)
        AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.TRANSFER_ENCODING) -> true
        else -> false
    }

    private fun checkWowHeader(headers: NettyHttpHeaders, name: CharSequence, seenMask: Long): Long {
        val idx = knownWowIndex[name] ?: return REJECTED_MASK
        if (idx < 0) return seenMask
        if (idx < Long.SIZE_BITS - 1) {
            val bit = 1L shl idx
            return if ((seenMask and bit) != 0L) REJECTED_MASK else seenMask or bit
        }
        return if (headers.getAll(name).size > 1) REJECTED_MASK else seenMask
    }

    companion object {
        private const val SCOPE_HEADER_INDEX = -1
        private const val REJECTED_MASK = -1L
        private const val TRACESTATE_NAME = "tracestate"
        private const val BAGGAGE_NAME = "baggage"

        internal val EMPTY_BYTES: ByteArray = ByteArray(0)
        internal val EMPTY_BODY: ByteArray = "{}".toByteArray()

        internal val WOW_SCOPE: AsciiString = AsciiString.cached(WowHeaders.SCOPE)
        internal val WOW_WAIT: AsciiString = AsciiString.cached(WowHeaders.WAIT)
        internal val WOW_WAIT_TIMEOUT: AsciiString = AsciiString.cached(WowHeaders.WAIT_TIMEOUT)
        internal val IF_MATCH: AsciiString = AsciiString.cached(WowHeaders.IF_MATCH)
        internal val TRACEPARENT: AsciiString = AsciiString.cached(CommandHandler.TRACEPARENT)
        internal val TRACESTATE: AsciiString = AsciiString.cached(TRACESTATE_NAME)
        internal val BAGGAGE: AsciiString = AsciiString.cached(BAGGAGE_NAME)

        /** The W3C trace context [headers] carry; empty without a `traceparent`. */
        internal fun traceOf(headers: HeaderView): Map<String, String> {
            val parent = headers.first(TRACEPARENT) ?: return emptyMap()
            val state = headers.first(TRACESTATE)
            val baggage = headers.first(BAGGAGE)
            if (state == null && baggage == null) {
                return mapOf(CommandHandler.TRACEPARENT to parent)
            }
            return buildMap(3) {
                put(CommandHandler.TRACEPARENT, parent)
                if (state != null) put(TRACESTATE_NAME, state)
                if (baggage != null) put(BAGGAGE_NAME, baggage)
            }
        }

        /** Rejects requests whose declared `Content-Length` exceeds [maxInMemorySize] before buffering. */
        internal fun checkContentLength(headers: HeaderView, maxInMemorySize: Int) {
            if (maxInMemorySize < 0) return
            val raw = headers.first(HttpHeaderNames.CONTENT_LENGTH) ?: return
            val declared = raw.trim().toLongOrNull() ?: return
            if (declared > maxInMemorySize) {
                throw DataBufferLimitException("Exceeded limit on max bytes to buffer : $maxInMemorySize")
            }
        }

        /** Case-insensitive prefix check for `Wow-` without allocating a `String`. */
        internal fun startsWithWowPrefix(name: CharSequence): Boolean {
            if (name.length < PublicRequests.PREFIX.length) return false
            val c0 = name[0]
            val c1 = name[1]
            val c2 = name[2]
            return (c0 == 'W' || c0 == 'w') &&
                (c1 == 'O' || c1 == 'o') &&
                (c2 == 'W' || c2 == 'w') &&
                name[3] == '-'
        }

        private fun isPositiveOrInvalidLength(raw: CharSequence): Boolean {
            val value = raw.toString().trim().toLongOrNull() ?: return true
            return value != 0L
        }

        internal fun buildKnownWowIndex(options: WowHttpOptions): Map<CharSequence, Int> {
            val known = PublicRequests.knownHeaders(options.requestFacts + options.requestIdHeaders)
            val map = TreeMap<CharSequence, Int>(CHAR_SEQUENCE_CASE_INSENSITIVE)
            var nextBit = 0
            for (header in known) {
                if (!header.startsWith(PublicRequests.PREFIX, ignoreCase = true)) continue
                if (!PublicRequests.isAllowedPublicWowHeader(header, known, options.spaceHeader)) continue
                if (header.equals(WowHeaders.SCOPE, ignoreCase = true)) {
                    map[header] = SCOPE_HEADER_INDEX
                } else {
                    map[header] = nextBit++
                }
            }
            return map
        }

        private val CHAR_SEQUENCE_CASE_INSENSITIVE = Comparator<CharSequence> { a, b ->
            val min = minOf(a.length, b.length)
            for (i in 0 until min) {
                val diff = a[i].lowercaseChar().code - b[i].lowercaseChar().code
                if (diff != 0) return@Comparator diff
            }
            a.length - b.length
        }
    }
}
