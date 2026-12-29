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

import kotlinx.coroutines.Dispatchers
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.client.DatasetHosts
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.client.PeerClients
import me.ahoo.wow.client.RetryPolicy
import me.ahoo.wow.client.RoutedCommandClient
import me.ahoo.wow.client.SilentPeers
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.client.WowClientOptions
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowAutoConfiguration.Companion.PEER_HTTP_CLIENT
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.HostFatals
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.NodeModels.Companion.serviceOf
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.web.server.WebFilter
import java.net.http.HttpClient
import kotlin.time.toKotlinDuration

/**
 * The node's peers: where their services are, the one HTTP client the node calls them with, the sagas' calls
 * ([CommandCaller]), the typed clients ([PeerClients], [WowClient]) and the service's [CommandClient], in process and
 * to the peers. Imported by [WowAutoConfiguration], whose order and conditions it shares.
 */
@Configuration(proxyBeanMethods = false)
internal class NodePeers {
    /**
     * Where the peers' services are: each context's public routes at
     * `wow.peers.<context>.public-url`; its internal port at `wow.peers.<context>.url`, else at the nodes
     * `wow.peer.discovery` finds of the service its contract on the class path names (`dns` by default, DNS SRV). An
     * application's own bean, a resolver that discovers them, replaces it for the sagas' calls and the clients alike.
     * The discovery is opened with the node's [observers].
     */
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowEndpointResolver(
        properties: WowProperties,
        contracts: ContractDirectory,
        discoveries: ObjectProvider<PeerDiscovery>,
        environment: Environment,
        context: ApplicationContext,
        fatals: HostFatals,
        observers: ObjectProvider<Observer>,
    ): EndpointResolver = PeerEndpoints.of(
        properties,
        PeerDiscoveries.load(
            context.classLoader,
            discoveries.orderedStream().toList(),
            Dispatchers.IO + fatals.contextOf(ObservedEvent.Fatal.Component.NODE, "peer-discovery"),
        ),
        ProviderSettingsSource(environment),
        contracts.localContexts,
        { peer -> serviceOf(contracts, peer) },
        Observer.of(observers.orderedStream().toList()),
    )

    /**
     * The one HTTP client the node calls its peers with, the sagas' calls and the typed clients alike. Shut down at
     * once with the context: `HttpClient.close`, which Spring infers, waits for every open exchange.
     */
    @Bean(PEER_HTTP_CLIENT, defaultCandidate = false, destroyMethod = "shutdownNow")
    @ConditionalOnMissingBean(name = [PEER_HTTP_CLIENT])
    @InternalWowApi
    fun wowPeerHttpClient(properties: WowProperties): HttpClient =
        configured("wow.peer") { HttpCommandCaller.client(properties.peer.connectTimeout.toKotlinDuration()) }

    /**
     * The client of the other contexts' command gateways the sagas call: the service mode of
     * `wow-client` at the internal ports [endpoints] resolves, as this node's service, each call waiting the wait it
     * goes on with, else this node's `wow.wait.default-timeout`, at most `wow.peer.timeout` or its peer's own, and sent
     * by the route its peer's contract in [contracts] lists.
     */
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowCommandCaller(
        properties: WowProperties,
        identity: NodeIdentity,
        endpoints: EndpointResolver,
        @Qualifier(PEER_HTTP_CLIENT) client: HttpClient,
        contracts: ContractDirectory,
        silent: SilentPeers,
    ): CommandCaller = configured("wow.peer") {
        HttpCommandCaller(
            endpoints,
            identity.service,
            client,
            properties.peer.timeout.toKotlinDuration(),
            properties.peerTimeouts(),
            contracts.fragments.map { it.manifest },
            // A call states at least this node's own wait: the side that pays for the wait sets it.
            properties.wait.defaultTimeout.toKotlinDuration(),
            silent,
        )
    }

    /**
     * The peers' nodes that took a request and did not answer it, which the node's clients, its sagas' calls, its
     * commands and its queries, pass over together for a while ([SilentPeers]).
     */
    @Bean
    @InternalWowApi
    fun wowSilentPeers(observers: ObjectProvider<Observer>): SilentPeers =
        SilentPeers(Observer.of(observers.orderedStream().toList()))

