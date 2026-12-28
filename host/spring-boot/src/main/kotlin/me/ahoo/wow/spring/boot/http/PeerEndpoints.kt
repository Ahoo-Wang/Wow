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

package me.ahoo.wow.spring.boot.http

import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.PeerMode
import me.ahoo.wow.client.Port
import me.ahoo.wow.runtime.cluster.NodeAddress
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.peerContextKey
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.transport.PortProviders
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import java.net.URI

/**
 * Where the node finds its peers: a context's public routes at its `wow.peers.<context>.public-url`;
 * its internal port at its `wow.peers.<context>.url` when set, else at the [targets] of its service, [serviceOf] the
 * context, as the peer's contract or Manifest names it. A context it can find either way [reaches], without a lookup.
 */
internal class PeerEndpoints(
    private val publicUrls: Map<String, URI>,
    private val internalUrls: Map<String, URI>,
    private val serviceOf: (context: String) -> String?,
    private val targets: PeerTargets,
    private val discovers: Boolean,
    private val serviceUrls: Map<String, URI> = emptyMap(),
    private val checked: EndpointResolver = EndpointResolver.of(publicUrls, internalUrls),
) : EndpointResolver, AutoCloseable {

    /** Static internal URLs keyed by service name: explicit `wow.peer.services`, then contract-mapped `wow.peers`. */
    private val seedsByService: Map<String, List<URI>> = buildMap<String, MutableSet<URI>> {
        serviceUrls.forEach { (service, uri) -> getOrPut(service) { LinkedHashSet() }.add(uri) }
        internalUrls.forEach { (context, uri) ->
            serviceOf(context)?.let { service -> getOrPut(service) { LinkedHashSet() }.add(uri) }
        }
    }.mapValues { (_, uris) -> uris.toList() }

    override suspend fun resolve(context: String, port: Port): URI? = resolveAll(context, port).firstOrNull()

    override suspend fun resolveAll(context: String, port: Port): List<URI> {
        checked.resolve(context, port)?.let { return listOf(it) }
        if (port == Port.PUBLIC || !discovers) return emptyList()
        return serviceOf(context)?.let { targets.targetsOf(it, context) }.orEmpty()
    }

    /** Direct internal-port URI of [node] in [service] when discovery tracks node ids; null otherwise (#7856). */
    suspend fun targetOf(service: String, node: String): URI? =
        if (discovers && service !in seedsByService) targets.targetOf(service, node) else null

    /** Seed internal-port URIs of [service] for resolving wait origins (#7856). */
    suspend fun targetsOfService(service: String): List<URI> {
        seedsByService[service]?.let { return it }
        if (!discovers) return emptyList()
        return targets.targetsOf(service, service)
    }

    /** Notes that every seed of [service] failed to answer, so discovery may look again sooner. */
    fun serviceUnreachable(service: String) {
        if (discovers && service !in seedsByService) {
            targets.unreachable(service, service)
        }
    }

    override suspend fun resolveService(service: String, port: Port): URI? =
        resolveAllService(service, port).firstOrNull()

    override suspend fun resolveAllService(service: String, port: Port): List<URI> =
        if (port == Port.INTERNAL) targetsOfService(service) else emptyList()

    override fun unreachableService(service: String, port: Port) {
        if (port == Port.INTERNAL) {
            serviceUnreachable(service)
        }
    }

    override suspend fun reaches(context: String, port: Port): Boolean =
        checked.resolve(context, port) != null || port == Port.INTERNAL && discovers && serviceOf(context) != null

    override fun unreachable(context: String, port: Port) {
        if (port == Port.INTERNAL && context !in internalUrls) {
            serviceOf(context)?.let { targets.unreachable(it, context) }
        }
    }

    override fun close() = targets.close()

    companion object {
        /**
         * The endpoints of [properties]' peers, their internal ports found as `wow.peer.discovery` says among
         * [discoveries], [serviceOf] each context. A peer of `wow.peers` called in service mode that nothing can find
         * (no `url`, and either the `static` discovery or no service name for it) refuses the start; an entry for one
         * of [localContexts], the contexts the node serves and never calls over HTTP, is not checked: several services
         * share one file of peers. Two discoveries of one type from one source are refused here, by the node that uses
         * them ([PeerDiscoveryDuplicate.report]). The discovery is opened with the [observer] it tells what it meets
         * ([PeerDiscoveryConfig.observer]).
         */
        fun of(
            properties: WowProperties,
            discoveries: PeerDiscoveries,
            settings: ProviderSettingsSource,
            localContexts: Set<String>,
            serviceOf: (context: String) -> String?,
            observer: Observer = Observer.NONE,
        ): PeerEndpoints {
            PeerDiscoveryDuplicate.report(discoveries.duplicates)
            val type = PeerDiscoveries.normalizeType(properties.peer.discovery)
            val discovery = discoveries.of(type)
            val discovers = discovery !== StaticPeerDiscovery
            // A peer called in user mode goes to its public routes, whose own URL it has.
            val unlisted = properties.peers.filterKeys { it !in localContexts }.filterValues {
                it.url == null && (it.mode ?: properties.peer.mode) == PeerMode.SERVICE
            }.keys
            unlisted.forEach { context ->
                configCheck(
                    discovers && serviceOf(context) != null,
                    peerUrlKey(context),
                    null,
                    "Set it to the peer's internal port, http://host:port.",
                ) {
                    if (discovers) {
                        "Peer $context has no url, and no contract on the class path names its service to look up."
                    } else {
                        "Peer $context has no url, and wow.peer.discovery is static."
                    }
                }
            }
            properties.peer.services.forEach(::checkServiceUrl)
            val publicUrls = properties.peers.mapNotNull { (context, target) ->
                target.publicUrl?.let { context to it }
            }.toMap()
            val internalUrls = properties.peers.mapNotNull { (context, target) ->
                target.url?.let { context to it }
            }.toMap()
            val checked = EndpointResolver.of(publicUrls, internalUrls)
            val config = PeerDiscoveryConfig.of(
                type,
                settings.options("wow.${PeerDiscoveries.PREFIX}.$type", discovery.options),
                observer = observer,
            )
            val opened = PortProviders.configured(config.key) { discovery.open(config) }
            return Closing.onFailure(listOf(opened)) {
                PeerEndpoints(
                    publicUrls,
                    internalUrls,
                    serviceOf,
                    opened,
                    discovers,
                    properties.peer.services.toMap(),
                    checked,
                )
            }
        }
    }
}

