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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * One item in a Layer 2 delegated access-policy partial-evaluation batch sent to `POST /wow/internal/access/resolve`.
 */
@WowSpi
@Poko
class AccessResolveRequest @InternalWowApi constructor(
    val aggregate: AggregateType,
    val queryType: String,
    val policyVersion: String = "",
    val service: String? = null,
) {
    init {
        require(queryType in KNOWN_QUERY_TYPES) {
            "Unknown queryType '$queryType'; expected one of $KNOWN_QUERY_TYPES."
        }
    }

    companion object {
        private val KNOWN_QUERY_TYPES: Set<String> = setOf(
            "single",
            "list",
            "paged",
            "cursor",
            "count",
            "aggregation",
            "state",
            "trace",
            "describe",
        )

        /** Builds an [AccessResolveRequest] normalizing [queryType] to lowercase. */
        @JvmStatic
        @JvmOverloads
        fun of(
            aggregate: AggregateType,
            queryType: String,
            policyVersion: String = "",
            service: String? = null,
        ): AccessResolveRequest = AccessResolveRequest(
            aggregate = aggregate,
            queryType = queryType.lowercase(Locale.ROOT),
            policyVersion = policyVersion,
            service = service?.takeIf(String::isNotBlank),
        )
    }
}

/**
 * Result of partial evaluation for one [aggregate] returned by `POST /wow/internal/access/resolve`.
 */
@WowSpi
@Poko
class AccessResolveResult @InternalWowApi constructor(
    val aggregate: AggregateType,
    val authorized: Boolean,
    val denyCode: String? = null,
    val predicate: AccessPredicate? = null,
    val policyVersion: String,
    val ttlSeconds: Int,
) {
    init {
        require(policyVersion.isNotBlank()) { "policyVersion must not be blank." }
        require(ttlSeconds >= 0) { "ttlSeconds must be >= 0, got $ttlSeconds." }
        if (authorized) {
            require(predicate != null) { "An authorized AccessResolveResult must include a predicate." }
            require(denyCode == null) { "An authorized AccessResolveResult must not carry a denyCode." }
        } else {
            require(predicate == null) { "A denied AccessResolveResult must not carry a predicate." }
        }
    }

    companion object {
        /** Builds an [AccessResolveResult]. */
        @JvmStatic
        @JvmOverloads
        fun of(
            aggregate: AggregateType,
            authorized: Boolean,
            denyCode: String? = null,
            predicate: AccessPredicate? = null,
            policyVersion: String,
            ttlSeconds: Int,
        ): AccessResolveResult = AccessResolveResult(
            aggregate = aggregate,
            authorized = authorized,
            denyCode = denyCode,
            predicate = predicate,
            policyVersion = policyVersion,
            ttlSeconds = ttlSeconds,
        )
    }
}

/**
 * Fail-closed failure raised by [AccessResolveClient] when delegated partial evaluation cannot complete securely
 * (missing/vouched identity headers, unreachable upstream, non-200 response, or malformed payload).
 */
