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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.ahoo.wow.spi.json.WowJson
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
 * Uses `sendAsync` and binds coroutine cancellation to closing the underlying [InputStream] so host shutdown or
 * subscriber stop immediately unblocks idle SSE reads without pinning a `Dispatchers.IO` thread.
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
        val request = buildRequest(uri)
        val response = sendAsyncCancellable(request)
        val status = response.statusCode()
        val input = response.body()
        if (status != HTTP_OK) {
            runCatching { input.close() }
            throw IOException("Analytics catalog SSE stream [$uri] returned HTTP $status.")
        }
        val onCancel = currentCoroutineContext().job.invokeOnCompletion {
            runCatching { input.close() }
        }
        try {
            BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { reader ->
                readFrames(reader) { emit(it) }
            }
        } catch (error: IOException) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Analytics catalog SSE stream cancelled.", error)
            }
            throw error
        } finally {
            onCancel.dispose()
            runCatching { input.close() }
        }
        if (!currentCoroutineContext().isActive) {
            throw CancellationException("Analytics catalog SSE stream cancelled.")
        }
        throw IOException("Analytics catalog SSE stream [$uri] ended.")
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

    private suspend fun sendAsyncCancellable(request: HttpRequest): HttpResponse<InputStream> =
        suspendCancellableCoroutine { cont ->
            val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            cont.invokeOnCancellation {
                future.cancel(true)
            }
            future.whenComplete { response, error ->
                if (error != null) {
                    val cause = (error as? CompletionException)?.cause ?: error
                    if (cont.isActive) cont.resumeWithException(cause)
                } else if (cont.isActive) {
                    cont.resume(response)
                } else {
                    runCatching { response.body().close() }
                }
            }
        }

    private suspend fun readFrames(
        reader: BufferedReader,
        onEvent: suspend (CatalogPublicationEvent) -> Unit,
    ) {
        var eventType: String? = null
        val data = StringBuilder()
        while (currentCoroutineContext().isActive) {
            val line = withContext(Dispatchers.IO) { reader.readLine() } ?: break
            when {
                line.isEmpty() -> {
                    parseFrame(eventType, data)?.let { onEvent(it) }
                    eventType = null
                    data.setLength(0)
                }
                line.startsWith(':') -> Unit
                line.startsWith(EVENT_PREFIX) -> eventType = line.removePrefix(EVENT_PREFIX).trim()
                line.startsWith(DATA_PREFIX) -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix(DATA_PREFIX).trimStart())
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

    private companion object {
        const val EVENTS_PATH = "/analytics-catalog/publications/events"
        const val PUBLICATION_EVENT = "publication"
        const val EVENT_PREFIX = "event:"
        const val DATA_PREFIX = "data:"
        const val HTTP_OK = 200
    }
}
