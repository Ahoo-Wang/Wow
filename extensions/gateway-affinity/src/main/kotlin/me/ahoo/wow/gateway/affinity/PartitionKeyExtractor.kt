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

package me.ahoo.wow.gateway.affinity

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.wire.WowHeaders
import org.springframework.cloud.gateway.route.Route
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType

/**
 * Parsed partition routing key extracted without reading the HTTP request body.
 *
 * When [isRequestKey] is `false`, [keyValue] is an aggregate id hashed via `Partitioner.slotOf`;
 * when `true`, [keyValue] is a creation request id hashed via `Partitioner.slotOfRequest`.
 * [fromHeader] distinguishes client-supplied `Wow-Partition-Key` headers from pure `rawPath` extraction.
 */
@ExperimentalWowApi
class PartitionKey(
    val context: String,
    val aggregate: String,
    val keyValue: String,
    val isRequestKey: Boolean,
    val fromHeader: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PartitionKey &&
            context == other.context &&
            aggregate == other.aggregate &&
            keyValue == other.keyValue &&
            isRequestKey == other.isRequestKey &&
            fromHeader == other.fromHeader

    override fun hashCode(): Int {
        var result = context.hashCode()
        result = 31 * result + aggregate.hashCode()
        result = 31 * result + keyValue.hashCode()
        result = 31 * result + isRequestKey.hashCode()
        result = 31 * result + fromHeader.hashCode()
        return result
    }

    /** Leaves [keyValue] out: a client sends it, so it goes into no log and no metric's label. */
    override fun toString(): String =
        "PartitionKey(context=$context, aggregate=$aggregate, isRequestKey=$isRequestKey, fromHeader=$fromHeader)"
}

/**
 * Per-request affinity attempt recorded on `ServerWebExchange.attributes` by [WowPartitionAffinityLoadBalancer]
 * and consumed by [WowRouteHintResponseFilter] to learn from mismatch hints and 503 unavailability signals.
 */
@ExperimentalWowApi
class AffinityAttempt(
    val serviceId: String,
    val context: String,
    val aggregate: String,
    val slot: Int,
    val chosenNodeId: String?,
    val fromHeader: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is AffinityAttempt &&
            serviceId == other.serviceId &&
            context == other.context &&
            aggregate == other.aggregate &&
            slot == other.slot &&
            chosenNodeId == other.chosenNodeId &&
            fromHeader == other.fromHeader

    override fun hashCode(): Int {
        var result = serviceId.hashCode()
        result = 31 * result + context.hashCode()
        result = 31 * result + aggregate.hashCode()
        result = 31 * result + slot
        result = 31 * result + (chosenNodeId?.hashCode() ?: 0)
        result = 31 * result + fromHeader.hashCode()
        return result
    }

    override fun toString(): String =
        "AffinityAttempt(serviceId=$serviceId, context=$context, aggregate=$aggregate, " +
            "slot=$slot, chosenNodeId=$chosenNodeId, fromHeader=$fromHeader)"
}

/**
 * Zero-body-read partition key extraction for Wow 10 HTTP command routes:
 *
 * 1. Guards method (`POST`/`DELETE` only), rejects any request carrying `Wow-Scope` (even with a blank first line),
 *    excludes `/wow/` paths, `/query` endpoints (case-insensitive), route-excluded prefixes, and optional SSE command
 *    requests (`wow-affinity-sse: false`).
 * 2. Priority 1: single-valued `Wow-Partition-Key` header parsed strictly left-to-right (printable ASCII `0x21..0x7E`,
 *    `<= 768` bytes; first `.` yields `context`, earliest `/` or `?` after `.` disambiguates `<ctx>.<agg>/<id>` vs
 *    `<ctx>.<agg>?<requestId>`). Multi-valued headers fail closed to `null`.
 * 3. Priority 2: fallback over rewritten `GATEWAY_REQUEST_URL_ATTR.rawPath` (4-segment `POST /{ctx}/{agg}/{id}/{cmd}`
 *    and 3-segment `DELETE /{ctx}/{agg}/{id}`), failing safe to `null` on `%`, `//`, `.`, `..`, or `;`.
 */
@ExperimentalWowApi
object PartitionKeyExtractor {
    /** Maximum accepted byte/char length for [GatewayAffinityConstants.PARTITION_KEY_HEADER]. */
    const val MAX_PARTITION_KEY_LENGTH: Int = 768

    private const val RESERVED_CONTEXT = "wow"
    private const val SEGMENT_QUERY = "query"
    private const val SEGMENT_STATE = "state"
    private const val SEGMENT_TRACE = "trace"
    private const val MIN_PRINTABLE_ASCII = 0x21
    private const val MAX_PRINTABLE_ASCII = 0x7E

    /** Extracts a [PartitionKey] for [method], [rawPath], [headers] and [route], or `null` to fall back to RR. */
    fun extract(
        method: HttpMethod?,
        rawPath: String?,
        headers: HttpHeaders?,
        route: Route,
    ): PartitionKey? {
        if (method != HttpMethod.POST && method != HttpMethod.DELETE) {
            return null
        }
        // Reject any presence of Wow-Scope (including multi-line headers whose first line is blank).
        if (headers?.get(WowHeaders.SCOPE) != null) {
            return null
        }
        if (!GatewayAffinityConstants.isSseAffinityEnabled(route) && isEventStreamRequest(headers)) {
            return null
        }
        if (rawPath.isNullOrEmpty() || isExcludedPath(rawPath, route)) {
            return null
        }
        val headerValues = headers?.get(GatewayAffinityConstants.PARTITION_KEY_HEADER)
        if (headerValues != null) {
            return if (headerValues.size == 1) parsePartitionKeyHeader(headerValues[0]) else null
        }
        return parseRawPath(method, rawPath)
    }

