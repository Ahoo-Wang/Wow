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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.node.TopologySyncer
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Flow as JdkFlow

/** Minimal SSE change notification pushed by `GET /analytics-catalog/publications/events`. */
internal data class CatalogPublicationEvent(
    val name: String = "",
    val channel: String = "",
    val catalogVersion: Int = 0,
    val status: String = "",
)

/** Streaming transport abstraction for subscribing to analytics catalog SSE publication notifications. */
internal fun interface CatalogEventStream {
    suspend fun open(): Flow<CatalogPublicationEvent>
}

/**
 * JDK [HttpClient] SSE client consuming `GET /analytics-catalog/publications/events`.
 *
 * Uses `sendAsync` with [HttpResponse.BodySubscribers.fromLineSubscriber] bridged into a bounded coroutine [Channel]
 * so idle SSE reads suspend without pinning a `Dispatchers.IO` thread and coroutine cancellation immediately aborts
 * the underlying exchange and subscription.
 */
internal class HttpCatalogEventStream private constructor(
    private val options: HostDatasetCatalogOptions,
    private val httpClient: HttpClient,
    private val ownsClient: Boolean,
) : CatalogEventStream, AutoCloseable {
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

    override suspend fun open(): Flow<CatalogPublicationEvent> = flow {
        val uri = buildUri()
        val shown = TopologySyncer.shownEndpoint(uri)
        val request = buildRequest(uri)
        val statusDeferred = CompletableDeferred<Int>()
        val lines = Channel<String>(LINE_BUFFER_CAPACITY)
        val subscriber = LineChannelSubscriber(lines)
        val exchange = httpClient.sendAsync(request) { info ->
            val status = info.statusCode()
            statusDeferred.complete(status)
            if (status == HTTP_OK) {
                HttpResponse.BodySubscribers.fromLineSubscriber(subscriber)
            } else {
                HttpResponse.BodySubscribers.discarding()
            }
        }
        exchange.whenComplete { _, error ->
            if (error != null) {
                val cause = (error as? CompletionException)?.cause ?: error
                statusDeferred.completeExceptionally(cause)
                lines.close(cause)
            } else {
                lines.close()
            }
        }
        try {
            val status = statusDeferred.await()
            if (status != HTTP_OK) {
                throw IOException("Analytics catalog SSE stream [$shown] returned HTTP $status.")
            }
            readFrames(lines, subscriber) { emit(it) }
        } catch (error: IOException) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Analytics catalog SSE stream cancelled.", error)
            }
            throw error
        } finally {
            subscriber.cancel()
            exchange.cancel(true)
            lines.close()
        }
        if (!currentCoroutineContext().isActive) {
            throw CancellationException("Analytics catalog SSE stream cancelled.")
        }
        throw IOException("Analytics catalog SSE stream [$shown] ended.")
    }

    override fun close() {
        if (ownsClient) {
            runCatching { httpClient.shutdownNow() }
            runCatching { httpClient.close() }
        }
    }

    private fun buildRequest(uri: URI): HttpRequest {
        val builder = HttpRequest.newBuilder(uri)
            .GET()
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
        options.headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    private suspend fun readFrames(
        lines: Channel<String>,
        subscriber: LineChannelSubscriber,
        onEvent: suspend (CatalogPublicationEvent) -> Unit,
    ) {
        var eventType: String? = null
        val data = StringBuilder()
        for (line in lines) {
            subscriber.requestOne()
            when {
                line.isEmpty() -> {
                    parseFrame(eventType, data)?.let { onEvent(it) }
                    eventType = null
                    data.setLength(0)
                }
                line.startsWith(':') -> Unit
                line.startsWith(EVENT_PREFIX) -> eventType = line.removePrefix(EVENT_PREFIX).trim()
                line.startsWith(DATA_PREFIX) -> {
                    val chunk = line.removePrefix(DATA_PREFIX).trimStart()
                    if (data.length + chunk.length + 1 > MAX_EVENT_DATA_CHARS) {
                        throw IOException("Analytics catalog SSE event exceeded $MAX_EVENT_DATA_CHARS characters.")
                    }
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(chunk)
                }
            }
        }
    }

    internal fun buildUri(): URI {
        val base = options.endpoint.trimEnd('/')
        val params = buildList {
            options.app?.trim()?.takeIf(String::isNotEmpty)?.let { add("app=${encode(it)}") }
            val contexts = options.contexts.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            if (contexts.isNotEmpty()) add("contexts=${encode(contexts.joinToString(","))}")
            val tags = options.tags.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            if (tags.isNotEmpty()) add("tags=${encode(tags.joinToString(","))}")
            add("channel=${encode(options.channel)}")
        }
        val query = if (params.isEmpty()) "" else "?${params.joinToString("&")}"
        return URI.create("$base$EVENTS_PATH$query")
    }

    private fun parseFrame(eventType: String?, data: StringBuilder): CatalogPublicationEvent? {
        if (data.isEmpty()) return null
        if (eventType != null && eventType != PUBLICATION_EVENT) return null
        return runCatching {
            WowJson.mapper.readValue(data.toString(), CatalogPublicationEvent::class.java)
        }.getOrNull()?.takeIf { it.name.isNotBlank() }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private class LineChannelSubscriber(
        private val channel: Channel<String>,
    ) : JdkFlow.Subscriber<String> {
        private val subscription = AtomicReference<JdkFlow.Subscription?>()
        private val cancelled = AtomicBoolean(false)

        override fun onSubscribe(subscription: JdkFlow.Subscription) {
            if (!this.subscription.compareAndSet(null, subscription) || cancelled.get()) {
                subscription.cancel()
                return
            }
            subscription.request(LINE_BUFFER_CAPACITY.toLong())
        }

        override fun onNext(item: String) {
            if (cancelled.get()) {
                cancel()
                return
            }
            if (channel.trySend(item).isFailure) {
                cancel()
            }
        }

        override fun onError(throwable: Throwable) {
            channel.close(throwable)
        }

        override fun onComplete() {
            channel.close()
        }

        fun requestOne() {
            if (!cancelled.get()) {
                subscription.get()?.request(1)
            }
        }

        fun cancel() {
            cancelled.set(true)
            subscription.getAndSet(null)?.cancel()
        }
    }

    private companion object {
        const val EVENTS_PATH = "/analytics-catalog/publications/events"
        const val PUBLICATION_EVENT = "publication"
        const val EVENT_PREFIX = "event:"
        const val DATA_PREFIX = "data:"
        const val HTTP_OK = 200
        const val LINE_BUFFER_CAPACITY = 64
        const val MAX_EVENT_DATA_CHARS = 1024 * 1024
    }
}
