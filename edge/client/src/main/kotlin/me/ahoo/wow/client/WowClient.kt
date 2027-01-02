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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.CommandIndex
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.WowJson
import java.net.http.HttpClient
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The typed clients of the peers' HTTP routes, all on one JDK [HttpClient] and one
 * [EndpointResolver], in one [ClientMode]: [commands] sends command objects as the location-transparent
 * [CommandClient] does in process, and [queries] reads their snapshots, events, datasets and states as the [QueryApi]
 * does. A peer's commands and state classes are found in the contract its api jar carries, read from
 * the class path: a consumer depends on the peer's `*-api` and writes no path.
 *
 * Open it in its mode with [service] or [user], giving its [EndpointResolver] and optional [WowClientOptions]. Close
 * it when done: it closes the JDK client it built, with what is in flight on it ([close]), not one it was given
 * ([WowClientOptions.httpClient]).
 *
 * ```kotlin
 * val endpoints = EndpointResolver.of(emptyMap(), mapOf("eshop-ordering" to URI.create("http://ordering:9090")))
 * WowClient.service("basket-service", endpoints).use { client ->
 *     client.commands.of(caller).wait(body, to = EshopOrderingContract.Order.ref(tenantId, id))
 * }
 * ```
 */
class WowClient private constructor(
    private val http: HttpCommandClient,
    private val httpQueries: HttpQueryApi,
    private val transport: HttpTransport,
    private val ids: GlobalIdGenerator,
    /** Ends the JDK client this client built, with it; null when it was given one. */
    private val owned: AutoCloseable?,
) : AutoCloseable {
    /** The query client of the peers' read routes, for a caller ([QueryApi.of]); see [HttpQueryApi]. */
    val queries: QueryApi get() = httpQueries

    /** The command client, sending as an anonymous caller until [CommandClient.of] gives it another. */
    val commands: CommandClient get() = http

    /**
     * The peer contexts described by their Manifest alone ([WowClientOptions.manifestPeers]), whose Manifests
     * [manifestOf] reads.
     */
    val manifestPeers: Set<String> get() = http.manifestPeers

    /**
     * The Manifest of [context], a peer described by its Manifest alone ([WowClientOptions.manifestPeers]), read from
     * its `GET /wow/manifest` as [caller] and kept a minute, as the [NamedCommand]s to it are checked against: what a
     * console or a gateway offers of its commands.
     */
    suspend fun manifestOf(context: String, caller: Caller): Manifest =
        (http.of(caller) as HttpCommandClient).manifestOf(context)

    /**
     * A [DatasetDirectory] targeting the datasets served by [peer] (a peer context or a federated Dataset BFF key in
     * [EndpointResolver]) as [caller], optionally scoped to [target].
     */
    @JvmOverloads
    fun datasetsOf(peer: String, caller: Caller, target: TargetScope? = null): DatasetDirectory =
        HttpDatasetDirectory(peer, caller, target, transport, httpQueries, ids)

    /**
     * Closes the JDK client this client built, now: it waits for no answer and no stream. What is in flight fails, a
     * command sent and not yet answered as `wow.command.unknown`. A JDK client it was given stays open, its owner's to
     * close, and what is in flight on it goes on.
     */
    override fun close() {
        owned?.close()
    }

    companion object {
        /**
         * The default bound of a request without a wait of its own: 35 seconds (the default 30-second query budget
         * plus the 5-second answer grace), so a slow query receives the server's 504 `wow.query.timeout` before the
         * client gives up and passes the node over.
         */
        val DEFAULT_TIMEOUT: Duration = 35.seconds

        /**
         * Opens a client in service mode ([ClientMode.Service]) as the service named [name] (`Wow-Service`), calling
         * the peers' internal ports at [endpoints] with [options].
         */
        @JvmStatic
        @JvmOverloads
        fun service(
            name: String,
            endpoints: EndpointResolver,
            options: WowClientOptions = WowClientOptions(),
        ): WowClient = openService(name, endpoints, options)

        /**
         * Opens a client in user mode ([ClientMode.User]), calling the peers' public routes at [endpoints] with
         * [credential] and [options].
         */
        @JvmStatic
        @JvmOverloads
        fun user(
            credential: UserCredential,
            endpoints: EndpointResolver,
            options: WowClientOptions = WowClientOptions(),
        ): WowClient = openUser(credential, endpoints, options)

        /**
         * Opens a service-mode [WowClient] with Wow's own host collaborators ([contracts], [ids], [silent]) and
         * transport bounds ([maxResponseBytes], [maxEventLineBytes], [streamIdleTimeout]).
         */
        @InternalWowApi
        fun openService(
            name: String,
            endpoints: EndpointResolver,
            options: WowClientOptions = WowClientOptions(),
            contracts: List<ManifestFragment>? = null,
            ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7,
            silent: SilentPeers? = null,
            maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
            maxEventLineBytes: Int = DEFAULT_MAX_EVENT_LINE_BYTES,
            streamIdleTimeout: Duration = DEFAULT_STREAM_IDLE_TIMEOUT,
        ): WowClient {
            require(name.isNotBlank()) { "A service is named." }
            return open(
                ClientMode.Service(name),
                endpoints,
                options,
                contracts,
                ids,
                silent,
                maxResponseBytes,
                maxEventLineBytes,
                streamIdleTimeout,
            )
        }

        /**
         * Opens a user-mode [WowClient] with Wow's own host collaborators ([contracts], [ids], [silent]) and
         * transport bounds ([maxResponseBytes], [maxEventLineBytes], [streamIdleTimeout]).
         */
        @InternalWowApi
        fun openUser(
            credential: UserCredential,
            endpoints: EndpointResolver,
            options: WowClientOptions = WowClientOptions(),
            contracts: List<ManifestFragment>? = null,
            ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7,
            silent: SilentPeers? = null,
            maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
            maxEventLineBytes: Int = DEFAULT_MAX_EVENT_LINE_BYTES,
            streamIdleTimeout: Duration = DEFAULT_STREAM_IDLE_TIMEOUT,
        ): WowClient = open(
            ClientMode.User(credential),
            endpoints,
            options,
            contracts,
            ids,
            silent,
            maxResponseBytes,
            maxEventLineBytes,
            streamIdleTimeout,
        )

        internal fun open(
            mode: ClientMode,
            endpoints: EndpointResolver,
            options: WowClientOptions = WowClientOptions(),
            contracts: List<ManifestFragment>? = null,
            ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7,
            silent: SilentPeers? = null,
            maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
            maxEventLineBytes: Int = DEFAULT_MAX_EVENT_LINE_BYTES,
            streamIdleTimeout: Duration = DEFAULT_STREAM_IDLE_TIMEOUT,
        ): WowClient {
            require(maxResponseBytes > 0) { "A response's maximum size is positive." }
            require(maxEventLineBytes > 0) { "An event stream line's maximum size is positive." }
            require(streamIdleTimeout.isPositive()) { "A stream's idle timeout is positive." }
            // The class path's contracts through :manifest's one reader, named by its one rule.
            val loaded = contracts ?: ClassPathContracts.load(
                options.classLoader ?: Thread.currentThread().contextClassLoader,
                ManifestTree.ReadMode.Lenient { clientLogger.warn { it } },
            ) { bytes -> WowJson.mapper.readValue(bytes, Map::class.java) }
            val manifests = loaded.map { it.manifest }
            val names = CommandIndex(manifests)
            val models = PeerModels.of(manifests)
            val client = options.httpClient ?: HttpCommandCaller.client(options.connectTimeout)
            // Closed with the client when this client built it.
            val owned = if (options.httpClient == null) AutoCloseable { client.closeNow() } else null
            return Closing.onFailure(listOfNotNull(owned)) {
                val transport = HttpTransport(
                    endpoints,
                    mode,
                    client,
                    options.timeout,
                    options.retry,
                    options.timeouts,
                    silent ?: SilentPeers(),
                    maxResponseBytes,
                    maxEventLineBytes,
                    streamIdleTimeout,
                )
                WowClient(
                    HttpCommandClient(
                        transport,
                        names,
                        ids,
                        described = options.manifestPeers.takeIf { it.isNotEmpty() }
                            ?.let { ManifestPeers(it, transport) },
                    ),
                    HttpQueryApi(transport, models, ids),
                    transport,
                    ids,
                    owned,
                )
            }
        }
    }
}

private val clientLogger = KotlinLogging.logger {}