@WowSpi
class AccessResolveException(
    val status: Int?,
    val code: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Layer 2 internal client for `POST /wow/internal/access/resolve` with a bounded short-TTL fail-closed cache keyed by
 * `callerDigest × aggregate × queryType × policyVersion`.
 *
 * - Evaluates distinct owning contexts concurrently.
 * - Strictly refuses to send bare vouched (`Wow-Call`) or empty identity headers.
 * - Respects `ttlSeconds = 0` by bypassing caching and evicting any prior entry.
 * - Fails closed with [AccessResolveException] whenever an upstream is unreachable after cache miss/expiry.
 */
@WowSpi
class AccessResolveClient(
    private val service: String,
    private val endpoints: EndpointResolver,
    private val identityHeaders: suspend (Caller) -> Map<String, String>,
    private val httpClient: HttpClient = defaultHttpClient(),
    private val requestTimeout: Duration = DEFAULT_REQUEST_TIMEOUT,
    private val maxCacheTtl: Duration = DEFAULT_MAX_CACHE_TTL,
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) : AutoCloseable {
    private val ownsClient: Boolean = ownedDefaultClients.remove(httpClient) != null
    private data class CacheKey(
        val callerDigest: String,
        val aggregate: AggregateType,
        val queryType: String,
        val policyVersion: String,
    )

    private data class BatchKey(
        val context: String,
        val service: String?,
    )

    private data class ResolvedEndpoint(
        val base: URI,
        val viaService: Boolean,
    )

    private class CacheEntry(
        val result: AccessResolveResult,
        val expiresAt: ComparableTimeMark,
    )

    private val cache = ConcurrentHashMap<CacheKey, CacheEntry>()

    init {
        require(service.isNotBlank()) { "Service name must not be blank." }
        require(requestTimeout.isPositive()) { "requestTimeout must be positive." }
        require(!maxCacheTtl.isNegative()) { "maxCacheTtl must not be negative." }
        require(maxCacheEntries > 0) { "maxCacheEntries must be positive." }
    }

    /**
     * Resolves access predicates for [requests] on behalf of [caller], returning cached results within TTL and
     * querying each owning context's internal port concurrently on cache misses.
     */
    suspend fun resolve(
        caller: Caller,
        requests: List<AccessResolveRequest>,
    ): Map<AggregateType, AccessResolveResult> {
        if (requests.isEmpty()) return emptyMap()
        val unique = deduplicateRequests(requests)
        val digest = callerDigestOf(caller)
        val now = timeSource.markNow()
        val results = LinkedHashMap<AggregateType, AccessResolveResult>(unique.size)
        val misses = ArrayList<AccessResolveRequest>()

        for (req in unique) {
            val key = CacheKey(digest, req.aggregate, req.queryType, req.policyVersion)
            val cached = cache[key]
            if (cached != null && now < cached.expiresAt) {
                results[req.aggregate] = cached.result
            } else {
                if (cached != null) {
                    cache.remove(key, cached)
                }
                misses += req
            }
        }
        if (misses.isEmpty()) return results

        val headers = validatedIdentityHeaders(caller)
        val byTarget = misses.groupBy { BatchKey(it.aggregate.context, it.service?.takeIf(String::isNotBlank)) }
        val fetched = coroutineScope {
            byTarget.map { (target, batch) ->
                async { fetchBatch(target, batch, headers) }
            }.awaitAll()
        }
        val afterFetch = timeSource.markNow()
        for ((batch, resolvedByAggregate) in fetched) {
            for (req in batch) {
                val resolved = resolvedByAggregate[req.aggregate]
                    ?: throw AccessResolveException(
                        status = null,
                        code = FrameworkCodes.PEER_UNAVAILABLE,
                        message = "Upstream response omitted aggregate ${req.aggregate}.",
                    )
                val key = CacheKey(digest, req.aggregate, req.queryType, req.policyVersion)
                if (resolved.ttlSeconds > 0 && maxCacheTtl.isPositive()) {
                    val effectiveTtl = minOf(resolved.ttlSeconds.seconds, maxCacheTtl)
                    if (cache.size >= maxCacheEntries) {
                        evictExpiredOrOldest(afterFetch)
                    }
                    cache[key] = CacheEntry(resolved, afterFetch + effectiveTtl)
                } else {
                    cache.remove(key)
                }
                results[req.aggregate] = resolved
            }
        }
        return results
    }

    /** Removes all cached entries. */
    fun invalidateAll() {
        cache.clear()
    }

    private fun deduplicateRequests(requests: List<AccessResolveRequest>): List<AccessResolveRequest> {
        val seen = HashMap<AggregateType, AccessResolveRequest>(requests.size)
        val unique = ArrayList<AccessResolveRequest>(requests.size)
        for (req in requests) {
            val prior = seen.putIfAbsent(req.aggregate, req)
            if (prior == null) {
                unique += req
            } else {
                require(prior == req) {
                    "Cannot resolve aggregate ${req.aggregate} with conflicting request parameters in one batch " +
                        "($prior vs $req); resolve distinct query types in separate calls."
                }
            }
        }
        return unique
    }

    /** Current number of entries held in the short-TTL cache. */
    fun cacheSize(): Int = cache.size

    private suspend fun validatedIdentityHeaders(caller: Caller): Map<String, String> {
        val headers = identityHeaders(caller)
        if (headers.isEmpty()) {
            throw AccessResolveException(
                status = null,
                code = FrameworkCodes.AUTH_UNAUTHENTICATED,
                message = "Full caller identity headers are required for $ACCESS_RESOLVE_PATH.",
            )
        }
        if (headers.keys.any { it.equals(WowHeaders.CALL, ignoreCase = true) }) {
            throw AccessResolveException(
                status = null,
                code = FrameworkCodes.AUTH_FORBIDDEN,
                message = "Bare vouched ${WowHeaders.CALL} headers are forbidden on $ACCESS_RESOLVE_PATH.",
            )
        }
        return headers
    }

    @Suppress("ThrowsCount") // Each fail-closed transport/protocol refusal raises AccessResolveException.
    private suspend fun fetchBatch(
        target: BatchKey,
        batch: List<AccessResolveRequest>,
        headers: Map<String, String>,
    ): Pair<List<AccessResolveRequest>, Map<AggregateType, AccessResolveResult>> {
        val resolved = resolveEndpoint(target)
        val uri = URI.create("${resolved.base.toString().trimEnd('/')}$ACCESS_RESOLVE_PATH")
        val payload = WowJson.mapper.createObjectNode().apply {
            val array = putArray("requests")
            batch.forEach { req ->
                array.addObject()
                    .put("aggregate", req.aggregate.toString())
                    .put("queryType", req.queryType)
            }
        }
        val builder = HttpRequest.newBuilder(uri)
            .timeout(requestTimeout.toJavaDuration())
            .header("Content-Type", "application/json")
            .header(WowHeaders.SERVICE, service)
            .POST(HttpRequest.BodyPublishers.ofByteArray(ClientJson.write(payload)))
        headers.forEach { (name, value) -> builder.header(name, value) }

        val (status, body) = exchange(builder.build(), uri, resolved, target)
        if (status != HTTP_OK) {
            val code = parseProblemCode(body) ?: when (status) {
                HTTP_UNAUTHORIZED -> FrameworkCodes.AUTH_UNAUTHENTICATED
                HTTP_FORBIDDEN -> FrameworkCodes.AUTH_FORBIDDEN
                else -> FrameworkCodes.PEER_UNAVAILABLE
            }
            throw AccessResolveException(
                status = status,
                code = code,
                message = "Upstream $uri refused access resolve with HTTP $status ($code).",
            )
        }
        return batch to parseResults(body, uri)
    }

    /**
     * The status and body of [request] to [uri]: the whole exchange, its body included, within the request's timeout,
     * since the JDK's own ends with the head (#6807) and a body stalled after it would hold the query that waits on
     * this decision (#9831); the body read up to the transport's bound, as every other peer answer is. Each failure
     * fails closed as `wow.peer.unavailable`, and one that leaves the endpoint unanswered marks it [unreachable].
     * An exchange given up before its body was read, on the timeout or the caller's cancellation, is cancelled, and a
     * head that arrives after that has its body discarded, so no connection is held by a body nobody reads, as
     * `HttpTransport.within` does (#9302).
     */
    @Suppress("ThrowsCount") // Each way the exchange fails closed is its own refusal.
    private suspend fun exchange(
        request: HttpRequest,
        uri: URI,
        resolved: ResolvedEndpoint,
        target: BatchKey,
    ): Pair<Int, ByteArray> {
        val exchange = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofPublisher())
        val read = AtomicBoolean(false)
        val answered = try {
            // On real time, whatever dispatcher the caller runs on: the exchange is the network's.
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(requestTimeout) {
                    // A copy is awaited, so giving up cancels the exchange below with `cancel(true)`, not `cancel(false)`.
                    val response = exchange.copy().await()
                    read.set(true)
                    response.statusCode() to response.body().bytes(DEFAULT_MAX_RESPONSE_BYTES)
                }
            }
        } catch (ex: IOException) {
            unreachable(resolved, target)
            throw AccessResolveException(
                status = null,
                code = FrameworkCodes.PEER_UNAVAILABLE,
                message = "Failed to call $uri: ${ex.message}",
                cause = ex,
            )
        } catch (ex: ResponseTooLargeException) {
            throw AccessResolveException(
                status = null,
                code = FrameworkCodes.PEER_UNAVAILABLE,
                message = "Upstream $uri answered access resolve with too large a body: ${ex.message}",
                cause = ex,
            )
        } finally {
            if (!read.get()) {
                // Discard is registered before the cancel, so a head that has arrived or races it frees its connection.
                exchange.whenComplete { response, _ -> response?.body()?.discard() }
                exchange.cancel(true)
            }
        }
        if (answered == null) {
            unreachable(resolved, target)
            throw AccessResolveException(
                status = null,
                code = FrameworkCodes.PEER_UNAVAILABLE,
                message = "Upstream $uri did not answer access resolve within $requestTimeout.",
            )
        }
        return answered
    }

    /** Marks the endpoint [resolved] for [target] unreachable, so the next call tries another. */
    private fun unreachable(resolved: ResolvedEndpoint, target: BatchKey) {
        if (resolved.viaService && target.service != null) {
            endpoints.unreachableService(target.service, Port.INTERNAL)
        } else {
            endpoints.unreachable(target.context, Port.INTERNAL)
        }
    }

    private suspend fun resolveEndpoint(target: BatchKey): ResolvedEndpoint {
        endpoints.resolve(target.context, Port.INTERNAL)?.let { uri ->
            return ResolvedEndpoint(checkedEndpoint(uri, "context '${target.context}'"), viaService = false)
        }
        val targetService = target.service
        if (targetService != null) {
            if (!SERVICE_NAME_PATTERN.matches(targetService)) {
                throw AccessResolveException(
                    status = null,
                    code = FrameworkCodes.PEER_UNAVAILABLE,
                    message = "Invalid peer service name for context '${target.context}'.",
                )
            }
            endpoints.resolveService(targetService, Port.INTERNAL)?.let { uri ->
                return ResolvedEndpoint(checkedEndpoint(uri, "service '$targetService'"), viaService = true)
            }
        }
        val detail = if (targetService != null) {
            "No internal endpoint available for context '${target.context}' (service '$targetService')."
        } else {
            "No internal endpoint available for context '${target.context}'."
        }
        throw AccessResolveException(
            status = null,
            code = FrameworkCodes.PEER_UNAVAILABLE,
            message = detail,
        )
    }

    private fun checkedEndpoint(uri: URI, target: String): URI {
        val validScheme = uri.scheme == "http" || uri.scheme == "https"
        if (!validScheme || uri.host.isNullOrBlank()) {
            throw AccessResolveException(
                status = null,
                code = FrameworkCodes.PEER_UNAVAILABLE,
                message = "Resolved internal endpoint for $target is not a valid http or https URL.",
            )
        }
        return withoutUserInfo(uri)
    }

    @Suppress("ThrowsCount") // Each fail-closed response validation refusal raises AccessResolveException.
    private fun parseResults(body: ByteArray, uri: URI): Map<AggregateType, AccessResolveResult> {
        val root = try {
            ClientJson.mapper.readTree(body)
        } catch (ex: JacksonException) {
            throw AccessResolveException(
                status = HTTP_OK,
                code = FrameworkCodes.PEER_UNAVAILABLE,
                message = "Invalid JSON response from $uri: ${ex.message}",
                cause = ex,
            )
        }
        val array = root.get("results")?.takeIf { it.isArray }
            ?: throw AccessResolveException(
                status = HTTP_OK,
                code = FrameworkCodes.PEER_UNAVAILABLE,
                message = "Response from $uri is missing 'results' array.",
            )
        val out = LinkedHashMap<AggregateType, AccessResolveResult>(array.size())
        for (node in array) {
            val item = try {
                val aggText = node.get("aggregate")?.takeIf { it.isString }?.asString()
                    ?: throw IllegalArgumentException("Missing 'aggregate'.")
                val dot = aggText.indexOf('.')
                require(dot > 0 && dot == aggText.lastIndexOf('.') && dot < aggText.length - 1) {
                    "Invalid aggregate '$aggText'."
                }
                val aggregate = AggregateType(aggText.substring(0, dot), aggText.substring(dot + 1))
                val authorized = node.get("authorized")?.takeIf { it.isBoolean }?.booleanValue()
                    ?: throw IllegalArgumentException("Missing boolean 'authorized'.")
                val denyCode = node.get("denyCode")?.takeIf { it.isString }?.asString()
                val predicateNode = node.get("predicate")?.takeIf { !it.isNull && !it.isMissingNode }
                val predicate = predicateNode?.let(AccessPredicateJson::fromJsonNode)
                val policyVersion = node.get("policyVersion")?.takeIf { it.isString }?.asString()
                    ?: throw IllegalArgumentException("Missing 'policyVersion'.")
                val ttlSeconds = node.get("ttlSeconds")?.takeIf { it.isIntegralNumber }?.intValue()
                    ?: throw IllegalArgumentException("Missing integer 'ttlSeconds'.")
                AccessResolveResult(aggregate, authorized, denyCode, predicate, policyVersion, ttlSeconds)
            } catch (ex: IllegalArgumentException) {
                throw AccessResolveException(
                    status = HTTP_OK,
                    code = FrameworkCodes.PEER_UNAVAILABLE,
                    message = "Invalid AccessResolveResult from $uri: ${ex.message}",
                    cause = ex,
                )
            }
            out[item.aggregate] = item
        }
        return out
    }

    private fun parseProblemCode(body: ByteArray): String? = try {
        ClientJson.mapper.readTree(body).get("code")?.takeIf { it.isString }?.asString()
    } catch (_: JacksonException) {
        null
    }

    /** Closes the default [HttpClient] when this client created it; leaves an injected [HttpClient] open. */
    override fun close() {
        if (ownsClient) {
            runCatching { httpClient.shutdownNow() }
            runCatching { httpClient.close() }
        }
    }

    private fun evictExpiredOrOldest(now: ComparableTimeMark) {
        cache.entries.removeIf { (_, entry) -> now >= entry.expiresAt }
        val excess = cache.size - maxCacheEntries + 1
        if (excess <= 0) return
        val toEvict = maxOf(excess, (maxCacheEntries / EVICT_DIVISOR).coerceAtLeast(1))
        cache.entries
            .sortedBy { it.value.expiresAt }
            .take(toEvict)
            .forEach { (key, entry) -> cache.remove(key, entry) }
    }

    companion object {
        /** Internal route path for Layer 2 batch partial evaluation. */
        const val ACCESS_RESOLVE_PATH: String = "/wow/internal/access/resolve"

        private const val HTTP_OK = 200
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val DEFAULT_MAX_CACHE_ENTRIES = 4096
        private const val EVICT_DIVISOR = 4
        private val SERVICE_NAME_PATTERN = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        private val DEFAULT_CONNECT_TIMEOUT: Duration = 2.seconds
        private val DEFAULT_REQUEST_TIMEOUT: Duration = 5.seconds
        private val DEFAULT_MAX_CACHE_TTL: Duration = 30.seconds
        private val ownedDefaultClients = Collections.synchronizedMap(WeakHashMap<HttpClient, Boolean>())

        private fun defaultHttpClient(): HttpClient = HttpClient.newBuilder()
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT.toJavaDuration())
            .build()
            .also { ownedDefaultClients[it] = true }

        /**
         * Deterministic lowercase SHA-256 hex digest of [caller]'s full identity (tenant, scope, subject, crossScope,
         * service, and sorted attributes including roles and claims) used to isolate cache keys without storing raw
         * claims.
         */
        @JvmStatic
        fun callerDigestOf(caller: Caller): String {
            val canonical = buildString {
                append(caller.tenantId).append('\u0000')
                append(caller.scope.ownerId.orEmpty()).append('\u0000')
                append(caller.scope.spaceId.orEmpty()).append('\u0000')
                append(caller.subject.orEmpty()).append('\u0000')
                append(caller.crossScope).append('\u0000')
                append(caller.service)
                caller.attributes.entries.sortedBy { it.key }.forEach { (key, values) ->
                    append('\u0001').append(key).append('=')
                    values.forEachIndexed { idx, value ->
                        if (idx > 0) append('\u0002')
                        append(value)
                    }
                }
            }
            val bytes = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
