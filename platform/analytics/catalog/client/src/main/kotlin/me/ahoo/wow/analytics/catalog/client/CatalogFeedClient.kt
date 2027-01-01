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

package me.ahoo.wow.analytics.catalog.client

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.Fatals
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.toKotlinDuration

/**
 * How the subscriber reads the analytics catalog's publication feed: returns the whole answer (all pages combined
 * atomically) or throws.
 */
internal fun interface CatalogFeedClient {
    suspend fun fetch(since: Long?): CatalogFeedReading.Read
}

/**
 * Whether this failure of [CatalogFeedClient.fetch] is the catalog's refusal of what was asked, which may still answer
 * for less: not a catalog that was not reached, or not in time, nor an answer that is no feed ([CatalogFeedReading]).
 */
@OptIn(WowSpi::class)
internal fun Exception.refusesFeed(): Boolean = when (this) {
    is HttpTimeoutException, is ConnectException -> false
    // What is no feed, and a cancellation.
    is IllegalStateException -> false
    else -> Fatals.fatalIn(this) == null
}

/**
 * The feed over the JDK [HttpClient]. One request's timeout covers its headers and its body, the body is held up to
 * [maxBytes] and no more, and an exchange that times out, fails or is cancelled is cancelled whole: the JDK's own
 * request timeout ends at the response headers, and a body left open keeps `HttpClient.close()` waiting (#9296).
 */
internal class HttpCatalogFeedClient private constructor(
    private val options: DatasetCatalogOptions,
    private val httpClient: HttpClient,
    private val ownsClient: Boolean,
    private val maxBytes: Int,
) : CatalogFeedClient, AutoCloseable {
    constructor(options: DatasetCatalogOptions) : this(
        options = options,
        // The JVM's proxy settings are for what is outside: the feed and its headers go to the endpoint named, or fail.
        httpClient = HttpClient.newBuilder()
            .proxy(ProxySelector.of(null))
            .connectTimeout(options.requestTimeout)
            .build(),
        ownsClient = true,
        maxBytes = MAX_FEED_BYTES,
    )

    /** Over [httpClient], which its owner closes. */
    internal constructor(
        options: DatasetCatalogOptions,
        httpClient: HttpClient,
        maxBytes: Int = MAX_FEED_BYTES,
    ) : this(options = options, httpClient = httpClient, ownsClient = false, maxBytes = maxBytes)

    override suspend fun fetch(since: Long?): CatalogFeedReading.Read {
        val pages = ArrayList<CatalogFeedReading.Read>()
        val seen = HashSet<String>()
        var after: String? = null
        do {
            val page = fetchPage(since, after)
            currentCoroutineContext().ensureActive()
            page.requireAnswer(options.channel, full = since == null)
            if (pages.isNotEmpty()) {
                check(page.feed.incremental == pages.first().feed.incremental) {
                    "The analytics catalog's feed switched between full and incremental mid-pagination."
                }
            }
            pages += page
            after = page.feed.next
            if (after != null) {
                check(seen.add(after)) { "The analytics catalog's feed repeats a page." }
                check(pages.size < MAX_PAGES) { "The analytics catalog's feed has more than $MAX_PAGES pages." }
            }
        } while (after != null)
        val combined = CatalogFeedReading.whole(pages)
        currentCoroutineContext().ensureActive()
        return combined
    }

    private suspend fun fetchPage(since: Long?, after: String?): CatalogFeedReading.Read {
        val uri = buildUri(options, since, limit = PAGE_LIMIT, after = after)
        val builder = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(options.requestTimeout)
            .header("Accept", "application/json")
        options.headers.forEach { (name, value) -> builder.header(name, value) }

        val shown = ShownEndpoint.shownEndpoint(uri)
        val response = exchange(builder.build()) {
            "Analytics catalog publication feed [$shown] timed out after ${options.requestTimeout}."
        }
        return when (val status = response.statusCode()) {
            HTTP_OK -> CatalogFeedReading.read(response.body())
            else -> throw IOException("Analytics catalog publication feed [$shown] returned HTTP $status.")
        }
    }

    private suspend fun exchange(request: HttpRequest, timedOut: () -> String): HttpResponse<ByteArray> {
        val abandoned = AtomicBoolean(false)
        val body = AtomicReference<CappedBody?>()
        val pending = httpClient.sendAsync(request) { _ ->
            CappedBody(maxBytes).also {
                body.set(it)
                if (abandoned.get()) it.cancel()
            }
        }
        var completed = false
        try {
            val response = withTimeoutOrNull(options.requestTimeout.toKotlinDuration()) { pending.await() }
                ?: throw HttpTimeoutException(timedOut())
            completed = true
            return response
        } finally {
            if (!completed) {
                abandoned.set(true)
                body.get()?.cancel()
                pending.cancel(true)
            }
        }
    }

    override fun close() {
        if (ownsClient) {
            runCatching { httpClient.shutdownNow() }
            runCatching { httpClient.close() }
        }
    }

    /**
     * A response body held up to [maxBytes]; one byte more cancels the stream and fails the exchange. Kept beside this
     * client rather than calling `BoundedHttpExchange` because `:analytics-catalog-client` is a published user library
     * compiled without Wow's internal API.
     */
    private class CappedBody(private val maxBytes: Int) : HttpResponse.BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val out = ByteArrayOutputStream()

        @Volatile
        private var subscription: Flow.Subscription? = null

        override fun getBody(): CompletionStage<ByteArray> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            if (result.isDone) subscription.cancel() else subscription.request(1)
        }

        override fun onNext(item: List<ByteBuffer>) {
            for (buffer in item) {
                if (result.isDone) return
                if (buffer.remaining() > maxBytes - out.size()) {
                    result.completeExceptionally(IOException("HTTP response body exceeded the $maxBytes-byte limit."))
                    subscription?.cancel()
                    return
                }
                val chunk = ByteArray(buffer.remaining())
                buffer.get(chunk)
                out.write(chunk)
            }
            subscription?.request(1)
        }

        override fun onError(throwable: Throwable) {
            result.completeExceptionally(throwable)
        }

        override fun onComplete() {
            result.complete(out.toByteArray())
        }

        fun cancel() {
            result.cancel(true)
            subscription?.cancel()
        }
    }

    companion object {
        private const val PUBLICATIONS_PATH = "/analytics-catalog/publications"
        private const val HTTP_OK = 200
        private const val MAX_FEED_BYTES = 16 * 1024 * 1024
        internal const val PAGE_LIMIT: Int = 50
        internal const val MAX_PAGES: Int = 1_000

        internal fun buildUri(
            options: DatasetCatalogOptions,
            since: Long?,
            limit: Int? = null,
            after: String? = null,
        ): URI {
            val base = options.endpoint.trimEnd('/')
            val params = buildList {
                options.app?.trim()?.takeIf(String::isNotEmpty)?.let { add("app=${encode(it)}") }
                val contexts = options.contexts.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                if (contexts.isNotEmpty()) add("contexts=${encode(contexts.joinToString(","))}")
                val tags = options.tags.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                if (tags.isNotEmpty()) add("tags=${encode(tags.joinToString(","))}")
                add("channel=${encode(options.channel)}")
                since?.let { add("since=$it") }
                limit?.let { add("limit=$it") }
                after?.let { add("after=${encode(it)}") }
            }
            return URI.create("$base$PUBLICATIONS_PATH?${params.joinToString("&")}")
        }

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
    }
}
