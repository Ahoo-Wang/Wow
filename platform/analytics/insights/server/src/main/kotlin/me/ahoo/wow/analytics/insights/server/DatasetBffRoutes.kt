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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.insights.server

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.platform.console.ConsoleProperties
import me.ahoo.wow.platform.console.relay.HttpRelay
import me.ahoo.wow.platform.console.relay.RelayGuard
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.platform.console.relay.RelayPaths
import me.ahoo.wow.platform.console.relay.RelayProblems
import me.ahoo.wow.platform.console.relay.RelayTimeout
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.json.WowJson
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Builds the Wow Insights Federated Dataset BFF WebFlux routes on top of `:console-relay`:
 * - `GET /wow/dataset?tag=<tag>` aggregates all configured upstreams concurrently (or returns an empty list with a
 *   digest ETag when no upstreams are configured), deduplicates first-win by `name`, rewrites each entry's `path`
 *   under `{prefix}/{upstream}`, and surfaces partial failures in `missing` (omitting `ETag`). An upstream that lists a
 *   path [ConsoleProperties.isSameOriginPath] refuses counts as failed, all its entries. When no upstream listed, it
 *   relays a 403 when every upstream refused the caller, else a 401 when one answered it, and otherwise answers 503
 *   `wow.peer.unavailable`: a 403 beside an upstream that failed says nothing of what that one would list.
 * - `{prefix}/{upstream}/wow/dataset` and every path below it forward requests through [HttpRelay], streaming
 *   `POST`/`PUT`/`PATCH` request bodies and upstream responses while bounding declared `DELETE` request bodies to
 *   [HttpRelay.MAX_DELETE_BODY_BYTES] (256 KiB; `413` above).
 *
 * Both routes forward the request headers [DatasetBffHeaders] lists and no others, and share [RelayGuard] with the
 * console view-store relay.
 */
fun datasetBffRoutes(
    options: DatasetBffOptions,
    fetcher: DatasetDirectoryFetcher? = null,
    proxyWebClient: WebClient = WebClientDatasetDirectoryFetcher.proxyWebClient(options),
    forwardsIdentity: Boolean = false,
    lifecycle: RelayLifecycle = RelayLifecycle.NONE,
): RouterFunction<ServerResponse> {
    val directoryFetcher = fetcher ?: WebClientDatasetDirectoryFetcher(
        webClient = WebClientDatasetDirectoryFetcher.directoryWebClient(options),
        forwardsIdentity = forwardsIdentity,
        timeout = options.timeout,
    )
    val handler = DatasetBffHandler(options, directoryFetcher, proxyWebClient, forwardsIdentity, lifecycle)
    val datasetsPath = WebClientDatasetDirectoryFetcher.DATASETS_PATH
    val proxyPredicate = RequestPredicates.path("${options.prefix}/*$datasetsPath")
        .or(RequestPredicates.path("${options.prefix}/*$datasetsPath/**"))
    return RouterFunctions.route(RequestPredicates.GET(datasetsPath), handler::list)
        .andRoute(proxyPredicate, handler::proxy)
        .filter(RelayGuard(INVALID_PROXY_PATH_DETAIL))
}

