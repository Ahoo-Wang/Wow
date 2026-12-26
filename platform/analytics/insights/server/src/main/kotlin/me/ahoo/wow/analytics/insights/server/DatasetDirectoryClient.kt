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
import me.ahoo.wow.platform.console.relay.HttpRelay
import me.ahoo.wow.platform.console.relay.IdentityTrust
import me.ahoo.wow.platform.console.relay.RelayHeaders
import me.ahoo.wow.platform.console.relay.RelayHttpClients
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.json.WowJson
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.server.ServerRequest
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.URLEncoder
import java.time.Duration

/** One dataset entry returned by an upstream directory for federated BFF aggregation. */
class DatasetEntry(
    val name: String,
    val context: String,
    val dataset: String,
    val title: String?,
    val path: String,
    val description: String? = null,
    val version: String? = null,
    val tags: List<String> = emptyList(),
)

/** Outcome of fetching one upstream's `GET /wow/dataset` directory. */
sealed interface UpstreamListing {
    /** The upstream returned a valid, complete directory listing. */
    class Listed(val entries: List<DatasetEntry>) : UpstreamListing

    /** The upstream explicitly refused the caller with 401 or 403. */
    class Refused(
        val status: Int,
        val problem: ByteArray?,
        val authenticate: List<String> = emptyList(),
    ) : UpstreamListing

    /** The upstream was unreachable, timed out, redirected, returned an error, or served an unreadable/incomplete listing. */
    data object Degraded : UpstreamListing
}

/** Fetches one upstream's `GET /wow/dataset` directory without retries. */
fun interface DatasetDirectoryFetcher {
    fun fetch(upstream: String, baseUri: URI, request: ServerRequest, tag: String?): Mono<UpstreamListing>
}

/**
 * Reactor-native [WebClient] directory fetcher: forwards caller headers (withholding untrusted `CoSec-Identity`),
 * treats 3xx redirects and incomplete/malformed payloads as [UpstreamListing.Degraded], relays 401/403 refusals with
 * their problem body and `WWW-Authenticate` challenges, propagates fatal JVM errors, and performs no automatic retries.
 */
