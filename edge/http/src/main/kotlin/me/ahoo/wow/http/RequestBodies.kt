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

package me.ahoo.wow.http

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import me.ahoo.wow.api.annotation.InternalWowApi
import org.reactivestreams.Subscription
import org.springframework.core.codec.ByteArrayDecoder
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.codec.DecoderHttpMessageReader
import org.springframework.http.codec.HttpMessageReader
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.support.ServerRequestWrapper
import reactor.core.CoreSubscriber
import reactor.core.publisher.Flux
import reactor.util.context.Context
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The request's body as its bytes, null without one: read under the codecs' in-memory limit, and refused before any of
 * it is read when its `Content-Length` is past that limit (#7001). The refusal is the [DataBufferLimitException] that
 * reading it would end in, so a route answers it as it answers a body past the limit: the public port's 413 problem,
 * the internal port's `TOO_LARGE` reply to a forward. Reactor Netty sends `100 Continue` only once the body is read, so
 * a client that asked for it is answered before it sends the body. A body without a `Content-Length` (chunked) reaches
 * the limit by reading, as before. Wow's routes read their bodies here; an application's routes read theirs their own
 * way, under their own limits.
 */
@InternalWowApi
suspend fun ServerRequest.awaitBytesOrNull(): ByteArray? {
    val decoder = byteArrayDecoder()
    val limit = decoder?.maxInMemorySize ?: -1
    val length = headers().contentLength()
    if (length.isPresent && limit >= 0 && length.asLong > limit) {
        throw DataBufferLimitException("Exceeded limit on max bytes to buffer : $limit")
    }
    if (decoder != null && isExchangeBacked()) {
        return readBoundedBytes(exchange().request.body, limit)
    }
    return bodyToMono(ByteArray::class.java).awaitSingleOrNull()
}

private class DecoderCacheEntry(
    val readers: List<HttpMessageReader<*>>,
    val decoder: ByteArrayDecoder?,
)

@Volatile
private var primaryDecoderCache: DecoderCacheEntry? = null

@Volatile
private var secondaryDecoderCache: DecoderCacheEntry? = null

private const val DEFAULT_SERVER_REQUEST_CLASS =
    "org.springframework.web.reactive.function.server.DefaultServerRequest"
private const val INITIAL_MULTI_CHUNK_CAPACITY = 256
private val EMPTY_BODY_BYTES = ByteArray(0)

private val CANCELLED_SUBSCRIPTION = object : Subscription {
    override fun request(n: Long) = Unit
    override fun cancel() = Unit
}

private fun ServerRequest.byteArrayDecoder(): ByteArrayDecoder? {
    val readers = messageReaders()
    val first = primaryDecoderCache
    if (first != null && first.readers === readers) {
        return first.decoder
    }
    val second = secondaryDecoderCache
    if (second != null && second.readers === readers) {
        return second.decoder
    }
    val found = findByteArrayDecoder(readers)
    val entry = DecoderCacheEntry(readers, found)
    secondaryDecoderCache = first
    primaryDecoderCache = entry
    return found
}

private fun findByteArrayDecoder(readers: List<HttpMessageReader<*>>): ByteArrayDecoder? {
    for (i in readers.indices) {
        val reader = readers[i]
        if (reader is DecoderHttpMessageReader<*>) {
            val decoder = reader.decoder
            if (decoder is ByteArrayDecoder) return decoder
        }
    }
    return null
}

private tailrec fun ServerRequest.isExchangeBacked(): Boolean = when {
    this::class.java == ServerRequestWrapper::class.java -> (this as ServerRequestWrapper).request().isExchangeBacked()
    this::class.java.name == DEFAULT_SERVER_REQUEST_CLASS -> true
    else -> false
}

/**
 * Reads [body] into a single [ByteArray] without intermediate `LimitedDataBufferList`, `DataBufferUtils.join`, or
 * WebFlux `BodyExtractors` / `Hints` allocations on normal single-buffer payloads, while enforcing [maxInMemorySize]
 * and releasing every [DataBuffer] deterministically.
 */
private suspend fun readBoundedBytes(body: Flux<DataBuffer>, maxInMemorySize: Int): ByteArray? =
    suspendCancellableCoroutine { continuation ->
        val reactorContext = continuation.context[ReactorContext]?.context ?: Context.empty()
        val subscriber = BodyBytesSubscriber(continuation, maxInMemorySize, reactorContext)
        continuation.invokeOnCancellation { subscriber.cancel() }
        body.subscribe(subscriber)
    }

private class BodyBytesSubscriber(
    private val continuation: CancellableContinuation<ByteArray?>,
    private val maxInMemorySize: Int,
    private val reactorContext: Context,
) : CoreSubscriber<DataBuffer> {
    private val subscription = AtomicReference<Subscription?>()
    private var single: ByteArray? = null
    private var stream: ByteArrayOutputStream? = null
    private var sawEmptyBuffer = false
    private var total = 0L
    private var done = false

    override fun currentContext(): Context = reactorContext

    override fun onSubscribe(s: Subscription) {
        if (subscription.compareAndSet(null, s)) {
            s.request(Long.MAX_VALUE)
        } else {
            s.cancel()
        }
    }

    override fun onNext(buffer: DataBuffer) {
        if (done) {
            DataBufferUtils.release(buffer)
            return
        }
        try {
            val readable = buffer.readableByteCount()
            if (readable == 0) {
                sawEmptyBuffer = true
                return
            }
            total += readable
            if (maxInMemorySize >= 0 && total > maxInMemorySize) {
                done = true
                cancel()
                continuation.resumeWithException(
                    DataBufferLimitException("Exceeded limit on max bytes to buffer : $maxInMemorySize"),
                )
                return
            }
            val chunk = ByteArray(readable)
            buffer.read(chunk)
            val first = single
            val existingStream = stream
            if (first == null && existingStream == null) {
                single = chunk
            } else {
                val out = existingStream ?: ByteArrayOutputStream(
                    (first!!.size + readable).coerceAtLeast(INITIAL_MULTI_CHUNK_CAPACITY),
                ).also {
                    it.write(first)
                    single = null
                    stream = it
                }
                out.write(chunk)
            }
        } finally {
            DataBufferUtils.release(buffer)
        }
    }

    override fun onError(t: Throwable) {
        if (done) return
        done = true
        continuation.resumeWithException(t)
    }

    override fun onComplete() {
        if (done) return
        done = true
        val bytes = stream?.toByteArray() ?: single ?: if (sawEmptyBuffer) EMPTY_BODY_BYTES else null
        continuation.resume(bytes)
    }

    fun cancel() {
        val current = subscription.getAndSet(CANCELLED_SUBSCRIPTION)
        if (current != null && current !== CANCELLED_SUBSCRIPTION) {
            current.cancel()
        }
    }
}
