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

package me.ahoo.wow.spring.boot.query

import me.ahoo.wow.http.internal.BoundedHttpExchange
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spring.boot.node.TopologySyncer
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import kotlin.time.toKotlinDuration

/** HTTP transport abstraction for polling the analytics catalog publication feed. */
internal fun interface CatalogFeedClient {
    suspend fun fetch(since: Long?, ifNoneMatch: String?): CatalogFeedResult
}

/** Validated configuration of [HostDatasetCatalogSubscriber]. */
internal data class HostDatasetCatalogOptions(
    val endpoint: String,
    val app: String? = null,
    val contexts: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val channel: String = QueryProperties.DEFAULT_CATALOG_CHANNEL,
    val pollInterval: Duration = QueryProperties.DEFAULT_CATALOG_POLL_INTERVAL,
    val reconcileInterval: Duration = QueryProperties.DEFAULT_CATALOG_RECONCILE_INTERVAL,
    val requestTimeout: Duration = QueryProperties.DEFAULT_CATALOG_REQUEST_TIMEOUT,
    val lkgPath: Path? = null,
    val precedence: DatasetPrecedence = DatasetPrecedence.FILE_FIRST,
    val headers: Map<String, String> = emptyMap(),
    val sseEnabled: Boolean = false,
    val sseReconnectDelay: Duration = QueryProperties.DEFAULT_CATALOG_SSE_RECONNECT_DELAY,
) {
    companion object {
        fun from(dataset: QueryProperties.Dataset): HostDatasetCatalogOptions {
            val catalog = dataset.catalog
            val endpoint = catalog.endpoint?.trim()?.takeIf(String::isNotEmpty)
            configCheck(
                endpoint != null,
                "${QueryProperties.PREFIX}.dataset.catalog.endpoint",
                catalog.endpoint,
                "Set wow.query.dataset.catalog.endpoint to the analytics catalog base URL.",
            ) { "wow.query.dataset.catalog.endpoint must not be blank when catalog subscription is enabled." }
            configCheck(
                !catalog.pollInterval.isZero && !catalog.pollInterval.isNegative,
                "${QueryProperties.PREFIX}.dataset.catalog.poll-interval",
                catalog.pollInterval,
                "Set wow.query.dataset.catalog.poll-interval to a positive duration.",
            ) { "wow.query.dataset.catalog.poll-interval must be positive." }
            configCheck(
                !catalog.requestTimeout.isZero && !catalog.requestTimeout.isNegative,
                "${QueryProperties.PREFIX}.dataset.catalog.request-timeout",
                catalog.requestTimeout,
                "Set wow.query.dataset.catalog.request-timeout to a positive duration.",
            ) { "wow.query.dataset.catalog.request-timeout must be positive." }
            configCheck(
                !catalog.sse.reconnectDelay.isZero && !catalog.sse.reconnectDelay.isNegative,
                "${QueryProperties.PREFIX}.dataset.catalog.sse.reconnect-delay",
                catalog.sse.reconnectDelay,
                "Set wow.query.dataset.catalog.sse.reconnect-delay to a positive duration.",
            ) { "wow.query.dataset.catalog.sse.reconnect-delay must be positive." }
            return HostDatasetCatalogOptions(
                endpoint = endpoint,
                app = catalog.app,
                contexts = catalog.contexts.toList(),
                tags = catalog.tags.toList(),
                channel = catalog.channel,
                pollInterval = catalog.pollInterval,
                reconcileInterval = catalog.reconcileInterval,
                requestTimeout = catalog.requestTimeout,
                lkgPath = catalog.lkgPath?.trim()?.takeIf(String::isNotEmpty)?.let(Path::of),
                precedence = dataset.precedence,
                headers = LinkedHashMap(catalog.headers),
                sseEnabled = catalog.sse.enabled,
                sseReconnectDelay = catalog.sse.reconnectDelay,
            )
        }
    }
}

/** JDK [HttpClient] implementation of [CatalogFeedClient] using bounded async cancellable exchanges. */
internal class HttpCatalogFeedClient private constructor(
    private val options: HostDatasetCatalogOptions,
    private val httpClient: HttpClient,
    private val ownsClient: Boolean,
) : CatalogFeedClient, AutoCloseable {
    constructor(options: HostDatasetCatalogOptions) : this(
        options = options,
        httpClient = HttpClient.newBuilder().connectTimeout(options.requestTimeout).build(),
        ownsClient = true,
    )

    internal constructor(options: HostDatasetCatalogOptions, httpClient: HttpClient) : this(
        options = options,
        httpClient = httpClient,
        ownsClient = false,
    )

    override suspend fun fetch(since: Long?, ifNoneMatch: String?): CatalogFeedResult {
        val uri = buildUri(since)
        val builder = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(options.requestTimeout)
            .header("Accept", "application/json")
        options.headers.forEach { (name, value) -> builder.header(name, value) }
        ifNoneMatch?.takeIf(String::isNotBlank)?.let { builder.header("If-None-Match", it) }

        val shown = TopologySyncer.shownEndpoint(uri)
        val response = BoundedHttpExchange.sendBytes(
            client = httpClient,
            request = builder.build(),
            timeout = options.requestTimeout.toKotlinDuration(),
            maxBytes = MAX_FEED_BYTES,
        ) { "Analytics catalog publication feed [$shown] timed out after ${options.requestTimeout}." }
        return when (val status = response.statusCode()) {
            HTTP_NOT_MODIFIED -> CatalogFeedResult.NotModified
            HTTP_OK -> {
                val read = CatalogFeedReading.read(response.body())
                val etag = response.headers().firstValue("ETag").orElse(null)
                CatalogFeedResult.Updated(read.feed, etag, read.unread)
            }
            else -> throw IOException("Analytics catalog publication feed [$shown] returned HTTP $status.")
        }
    }

    override fun close() {
        if (ownsClient) {
            runCatching { httpClient.shutdownNow() }
            runCatching { httpClient.close() }
        }
    }

    internal fun buildUri(since: Long?): URI = buildUri(options, since)

    companion object {
        private const val PUBLICATIONS_PATH = "/analytics-catalog/publications"
        private const val HTTP_OK = 200
        private const val HTTP_NOT_MODIFIED = 304
        private const val MAX_FEED_BYTES = 16 * 1024 * 1024

        internal fun buildUri(options: HostDatasetCatalogOptions, since: Long?): URI {
            val base = options.endpoint.trimEnd('/')
            val params = buildList {
                options.app?.trim()?.takeIf(String::isNotEmpty)?.let { add("app=${encode(it)}") }
                val contexts = options.contexts.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                if (contexts.isNotEmpty()) add("contexts=${encode(contexts.joinToString(","))}")
                val tags = options.tags.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                if (tags.isNotEmpty()) add("tags=${encode(tags.joinToString(","))}")
                add("channel=${encode(options.channel)}")
                since?.let { add("since=$it") }
            }
            return URI.create("$base$PUBLICATIONS_PATH?${params.joinToString("&")}")
        }

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
    }
}
