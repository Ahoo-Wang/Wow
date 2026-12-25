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

import io.github.oshai.kotlinlogging.KotlinLogging
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelOption
import io.netty.channel.ConnectTimeoutException
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.timeout.ReadTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.spi.Fatals
import reactor.core.Exceptions
import reactor.core.publisher.Mono
import reactor.netty.ByteBufFlux
import reactor.netty.http.HttpProtocol
import reactor.netty.resources.ConnectionProvider
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.UnresolvedAddressException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import reactor.netty.http.client.HttpClient as ReactorHttpClient

/** Cached validated endpoints of one peer address (`host:port`), avoiding per-forward URI parsing. */
internal class PeerEndpoints(address: String) {
    val forwardUri: URI = InternalHttp.uri(address, InternalHttp.FORWARD_PATH)
    val parkedUri: URI = InternalHttp.uri(address, InternalHttp.PARKED_PATH)
    val forwardUrl: String = forwardUri.toString()
    val parkedUrl: String = parkedUri.toString()
}

/** Raw HTTP response status and body bytes from an internal peer call. */
internal class RawHttpResponse(val status: Int, val body: ByteArray)

/** Underlying HTTP transport of [HttpClusterChannel]. */
internal interface ClusterTransport : AutoCloseable {
    /** Sends a lightweight `HEAD` probe to establish connectivity to [endpoints] within [connectTimeout]. */
    fun open(endpoints: PeerEndpoints, connectTimeout: Duration): CompletableFuture<*>

    /**
     * Posts [body] to [path] on [address] ([endpoints]) by [deadline] (plus [grace]), invoking [release] once the
     * underlying stream/connection slot is free.
     */
    @Suppress("LongParameterList")
    suspend fun post(
        action: String,
        address: String,
        endpoints: PeerEndpoints,
        path: String,
        body: ByteArray,
        deadline: Long,
        grace: Duration,
        service: String?,
        clock: () -> Long,
        onDisconnect: (String) -> Unit,
        release: () -> Unit,
    ): RawHttpResponse

    override fun close() {}

    companion object {
        /** Fixed maximum size of an internal cluster HTTP reply body (16 MiB), matching `ServerSentEvents`. */
        const val MAX_REPLY_BYTES: Int = 16 * 1024 * 1024
    }
}

/** A peer's cluster reply exceeded [ClusterTransport.MAX_REPLY_BYTES]; never an [IOException] or unsent failure. */
internal class ReplyTooLargeException(limit: Int) :
    RuntimeException("The peer's reply exceeded the $limit-byte limit.")

/**
 * Pooled Reactor Netty HTTP/1.1 keep-alive transport: multi-threaded Netty event loops, up to [maxConnections]
 * persistent connections per peer, zero HTTP/2 head-of-line blocking and zero 84-stream ceiling.
 */