private class DatasetBffHandler(
    private val options: DatasetBffOptions,
    private val fetcher: DatasetDirectoryFetcher,
    proxyWebClient: WebClient,
    forwardsIdentity: Boolean,
    lifecycle: RelayLifecycle,
) {
    private val relay: HttpRelay = HttpRelay(
        webClient = proxyWebClient,
        timeout = RelayTimeout.PerRead(options.timeout),
        forwardsHeader = { name -> DatasetBffHeaders.forwards(name, forwardsIdentity) },
        mapFailure = { upstream, failure ->
            val code = if (HttpRelay.isTimeout(failure)) {
                FrameworkCodes.QUERY_TIMEOUT
            } else {
                FrameworkCodes.PEER_UNAVAILABLE
            }
            RelayProblems.respondCode(code, "Dataset upstream '$upstream' is unavailable.")
        },
        stopped = lifecycle.stopped,
    )

    fun list(request: ServerRequest): Mono<ServerResponse> {
        val tagResult = parseTagParameter(request)
        if (tagResult is TagResult.Invalid) {
            return tagResult.response
        }
        val tag = (tagResult as TagResult.Valid).tag
        checkAcceptable(request)?.let { return it }

        if (options.upstreams.isEmpty()) {
            return listingResponse(request, emptyList(), emptyList())
        }

        val calls = options.upstreams.entries.map { (name, baseUri) ->
            Mono.defer { fetcher.fetch(name, baseUri, request, tag) }
                .onErrorResume { failure ->
                    val fatal = Fatals.fatalIn(failure)
                    if (fatal != null) Mono.error(fatal) else Mono.just(UpstreamListing.Degraded)
                }
                .map { name to it }
        }
        return Flux.mergeSequential(calls, maxOf(calls.size, 1), 1)
            .collectList()
            .flatMap { perUpstream -> answerListing(request, perUpstream) }
    }

    fun proxy(request: ServerRequest): Mono<ServerResponse> {
        val parsed = parseProxyPath(options.prefix, request.uri().rawPath)
            ?: return RelayProblems.respondCode(FrameworkCodes.REQUEST_MALFORMED, INVALID_PROXY_PATH_DETAIL)
        val baseUri = options.upstreams[parsed.upstream]
            ?: return RelayProblems.respondCode(
                FrameworkCodes.QUERY_DATASET_NOT_FOUND,
                "Unknown dataset upstream '${parsed.upstream}'.",
            )
        val targetUri = RelayPaths.target(baseUri, parsed.suffix, request.uri().rawQuery)
            ?: return RelayProblems.respondCode(FrameworkCodes.REQUEST_MALFORMED, INVALID_PROXY_PATH_DETAIL)
        return relay.forward(request, targetUri, parsed.upstream)
    }

    private fun answerListing(
        request: ServerRequest,
        fetched: List<Pair<String, UpstreamListing>>,
    ): Mono<ServerResponse> {
        val perUpstream = fetched.map { (name, listing) -> name to degradeUnsafePaths(name, listing) }
        val refusals = perUpstream.mapNotNull { (_, listing) -> listing as? UpstreamListing.Refused }
        val missing = perUpstream.mapNotNull { (name, listing) -> name.takeIf { listing is UpstreamListing.Degraded } }
        if (perUpstream.any { it.second is UpstreamListing.Listed }) {
            return listingResponse(request, mergeFirstWin(perUpstream), missing)
        }
        val status = refusalStatus(refusals, degraded = missing.isNotEmpty())
            ?: return RelayProblems.respondCode(
                FrameworkCodes.PEER_UNAVAILABLE,
                "A dataset upstream is unavailable, so the datasets cannot be listed.",
            )
        return refusalResponse(refusals, status)
    }

    /**
     * [listing], or [UpstreamListing.Degraded] when any path in it is not a same-origin path: clients send the caller's
     * credentials to a listed path, and leaving out that entry alone would pass the rest off as the whole listing.
     */
    private fun degradeUnsafePaths(upstream: String, listing: UpstreamListing): UpstreamListing {
        if (listing !is UpstreamListing.Listed || listing.entries.all { ConsoleProperties.isSameOriginPath(it.path) }) {
            return listing
        }
        logger.warn { "Dataset BFF degraded: upstream '$upstream' lists an entry whose path is not a same-origin path." }
        return UpstreamListing.Degraded
    }

    /**
     * The refusal that answers a directory no upstream listed, or null when none does. A 403 does only when no upstream
     * is [degraded]: one that failed might list for this caller once it is back. A 401 does either way: the caller has
     * to sign in again whatever the others answer.
     */
    private fun refusalStatus(refusals: List<UpstreamListing.Refused>, degraded: Boolean): HttpStatus? = when {
        !degraded && refusals.any { it.status == HttpStatus.FORBIDDEN.value() } -> HttpStatus.FORBIDDEN
        refusals.any { it.status == HttpStatus.UNAUTHORIZED.value() } -> HttpStatus.UNAUTHORIZED
        else -> null
    }

    private fun mergeFirstWin(perUpstream: List<Pair<String, UpstreamListing>>): List<Map<String, Any?>> {
        val seen = HashSet<String>()
        return perUpstream.flatMap { (upstream, listing) ->
            val entries = (listing as? UpstreamListing.Listed)?.entries.orEmpty()
            entries.filter { seen.add(it.name) }.map { rewriteEntry(upstream, it) }
        }
    }

    private fun rewriteEntry(upstream: String, entry: DatasetEntry): Map<String, Any?> = buildMap {
        put("name", entry.name)
        put("context", entry.context)
        put("dataset", entry.dataset)
        put("title", entry.title)
        entry.description?.let { put("description", it) }
        entry.version?.let { put("version", it) }
        if (entry.tags.isNotEmpty()) put("tags", entry.tags)
        put("path", "${options.prefix}/$upstream${entry.path}")
    }

    private fun listingResponse(
        request: ServerRequest,
        datasets: List<Any>,
        missing: List<String>,
    ): Mono<ServerResponse> {
        if (missing.isNotEmpty()) {
            val payload = WowJson.mapper.writeValueAsBytes(mapOf("datasets" to datasets, "missing" to missing))
            return ServerResponse.ok()
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_PRIVATE_NO_CACHE)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(payload)
        }
        val body = WowJson.mapper.writeValueAsBytes(mapOf("datasets" to datasets))
        val etag = etagOf(body)
        if (matchesIfNoneMatch(request, etag)) {
            return ServerResponse.status(HttpStatus.NOT_MODIFIED)
                .eTag(etag)
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_PRIVATE_NO_CACHE)
                .build()
        }
        return ServerResponse.ok()
            .eTag(etag)
            .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_PRIVATE_NO_CACHE)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body)
    }

    private fun refusalResponse(refusals: List<UpstreamListing.Refused>, status: HttpStatus): Mono<ServerResponse> {
        val first = refusals.first { it.status == status.value() }
        val (answeredStatus, body) = first.problem?.let { status.value() to it } ?: ownRefusal(status.value()).let {
            it.status to it.body()
        }
        return ServerResponse.status(answeredStatus)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .headers { headers ->
                if (first.authenticate.isNotEmpty()) {
                    headers.addAll(HttpHeaders.WWW_AUTHENTICATE, first.authenticate)
                }
            }
            .bodyValue(body)
    }

    private fun ownRefusal(status: Int) = if (status == HttpStatus.FORBIDDEN.value()) {
        RelayProblems.ofCode(FrameworkCodes.AUTH_FORBIDDEN, "The dataset upstreams refused the caller.")
    } else {
        RelayProblems.ofCode(FrameworkCodes.AUTH_UNAUTHENTICATED, "A dataset upstream did not authenticate the caller.")
    }

    private sealed interface TagResult {
        class Valid(val tag: String?) : TagResult
        class Invalid(val response: Mono<ServerResponse>) : TagResult
    }

    private fun parseTagParameter(request: ServerRequest): TagResult {
        val params = request.queryParams()
        val tagParam = WebClientDatasetDirectoryFetcher.TAG_PARAM
        val unexpected = params.keys.firstOrNull { it != tagParam }
        if (unexpected != null) {
            val detail = "'$unexpected' is a query parameter, which this route does not take: " +
                "only '$tagParam' is supported."
            val violation = Violation.of(unexpected, FrameworkCodes.QUERY_INVALID, detail)
            return TagResult.Invalid(RelayProblems.respondCode(FrameworkCodes.QUERY_INVALID, detail, listOf(violation)))
        }
        val values = params[tagParam] ?: return TagResult.Valid(null)
        if (values.size != 1 || values.single().isBlank()) {
            val detail = "Query parameter '$tagParam' must be a single non-blank value."
            val violation = Violation.of(tagParam, FrameworkCodes.QUERY_INVALID, detail)
            return TagResult.Invalid(RelayProblems.respondCode(FrameworkCodes.QUERY_INVALID, detail, listOf(violation)))
        }
        return TagResult.Valid(values.single().trim())
    }

    private fun checkAcceptable(request: ServerRequest): Mono<ServerResponse>? {
        val rawHeaders = request.headers().header(HttpHeaders.ACCEPT)
        if (rawHeaders.isEmpty()) return null
        val accepted = try {
            request.headers().accept()
        } catch (_: InvalidMediaTypeException) {
            return RelayProblems.respondCode(FrameworkCodes.REQUEST_MALFORMED, "Invalid Accept header.")
        }
        if (accepted.isEmpty()) return null
        val acceptable = ANSWERED_MEDIA_TYPES.any { target -> qualityOf(accepted, target) > 0.0 }
        if (acceptable) return null
        return RelayProblems.respondStatus(
            HttpStatus.NOT_ACCEPTABLE,
            "The route answers in ${ANSWERED_MEDIA_TYPES.joinToString()}.",
        )
    }

    private fun qualityOf(ranges: List<MediaType>, target: MediaType): Double {
        var bestSpecificity = -1
        var bestParams = -1
        var bestQuality = 0.0
        for (range in ranges) {
            if (!range.includes(target)) continue
            val specificity = when {
                !range.isWildcardType && !range.isWildcardSubtype -> 2
                !range.isWildcardType -> 1
                else -> 0
            }
            val paramCount = range.parameters.count { (k, _) -> !k.equals("q", ignoreCase = true) }
            if (specificity > bestSpecificity || (specificity == bestSpecificity && paramCount >= bestParams)) {
                bestSpecificity = specificity
                bestParams = paramCount
                bestQuality = range.qualityValue
            }
        }
        return bestQuality
    }
}

