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
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.CommandIndex
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.WowJson
import java.net.http.HttpClient
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

/**
 * The typed clients of the peers' HTTP routes, all on one JDK [HttpClient] and one
 * [EndpointResolver], in one [ClientMode]: [commands] sends command objects as the location-transparent
 * [CommandClient] does in process, and [queries] reads their snapshots, events, datasets and states as the [QueryApi]
 * does. A peer's commands and state classes are found in the contract its api jar carries, read from
 * the class path: a consumer depends on the peer's `*-api` and writes no path.
 *
 * Build it with [builder], naming its mode: [Builder.service] or [Builder.user]. Close it when done: it closes the
 * JDK client it built, not one it was given ([Builder.httpClient]).
 *
 * ```kotlin
 * WowClient.builder()
 *     .endpoints(EndpointResolver.of(emptyMap(), mapOf("eshop-ordering" to URI.create("http://ordering:9090"))))
 *     .service("basket-service")
 *     .build()
 *     .use { client ->
 *         client.commands.of(caller).wait(body, to = EshopOrderingContract.Order.ref(tenantId, id))
 *     }
 * ```
 */
class WowClient private constructor(
    private val http: HttpCommandClient,
    /** The query client of the peers' read routes, for a caller ([QueryApi.of]); see [HttpQueryApi]. */
    val queries: QueryApi,
    /** The JDK client the builder made, closed with this client; null when it was given one. */
    private val owned: HttpClient?,
) : AutoCloseable {
    /** The command client, sending as an anonymous caller until [CommandClient.of] gives it another. */
    val commands: CommandClient get() = http

    /**
     * The Manifest of [context], a peer described by its Manifest alone ([Builder.manifestPeers]), read from its
     * `GET /wow/manifest` as [caller] and kept a minute, as the [NamedCommand]s to it are checked against: what a
     * console or a gateway offers of its commands.
     */
    suspend fun manifestOf(context: String, caller: Caller): Manifest =
        (http.of(caller) as HttpCommandClient).manifestOf(context)

    /** Closes the JDK client this client built; one it was given stays its owner's to close. */
    override fun close() {
        owned?.close()
    }

    /** How a [WowClient] is built: its mode is named ([service] or [user]); every other setting has a default. */
    class Builder internal constructor() {
        private var endpoints: EndpointResolver = EndpointResolver.NONE
        private var mode: ClientMode? = null
        private var httpClient: HttpClient? = null
        private var connectTimeout: Duration = HttpCommandCaller.DEFAULT_CONNECT_TIMEOUT
        private var timeout: Duration = DEFAULT_TIMEOUT
        private val timeouts = LinkedHashMap<String, Duration>()
        private var retry: RetryPolicy = RetryPolicy.DEFAULT
        private var classLoader: ClassLoader? = null
        private var contracts: List<ManifestFragment>? = null
        private var ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7
        private var manifestPeers: Set<String> = emptySet()
        private var silent: SilentPeers? = null
        private var maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES
        private var maxEventLineBytes: Int = DEFAULT_MAX_EVENT_LINE_BYTES
        private var streamIdleTimeout: Duration = DEFAULT_STREAM_IDLE_TIMEOUT

        /** Where each context's service is (none by default: every call fails until it is given). */
        fun endpoints(endpoints: EndpointResolver): Builder = apply { this.endpoints = endpoints }

        /**
         * Service mode ([ClientMode.Service]) as the service named [name], the `spring.application.name` the peers list
         * it by (`Wow-Service`).
         */
        fun service(name: String): Builder = apply {
            require(name.isNotBlank()) { "A service is named." }
            mode = ClientMode.Service(name)
        }

        /** User mode ([ClientMode.User]), forwarding the end user's [credential]. */
        fun user(credential: UserCredential): Builder = apply { mode = ClientMode.User(credential) }

        /** The JDK client to send with; by default one of HTTP/1.1 that connects within [connectTimeout]. */
        fun httpClient(httpClient: HttpClient): Builder = apply { this.httpClient = httpClient }

        /** [connectTimeout] of a [java.time.Duration], for Java callers. */
        fun connectTimeout(connectTimeout: java.time.Duration): Builder = connectTimeout(
            connectTimeout.toKotlinDuration()
        )

        /** [timeout] of a [java.time.Duration], for Java callers. */
        fun timeout(timeout: java.time.Duration): Builder = timeout(timeout.toKotlinDuration())

        /** How long the default client takes to connect: 2 seconds by default. */
        fun connectTimeout(connectTimeout: Duration): Builder = apply {
            require(connectTimeout.isPositive()) { "A connect timeout is positive." }
            this.connectTimeout = connectTimeout
        }

        /**
         * How long a request may take until the peer answers it (a stream's head): 30 seconds by default, longer for
         * a command whose wait is longer.
         */
        fun timeout(timeout: Duration): Builder = apply {
            require(timeout.isPositive()) { "A request's timeout is positive." }
            this.timeout = timeout
        }

        /** How long a request to the peer [context] may take until it answers, over [timeout]. */
        fun timeout(context: String, timeout: Duration): Builder = apply {
            require(timeout.isPositive()) { "A request's timeout is positive." }
            timeouts[context] = timeout
        }

        /** How a problem a retry may get past is retried ([RetryPolicy.DEFAULT] by default). */
        fun retry(retry: RetryPolicy): Builder = apply { this.retry = retry }

        /** The class loader whose api jars carry the peers' contracts: the thread's context class loader by default. */
        fun classLoader(classLoader: ClassLoader): Builder = apply { this.classLoader = classLoader }

        /**
         * The peer contexts described by their Manifest alone (none by default), called without their api jars: each
         * takes [NamedCommand]s only, which its `GET /wow/manifest` must declare.
         */
        fun manifestPeers(contexts: Set<String>): Builder = apply { manifestPeers = contexts.toSet() }

        /**
         * The peers' contracts, which name their commands and models: those on [classLoader] by default; Wow's host
         * gives the ones its node read.
         */
        @InternalWowApi
        fun contracts(contracts: List<ManifestFragment>): Builder = apply { this.contracts = contracts.toList() }

        /** The ids of new request ids and root commands: UUIDs of version 7 by default. */
        @InternalWowApi
        fun ids(ids: GlobalIdGenerator): Builder = apply { this.ids = ids }

        /**
         * The nodes that took a request and did not answer it, which the requests that follow pass over: the node's,
         * which its clients share; the client's own by default.
         */
        @InternalWowApi
        fun silentPeers(silent: SilentPeers): Builder = apply { this.silent = silent }

        /** Maximum bytes buffered for one response body or assembled server-sent event (#7792). */
        @InternalWowApi
        fun maxResponseBytes(bytes: Int): Builder = apply {
            require(bytes > 0) { "A response's maximum size is positive." }
            this.maxResponseBytes = bytes
        }

        /** Maximum UTF-8 bytes buffered for one line of a server-sent event stream (#7792). */
        @InternalWowApi
        fun maxEventLineBytes(bytes: Int): Builder = apply {
            require(bytes > 0) { "An event stream line's maximum size is positive." }
            this.maxEventLineBytes = bytes
        }

        /** Idle read timeout between chunks of a streamed list or unbounded event stream (#7997). */
        @InternalWowApi
        fun streamIdleTimeout(timeout: Duration): Builder = apply {
            require(timeout.isPositive()) { "A stream's idle timeout is positive." }
            this.streamIdleTimeout = timeout
        }

        /** The client; refused until its mode is named ([service] or [user]): a client of no identity calls no peer. */
        fun build(): WowClient {
            val mode = checkNotNull(mode) {
                "Name the client's mode: service(name), as a service calls a peer, or user(credential), forwarding the " +
                    "end user's."
            }
            val client = httpClient ?: HttpCommandCaller.client(connectTimeout)
            val transport = HttpTransport(
                endpoints,
                mode,
                client,
                timeout,
                retry,
                timeouts.toMap(),
                silent ?: SilentPeers(),
                maxResponseBytes,
                maxEventLineBytes,
                streamIdleTimeout,
            )
            // The class path's contracts through:manifest's one reader, named by its one rule.
            val contracts = contracts ?: ClassPathContracts.load(
                classLoader ?: Thread.currentThread().contextClassLoader,
                { clientLogger.warn { it } },
            ) { bytes -> WowJson.mapper.readValue(bytes, Map::class.java) }
            val manifests = contracts.map { it.manifest }
            val names = CommandIndex(manifests)
            return WowClient(
                HttpCommandClient(
                    transport,
                    names,
                    ids,
                    described = manifestPeers.takeIf { it.isNotEmpty() }?.let { ManifestPeers(it, transport) },
                ),
                HttpQueryApi(transport, PeerModels.of(manifests), ids),
                // Closed with the client when the builder made it.
                client.takeIf { httpClient == null },
            )
        }
    }

    companion object {
        /** The default bound of a request: a wait of the default timeout (10 seconds) and then some. */
        val DEFAULT_TIMEOUT: Duration = 30.seconds

        @JvmStatic
        fun builder(): Builder = Builder()
    }
}

private val clientLogger = KotlinLogging.logger {}
