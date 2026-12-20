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

package me.ahoo.wow.http.command

import io.netty.buffer.ByteBuf
import kotlinx.coroutines.suspendCancellableCoroutine
import org.reactivestreams.Subscription
import org.springframework.core.io.buffer.DataBufferLimitException
import reactor.core.CoreSubscriber
import reactor.netty.http.server.HttpServerRequest
import reactor.util.context.Context
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Suspends until Reactor Netty delivers [request]'s body within [maxInMemorySize], failing with
 * [DataBufferLimitException] if exceeded.
 */
internal suspend fun awaitBoundedBody(request: HttpServerRequest, maxInMemorySize: Int): ByteArray =
    suspendCancellableCoroutine { continuation ->
        val subscriber = ByteBufBodySubscriber(
            maxInMemorySize = maxInMemorySize,
            onBytes = { bytes -> continuation.resume(bytes) },
            onFailure = { error -> continuation.resumeWithException(error) },
        )
        continuation.invokeOnCancellation { subscriber.cancel() }
        request.receive().subscribe(subscriber)
    }

/**
 * Direct [CoreSubscriber] on Reactor Netty's [HttpServerRequest.receive]: copies single-chunk payloads directly into a
 * `ByteArray` without `DataBuffer` wrapping or `Flux.handle`/`Mono.then` operators while enforcing [maxInMemorySize].
 * Does not release incoming [ByteBuf]s because Reactor Netty's `FluxReceive` releases each buffer after `onNext`
 * returns.
 */
internal class ByteBufBodySubscriber(
    private val maxInMemorySize: Int,
    private val onBytes: (ByteArray) -> Unit,
    private val onFailure: (Throwable) -> Unit,
) : CoreSubscriber<ByteBuf> {
    private val subscription = AtomicReference<Subscription?>()
    private var single: ByteArray? = null
    private var stream: ByteArrayOutputStream? = null
    private var total = 0L
    private var done = false

    override fun currentContext(): Context = Context.empty()

    override fun onSubscribe(s: Subscription) {
        if (subscription.compareAndSet(null, s)) {
            s.request(Long.MAX_VALUE)
        } else {
            s.cancel()
        }
    }

    override fun onNext(buf: ByteBuf) {
        if (done) return
        val readable = buf.readableBytes()
        if (readable == 0) return
        total += readable
        if (maxInMemorySize >= 0 && total > maxInMemorySize) {
            done = true
            cancel()
            onFailure(DataBufferLimitException("Exceeded limit on max bytes to buffer : $maxInMemorySize"))
            return
        }
        val first = single
        val existingStream = stream
        if (first == null && existingStream == null) {
            val chunk = ByteArray(readable)
            buf.getBytes(buf.readerIndex(), chunk)
            single = chunk
        } else {
            val out = existingStream ?: ByteArrayOutputStream(
                (first!!.size + readable).coerceAtLeast(INITIAL_MULTI_CHUNK_CAPACITY),
            ).also {
                it.write(first)
                single = null
                stream = it
            }
            buf.getBytes(buf.readerIndex(), out, readable)
        }
    }

    override fun onError(t: Throwable) {
        if (done) return
        done = true
        onFailure(t)
    }

    override fun onComplete() {
        if (done) return
        done = true
        onBytes(stream?.toByteArray() ?: single ?: PublicCommandAdmission.EMPTY_BYTES)
    }

    fun cancel() {
        val current = subscription.getAndSet(CANCELLED_SUBSCRIPTION)
        if (current != null && current !== CANCELLED_SUBSCRIPTION) {
            current.cancel()
        }
    }

    private companion object {
        const val INITIAL_MULTI_CHUNK_CAPACITY = 256
        val CANCELLED_SUBSCRIPTION = object : Subscription {
            override fun request(n: Long) = Unit
            override fun cancel() = Unit
        }
    }
}