/** Spring Boot's map-binding spelling of a peer context's internal URL key: bracketed when [context] holds a dot. */
internal fun peerUrlKey(context: String): String = "${peerContextKey(context)}.url"

/** Spring Boot's map-binding spelling of a peer service's seed URL key: bracketed when [service] holds a dot. */
private fun peerServiceKey(service: String): String =
    if ('.' in service) "wow.peer.services.[$service]" else "wow.peer.services.$service"

private fun checkServiceUrl(service: String, uri: URI) {
    val host = uri.host?.takeIf { it.isNotBlank() }
    val port = if (uri.port == -1) HTTP_DEFAULT_PORT else uri.port
    val valid = uri.scheme == "http" &&
        uri.rawUserInfo == null &&
        uri.rawAuthority?.contains('@') != true &&
        (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") &&
        uri.rawQuery == null &&
        uri.rawFragment == null &&
        host != null &&
        port in 1..MAX_PORT &&
        NodeAddress.isAddress(NodeAddress.of(host, port))
    configCheck(
        valid,
        peerServiceKey(service),
        null,
        "Set it to the peer service's internal port, http://host:port.",
    ) {
        "The internal URL of peer service $service (${peerServiceKey(service)}) is not an http://host:port URL; " +
            "it is not shown, as a URL may hold a credential."
    }
}

private const val HTTP_DEFAULT_PORT = 80
private const val MAX_PORT = 65_535
