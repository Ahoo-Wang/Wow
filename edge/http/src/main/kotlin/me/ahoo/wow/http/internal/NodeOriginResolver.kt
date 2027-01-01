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

package me.ahoo.wow.http.internal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.NodeAddress
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.spi.wait.Origin
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

/**
 * Resolves a wait's [Origin] (`service`, `node`) to its internal `host:port` address on the reader's side (#7856):
 *
 * - **Same service** (`origin.service == service`): resolves directly from this node's live memberships
 *   ([localMember]), refreshing on miss or after [unreachable].
 * - **Another service**: tries [directTarget] first (for registries that track node ids in instance metadata, such as
 *   Spring Cloud's `wow-node`), then queries `GET /wow/internal/members` on a seed from [serviceSeeds], verifies the
 *   response names [Origin.service] and valid `host:port` addresses ([NodeAddress.isAddress]), and caches the service's
 *   `node -> address` table for [cacheTtl]. Within it, [refreshCooldown] bounds two things apart: each node is asked
 *   for directly once in it, so one node's lookup holds no other's back; and the service's discovery and members are
 *   read again, on a miss or an [unreachable] notification, once in it for all its nodes. An [unreachable] report older
 *   than [cacheTtl] is dropped at the next one or the next lookup, and with an expired table all but those within
 *   [refreshCooldown] are, so the reports of nodes that are gone for good do not add up.
 *
 * Unknown, dead or unconfigured origins return `null` without throwing or stalling callers.
 */
