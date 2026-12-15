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
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ClusterStream
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.cluster.UnknownFormatException
import tools.jackson.core.JacksonException
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The [ClusterChannel] over HTTP: a forward is a `POST` of its JSON to
 * [InternalHttp.FORWARD_PATH] on the peer's internal port, through the JDK [client] (HTTP/2 over h2c).
 *
 * The client's first request to a peer opens the connection and upgrades it to h2c, which on a node that started a
 * moment ago takes longer than a forward's timeout. [connect] opens it with a request of its own, a
 * `HEAD` of [InternalHttp.FORWARD_PATH] that the peer answers without running anything (with any status), bounded by
 * [connectTimeout]: concurrent callers share one, and a peer once connected is not asked again until a forward to it
 * fails for want of a connection. A peer that cannot be reached in time is a [ClusterChannelException].
 *
 * A peer's connection carries at most [InternalHttp.MAX_CONCURRENT_STREAMS] requests at a time, which the JDK client
 * does not queue past. The channel keeps at most [streams] forwards open to a peer, leaving the rest of the peer's
 * streams to the node's [HttpSignalSender]. A forward [reserves][reserve] one of them before it is sent, waiting for
 * one, in order, with no bound of its own: the router bounds the wait by the forward's deadline, and a forward that
 * got none by then was not sent, which the router answers as such (withdrawn or busy), never by running it locally,
 * which near the deadline would put a second writer beside the owner. One the JDK still refuses for the peer's limit,
 * a stream just ended that it has not released yet, is sent again on its stream after a short pause, until the
 * deadline, and is then [unsent][ClusterChannelException.unsent] too.
 *
 * The caller bounds a forward ([me.ahoo.wow.runtime.cluster.PartitionedRouter]), and the channel stops waiting for the
 * reply [answerGrace] after the forward's deadline too, so a forward never outlives that. Its stream stays open,
 * counted among [streams], until the owner's answer ends it, which comes about the deadline (the owner withdraws a
 * command still queued at its wait's deadline), and the router waits for that answer as long. Only an owner that has
 * not answered [answerGrace] after the deadline has the stream reset: resetting each stream at the very deadline it is
 * answered at made the peer's server close the whole connection under load, failing every forward on it
 * ([InternalHttp.ANSWER_GRACE]).
 *
 * Whatever keeps a reply from arriving (no connection, no reply by the deadline and its grace, a reset stream or a
 * closed connection, a status other than 200, a body that is not a reply, a reply of a format this node does not read)
 * is a [ClusterChannelException]. Only one raised before the request was sent (no connection to the peer, refused or
 * not opened in time, or refused by the JDK for the peer's limit until the deadline) is
 * [unsent][ClusterChannelException.unsent], which the router degrades to running the command locally while the
 * forward's deadline is ahead; nothing after the send is, whose outcome is unknown.
 *
 * Each forward names the node's [service] in `Wow-Service`. A peer that answers 401 or 403 did not
 * take the forward, being a node of another service, and one that answers 404 has no route for it (an older node
 * lacking a route added later, or another server on that port): each is a refusal, [unsent][ClusterChannelException.unsent]
 * too, so the sender runs the command itself, and logged as a warning.
 */
@InternalWowApi
class HttpClusterChannel(
    private val client: HttpClient = InternalHttp.client(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    private val service: String? = null,
    /** The forwards open to one peer at a time: its connection's streams, less the signal sender's. */
    private val streams: Int = DEFAULT_STREAMS,
    /** How long a forward's stream stays open past its deadline for the owner's answer before it is reset. */
    override val answerGrace: Duration = InternalHttp.ANSWER_GRACE,
    /** How long an idle peer's connection and stream pool stay cached before eviction. */
    private val idleTimeout: Duration = DEFAULT_IDLE_TIMEOUT,
    /** How long a best-effort parked notification waits for the peer's 204 answer. */
    private val notifyTimeout: Duration = DEFAULT_NOTIFY_TIMEOUT,
) : ClusterChannel {
    /** The connections opened or opening, by peer address: completed once the peer answered. */
    private val connections = ConcurrentHashMap<String, ConnectionEntry>()

    /** The streams free to each peer, by address: one is taken until the forward's response ends its stream. */
    private val freeStreams = ConcurrentHashMap<String, StreamPool>()

    private val idleMillis: Long = idleTimeout.inWholeMilliseconds
    private val lastEvicted = AtomicLong(clock())

    internal val cachedConnections: Int get() = connections.size
    internal val cachedStreamPools: Int get() = freeStreams.size

    init {
        require(streams >= 1) { "A forward takes a stream." }
        require(!answerGrace.isNegative()) { "The answer grace is never negative." }
        require(idleTimeout.isPositive()) { "The idle timeout is positive." }
        require(notifyTimeout.isPositive()) { "The notify timeout is positive." }
    }

    override suspend fun connect(address: String) {
        val now = clock()
        evictIdle(now)
        val opening = connections.computeIfAbsent(address) { open(it, now) }
        try {
            // A copy: a caller that gives up does not cancel the connection the others wait for.
            opening.future.copy().await()
            opening.lastUsed = clock()
        } catch (failure: IOException) {
            connections.remove(address, opening)
            throw ClusterChannelException("Connecting to $address failed: $failure", failure, unsent = true)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            if (opening.future.isCompletedExceptionally) {
                connections.remove(address, opening)
            }
            throw failure
        }
    }

    private fun open(address: String, now: Long): ConnectionEntry {
        val future = try {
            val request = HttpRequest.newBuilder(InternalHttp.uri(address, InternalHttp.FORWARD_PATH))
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
            CompletableFuture.failedFuture(failure)
        }
        val entry = ConnectionEntry(future, now)
        future.whenComplete { _, failure ->
            if (failure != null) {
                connections.remove(address, entry)
            }
        }
        return entry
    }

    /**
     * Takes one of the [streams] to [address], waiting for one, in order, with no bound of its own: the router's bound
     * ends the wait at the forward's deadline, before anything is sent.
     */
    override suspend fun reserve(address: String): ClusterStream = Reserved(address, acquirePool(address))

    private suspend fun acquirePool(address: String): StreamPool {
        val now = clock()
        evictIdle(now)
        val pool = freeStreams.compute(address) { _, existing ->
            (existing ?: StreamPool(Semaphore(streams), now)).also {
                it.active.incrementAndGet()
                it.lastUsed = now
            }
        }!!
        try {
            pool.semaphore.acquire()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            pool.releaseActivity(clock())
            throw failure
        }
        return pool
    }

    /** Evicts peer connection and stream pool entries that have been idle for at least [idleTimeout]. */
    internal fun evictIdle(now: Long = clock()) {
        val previous = lastEvicted.get()
        if (now - previous < idleMillis || !lastEvicted.compareAndSet(previous, now)) {
            return
        }
        connections.keys.forEach { address ->
            connections.computeIfPresent(address) { _, current ->
                current.takeUnless { it.future.isDone && now - it.lastUsed >= idleMillis }
            }
        }
        freeStreams.keys.forEach { address ->
            freeStreams.computeIfPresent(address) { _, current ->
                current.takeUnless { it.active.get() == 0 && now - it.lastUsed >= idleMillis }
            }
        }
    }

    private class ConnectionEntry(val future: CompletableFuture<*>, @Volatile var lastUsed: Long)

    private class StreamPool(val semaphore: Semaphore, @Volatile var lastUsed: Long) {
        val active = AtomicInteger()

        fun releaseActivity(now: Long) {
            lastUsed = now
            active.decrementAndGet()
        }
    }

    override suspend fun forward(address: String, request: ForwardCommand): ForwardReply {
        val stream = reserve(address)
        try {
            return stream.forward(request)
        } finally {
            stream.release()
        }
    }

    override suspend fun notifyParked(address: String, notification: ParkedNotification) {
        val body = ClusterCodec.encode(notification)
        val deadline = clock() + notifyTimeout.inWholeMilliseconds
        val pool = acquirePool(address)
        val response = send("Notifying $address", address, pool, deadline, Duration.ZERO) { remaining ->
            jsonPost(address, InternalHttp.PARKED_PATH, remaining, body)
        }
        val status = response.statusCode()
        checkAccepted("parked notification", address, status)
        if (status != HttpURLConnection.HTTP_NO_CONTENT && status != HttpURLConnection.HTTP_OK) {
            throw ClusterChannelException("$address answered the parked notification with HTTP $status.")
        }
        connections[address]?.lastUsed = clock()
    }

    /** One of the [streams] to [address], taken from [pool]: freed once, by [release] or by the forward sent on it. */
    private inner class Reserved(private val address: String, private val pool: StreamPool) : ClusterStream {
        private val unused = AtomicBoolean(true)

        override suspend fun forward(request: ForwardCommand): ForwardReply {
            // Encoded while the stream is still the caller's to release, should the request not encode.
            val body = ClusterCodec.encode(request)
            check(unused.compareAndSet(true, false)) { "A stream carries one forward." }
            return post(address, pool, request.deadline, body)
        }

        override fun release() {
            if (unused.compareAndSet(true, false)) {
                pool.semaphore.release()
                pool.releaseActivity(clock())
            }
        }
    }

    /** Posts the forward [body] due by [deadline] to [address] on the stream taken from [pool]: the peer's reply. */
    @Suppress("ThrowsCount") // Each way a reply fails to arrive, as its own ClusterChannelException.
    private suspend fun post(address: String, pool: StreamPool, deadline: Long, body: ByteArray): ForwardReply {
        val response = send("Forwarding to $address", address, pool, deadline, answerGrace) { remaining ->
            jsonPost(address, InternalHttp.FORWARD_PATH, remaining + answerGrace, body)
        }
        val status = response.statusCode()
        checkAccepted("forward", address, status)
        if (status != HttpURLConnection.HTTP_OK) {
            throw ClusterChannelException("$address answered the forward with HTTP $status.")
        }
        connections[address]?.lastUsed = clock()
        return try {
            ClusterCodec.decodeReply(response.body())
        } catch (malformed: JacksonException) {
            throw ClusterChannelException("$address answered the forward with a malformed reply.", malformed)
        } catch (unknown: UnknownFormatException) {
            // The owner answered, in a format this node does not read: it may have run the command.
            throw ClusterChannelException(
                "$address answered the forward in another format: ${unknown.message}",
                unknown,
            )
        }
    }

    private fun jsonPost(address: String, path: String, timeout: Duration, body: ByteArray): HttpRequest =
        HttpRequest.newBuilder(InternalHttp.uri(address, path))
            .timeout(timeout.toJavaDuration())
            .header("Content-Type", InternalHttp.JSON)
            .apply { service?.let { header(WowHeaders.SERVICE, it) } }
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()

    private fun checkAccepted(what: String, address: String, status: Int) {
        if (status in REFUSED) {
            // The peer refused the request before reading it, as another service's node: it surely did not run it.
            logger.warn { "$address refused a $what of service $service (HTTP $status): it is no node of it." }
            throw ClusterChannelException(
                "$address refused the $what of service $service with HTTP $status.",
                unsent = true,
            )
        }
        if (status == HttpURLConnection.HTTP_NOT_FOUND) {
            // No handler matched the route: an older peer lacking a route added later surely did not run it.
            logger.warn { "$address has no route for the $what (HTTP 404); it did not run it." }
            throw ClusterChannelException(
                "$address answered the $what with HTTP ${HttpURLConnection.HTTP_NOT_FOUND}.",
                unsent = true,
            )
        }
    }

    @Suppress("ThrowsCount") // Each transport failure maps to its own ClusterChannelException with unsent accuracy.
    private suspend fun send(
        action: String,
        address: String,
        pool: StreamPool,
        deadline: Long,
        grace: Duration,
        build: (remaining: Duration) -> HttpRequest,
    ): HttpResponse<ByteArray> = try {
        exchange(address, pool, deadline, grace, build)
    } catch (unconnected: HttpConnectTimeoutException) {
        // No connection was opened in time: the request was not sent.
        connections.remove(address)
        throw ClusterChannelException("$action failed: $unconnected", unconnected, unsent = true)
    } catch (timeout: HttpTimeoutException) {
        throw ClusterChannelException("$action failed: $timeout", timeout)
    } catch (refused: ConnectException) {
        // No connection could be opened: the request was not sent.
        connections.remove(address)
        throw ClusterChannelException("$action failed: $refused", refused, unsent = true)
    } catch (failure: IOException) {
        // The connection may be gone: the next request opens one first. The request may have reached the peer.
        connections.remove(address)
        throw ClusterChannelException("$action failed: $failure", failure)
    }

    /**
     * [address]'s response to the request [build] makes for the time left until [deadline], on the stream taken from
     * [pool], waited for until [deadline] and [grace] after it: an [HttpTimeoutException] when none came by
     * then. The stream stays taken until the response, or the request's own timeout, ends it. A request the JDK refuses
     * for the peer's limit (a stream that just ended it has not released yet) is sent again on the same stream after a
     * short pause, until [deadline]: then it is [unsent][ClusterChannelException.unsent], as it never was sent.
     */
    private suspend fun exchange(
        address: String,
        pool: StreamPool,
        deadline: Long,
        grace: Duration,
        build: (remaining: Duration) -> HttpRequest,
    ): HttpResponse<ByteArray> {
        // The last request given to the JDK, which frees the stream once it ends; a refused one has ended.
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
                val attempt = client.sendAsync(build(remaining(deadline)), HttpResponse.BodyHandlers.ofByteArray())
                sending = attempt
                responseTo(attempt, deadline, grace)?.let { return it }
                // Not sent: the peer's streams were all taken, one of them only just ended. Again after a pause.
                logger.debug { "The streams to $address are all taken; the request waits for one." }
                delay(pause)
                pause = minOf(pause * 2, MAX_STREAM_PAUSE)
            }
        } finally {
            val last = sending
            if (last == null) {
                pool.semaphore.release()
                pool.releaseActivity(clock())
            } else {
                last.whenComplete { _, _ ->
                    pool.semaphore.release()
                    pool.releaseActivity(clock())
                }
            }
        }
    }

    /**
     * The response [attempt] gets, waited for until [deadline] and [grace] after it; null when the JDK refused
     * it for the peer's limit, unsent.
     */
    private suspend fun responseTo(
        attempt: CompletableFuture<HttpResponse<ByteArray>>,
        deadline: Long,
        grace: Duration,
    ): HttpResponse<ByteArray>? =
        try {
            // A copy: cancelling the JDK's own future completes it, which would free a stream still open.
            withTimeoutOrNull(remaining(deadline) + grace) { attempt.copy().await() }
                ?: throw HttpTimeoutException("No reply by the request's deadline and its grace.")
        } catch (failure: IOException) {
            if (failure.isStreamLimit()) null else throw failure
        }

    /** The time left until [deadline], at least a millisecond. */
    private fun remaining(deadline: Long): Duration = (deadline - clock()).coerceAtLeast(1).milliseconds

    @InternalWowApi
    companion object {
        /**
         * The default of the forwards open to one peer at a time: the peer's [InternalHttp.MAX_CONCURRENT_STREAMS] less
         * the [HttpSignalSenderOptions.DEFAULT_CONCURRENCY] the node's signal sender takes on the same connection.
         */
        const val DEFAULT_STREAMS: Int =
            InternalHttp.MAX_CONCURRENT_STREAMS - HttpSignalSenderOptions.DEFAULT_CONCURRENCY

        private val MIN_STREAM_PAUSE = 1.milliseconds
        private val MAX_STREAM_PAUSE = 50.milliseconds

        /**
         * How long [connect] waits for a peer to answer on a new connection: well over the second a forward waits,
         * as a node's first connection to a peer that has just started pays for the h2c upgrade and the peer's warm-up.
         */
        val DEFAULT_CONNECT_TIMEOUT: Duration = 5.seconds

        /** How long an idle peer's connection and stream pool stay cached, aligned with [HttpSignalSenderOptions]. */
        val DEFAULT_IDLE_TIMEOUT: Duration = HttpSignalSenderOptions.DEFAULT_IDLE_TIMEOUT

        /** How long a best-effort parked notification waits for the peer's answer before degrading to the scan. */
        val DEFAULT_NOTIFY_TIMEOUT: Duration = 2.seconds

        private val REFUSED = setOf(HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN)
        private val logger = KotlinLogging.logger {}
    }
}
