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
import io.netty.handler.timeout.ReadTimeoutException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.api.annotation.InternalWowApi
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
import java.net.HttpURLConnection
import java.net.http.HttpClient
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The [ClusterChannel] over HTTP: a forward is a `POST` of its JSON to [InternalHttp.FORWARD_PATH] on the peer's
 * internal port, either through a pooled Reactor Netty HTTP/1.1 keep-alive transport ([pooled], multi-threaded event
 * loops with up to [DEFAULT_POOLED_STREAMS] concurrent connections per peer and zero HTTP/2 stream ceiling) or an
 * explicit JDK [HttpClient] (HTTP/2 over h2c).
 *
 * [connect] opens connectivity to a peer with a `HEAD` of [InternalHttp.FORWARD_PATH] that the peer answers without
 * running anything, bounded by [connectTimeout]: concurrent callers share one, and a peer once connected takes the
 * non-suspending [isConnected] fast path until a forward to it fails for want of a connection. A peer that cannot be
 * reached in time is a [ClusterChannelException].
 *
 * Each peer's in-flight forwards are bounded to [streams] via a lock-free per-peer pool ([tryReserve] when a slot is
 * free immediately, else [reserve] waiting in order under the caller's deadline). A forward that got no slot by its
 * deadline was not sent, which the router answers as withdrawn or busy, never by running it locally beside the owner.
 *
 * Whatever keeps a reply from arriving (no connection, no reply by the deadline and its grace, a reset stream or a
 * closed connection, a reply larger than [MAX_REPLY_BYTES], a status other than 200, a body that is not a reply, a
 * reply of a format this node does not read) is a [ClusterChannelException]. Only one raised before the request was
 * sent is [unsent][ClusterChannelException.unsent], which the router degrades to running the command locally while the
 * forward's deadline is ahead; nothing after the send is, whose outcome is unknown.
 *
 * Each forward names the node's [service] in `Wow-Service`. A peer that answers 401 or 403 did not take the forward,
 * being a node of another service, and one that answers 404 has no route for it: each is a refusal,
 * [unsent][ClusterChannelException.unsent] too, so the sender runs the command itself, and logged as a warning.
 */