class WebClientDatasetDirectoryFetcher(
    private val webClient: WebClient,
    private val forwardsIdentity: Boolean = false,
    private val timeout: Duration = DatasetBffProperties.DEFAULT_TIMEOUT,
) : DatasetDirectoryFetcher {
    override fun fetch(
        upstream: String,
        baseUri: URI,
        request: ServerRequest,
        tag: String?,
    ): Mono<UpstreamListing> {
        val query = tag?.let(::encodeTagQuery).orEmpty()
        val uri = URI.create("${baseUri.toString().trimEnd('/')}$DATASETS_PATH$query")
        return webClient.get()
            .uri(uri)
            .headers { target -> copyDirectoryHeaders(request.headers().asHttpHeaders(), target) }
            .retrieve()
            // A redirect (such as a sign-in front) is no directory: count the upstream as degraded.
            .onStatus({ it.is3xxRedirection }) { it.createException() }
            .bodyToMono(ByteArray::class.java)
            .defaultIfEmpty(EMPTY_BYTES)
            .timeout(timeout)
            .map<UpstreamListing> { bytes -> UpstreamListing.Listed(parseListing(upstream, bytes)) }
            .onErrorResume { failure ->
                val fatal = Fatals.fatalIn(failure)
                if (fatal != null) {
                    Mono.error(fatal)
                } else {
                    val refused = refusalOf(failure)
                    if (refused != null) {
                        Mono.just(refused)
                    } else {
                        logger.warn {
                            "Dataset BFF degraded: upstream '$upstream' failed during directory listing: " +
                                "${HttpRelay.reasonOf(failure)}."
                        }
                        Mono.just(UpstreamListing.Degraded)
                    }
                }
            }
    }

    private fun copyDirectoryHeaders(source: HttpHeaders, target: HttpHeaders) {
        RelayHeaders.copyRequest(source, target) { name ->
            forwardsIdentity || !name.equals(IdentityTrust.IDENTITY_HEADER, ignoreCase = true)
        }
        target.remove(HttpHeaders.IF_NONE_MATCH)
        target.remove(HttpHeaders.ACCEPT_ENCODING)
        target.remove(HttpHeaders.EXPECT)
        target.set(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
    }

    private fun parseListing(upstream: String, bytes: ByteArray): List<DatasetEntry> {
        check(bytes.isNotEmpty()) { "The answer holds no JSON array 'datasets'." }
        val tree = WowJson.mapper.readTree(bytes)
        val items = tree?.get("datasets") as? ArrayNode
        checkNotNull(items) { "The answer holds no JSON array 'datasets'." }
        val missing = tree["missing"]
        check(missing == null || missing.isNull || (missing is ArrayNode && missing.isEmpty)) {
            "Upstream '$upstream' listing is incomplete."
        }
        return items.values().map { parseEntry(it) ?: error("An entry lacks its name, context, dataset or path.") }
    }

    private fun parseEntry(node: JsonNode): DatasetEntry? {
        val obj = node as? ObjectNode ?: return null
        val name = obj["name"]?.takeIf { it.isString }?.stringValue() ?: return null
        val context = obj["context"]?.takeIf { it.isString }?.stringValue() ?: return null
        val dataset = obj["dataset"]?.takeIf { it.isString }?.stringValue() ?: return null
        val path = obj["path"]?.takeIf { it.isString }?.stringValue() ?: return null
        val title = obj["title"]?.takeIf { it.isString }?.stringValue()
        val description = obj["description"]?.takeIf { it.isString }?.stringValue()
        val version = obj["version"]?.takeIf { it.isString }?.stringValue()
        val tags = (obj["tags"] as? ArrayNode)?.iterator()?.asSequence()
            ?.mapNotNull { it.takeIf(JsonNode::isString)?.stringValue() }
            ?.toList()
            .orEmpty()
        return DatasetEntry(name, context, dataset, title, path, description, version, tags)
    }

    private fun refusalOf(failure: Throwable): UpstreamListing.Refused? {
        if (failure !is WebClientResponseException || failure.statusCode.value() !in REFUSALS) {
            return null
        }
        val body = failure.responseBodyAsByteArray.takeIf {
            MediaType.APPLICATION_PROBLEM_JSON.isCompatibleWith(failure.headers.contentType) && isJsonObject(it)
        }
        return UpstreamListing.Refused(
            status = failure.statusCode.value(),
            problem = body,
            authenticate = failure.headers[HttpHeaders.WWW_AUTHENTICATE].orEmpty(),
        )
    }

    private fun isJsonObject(body: ByteArray): Boolean = try {
        body.isNotEmpty() && WowJson.mapper.readTree(body)?.isObject == true
    } catch (_: JacksonException) {
        false
    } catch (_: NumberFormatException) {
        false
    }

    private fun encodeTagQuery(tag: String): String {
        val encoded = URLEncoder.encode(tag, Charsets.UTF_8).replace("+", "%20")
        return "?$TAG_PARAM=$encoded"
    }

    companion object {
        const val DATASETS_PATH: String = "/wow/dataset"
        const val TAG_PARAM: String = "tag"

        /** Maximum directory payload buffered in memory (16 MiB, matching WowClient's bound). */
        const val MAX_DIRECTORY_BYTES: Int = 16 * 1024 * 1024

        private val REFUSALS: Set<Int> = setOf(401, 403)
        private val EMPTY_BYTES: ByteArray = ByteArray(0)
        private val logger = KotlinLogging.logger {}

        /** Builds a [WebClient] configured for directory fetches (16 MiB buffer, connect and response timeouts). */
        fun directoryWebClient(
            options: DatasetBffOptions,
            resourceFactory: ReactorResourceFactory? = null,
        ): WebClient = RelayHttpClients.webClient(
            connectTimeout = options.connectTimeout,
            responseTimeout = options.timeout,
            resourceFactory = resourceFactory,
            maxInMemorySize = MAX_DIRECTORY_BYTES,
        )

        /** Builds a [WebClient] configured for streaming proxy calls (connect and response timeouts). */
        fun proxyWebClient(
            options: DatasetBffOptions,
            resourceFactory: ReactorResourceFactory? = null,
        ): WebClient = RelayHttpClients.webClient(
            connectTimeout = options.connectTimeout,
            responseTimeout = options.timeout,
            resourceFactory = resourceFactory,
        )
    }
}