private data class ParsedProxyPath(val upstream: String, val suffix: String)

private fun parseProxyPath(prefix: String, rawPath: String?): ParsedProxyPath? {
    val lead = "$prefix/"
    if (rawPath == null || !rawPath.startsWith(lead)) return null
    val remainder = rawPath.removePrefix(lead)
    val slash = remainder.indexOf('/')
    if (slash <= 0) return null
    val upstream = remainder.substring(0, slash)
    val suffix = remainder.substring(slash)
    val datasetsPath = WebClientDatasetDirectoryFetcher.DATASETS_PATH
    if (suffix != datasetsPath && !suffix.startsWith("$datasetsPath/")) return null
    return ParsedProxyPath(upstream, suffix)
}

internal fun etagOf(body: ByteArray): String {
    val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
    return "\"${digest.take(ETAG_DIGEST_HEX_LENGTH)}\""
}

/**
 * RFC 9110 §13.1.2 weak `If-None-Match` comparison, explicitly supporting `*` on GET before any Spring conditional
 * check.
 */
internal fun matchesIfNoneMatch(request: ServerRequest, etag: String): Boolean {
    val lines = request.headers().header(HttpHeaders.IF_NONE_MATCH)
    if (lines.isEmpty()) return false
    val combined = lines.joinToString(",").trim()
    if (combined == "*") return true
    return parseEntityTags(combined)?.any { it == etag } == true
}