internal class ReactorNettyClusterTransport(
    connectTimeout: Duration,
    idleTimeout: Duration,
    maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    private val maxReplyBytes: Int = ClusterTransport.MAX_REPLY_BYTES,
) : ClusterTransport {
    init {
        require(maxReplyBytes > 0) { "A reply's maximum size is positive: $maxReplyBytes." }
    }
    private val provider: ConnectionProvider = ConnectionProvider.builder("wow-cluster")
        .maxConnections(maxConnections)
        .pendingAcquireMaxCount(maxConnections * PENDING_ACQUIRE_MULTIPLIER)
        .pendingAcquireTimeout(DEFAULT_PENDING_ACQUIRE_TIMEOUT.toJavaDuration())
        .maxIdleTime(idleTimeout.toJavaDuration())
        .evictInBackground(EVICT_INTERVAL.toJavaDuration())
        .lifo()
        .build()

    private val client: ReactorHttpClient = ReactorHttpClient.create(provider)
        .protocol(HttpProtocol.HTTP11)
        .keepAlive(true)
        .option(ChannelOption.TCP_NODELAY, true)
        .option(
            ChannelOption.CONNECT_TIMEOUT_MILLIS,
            connectTimeout.inWholeMilliseconds.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt(),
        )

    override fun open(endpoints: PeerEndpoints, connectTimeout: Duration): CompletableFuture<*> = try {
        client
            .responseTimeout(connectTimeout.toJavaDuration())
            .head()
            .uri(endpoints.forwardUrl)
            .responseSingle { _, _ -> Mono.just(Unit) }
            .toFuture()
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        rethrowIfFatal(failure)
        CompletableFuture.failedFuture<Unit>(failure)
    }

    override suspend fun post(
        action: String,
        address: String,
        endpoints: PeerEndpoints,
        path: String,
        body: ByteArray,
        deadline: Long,
        grace: Duration,
        service: String?,
        clock: () -> Long,
        onDisconnect: (String) -> Unit,
        release: () -> Unit,
    ): RawHttpResponse {
        try {
            if (deadline <= clock()) {
                throw ClusterChannelException(
                    "The streams to $address stayed taken until the request's deadline; it was not sent.",
                    unsent = true,
                )
            }
            val url = if (path == InternalHttp.FORWARD_PATH) endpoints.forwardUrl else endpoints.parkedUrl
            val timeout = ((deadline - clock()).coerceAtLeast(1L).milliseconds + grace).toJavaDuration()
            return client
                .headers { headers ->
                    headers.set(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                    headers.setInt(HttpHeaderNames.CONTENT_LENGTH, body.size)
                    if (service != null) {
                        headers.set(WowHeaders.SERVICE, service)
                    }
                }
                .responseTimeout(timeout)
                .post()
                .uri(url)
                .send(Mono.fromSupplier { Unpooled.wrappedBuffer(body) })
                .response { response, content ->
                    val status = response.status().code()
                    val declaredLength = response.responseHeaders()
                        .get(HttpHeaderNames.CONTENT_LENGTH)?.trim()?.toLongOrNull()
                    if (declaredLength != null && declaredLength > maxReplyBytes) {
                        Mono.error(ReplyTooLargeException(maxReplyBytes))
                    } else {
                        readBoundedReply(status, content)
                    }
                }
                .single()
                .awaitSingle()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (channel: ClusterChannelException) {
            throw channel
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            rethrowIfFatal(failure)
            throw mapFailure(action, address, failure, onDisconnect)
        } finally {
            release()
        }
    }

    private fun readBoundedReply(status: Int, content: ByteBufFlux): Mono<RawHttpResponse> =
        content.readBoundedBytes(maxReplyBytes, ::ReplyTooLargeException)
            .map { bytes -> RawHttpResponse(status, bytes) }

    override fun close() {
        provider.dispose()
    }

    private fun mapFailure(
        action: String,
        address: String,
        failure: Throwable,
        onDisconnect: (String) -> Unit,
    ): ClusterChannelException {
        val cause = unwrap(failure)
        if (isUnsentConnectFailure(cause)) {
            onDisconnect(address)
            return ClusterChannelException("$action failed: $cause", cause, unsent = true)
        }
        if (isPoolAcquireFailure(cause)) {
            return ClusterChannelException("$action failed: $cause", cause, unsent = true)
        }
        if (cause !is ReadTimeoutException && cause !is ReplyTooLargeException) {
            onDisconnect(address)
        }
        return ClusterChannelException("$action failed: $cause", cause, unsent = false)
    }

    companion object {
        const val DEFAULT_MAX_CONNECTIONS: Int = 256
        private const val PENDING_ACQUIRE_MULTIPLIER: Int = 4
        private val DEFAULT_PENDING_ACQUIRE_TIMEOUT: Duration = 10.seconds
        private val EVICT_INTERVAL: Duration = 30.seconds
        private val POOL_ACQUIRE_NAMES = setOf("PoolAcquireTimeoutException", "PoolAcquirePendingLimitException")

        private fun unwrap(failure: Throwable): Throwable {
            var current = failure
            while (true) {
                val next = if (current is CompletionException && current.cause != null) {
                    current.cause!!
                } else {
                    Exceptions.unwrap(current)
                }
                if (next === current) {
                    return current
                }
                current = next
            }
        }

        private fun isUnsentConnectFailure(failure: Throwable): Boolean {
            var current: Throwable? = failure
            while (current != null) {
                val unsent = when (current) {
                    is ConnectException,
                    is ConnectTimeoutException,
                    is UnknownHostException,
                    is UnresolvedAddressException,
                    -> true

                    else -> false
                }
                if (unsent) {
                    return true
                }
                current = current.cause
            }
            return false
        }

        private fun isPoolAcquireFailure(failure: Throwable): Boolean {
            var current: Throwable? = failure
            while (current != null) {
                if (current.javaClass.simpleName in POOL_ACQUIRE_NAMES) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }
}

/**
 * JDK [HttpClient] (HTTP/2 over h2c) transport: preserves single-connection h2c semantics for explicit JDK clients.
 */
internal class JdkClusterTransport(
    private val client: HttpClient,
    private val maxReplyBytes: Int = ClusterTransport.MAX_REPLY_BYTES,
) : ClusterTransport {
    init {
        require(maxReplyBytes > 0) { "A reply's maximum size is positive: $maxReplyBytes." }
    }
    override fun open(endpoints: PeerEndpoints, connectTimeout: Duration): CompletableFuture<*> = try {
        val request = HttpRequest.newBuilder(endpoints.forwardUri)
            .timeout(connectTimeout.toJavaDuration())
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .build()
        client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).exceptionallyCompose { failure ->
            // A peer whose streams are all taken is connected: the forward waits for one of them.
            val cause = (failure as? CompletionException)?.cause ?: failure
            if (cause.isStreamLimit()) {
                CompletableFuture.completedFuture(null)
            } else {
                CompletableFuture.failedFuture(cause)
            }
        }
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        rethrowIfFatal(failure)
        CompletableFuture.failedFuture<Unit>(failure)
    }

    @Suppress("ThrowsCount")
    override suspend fun post(
        action: String,
        address: String,
        endpoints: PeerEndpoints,
        path: String,
        body: ByteArray,
        deadline: Long,
        grace: Duration,
        service: String?,
        clock: () -> Long,
        onDisconnect: (String) -> Unit,
        release: () -> Unit,
    ): RawHttpResponse {
        val uri = if (path == InternalHttp.FORWARD_PATH) endpoints.forwardUri else endpoints.parkedUri
        return try {
            val response = exchange(address, deadline, grace, clock, release) { remaining ->
                jsonPost(uri, remaining + grace, service, body)
            }
            RawHttpResponse(response.statusCode(), response.body())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (channel: ClusterChannelException) {
            throw channel
        } catch (unconnected: HttpConnectTimeoutException) {
            onDisconnect(address)
            throw ClusterChannelException("$action failed: $unconnected", unconnected, unsent = true)
        } catch (timeout: HttpTimeoutException) {
            throw ClusterChannelException("$action failed: $timeout", timeout)
        } catch (refused: ConnectException) {
            onDisconnect(address)
            throw ClusterChannelException("$action failed: $refused", refused, unsent = true)
        } catch (tooLarge: ReplyTooLargeException) {
            throw ClusterChannelException("$action failed: $tooLarge", tooLarge, unsent = false)
        } catch (failure: IOException) {
            rethrowIfFatal(failure)
            onDisconnect(address)
            throw ClusterChannelException("$action failed: $failure", failure)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            rethrowIfFatal(failure)
            onDisconnect(address)
            throw ClusterChannelException("$action failed: $failure", failure, unsent = false)
        }
    }

    private suspend fun exchange(
        address: String,
        deadline: Long,
        grace: Duration,
        clock: () -> Long,
        release: () -> Unit,
        build: (remaining: Duration) -> HttpRequest,
    ): HttpResponse<ByteArray> {
        var sending: CompletableFuture<HttpResponse<ByteArray>>? = null
        try {
            var pause = MIN_STREAM_PAUSE
            while (true) {
                if (deadline <= clock()) {
                    throw ClusterChannelException(
                        "The streams to $address stayed taken until the request's deadline; it was not sent.",
                        unsent = true,
                    )
                }
                val request = build(remaining(deadline, clock))
                val overflow = AtomicReference<ReplyTooLargeException?>()
                val attempt = client.sendAsync(request, boundedReplyHandler(maxReplyBytes, overflow))
                sending = attempt
                responseTo(attempt, overflow, deadline, grace, clock)?.let { return it }
                logger.debug { "The streams to $address are all taken; the request waits for one." }
                delay(pause)
                pause = minOf(pause * 2, MAX_STREAM_PAUSE)
            }
        } finally {
            val last = sending
            if (last == null) {
                release()
            } else {
                last.whenComplete { _, _ -> release() }
            }
        }
    }

    private suspend fun responseTo(
        attempt: CompletableFuture<HttpResponse<ByteArray>>,
        overflow: AtomicReference<ReplyTooLargeException?>,
        deadline: Long,
        grace: Duration,
        clock: () -> Long,
    ): HttpResponse<ByteArray>? = try {
        // A copy: cancelling the JDK's own future completes it, which would free a stream still open.
        withTimeoutOrNull(remaining(deadline, clock) + grace) { attempt.copy().await() }
            ?: throw HttpTimeoutException("No reply by the request's deadline and its grace.")
    } catch (failure: IOException) {
        overflow.get()?.let { throw it }
        if (failure.isStreamLimit()) null else throw failure
    }

    private fun jsonPost(uri: URI, timeout: Duration, service: String?, body: ByteArray): HttpRequest =
        HttpRequest.newBuilder(uri)
            .timeout(timeout.toJavaDuration())
            .header("Content-Type", InternalHttp.JSON)
            .apply { service?.let { header(WowHeaders.SERVICE, it) } }
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()

    private fun remaining(deadline: Long, clock: () -> Long): Duration =
        (deadline - clock()).coerceAtLeast(1).milliseconds

    private companion object {
        val MIN_STREAM_PAUSE = 1.milliseconds
        val MAX_STREAM_PAUSE = 50.milliseconds
        val logger = KotlinLogging.logger {}
    }
}

/**
 * Rethrows the first fatal JVM error ([Fatals.isFatal]) in [failure], its unwrapped cause chain (including Reactor's
 * `ReactiveException` and [CompletionException]), or its suppressed exceptions, so fatal errors never collapse into
 * transport failures.
 */
internal fun rethrowIfFatal(failure: Throwable) {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val pending = ArrayDeque<Throwable>()
    pending.addLast(failure)
    while (pending.isNotEmpty()) {
        val current = pending.removeFirst()
        if (!seen.add(current)) continue
        val unwrapped = Exceptions.unwrap(current)
        if (Fatals.isFatal(unwrapped)) throw unwrapped
        unwrapped.cause?.let(pending::addLast)
        for (suppressed in unwrapped.suppressed) {
            pending.addLast(suppressed)
        }
    }
}

private const val INITIAL_MULTI_CHUNK_CAPACITY: Int = 256
private val EMPTY_BODY_BYTES: ByteArray = ByteArray(0)

/**
 * Reads a Reactor Netty [ByteBufFlux] into a single [ByteArray] up to [maxBytes], aborting with [onLimitExceeded] as
 * soon as total bytes exceed [maxBytes] without copying the overflowing chunk. Shared by [ReactorNettyClusterTransport]
 * and [FastForwardHandler].
 */
internal fun ByteBufFlux.readBoundedBytes(maxBytes: Int, onLimitExceeded: (Int) -> Throwable): Mono<ByteArray> {
    var single: ByteArray? = null
    var stream: ByteArrayOutputStream? = null
    var total = 0L
    return handle<ByteBuf> { buf, sink ->
        val readable = buf.readableBytes()
        if (readable == 0) {
            return@handle
        }
        total += readable
        if (total > maxBytes) {
            sink.error(onLimitExceeded(maxBytes))
            return@handle
        }
        val chunk = ByteArray(readable)
        buf.getBytes(buf.readerIndex(), chunk)
        val first = single
        if (first == null && stream == null) {
            single = chunk
        } else {
            val out = stream ?: ByteArrayOutputStream(
                (first!!.size + readable).coerceAtLeast(INITIAL_MULTI_CHUNK_CAPACITY),
            ).also {
                it.write(first)
                single = null
                stream = it
            }
            out.write(chunk)
        }
    }.then(Mono.fromSupplier { stream?.toByteArray() ?: single ?: EMPTY_BODY_BYTES })
}

internal fun boundedReplyHandler(
    maxBytes: Int,
    overflow: AtomicReference<ReplyTooLargeException?>,
): HttpResponse.BodyHandler<ByteArray> = HttpResponse.BodyHandler { info ->
    val declared = info.headers().firstValue("content-length").orElse(null)?.trim()?.toLongOrNull()
    if (declared != null && declared > maxBytes) {
        RejectingReplySubscriber(maxBytes, overflow)
    } else {
        BoundedReplySubscriber(maxBytes, overflow)
    }
}

/** Cancels the stream immediately when response headers already declare a body larger than [maxBytes]. */
private class RejectingReplySubscriber(
    private val maxBytes: Int,
    private val overflow: AtomicReference<ReplyTooLargeException?>,
) : HttpResponse.BodySubscriber<ByteArray> {
    private val result = CompletableFuture<ByteArray>()

    override fun getBody(): CompletionStage<ByteArray> = result

    override fun onSubscribe(subscription: Flow.Subscription) {
        val failure = recordOverflow()
        subscription.cancel()
        result.completeExceptionally(failure)
    }

    override fun onNext(items: List<ByteBuffer>) = Unit

    override fun onError(throwable: Throwable) {
        result.completeExceptionally(recordOverflow())
    }

    override fun onComplete() {
        result.completeExceptionally(recordOverflow())
    }

    private fun recordOverflow(): ReplyTooLargeException {
        val created = ReplyTooLargeException(maxBytes)
        return if (overflow.compareAndSet(null, created)) created else overflow.get()!!
    }
}

/** Reads at most [maxBytes] reply bytes chunk-by-chunk, aborting and cancelling the stream once exceeded. */
private class BoundedReplySubscriber(
    private val maxBytes: Int,
    private val overflow: AtomicReference<ReplyTooLargeException?>,
) : HttpResponse.BodySubscriber<ByteArray> {
    private val result = CompletableFuture<ByteArray>()
    private val out = ByteArrayOutputStream()

    @Volatile
    private var subscription: Flow.Subscription? = null

    override fun getBody(): CompletionStage<ByteArray> = result

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        subscription.request(1)
    }

    override fun onNext(items: List<ByteBuffer>) {
        if (overflow.get() != null) {
            subscription?.cancel()
            return
        }
        for (buffer in items) {
            val remaining = buffer.remaining()
            if (remaining == 0) continue
            if (remaining > maxBytes - out.size()) {
                val failure = ReplyTooLargeException(maxBytes)
                overflow.compareAndSet(null, failure)
                subscription?.cancel()
                result.completeExceptionally(overflow.get()!!)
                return
            }
            val chunk = ByteArray(remaining)
            buffer.get(chunk)
            out.write(chunk)
        }
        subscription?.request(1)
    }

    override fun onError(throwable: Throwable) {
        result.completeExceptionally(overflow.get() ?: throwable)
    }

    override fun onComplete() {
        val exceeded = overflow.get()
        if (exceeded != null) {
            result.completeExceptionally(exceeded)
        } else {
            result.complete(out.toByteArray())
        }
    }
}