    /**
     * The peer contexts reached over HTTP and their clients in either mode, each
     * built when first used: the service mode naming this node's service, the user mode forwarding the request's
     * `wow.peer.forwarded-headers`. Commands go over HTTP to the contexts `wow.peers` lists alone; reads to every peer
     * a contract on the class path declares, one `wow.peers` does not list in `wow.peer.mode`. A context of `wow.peers`
     * the node serves itself is reached by its sagas' calls alone: its commands and queries stay in the node.
     */
    @Bean
    @InternalWowApi
    fun wowPeerClients(
        properties: WowProperties,
        endpoints: EndpointResolver,
        identity: NodeIdentity,
        contracts: ContractDirectory,
        globalIds: GlobalIdGenerator,
        @Qualifier(PEER_HTTP_CLIENT) httpClient: HttpClient,
        silent: SilentPeers,
    ): PeerClients {
        val peer = properties.peer
        // Read when the start reads the settings, not when a client is first used.
        val retry = configured("wow.peer.retry") {
            RetryPolicy.of(
                peer.retry.maxAttempts,
                peer.retry.maxRetryAfter.toKotlinDuration(),
                peer.retry.initialBackoff.toKotlinDuration(),
            )
        }
        val reached = properties.peers.filterKeys { it !in contracts.localContexts }
        val described = reached.filterValues { it.contract == PeerTargetProperties.Contract.MANIFEST }.keys

        val options = WowClientOptions(
            timeout = peer.timeout.toKotlinDuration(),
            timeouts = properties.peerTimeouts(),
            retry = retry,
            httpClient = httpClient,
            manifestPeers = described,
        )
        return PeerClients(
            reached.mapValues { (_, target) -> target.mode ?: peer.mode },
            contracts.localContexts,
            contracts.peerContexts,
            lazy {
                WowClient.openService(identity.service, endpoints, options, contracts.fragments, globalIds, silent)
            },
            lazy {
                WowClient.openUser(UserCredential.FORWARDED, endpoints, options, contracts.fragments, globalIds, silent)
            },
            peer.mode,
            // The service a subscription reads a peer as: the one its service-mode client states on the internal port,
            // which a peer trusts as the calling service itself, and no other (#7509).
            identity.service,
            described,
            contracts.fragments.map { it.manifest },
            // Of every entry: a dataset listed under a context the node serves itself stays in the node.
            DatasetHosts.of(properties.peers.mapValues { (_, target) -> target.datasets }),
        )
    }

    /**
     * The typed clients of the peers over HTTP in `wow.peer.mode`, for the application that calls a
     * peer explicitly. On their own, the [CommandClient] bean routes to them for the peers `wow.peers` lists, and the
     * [me.ahoo.wow.api.read.QueryApi] bean for every peer whose contract is on the class path.
     * An application replaces it by declaring a [WowClient] bean, not by calling this method.
     */
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowClient(peers: PeerClients): WowClient = peers.client

    /**
     * Puts the `wow.peer.forwarded-headers` of each public request in its handling's coroutine context
     * ([me.ahoo.wow.client.ForwardedHeaders]), which a user-mode client forwards to a peer.
     */
    @Bean
    @InternalWowApi
    fun wowForwardedHeadersFilter(properties: WowProperties): WebFilter =
        ForwardedHeadersFilter(properties.peer.forwardedHeaders.map(String::trim).filter(String::isNotEmpty))

    /**
     * The service's [CommandClient]: command objects sent through the node's gateway, in
     * process to the aggregates it serves, to its peers' command topics for the contexts their api jars declare, and
     * over HTTP to the peer contexts `wow.peers` lists ([PeerClients]), an entry the reads of a peer do not need. It
     * sends as an anonymous caller; [CommandClient.of] gives it another. An application replaces it by declaring a
     * [CommandClient] bean, not by calling this method. It is built on its first use ([DeferredCommandClient]), so a
     * transformer, validator, authorizer or subscription the node is assembled with may take it.
     */
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowCommandClient(
        gateway: ObjectProvider<CommandGateway>,
        peers: ObjectProvider<PeerClients>,
        manifest: ObjectProvider<Manifest>,
        properties: WowProperties,
    ): CommandClient = DeferredCommandClient {
        commandClientOf(
            gateway.getObject(),
            peers.getObject(),
            manifest.ifAvailable,
            properties.http.errorStatuses(),
        )
    }

    private companion object {
        private fun commandClientOf(
            gateway: CommandGateway,
            peers: PeerClients,
            manifest: Manifest?,
            errorStatuses: Map<String, Int>,
        ): CommandClient {
            val statuses = manifest?.let { ErrorStatuses(it, errorStatuses) }
            val local = InProcessCommandClient(gateway) { code, context ->
                statuses?.status(code, context) ?: errorStatuses[code]
            }
            return if (peers.contexts.isEmpty()) local else RoutedCommandClient(local, peers, gateway::aggregatesOf)
        }
    }
}