private fun parseEntityTags(header: String): List<String>? {
    val tags = ArrayList<String>()
    var i = 0
    while (i < header.length) {
        i = header.skipTagSeparators(i)
        if (i >= header.length) break
        if (header.startsWith("W/", i)) i += 2
        if (i >= header.length || header[i] != '"') return null
        val end = header.indexOf('"', i + 1)
        if (end < 0) return null
        tags += header.substring(i, end + 1)
        i = header.skipSpaces(end + 1)
        if (i < header.length && header[i] != ',') return null
    }
    return tags.takeIf { it.isNotEmpty() }
}

private fun String.skipTagSeparators(from: Int): Int {
    var i = from
    while (i < length && this[i] in TAG_SEPARATORS) i++
    return i
}

private fun String.skipSpaces(from: Int): Int {
    var i = from
    while (i < length && (this[i] == ' ' || this[i] == '\t')) i++
    return i
}

private val logger = KotlinLogging.logger {}

private const val TAG_SEPARATORS = " \t,"

private const val INVALID_PROXY_PATH_DETAIL = "Invalid dataset proxy path."
private const val CACHE_CONTROL_PRIVATE_NO_CACHE = "private, no-cache"
private const val ETAG_DIGEST_HEX_LENGTH = 16
private val ANSWERED_MEDIA_TYPES = listOf(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON)