@InternalWowApi
class HttpClusterChannel internal constructor(
    private val transport: ClusterTransport,
    private val clock: () -> Long,
    private val connectTimeout: Duration,
    private val service: String?,
    private val streams: Int,
    override val answerGrace: Duration,
    private val idleTimeout: Duration,
    private val notifyTimeout: Duration,
) : ClusterChannel, AutoCloseable {

    @InternalWowApi
    constructor(
        client: HttpClient = InternalHttp.client(),
        clock: () -> Long = System::currentTimeMillis,
        connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        service: String? = null,
        /** The forwards open to one peer at a time: its connection's streams, less the signal sender's. */
        streams: Int = DEFAULT_STREAMS,
        /** How long a forward's stream stays open past its deadline for the owner's answer before it is reset. */
        answerGrace: Duration = InternalHttp.ANSWER_GRACE,
        /** How long an idle peer's connection and stream pool stay cached before eviction. */
        idleTimeout: Duration = DEFAULT_IDLE_TIMEOUT,
        /** How long a best-effort parked notification waits for the peer's 204 answer. */
        notifyTimeout: Duration = DEFAULT_NOTIFY_TIMEOUT,
    ) : this(
        transport = JdkClusterTransport(client),
        clock = clock,
        connectTimeout = connectTimeout,
        service = service,
        streams = streams,
        answerGrace = answerGrace,
        idleTimeout = idleTimeout,
        notifyTimeout = notifyTimeout,
    )

    /** Cached validated endpoints by peer address, evicted once the peer is idle. */
    private val endpoints = ConcurrentHashMap<String, PeerEndpoints>()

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

    override fun close() {
        transport.close()
    }

    override fun isConnected(address: String): Boolean {
        val entry = connections[address] ?: return false
        if (!entry.connected) {
            return false
        }
        val now = clock()
        if (now - entry.lastUsed >= TOUCH_INTERVAL_MILLIS) {
            entry.lastUsed = now
        }
        return true
    }

    override suspend fun connect(address: String) {
        val now = clock()
        evictIdle(now)
        val existing = connections[address]
        if (existing != null && existing.connected) {
            existing.lastUsed = now
            return
        }
        val peer = peerEndpoints(address)
        val opening = connections.computeIfAbsent(address) { open(it, peer, now) }
        if (opening.connected) {
            opening.lastUsed = now
            return
        }
        try {
            // A copy: a caller that gives up does not cancel the connection the others wait for.
            opening.future.copy().await()
            opening.lastUsed = clock()
        } catch (failure: IOException) {
            connections.remove(address, opening)
            rethrowIfFatal(failure)
            throw ClusterChannelException("Connecting to $address failed: $failure", failure, unsent = true)
        } catch (timeout: ReadTimeoutException) {
            connections.remove(address, opening)
            throw ClusterChannelException("Connecting to $address failed: $timeout", timeout, unsent = true)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            if (opening.future.isCompletedExceptionally) {
                connections.remove(address, opening)
            }
            rethrowIfFatal(failure)
            throw failure
        }
    }

    private fun open(address: String, peer: PeerEndpoints, now: Long): ConnectionEntry =
        ConnectionEntry(transport.open(peer, connectTimeout), now) { connections.remove(address, it) }

    private fun peerEndpoints(address: String): PeerEndpoints =
        endpoints[address] ?: endpoints.computeIfAbsent(address, ::PeerEndpoints)

    override fun tryReserve(address: String): ClusterStream? {
        val now = clock()
        val pool = retainPool(address, now)
        if (pool.semaphore.tryAcquire()) {
            return Reserved(address, pool)
        }
        pool.releaseActivity(now)
        return null
    }

    /**
     * Takes one of the [streams] to [address], waiting for one, in order, with no bound of its own: the router's bound
     * ends the wait at the forward's deadline, before anything is sent.
     */
    override suspend fun reserve(address: String): ClusterStream = Reserved(address, acquirePool(address))

    private suspend fun acquirePool(address: String): StreamPool {
        val now = clock()
        val pool = retainPool(address, now)
        if (pool.semaphore.tryAcquire()) {
            return pool
        }
        try {
            pool.semaphore.acquire()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            pool.releaseActivity(clock())
            throw failure
        }
        return pool
    }

    private fun retainPool(address: String, now: Long): StreamPool {
        evictIdle(now)
        while (true) {
            val existing = freeStreams[address]
            if (existing != null && existing.tryRetain(now)) {
                return existing
            }
            val created = StreamPool(Semaphore(streams), now)
            val raced = freeStreams.putIfAbsent(address, created)
            if (raced == null) {
                return created
            }
            if (raced.tryRetain(now)) {
                return raced
            }
        }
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
        freeStreams.entries.forEach { (address, pool) ->
            if (pool.tryMarkEvicted(now, idleMillis)) {
                freeStreams.remove(address, pool)
            }
        }
        endpoints.keys.forEach { address ->
            if (!connections.containsKey(address) && !freeStreams.containsKey(address)) {
                endpoints.remove(address)
            }
        }
    }

    private class ConnectionEntry(
        raw: CompletableFuture<*>,
        @Volatile var lastUsed: Long,
        onFailure: (ConnectionEntry) -> Unit,
    ) {
        @Volatile
        var connected: Boolean = false

        // Awaiting this dependent stage instead of `raw` guarantees `connected = true` (or eviction on failure)
        // happens-before any caller resuming from `connect` via `future.copy().await()`, regardless of
        // CompletableFuture's LIFO completion stack order.
        val future: CompletableFuture<*> = raw.whenComplete { _, failure ->
            if (failure != null) {
                onFailure(this)
            } else {
                connected = true
            }
        }
    }

    private class StreamPool(val semaphore: Semaphore, @Volatile var lastUsed: Long) {
        // Starts retained by its creator; -1 marks the pool evicted so concurrent callers create a fresh one.
        val active = AtomicInteger(1)

        fun tryRetain(now: Long): Boolean {
            while (true) {
                val current = active.get()
                if (current < 0) {
                    return false
                }
                if (active.compareAndSet(current, current + 1)) {
                    lastUsed = now
                    return true
                }
            }
        }

        fun tryMarkEvicted(now: Long, idleMillis: Long): Boolean =
            active.get() == 0 && now - lastUsed >= idleMillis && active.compareAndSet(0, -1)

        fun releaseActivity(now: Long) {
            lastUsed = now
            active.decrementAndGet()
        }
    }

    override suspend fun forward(address: String, request: ForwardCommand): ForwardReply {
        val stream = tryReserve(address) ?: reserve(address)
        try {
            return stream.forward(request)
        } finally {
            stream.release()
        }
    }

    override suspend fun notifyParked(address: String, notification: ParkedNotification) {
        val body = ClusterCodec.encode(notification)
        val deadline = clock() + notifyTimeout.inWholeMilliseconds
        val peer = peerEndpoints(address)
        val pool = acquirePool(address)
        val response = transport.post(
            action = "Notifying $address",
            address = address,
            endpoints = peer,
            path = InternalHttp.PARKED_PATH,
            body = body,
            deadline = deadline,
            grace = Duration.ZERO,
            service = service,
            clock = clock,
            onDisconnect = connections::remove,
            release = {
                pool.semaphore.release()
                pool.releaseActivity(clock())
            },
        )
        val status = response.status
        checkAccepted("parked notification", address, status)
        if (status != HttpURLConnection.HTTP_NO_CONTENT && status != HttpURLConnection.HTTP_OK) {
            throw ClusterChannelException("$address answered the parked notification with HTTP $status.")
        }
        touchConnection(address)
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
        val peer = try {
            peerEndpoints(address)
        } catch (@Suppress("TooGenericExceptionCaught") invalid: Throwable) {
            pool.semaphore.release()
            pool.releaseActivity(clock())
            throw invalid
        }
        val response = transport.post(
            action = "Forwarding to $address",
            address = address,
            endpoints = peer,
            path = InternalHttp.FORWARD_PATH,
            body = body,
            deadline = deadline,
            grace = answerGrace,
            service = service,
            clock = clock,
            onDisconnect = connections::remove,
            release = {
                pool.semaphore.release()
                pool.releaseActivity(clock())
            },
        )
        val status = response.status
        checkAccepted("forward", address, status)
        if (status != HttpURLConnection.HTTP_OK) {
            throw ClusterChannelException("$address answered the forward with HTTP $status.")
        }
        touchConnection(address)
        return try {
            ClusterCodec.decodeReply(response.body)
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

    private fun touchConnection(address: String) {
        val entry = connections[address] ?: return
        val now = clock()
        if (now - entry.lastUsed >= TOUCH_INTERVAL_MILLIS) {
            entry.lastUsed = now
        }
    }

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

    @InternalWowApi
    companion object {
        /**
         * The default of the forwards open to one peer at a time on a single JDK HTTP/2 connection: the peer's
         * [InternalHttp.MAX_CONCURRENT_STREAMS] less the [HttpSignalSenderOptions.DEFAULT_CONCURRENCY] the node's
         * signal sender takes on the same connection.
         */
        const val DEFAULT_STREAMS: Int =
            InternalHttp.MAX_CONCURRENT_STREAMS - HttpSignalSenderOptions.DEFAULT_CONCURRENCY

        /**
         * The default concurrent forwards per peer on the pooled Reactor Netty transport ([pooled]): one keep-alive
         * HTTP/1.1 connection per concurrent forward, avoiding HTTP/2 head-of-line blocking and the 84-stream ceiling.
         */
        const val DEFAULT_POOLED_STREAMS: Int = ReactorNettyClusterTransport.DEFAULT_MAX_CONNECTIONS

        /**
         * How long [connect] waits for a peer to answer on a new connection, unified with
         * [InternalHttp.DEFAULT_CONNECT_TIMEOUT] (`wow.internal.connect-timeout`, 2 seconds): clears Linux's 1-second
         * initial TCP SYN retransmit window while keeping unreachable-peer failure detection fast.
         */
        val DEFAULT_CONNECT_TIMEOUT: Duration = InternalHttp.DEFAULT_CONNECT_TIMEOUT

        /** How long an idle peer's connection and stream pool stay cached, aligned with [HttpSignalSenderOptions]. */
        val DEFAULT_IDLE_TIMEOUT: Duration = HttpSignalSenderOptions.DEFAULT_IDLE_TIMEOUT

        /**
         * How long a best-effort parked notification waits for the peer's answer before degrading to the scan:
         * strictly above [DEFAULT_CONNECT_TIMEOUT] (2 s) so a connect timeout reports `unsent = true` cleanly rather
         * than racing the request deadline.
         */
        val DEFAULT_NOTIFY_TIMEOUT: Duration = 3.seconds

        /** Fixed maximum size of an internal cluster reply body (16 MiB). */
        internal const val MAX_REPLY_BYTES: Int = ClusterTransport.MAX_REPLY_BYTES

        private const val TOUCH_INTERVAL_MILLIS = 1_000L
        private val REFUSED = setOf(HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN)
        private val logger = KotlinLogging.logger {}

        /**
         * A cluster channel backed by a pooled Reactor Netty HTTP/1.1 keep-alive client: multi-threaded event loops
         * and up to [maxConnections] persistent connections per peer.
         */
        @InternalWowApi
        fun pooled(
            connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
            service: String? = null,
            maxConnections: Int = DEFAULT_POOLED_STREAMS,
            streams: Int = maxConnections,
            answerGrace: Duration = InternalHttp.ANSWER_GRACE,
            idleTimeout: Duration = DEFAULT_IDLE_TIMEOUT,
            notifyTimeout: Duration = DEFAULT_NOTIFY_TIMEOUT,
            clock: () -> Long = System::currentTimeMillis,
        ): HttpClusterChannel {
            require(maxConnections >= 1) { "The connection pool holds at least one connection per peer." }
            return HttpClusterChannel(
                transport = ReactorNettyClusterTransport(connectTimeout, idleTimeout, maxConnections),
                clock = clock,
                connectTimeout = connectTimeout,
                service = service,
                streams = streams,
                answerGrace = answerGrace,
                idleTimeout = idleTimeout,
                notifyTimeout = notifyTimeout,
            )
        }
    }
}
