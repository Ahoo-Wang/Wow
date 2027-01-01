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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.FrameworkErrors
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
            service: String? = null,
        ): AccessResolveRequest = AccessResolveRequest(
            aggregate = aggregate,
            queryType = queryType.lowercase(Locale.ROOT),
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
    val ttlSeconds: Int,
) {
    init {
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
            ttlSeconds: Int,
        ): AccessResolveResult = AccessResolveResult(
            aggregate = aggregate,
            authorized = authorized,
            denyCode = denyCode,
            predicate = predicate,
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
) : RuntimeException(message, cause) {
    /**
     * Whether [code] came from an owning peer's Wow problem response or this client's own identity check, rather than
     * a transport failure, a missing or malformed answer, or a codeless proxy/mesh 401/403 (`serviceCode == null`).
     */
    @property:InternalWowApi
    var peerDecided: Boolean = true
        private set

    @InternalWowApi
    constructor(
        status: Int?,
        code: String,
        message: String,
        cause: Throwable? = null,
        peerDecided: Boolean,
    ) : this(status, code, message, cause) {
        this.peerDecided = peerDecided
    }
}

/**
 * Whether a refusal by [code] says something of the caller, which holds for the time the peer gives it: an
 * application's code, or one the error catalog lists below 500. Any other may end at any moment: an outage or a limit
 * of the peer's (5xx, 429), a `wow.` code of a newer peer, which this client cannot tell from one, and none at all,
 * a blank one included.
 */
internal fun isDecidedRefusal(code: String?): Boolean {
    if (code.isNullOrBlank()) return false
    val status = FrameworkErrors.BY_CODE[code]?.status ?: return !code.startsWith(FrameworkCodes.PREFIX)
    return status < PeerProblem.INTERNAL_ERROR && status != PeerProblem.TOO_MANY_REQUESTS
}

/**
 * Layer 2 internal client for `POST /wow/internal/access/resolve` with a bounded short-TTL fail-closed cache keyed by
 * `callerDigest × aggregate × queryType × target × origin tenant`.
 *
 * - States beside the identity headers who it asks for and in which target it reads, so an owning service that reads
 *   another caller, or another space, out of the headers refuses the question instead of answering it for that one.
 * - Evaluates distinct owning contexts concurrently, each through the nodes of its service as every request to a peer
 *   goes ([HttpTransport]): the next one in turn, on to another where one is not reached or refuses before handling, each
 *   at most once, past one that went silent.
 * - Strictly refuses to send bare vouched (`Wow-Call`) or empty identity headers.
 * - Respects `ttlSeconds = 0` by bypassing caching and evicting any prior entry; so it treats a refusal that decides
 *   nothing of the caller ([isDecidedRefusal]), whatever its `ttlSeconds`: the next question is asked again. Each
 *   owning context's answer is cached, or evicts, as it comes in, whatever then comes of the others'.
 * - Fails closed with [AccessResolveException] whenever no node of an upstream answers after cache miss/expiry, the
 *   lookup of its nodes and the exchange each bounded by the request timeout.
 */
@WowSpi
class AccessResolveClient(
    service: String,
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
        val targetScope: TargetScope?,
        val originTenantId: String?,
    )

    private data class BatchKey(
        val context: String,
        val service: String?,
    )

    /**
     * The nodes one question may go to, [listed] for the peer it [name]s, as its lookup found them; [unreachable] tells
     * the resolver of that list to look again. The question carries them to the [transport] in its coroutine context.
     */
    private class Nodes(
        val name: String,
        val listed: List<URI>,
        val unreachable: () -> Unit,
    ) : AbstractCoroutineContextElement(Nodes) {
        companion object Key : CoroutineContext.Key<Nodes>
    }

    /** What the [transport] asks for a peer's nodes: those of the question it sends ([Nodes]), and no others. */
    private object QuestionNodes : EndpointResolver by EndpointResolver.NONE {
        override suspend fun resolveAll(context: String, port: Port): List<URI> =
            currentCoroutineContext()[Nodes]?.listed.orEmpty()
    }

    private class CacheEntry(
        val result: AccessResolveResult,
        val expiresAt: ComparableTimeMark,
    )

    private val cache = ConcurrentHashMap<CacheKey, CacheEntry>()

    init {
        require(service.isNotBlank()) { "Service name must not be blank." }
        require(requestTimeout.isPositive() && requestTimeout.isFinite()) {
            "requestTimeout must be positive and finite."
        }
        require(!maxCacheTtl.isNegative()) { "maxCacheTtl must not be negative." }
        require(maxCacheEntries > 0) { "maxCacheEntries must be positive." }
    }

    /** Asks each node at most once, without a retry: a query waits for the answer. Its silent nodes are its own. */
    private val transport =
        HttpTransport(QuestionNodes, ClientMode.Service(service), httpClient, requestTimeout, RetryPolicy.NONE)

    /**
     * Resolves access predicates for [requests] on behalf of [caller], returning cached results within TTL and
     * querying each owning context's internal port concurrently on cache misses. [caller] reads in its own tenant and
     * scope.
     */
    suspend fun resolve(
        caller: Caller,
        requests: List<AccessResolveRequest>,
    ): Map<AggregateType, AccessResolveResult> = resolve(caller, requests, targetScope = null)

    /**
     * As the overload without a target, of a [caller] that reads in the target [targetScope] it named (`Wow-Scope`),
     * null for none: [caller] acts in it already, and [originTenantId] is the tenant it came from, which is the one its
     * identity headers say. The owning service admits the target itself.
     */
    suspend fun resolve(
        caller: Caller,
        requests: List<AccessResolveRequest>,
        targetScope: TargetScope?,
        originTenantId: String? = null,
    ): Map<AggregateType, AccessResolveResult> {
        if (requests.isEmpty()) return emptyMap()
        requireStated(caller)
        val unique = deduplicateRequests(requests)
        val digest = callerDigestOf(caller)
        val origin = originTenantId ?: caller.tenantId
        val now = timeSource.markNow()
        val results = LinkedHashMap<AggregateType, AccessResolveResult>(unique.size)
        val misses = ArrayList<AccessResolveRequest>()
        fun keyOf(req: AccessResolveRequest) =
            CacheKey(digest, req.aggregate, req.queryType, targetScope, origin)

        for (req in unique) {
            val key = keyOf(req)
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
        val byOwner = misses.groupBy { BatchKey(it.aggregate.context, it.service?.takeIf(String::isNotBlank)) }
        val fetched = coroutineScope {
            byOwner.map { (owner, batch) ->
                async {
                    val question = questionOf(caller, batch, targetScope, origin)
                    val answered = fetchBatch(owner, question, caller, headers)
                    // Not once all have answered: another owner's failure ends the batch, and would leave cached what
                    // this one no longer vouches for.
                    val afterFetch = timeSource.markNow()
                    batch.forEach { req -> answered[req.aggregate]?.let { cacheResult(keyOf(req), it, afterFetch) } }
                    batch to answered
                }
            }.awaitAll()
        }
        for ((batch, resolvedByAggregate) in fetched) {
            for (req in batch) {
                results[req.aggregate] = resolvedByAggregate[req.aggregate]
                    ?: throw AccessResolveException(
                        status = null,
                        code = FrameworkCodes.PEER_UNAVAILABLE,
                        message = "Upstream response omitted aggregate ${req.aggregate}.",
                        peerDecided = false,
                    )
            }
        }
        return results
    }

    private fun cacheResult(key: CacheKey, resolved: AccessResolveResult, now: ComparableTimeMark) {
        val cacheable = (resolved.authorized || isDecidedRefusal(resolved.denyCode)) &&
            resolved.ttlSeconds > 0 &&
            maxCacheTtl.isPositive()
        if (cacheable) {
            val effectiveTtl = minOf(resolved.ttlSeconds.seconds, maxCacheTtl)
            if (cache.size >= maxCacheEntries) {
                evictExpiredOrOldest(now)
            }
            cache[key] = CacheEntry(resolved, now + effectiveTtl)
        } else {
            cache.remove(key)
        }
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

    /** Refuses a question that could not say who it asks for: before the cache, which holds no such answer. */
    private fun requireStated(caller: Caller) {
        if (caller.subject == null) {
            throw AccessResolveException(
                status = null,
                code = FrameworkCodes.AUTH_UNAUTHENTICATED,
                message = "A caller without a subject is not resolved on $ACCESS_RESOLVE_PATH.",
            )
        }
    }

    private fun questionOf(
        caller: Caller,
        batch: List<AccessResolveRequest>,
        targetScope: TargetScope?,
        originTenantId: String,
    ): ObjectNode = encodeAccessResolveQuestion(caller, batch, targetScope, originTenantId)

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

    private suspend fun fetchBatch(
        owner: BatchKey,
        question: ObjectNode,
        caller: Caller,
        headers: Map<String, String>,
    ): Map<AggregateType, AccessResolveResult> {
        // On real time, as the exchange below: a lookup that never ends fails closed, whatever the caller's clock.
        val nodes = withContext(Dispatchers.IO) { withTimeoutOrNull(requestTimeout) { nodesOf(owner) } }
            ?: throw unavailable("The node lookup of context '${owner.context}' did not end within $requestTimeout.")
        val request = PeerRequest(
            context = nodes.name,
            path = ACCESS_RESOLVE_PATH,
            caller = caller,
            call = null,
            // A request's headers replace the transport's, which names this service: the caller's never name another.
            headers = headers.filterKeys { !it.equals(WowHeaders.SERVICE, ignoreCase = true) },
            body = ClientJson.write(question),
        )
        // On real time, whatever dispatcher the caller runs on: the exchange is the network's.
        val answer = withContext(Dispatchers.IO + nodes) { transport.exchange(request, Exchange.QUERY) }
        return when (answer) {
            is Answer.Ok -> parseAccessResolveResults(answer.value, nodes.name)
            is Answer.Problem -> throw refusalOf(answer.problem, nodes)
        }
    }

    /**
     * How a question to [nodes] that ended as [problem] fails closed: by the code and status of the node that answered
     * it, else, a failure the transport met itself, as `wow.peer.unavailable`. The resolver hears of a list that let the
     * question down, but for a node that went silent beside others: they are asked from now on, and the list read again
     * would bring it back among them ([SilentPeers]).
     */
    private fun refusalOf(problem: PeerProblem, nodes: Nodes): AccessResolveException {
        val cause = problem.cause
        if (cause == null) {
            // A gateway's own code is no refusal of the peer's (#10541): the status says what it is.
            val code = problem.serviceCode ?: when (problem.status) {
                HTTP_UNAUTHORIZED -> FrameworkCodes.AUTH_UNAUTHENTICATED
                HTTP_FORBIDDEN -> FrameworkCodes.AUTH_FORBIDDEN
                else -> FrameworkCodes.PEER_UNAVAILABLE
            }
            return AccessResolveException(
                status = problem.status,
                code = code,
                message = "Upstream ${nodes.name} refused access resolve with HTTP ${problem.status} ($code).",
                peerDecided = problem.serviceCode != null,
            )
        }
        val unanswered = cause is HttpTimeoutException && cause !is HttpConnectTimeoutException
        if (cause is IOException && !(unanswered && nodes.listed.size > 1)) nodes.unreachable()
        val message = when {
            unanswered -> "Upstream ${nodes.name} did not answer access resolve within $requestTimeout."
            cause is ResponseTooLargeException ->
                "Upstream ${nodes.name} answered access resolve with too large a body: ${cause.message}"
            else -> "Failed to call ${nodes.name}: ${problem.detail}"
        }
        return unavailable(message, cause)
    }

    private fun unavailable(message: String, cause: Throwable? = null) = AccessResolveException(
        status = null,
        code = FrameworkCodes.PEER_UNAVAILABLE,
        message = message,
        cause = cause,
        peerDecided = false,
    )

    /** The nodes of [target]: those listed for its context, else for its service; refused when neither lists one. */
    @Suppress("ThrowsCount") // Each way a target has no node to ask is its own refusal.
    private suspend fun nodesOf(target: BatchKey): Nodes {
        val context = "context '${target.context}'"
        val ofContext = endpoints.resolveAll(target.context, Port.INTERNAL)
        if (ofContext.isNotEmpty()) {
            return checkedNodes(context, ofContext) { endpoints.unreachable(target.context, Port.INTERNAL) }
        }
        val service = target.service ?: throw unavailable("No internal endpoint available for $context.")
        if (!SERVICE_NAME_PATTERN.matches(service)) throw unavailable("Invalid peer service name for $context.")
        val ofService = endpoints.resolveAllService(service, Port.INTERNAL)
        if (ofService.isEmpty()) {
            throw unavailable("No internal endpoint available for $context (service '$service').")
        }
        return checkedNodes("service '$service'", ofService) {
            endpoints.unreachableService(service, Port.INTERNAL)
        }
    }

    /** [listed] as the nodes of [name], refused whole when one is no address a question can be sent to. */
    private fun checkedNodes(name: String, listed: List<URI>, unreachable: () -> Unit): Nodes {
        val valid = listed.all { (it.scheme == "http" || it.scheme == "https") && !it.host.isNullOrBlank() }
        if (!valid) throw unavailable("Resolved internal endpoint for $name is not a valid http or https URL.")
        return Nodes(name, listed, unreachable)
    }

    /**
     * Closes the default [HttpClient] when this client created it, ending the questions in flight; leaves an injected
     * [HttpClient] open.
     */
    override fun close() {
        if (ownsClient) httpClient.closeNow()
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

        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val DEFAULT_MAX_CACHE_ENTRIES = 4096
        private const val EVICT_DIVISOR = 4
        private val SERVICE_NAME_PATTERN = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        private val DEFAULT_CONNECT_TIMEOUT: Duration = 2.seconds
        private val DEFAULT_REQUEST_TIMEOUT: Duration = 5.seconds
        private val DEFAULT_MAX_CACHE_TTL: Duration = 30.seconds
        private val ownedDefaultClients = Collections.synchronizedMap(WeakHashMap<HttpClient, Boolean>())

        /** It goes through no proxy, whatever the JVM is set to: internal ports are reached directly. */
        private fun defaultHttpClient(): HttpClient = HttpClient.newBuilder()
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT.toJavaDuration())
            .proxy(ProxySelector.of(null))
            .build()
            .also { ownedDefaultClients[it] = true }

        /**
         * Deterministic lowercase SHA-256 hex digest of [caller]'s full identity (tenant, scope, subject, crossScope,
         * service, tenantLevel, rolesKnown, and sorted attributes including roles and claims) using length-prefixed
         * framing so distinct caller identities have distinct cache keys without storing raw claims.
         */
        @JvmStatic
        fun callerDigestOf(caller: Caller): String = computeCallerDigest(caller)
    }
}