@InternalWowApi
class NodeOriginResolver(
    /** This node's service name, sent in `Wow-Service` on internal member queries. */
    private val service: String,
    /** Resolves a node of this service from local lease memberships. */
    private val localMember: suspend (node: String, refresh: Boolean) -> String?,
    /** Resolves a peer node directly when discovery tracks node ids; null otherwise. */
    private val directTarget: suspend (service: String, node: String) -> URI? = { _, _ -> null },
    /** Seed internal-port URIs of a peer service (configured service URLs, peer URLs, or discovery). */
    private val serviceSeeds: suspend (service: String) -> List<URI> = { emptyList() },
    /** Notifies discovery that every seed of a peer service failed to answer. */
    private val seedsUnreachable: (service: String) -> Unit = {},
    /** HTTP client for `GET /wow/internal/members` on peer seeds. */
    private val client: HttpClient = InternalHttp.client(),
    /** How long a peer service's member table stays fresh. */
    private val cacheTtl: Duration = DEFAULT_CACHE_TTL,
    /**
     * Minimum interval between forced refreshes of a peer service on miss or [unreachable], and between two direct
     * lookups of one node ([directTarget]) while the service's table is fresh.
     */
    private val refreshCooldown: Duration = DEFAULT_REFRESH_COOLDOWN,
    /** Timeout of a single `GET /wow/internal/members` request. */
    private val lookupTimeout: Duration = DEFAULT_LOOKUP_TIMEOUT,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : OriginResolver {
    private val staleLocal = ConcurrentHashMap.newKeySet<String>()
    private val peers = ConcurrentHashMap<String, PeerEntry>()

    /** The [address] a node was reported unreachable at, and when. */
    private class StaleNode(val address: String, val markedAt: TimeMark)

    private class PeerEntry(private val timeSource: TimeSource) {
        val lock = Mutex()

        @Volatile
        var members: Map<String, String> = emptyMap()

        @Volatile
        var fetched: TimeMark? = null

        /** When the service's discovery or members were last read again before the table expired. */
        @Volatile
        var forced: TimeMark? = null

        /** Node -> address reported unreachable, until the service is read again for it or the report is old. */
        val staleNodes = ConcurrentHashMap<String, StaleNode>()
        val warned = AtomicBoolean()

        /** Node -> when it was last asked for directly; read and written under [lock]. */
        private val asked = HashMap<String, TimeMark>()

        fun fresh(ttl: Duration): Boolean = fetched?.let { it.elapsedNow() < ttl } == true

        /** Whether [node] may be asked for directly now, once per [cooldown]; it is then marked as asked for. */
        fun mayAsk(node: String, cooldown: Duration): Boolean {
            if (asked[node]?.let { it.elapsedNow() < cooldown } == true) return false
            markAsked(node, cooldown)
            return true
        }

        /**
         * Marks [node] as asked for directly now. The marks older than [cooldown] are dropped, so only the nodes asked
         * for within it are held.
         */
        fun markAsked(node: String, cooldown: Duration) {
            asked.values.removeIf { it.elapsedNow() >= cooldown }
            asked[node] = timeSource.markNow()
        }

        fun cached(node: String, ttl: Duration): String? {
            if (!fresh(ttl)) return null
            val address = members[node] ?: return null
            return if (staleNodes[node]?.address == address) null else address
        }

        /** [node] was reported unreachable at [address]; the reports older than [ttl] are dropped. */
        fun reportDead(node: String, address: String, ttl: Duration) {
            dropReports(ttl)
            staleNodes[node] = StaleNode(address, timeSource.markNow())
        }

        /** Drops the reports of [age] or older. */
        fun dropReports(age: Duration) {
            staleNodes.values.removeIf { it.markedAt.elapsedNow() >= age }
        }

        /** The address [node] was reported unreachable at, which the table then no longer holds; null for none. */
        fun dropDead(node: String): String? {
            val dead = staleNodes[node]?.address ?: return null
            if (members[node] == dead) members = members - node
            return dead
        }
    }

    override suspend fun resolve(origin: Origin): String? {
        if (origin.service == service) {
            val refresh = staleLocal.remove(origin.node)
            return localMember(origin.node, refresh)?.takeIf(NodeAddress::isAddress)
        }
        return resolvePeer(origin)
    }

    override fun unreachable(origin: Origin, address: String) {
        if (origin.service == service) {
            staleLocal.add(origin.node)
            return
        }
        peers[origin.service]?.reportDead(origin.node, address, cacheTtl)
    }

    /** How many nodes of [service] are held as reported unreachable, for a test. */
    internal fun staleCount(service: String): Int = peers[service]?.staleNodes?.size ?: 0

    private suspend fun resolvePeer(origin: Origin): String? {
        val peer = peers.computeIfAbsent(origin.service) { PeerEntry(timeSource) }
        peer.cached(origin.node, cacheTtl)?.let { return it }
        return peer.lock.withLock {
            peer.cached(origin.node, cacheTtl)?.let { return@withLock it }
            val deadAddress = peer.dropDead(origin.node)
            val expired = !peer.fresh(cacheTtl)
            // An expired table holds no address a report speaks of; only one within the cooldown still has to keep a
            // dead address out, which the discovery's own cache may list on.
            peer.dropReports(if (expired) refreshCooldown else cacheTtl)
            val canForce = expired || peer.forced?.let { it.elapsedNow() < refreshCooldown } != true
            // Its report is kept until the discovery may be read again: what that has cached may still list it there.
            val invalidated = deadAddress != null && canForce
            if (invalidated) {
                peer.staleNodes.remove(origin.node)
                seedsUnreachable(origin.service)
            }
            resolveDirect(peer, origin, deadAddress, expired, invalidated)?.let { return@withLock it }
            if (!canForce) {
                return@withLock peer.members[origin.node]
            }
            refreshFromSeeds(peer, origin, expired, invalidated)
        }
    }

    /**
     * The address a direct lookup of [origin] finds, cached; null when it finds none, finds the [deadAddress] again, or
     * the node was asked for within the cooldown. An [expired] table asks whenever that was, and its miss is marked as
     * any other, as the table read next is fresh. A discovery to be read again ([invalidated]) is asked too: the
     * service's own cooldown bounds it.
     */
    private suspend fun resolveDirect(
        peer: PeerEntry,
        origin: Origin,
        deadAddress: String?,
        expired: Boolean,
        invalidated: Boolean,
    ): String? {
        if (!expired && !peer.mayAsk(origin.node, refreshCooldown) && !invalidated) return null
        val address = tryDirect(origin)?.takeIf { invalidated || it != deadAddress }
        if (address != null) {
            cacheDirect(peer, origin.node, address, expired, invalidated)
        } else if (expired && !invalidated) {
            peer.markAsked(origin.node, refreshCooldown)
        }
        return address
    }

    /**
     * Caches the [address] a direct lookup found for [node]. Of an [expired] table it is the only entry left, the
     * others being as old. Only a lookup that had the discovery read again ([invalidated]) spends the service's
     * cooldown: any other leaves the next node's as it was.
     */
    private fun cacheDirect(peer: PeerEntry, node: String, address: String, expired: Boolean, invalidated: Boolean) {
        val now = timeSource.markNow()
        peer.members = if (expired) mapOf(node to address) else peer.members + (node to address)
        if (expired) peer.fetched = now
        if (invalidated) peer.forced = now
        peer.staleNodes.remove(node)
        peer.warned.set(false)
    }

    @Suppress("TooGenericExceptionCaught") // Discovery failure falls back to seeds or drops cleanly.
    private suspend fun tryDirect(origin: Origin): String? = try {
        directTarget(origin.service, origin.node)?.let(::addressOf)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.debug(failure) { "Direct origin lookup of ${origin.node} in ${origin.service} failed." }
        null
    }

    private suspend fun refreshFromSeeds(
        peer: PeerEntry,
        origin: Origin,
        expired: Boolean,
        invalidated: Boolean,
    ): String? {
        val seeds = discoverSeeds(peer, origin.service)
        if (seeds.isEmpty()) {
            val now = timeSource.markNow()
            if (expired) {
                peer.members = emptyMap()
                peer.fetched = now
            }
            peer.forced = now
            return null
        }
        for (seed in seeds) {
            val address = addressOf(seed) ?: continue
            val members = fetchMembers(address, origin.service) ?: continue
            val now = timeSource.markNow()
            peer.members = members
            peer.fetched = now
            if (!expired) peer.forced = now
            peer.staleNodes.clear()
            peer.warned.set(false)
            return members[origin.node]
        }
        if (!invalidated) {
            seedsUnreachable(origin.service)
        }
        val now = timeSource.markNow()
        if (expired) {
            peer.members = emptyMap()
            peer.fetched = now
        }
        peer.forced = now
        return null
    }

    @Suppress("TooGenericExceptionCaught") // Unconfigured discovery (e.g. DNS without namespace) drops cleanly.
    private suspend fun discoverSeeds(peer: PeerEntry, targetService: String): List<URI> = try {
        serviceSeeds(targetService)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (peer.warned.compareAndSet(false, true)) {
            logger.warn {
                "Could not discover seeds for peer service $targetService (${failure.message ?: failure.javaClass.simpleName}); " +
                    "wait signals for its nodes will be dropped until it can be discovered."
            }
        }
        emptyList()
    }

    @Suppress("TooGenericExceptionCaught") // Unreachable or malformed seed tries the next seed.
    private suspend fun fetchMembers(seedAddress: String, expectedService: String): Map<String, String>? = try {
        val request = HttpRequest.newBuilder(InternalHttp.uri(seedAddress, InternalHttp.MEMBERS_PATH))
            .timeout(lookupTimeout.toJavaDuration())
            .header(WowHeaders.SERVICE, service)
            .GET()
            .build()
        val response = BoundedHttpExchange.sendBytes(
            client = client,
            request = request,
            timeout = lookupTimeout,
            maxBytes = MAX_MEMBERS_RESPONSE_BYTES,
        ) { "Seed $seedAddress did not finish ${InternalHttp.MEMBERS_PATH} within $lookupTimeout." }
        if (response.statusCode() != OK) {
            logger.debug {
                "Seed $seedAddress answered HTTP ${response.statusCode()} on ${InternalHttp.MEMBERS_PATH} " +
                    "for $expectedService."
            }
            return null
        }
        val decoded = ClusterCodec.decodeMembers(response.body())
        if (decoded.service != expectedService) {
            logger.warn {
                "Seed $seedAddress answered members of service ${decoded.service}, not $expectedService; ignoring."
            }
            return null
        }
        decoded.members.filter { NodeAddress.isAddress(it.address) }.associate { it.node to it.address }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.debug(failure) { "Failed to read ${InternalHttp.MEMBERS_PATH} from $seedAddress for $expectedService." }
        null
    }

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}
        private const val OK = 200
        private const val HTTP_DEFAULT_PORT = 80
        private const val MAX_PORT = 65_535
        internal const val MAX_MEMBERS_RESPONSE_BYTES = 1024 * 1024

        /** How long a peer service's member table stays cached. */
        val DEFAULT_CACHE_TTL: Duration = 30.seconds

        /** Minimum interval between forced refreshes on miss or unreachable. */
        val DEFAULT_REFRESH_COOLDOWN: Duration = 2.seconds

        /** Timeout for one `GET /wow/internal/members` request to a seed. */
        val DEFAULT_LOOKUP_TIMEOUT: Duration = 2.seconds

        /** Converts a peer internal-port [uri] into a validated `host:port` address, or null if invalid. */
        internal fun addressOf(uri: URI): String? {
            if (uri.scheme != "http") return null
            if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return null
            if (!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return null
            if (uri.rawQuery != null || uri.rawFragment != null) return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = if (uri.port == -1) HTTP_DEFAULT_PORT else uri.port
            if (port !in 1..MAX_PORT) return null
            return NodeAddress.of(host, port).takeIf(NodeAddress::isAddress)
        }
    }
}