    /**
     * Parses [raw] (`Wow-Partition-Key`) with deterministic left-to-right scanning:
     * `<context>.<aggregate>/<aggregateId>` or `<context>.<aggregate>?<requestId>`.
     */
    fun parsePartitionKeyHeader(raw: String): PartitionKey? {
        if (raw.isEmpty() || raw.length > MAX_PARTITION_KEY_LENGTH || !isPrintableAscii(raw)) {
            return null
        }
        val dot = raw.indexOf('.')
        if (dot <= 0) return null
        val context = raw.substring(0, dot)
        if (context.equals(RESERVED_CONTEXT, ignoreCase = true) || !isValidName(context)) return null
        val sep = findKeySeparator(raw, dot + 1)
        if (sep <= dot + 1 || sep == raw.length - 1) return null
        val aggregate = raw.substring(dot + 1, sep)
        if (!isValidName(aggregate)) return null
        return PartitionKey(
            context = context,
            aggregate = aggregate,
            keyValue = raw.substring(sep + 1),
            isRequestKey = raw[sep] == '?',
            fromHeader = true,
        )
    }

    /**
     * Parses a rewritten `rawPath` without regex or body consumption:
     * - `POST /{ctx}/{agg}/{id}/{cmd}` (4 segments, `cmd` not in `query|state|trace`)
     * - `DELETE /{ctx}/{agg}/{id}` (3 segments, `id` not in `query|state|trace`)
     */
    fun parseRawPath(method: HttpMethod, rawPath: String): PartitionKey? {
        val expectedSegments = when (method) {
            HttpMethod.POST -> 4
            HttpMethod.DELETE -> 3
            else -> return null
        }
        val segments = splitSafeSegments(rawPath, expectedSegments) ?: return null
        val context = segments[0]
        val aggregate = segments[1]
        if (context.equals(RESERVED_CONTEXT, ignoreCase = true) || !isValidName(context) || !isValidName(aggregate)) {
            return null
        }
        if (isReservedSegment(segments[expectedSegments - 1])) {
            return null
        }
        return PartitionKey(
            context = context,
            aggregate = aggregate,
            keyValue = segments[2],
            isRequestKey = false,
            fromHeader = false,
        )
    }

    private fun splitSafeSegments(rawPath: String, expected: Int): Array<String>? {
        if (rawPath.length < 2 || rawPath[0] != '/') return null
        val segments = Array(expected) { "" }
        var count = 0
        var start = 1
        for (i in 1..rawPath.length) {
            val atEnd = i == rawPath.length
            if (!atEnd && isUnsafePathChar(rawPath[i])) return null
            if (atEnd || rawPath[i] == '/') {
                if (i == start || count >= expected) return null
                val segment = rawPath.substring(start, i)
                if (segment == "." || segment == "..") return null
                segments[count++] = segment
                start = i + 1
            }
        }
        return segments.takeIf { count == expected }
    }

    private fun isUnsafePathChar(ch: Char): Boolean {
        val code = ch.code
        return ch == '%' || ch == ';' || code < MIN_PRINTABLE_ASCII || code == 0x7F
    }

    private fun isPrintableAscii(value: String): Boolean {
        for (i in 0 until value.length) {
            val code = value[i].code
            if (code < MIN_PRINTABLE_ASCII || code > MAX_PRINTABLE_ASCII) return false
        }
        return true
    }

    private fun findKeySeparator(raw: String, start: Int): Int {
        for (i in start until raw.length) {
            val ch = raw[i]
            if (ch == '/' || ch == '?') return i
        }
        return -1
    }

    private fun isReservedSegment(segment: String): Boolean =
        segment.equals(SEGMENT_QUERY, ignoreCase = true) ||
            segment.equals(SEGMENT_STATE, ignoreCase = true) ||
            segment.equals(SEGMENT_TRACE, ignoreCase = true)

    private fun isExcludedPath(rawPath: String, route: Route): Boolean {
        if (isWowNamespacePath(rawPath) || endsWithQuerySegment(rawPath)) {
            return true
        }
        return GatewayAffinityConstants.excludedPathPrefixes(route).any(rawPath::startsWith)
    }

    private fun isWowNamespacePath(rawPath: String): Boolean {
        if (rawPath.length < 4 || rawPath[0] != '/') return false
        if (!rawPath.regionMatches(1, RESERVED_CONTEXT, 0, RESERVED_CONTEXT.length, ignoreCase = true)) {
            return false
        }
        return rawPath.length == 4 || rawPath[4] == '/'
    }

    private fun endsWithQuerySegment(rawPath: String): Boolean {
        val trimmed = rawPath.trimEnd('/')
        val slash = trimmed.lastIndexOf('/')
        return slash >= 0 && trimmed.substring(slash + 1).equals(SEGMENT_QUERY, ignoreCase = true)
    }

    private fun isEventStreamRequest(headers: HttpHeaders?): Boolean {
        val accepts = headers?.get(HttpHeaders.ACCEPT) ?: return false
        return accepts.any { it.contains(MediaType.TEXT_EVENT_STREAM_VALUE, ignoreCase = true) }
    }

    /** Matches Wow's `NameRules` identifier grammar `[A-Za-z][A-Za-z0-9_-]*` without regex allocation. */
    private fun isValidName(value: String): Boolean {
        if (value.isEmpty()) return false
        val first = value[0]
        if (first !in 'a'..'z' && first !in 'A'..'Z') return false
        for (i in 1 until value.length) {
            val c = value[i]
            val valid = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'
            if (!valid) return false
        }
        return true
    }
}
