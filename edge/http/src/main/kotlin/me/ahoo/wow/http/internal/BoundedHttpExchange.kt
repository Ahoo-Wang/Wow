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

package me.ahoo.wow.http.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * Runs a JDK [HttpClient.sendAsync] exchange whose timeout covers both headers and response body reads, whose body
 * memory is bounded, and whose underlying exchange and [Flow.Subscription] are cancelled on timeout or coroutine
 * cancellation (#9296).
 *
 * JDK's [HttpRequest.Builder.timeout] ends as soon as response headers arrive, and `CompletableFuture.await()` leaves
 * the HTTP exchange open when a coroutine times out or is cancelled, which stalls locks, permits, failovers, and
 * `HttpClient.close()`.
 */
@InternalWowApi
object BoundedHttpExchange {
    /**
     * Sends [request] on [client] within [timeout] and reads the whole response body up to [maxBytes] bytes.
     *
     * Exceeding [maxBytes] cancels the body subscription immediately and fails with an [IOException], rather than
     * silently returning truncated bytes.
     */
    suspend fun sendBytes(
        client: HttpClient,
        request: HttpRequest,
        timeout: Duration,
        maxBytes: Int,
        timeoutMessage: () -> String,
    ): HttpResponse<ByteArray> {
        require(maxBytes >= 0) { "maxBytes must be non-negative: $maxBytes." }
        return send(client, request, timeout, timeoutMessage) { BoundedBytesSubscriber(maxBytes) }
    }

    /**
     * Sends [request] on [client] within [timeout] and reads at most [maxBytes] UTF-8 bytes of the response body,
     * cancelling the rest of the stream once the cap is reached.
     */
    suspend fun sendString(
        client: HttpClient,
        request: HttpRequest,
        timeout: Duration,
        maxBytes: Int,
        timeoutMessage: () -> String,
    ): HttpResponse<String> {
        require(maxBytes >= 0) { "maxBytes must be non-negative: $maxBytes." }
        return send(client, request, timeout, timeoutMessage) { BoundedStringSubscriber(maxBytes) }
    }

    /**
     * Sends [request] on [client] within [timeout] and discards the response body in O(1) memory, cancelling the
     * stream if more than [maxBytes] bytes arrive.
     */
    suspend fun sendDiscarding(
        client: HttpClient,
        request: HttpRequest,
        timeout: Duration,
        maxBytes: Int,
        timeoutMessage: () -> String,
    ): HttpResponse<Unit> {
        require(maxBytes >= 0) { "maxBytes must be non-negative: $maxBytes." }
        return send(client, request, timeout, timeoutMessage) { DiscardingSubscriber(maxBytes) }
    }

    private suspend fun <T> send(
        client: HttpClient,
        request: HttpRequest,
        timeout: Duration,
        timeoutMessage: () -> String,
        newSubscriber: () -> BaseSubscriber<T>,
    ): HttpResponse<T> {
        if (!timeout.isPositive()) {
            throw HttpTimeoutException(timeoutMessage())
        }
        val aborted = AtomicBoolean(false)
        val subscriber = AtomicReference<BaseSubscriber<T>?>()
        val exchange = client.sendAsync(request) {
            val next = newSubscriber()
            subscriber.getAndSet(next)?.cancel()
            if (aborted.get()) {
                next.cancel()
            }
            next
        }
        var completed = false
        try {
            val outcome = withTimeoutOrNull(timeout) { outcomeOf { exchange.await() } }
                ?: throw HttpTimeoutException(timeoutMessage())
            return outcome.getOrThrow().also { completed = true }
        } finally {
            if (!completed) {
                aborted.set(true)
                subscriber.get()?.cancel()
                exchange.cancel(true)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Every failure is rethrown, as itself, once out of the timeout scope.
    private inline fun <T> outcomeOf(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    private abstract class BaseSubscriber<T> : HttpResponse.BodySubscriber<T> {
        protected val result = CompletableFuture<T>()

        @Volatile
        protected var subscription: Flow.Subscription? = null
        protected val cancelled = AtomicBoolean(false)

        override fun getBody(): CompletionStage<T> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            if (cancelled.get()) {
                subscription.cancel()
            } else {
                subscription.request(1)
            }
        }

        override fun onNext(items: List<ByteBuffer>) {
            if (cancelled.get()) {
                subscription?.cancel()
                return
            }
            onChunks(items)
        }

        override fun onError(throwable: Throwable) {
            result.completeExceptionally(throwable)
        }

        override fun onComplete() {
            result.complete(completeValue())
        }

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                subscription?.cancel()
                result.cancel(true)
            }
        }

        protected abstract fun onChunks(items: List<ByteBuffer>)

        protected abstract fun completeValue(): T
    }

    /** Reads at most [maxBytes] bytes, failing with [IOException] and cancelling the stream if exceeded. */
    private class BoundedBytesSubscriber(private val maxBytes: Int) : BaseSubscriber<ByteArray>() {
        private val out = ByteArrayOutputStream()

        override fun onChunks(items: List<ByteBuffer>) {
            for (buffer in items) {
                val remaining = buffer.remaining()
                if (remaining == 0) continue
                if (remaining > maxBytes - out.size()) {
                    if (cancelled.compareAndSet(false, true)) {
                        result.completeExceptionally(
                            IOException("HTTP response body exceeded the $maxBytes-byte limit."),
                        )
                    }
                    subscription?.cancel()
                    return
                }
                val chunk = ByteArray(remaining)
                buffer.get(chunk)
                out.write(chunk)
            }
            if (cancelled.get()) {
                subscription?.cancel()
            } else {
                subscription?.request(1)
            }
        }

        override fun completeValue(): ByteArray = out.toByteArray()
    }

    /** Reads at most [maxBytes] UTF-8 bytes, cancelling the rest once the cap is reached. */
    private class BoundedStringSubscriber(private val maxBytes: Int) : BaseSubscriber<String>() {
        private val out = ByteArrayOutputStream()

        override fun onChunks(items: List<ByteBuffer>) {
            val iterator = items.iterator()
            while (iterator.hasNext() && out.size() < maxBytes) {
                val buffer = iterator.next()
                val take = minOf(buffer.remaining(), maxBytes - out.size())
                if (take == 0) continue
                val chunk = ByteArray(take)
                buffer.get(chunk)
                out.write(chunk)
            }
            if (out.size() >= maxBytes) {
                if (cancelled.compareAndSet(false, true)) {
                    result.complete(out.toString(Charsets.UTF_8))
                }
                subscription?.cancel()
            } else if (cancelled.get()) {
                subscription?.cancel()
            } else {
                subscription?.request(1)
            }
        }

        override fun completeValue(): String = out.toString(Charsets.UTF_8)
    }

    /** Discards response bytes in O(1) memory, cancelling the stream if more than [maxBytes] bytes arrive. */
    private class DiscardingSubscriber(private val maxBytes: Int) : BaseSubscriber<Unit>() {
        private var discarded: Long = 0

        override fun onChunks(items: List<ByteBuffer>) {
            for (buffer in items) {
                val remaining = buffer.remaining()
                if (remaining > 0) {
                    discarded += remaining
                    buffer.position(buffer.limit())
                }
            }
            if (discarded > maxBytes.toLong()) {
                if (cancelled.compareAndSet(false, true)) {
                    result.complete(Unit)
                }
                subscription?.cancel()
            } else if (cancelled.get()) {
                subscription?.cancel()
            } else {
                subscription?.request(1)
            }
        }

        override fun completeValue() = Unit
    }
}
