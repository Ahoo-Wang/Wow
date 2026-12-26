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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.NodeAddress
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.SignalDropped.Reason
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.nio.channels.UnresolvedAddressException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import java.time.Duration as JavaDuration

/**
 * Sends wait signals to the internal signal entry ([InternalHttp.SIGNALS_PATH]) of the node a wait started on,
 * resolving its [Origin] (`service`, `node`) to an internal `host:port` address on this node via [origins] (#7856):
 * the `remote` of a [me.ahoo.wow.runtime.wait.LocalSignalSender]. A signal is written by [ClusterCodec], as every
 * message between the nodes of a service.
 *
 * [send] never waits: it puts the signal in its origin's queue of [HttpSignalSenderOptions.queueCapacity] and returns.
 * Resolution happens asynchronously inside the origin's outbox coroutine so [send] never stalls a handler or executor.
 * Each origin's queue is sent from by at most [HttpSignalSenderOptions.concurrency] requests at a time. A request
 * carries what the queue holds then, up to [HttpSignalSenderOptions.maxBatch] signals: under a burst, one request per
 * batch instead of one per signal; a lone signal goes as before. [sendAll] puts its signals in the queue as one entry,
 * which one request carries, in their order, whatever it holds besides, so two requests in flight at once cannot
 * reorder them: the hop a duplicate reached and its commit (#7324). The origin applies a request's signals in order.
 * A batch the origin refuses as malformed (HTTP 400),
 * one of its signals of a format it does not read among them, has each of its signals sent again alone, once, so that
 * one the origin cannot read costs only itself; the origin's next signals still go in batches, as every node of this
 * version reads them. A batch larger than the origin's internal port takes (HTTP 413) is sent again as its two halves,
 * each split again while the origin refuses it so; a lone signal it refuses so is dropped.
 *
 * A request is given until the latest deadline of the waits its signals end, as a forward is: a signal
 * is worth delivering while its waiter waits, so an origin slow to take it, its event loops lagging under load, still
 * ends the wait.
 *
 * A request that fails for a while only, its origin's address not resolving or refusing connections yet, its connect
 * timing out, the connection's streams all taken (`too many concurrent streams`: the request was not sent), or the
 * origin answering 503 or 429 (a partition owner being replaced, a node starting), is sent again after
 * [HttpSignalSenderOptions.retryBackoff], doubled each time up to [MAX_RETRY_BACKOFF], at most
 * [HttpSignalSenderOptions.maxAttempts] times in all, and never past the latest deadline of its waits: on a connection
 * failure [OriginResolver.unreachable] invalidates the cached address so the next attempt re-resolves the origin. The
 * origin deduplicates a signal it took twice, as one sent by two nodes, so a request that reached it and failed after
 * is safe to send again. An origin's definite answer, any other status, is never retried.
 *
 * A signal is dropped when its origin cannot be resolved or resolves to no valid `host:port` ([NodeAddress.isAddress]:
 * never dialled), when its queue is full, when its wait is over before it is sent
 * ([ObservedEvent.SignalDropped.Reason.EXPIRED]), when its request fails otherwise, or after its last attempt, or
 * outlives its waits, or when the origin answers other than 2xx: a lost signal costs its waiter a timeout, never a
 * fact. Every drop is counted ([dropped], and [observer]'s [ObservedEvent.SignalDropped] by reason) and logged, at
 * WARN for the sender's first drop and every [WARN_EVERY]th after, counted over every origin, at DEBUG otherwise: never
 * silent, never a log line per signal of a burst.
 *
 * An origin's queue goes away after [HttpSignalSenderOptions.idleTimeout] without signals, so the origins of nodes long
 * gone do not accumulate. [close] stops sending; what is queued or not yet sent then is dropped.
 *
 * Any failure to resolve an origin or to send to it drops signals as above, an [Error] included. A fatal one
 * ([Fatals.fatalIn]) is thrown on instead, to the handler of the context the sender runs in: the batch that met it, and
 * the queue of an origin whose loop it ended, are dropped, and the origin's next signal opens a new queue.
 *
 * Every signal names this node's [service] in `Wow-Service`, whether its origin is a node of this
 * service or of another one, the origin of a wait that crossed into this one: the signal entry takes a signal from a
 * service that names itself, the internal port being reachable by the platform's own pods alone.
 */
@InternalWowApi
class HttpSignalSender(
    private val client: HttpClient = InternalHttp.client(),
    private val service: String? = null,
    /** Counts the dropped signals by reason. */
    private val observer: Observer = Observer.NONE,
    /** The time the waits' deadlines are read against, in epoch milliseconds. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Its queues, batches and retries. */
    private val options: HttpSignalSenderOptions = HttpSignalSenderOptions(),
    /** Where the outbox loops run; tests pass a deterministic interceptor. */
    context: CoroutineContext = Dispatchers.Default,
    /** Resolves each wait's [Origin] (`service`, `node`) to its internal `host:port` address. */
    private val origins: OriginResolver = OriginResolver.NONE,
) : SignalSender, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + context)
    private val outboxes = ConcurrentHashMap<Origin, Outbox>()
    private val drops = AtomicLong()

    @Volatile
    private var closed = false

    /** The signals dropped so far. */
    val dropped: Long get() = drops.get()

    override suspend fun send(origin: Origin, signal: WaitSignal, deadline: Long) =
        enqueue(origin, Pending(signal, deadline))

    override suspend fun sendAll(origin: Origin, signals: List<WaitSignal>, deadline: Long) {
        when (signals.size) {
            0 -> Unit
            1 -> send(origin, signals.single(), deadline)
            else -> enqueue(origin, Pending(signals[0], deadline, signals.drop(1).map { Pending(it, deadline) }))
        }
    }

    /** Puts [pending], with the rest of its group, in [origin]'s queue as one entry, which one request carries. */
    private fun enqueue(origin: Origin, pending: Pending) {
        while (!closed) {
            val outbox = outboxes.computeIfAbsent(origin) { Outbox(it) }
            val offered = outbox.queue.trySend(pending)
            when {
                offered.isSuccess -> return
                // The queue went idle and away meanwhile: take the origin's next one.
                offered.isClosed -> continue
                else -> return pending.forEach { drop(origin, it.signal, Reason.QUEUE_FULL) }
            }
        }
        pending.forEach { drop(origin, it.signal, Reason.CLOSED) }
    }

    override fun close() {
        closed = true
        scope.cancel()
        outboxes.values.forEach { it.queue.cancel() }
        outboxes.clear()
    }

    /**
     * Drops [live] for [origin] when it could not be resolved or resolved to no valid host and port: counted and
     * observed as [Reason.FAILED] under [Origin.node], and logged once per batch with [Origin.logged], never repeating
     * an invalid address.
     */
    private fun dropUnresolved(origin: Origin, live: List<Pending>, why: String) {
        live.forEach { observer.observed(ObservedEvent.SignalDropped(origin.node, Reason.FAILED)) }
        val dropped = live.size.toLong()
        val count = drops.addAndGet(dropped)
        val before = count - dropped
        val message = {
            "Dropped the signals of the ${origin.logged(live.first().signal.waitId)}: $why, so nothing is sent; " +
                "$count dropped so far."
        }
        if (before == 0L || count / WARN_EVERY > before / WARN_EVERY) logger.warn(message) else logger.debug(message)
    }

    private fun drop(origin: Origin, signal: WaitSignal, reason: Reason, detail: String = reason.value) {
        observer.observed(ObservedEvent.SignalDropped(origin.node, reason))
        val count = drops.incrementAndGet()
        val message = {
            "Dropped the signal of the ${origin.logged(signal.waitId)} ($detail); $count dropped so far."
        }
        if (count == 1L || count % WARN_EVERY == 0L) logger.warn(message) else logger.debug(message)
    }

    private fun dropClosed(origin: Origin, batch: List<Pending>) {
        batch.forEach { drop(origin, it.signal, Reason.CLOSED) }
    }

    /**
     * A queued signal and the deadline of its wait; the first of a [sendAll]'s signals holds the others, its [group],
     * which go in its request after it. A [send]'s holds none: it costs what a signal cost before groups.
     */
    private class Pending(val signal: WaitSignal, val deadline: Long, val group: List<Pending>? = null) {
        /** This signal, then its group's. */
        inline fun forEach(action: (Pending) -> Unit) {
            action(this)
            group?.forEach(action)
        }
    }

    /** Immutable pair of resolved peer address and its validated signal endpoint URI, published atomically. */
    private class CachedEndpoint(val address: String, val uri: URI)

    /** The queue of one origin and the coroutine that sends from it. */
    private inner class Outbox(val origin: Origin) {
        val queue = Channel<Pending>(options.queueCapacity) { pending ->
            pending.forEach { drop(origin, it.signal, Reason.CLOSED) }
        }
        private val permits = Semaphore(options.concurrency)

        @Volatile
        private var cachedEndpoint: CachedEndpoint? = null

        init {
            scope.launch { sending() }
        }

        /** Returns the validated signal endpoint URI for [address], caching the latest endpoint atomically. */
        fun uriFor(address: String): URI? {
            val cached = cachedEndpoint
            if (cached != null && cached.address == address) {
                return cached.uri
            }
            if (!NodeAddress.isAddress(address)) {
                return null
            }
            val created = InternalHttp.uri(address, InternalHttp.SIGNALS_PATH)
            cachedEndpoint = CachedEndpoint(address, created)
            return created
        }

        /**
         * [run]s the outbox. One that ends otherwise than idle, as on a fatal error, leaves the origins and drops what
         * it holds, so that no signal waits in a queue nothing sends from.
         */
        private suspend fun sending() {
            var idled = false
            try {
                run()
                idled = true
            } finally {
                if (!idled) {
                    outboxes.remove(origin, this)
                    queue.cancel()
                }
            }
        }

        private suspend fun run() {
            while (true) {
                val received = queue.tryReceive().getOrNull() ?: receiveOrIdle() ?: break
                dispatch(batch(received))
            }
            // Idle: leave first, so new signals open a new queue, then send what came in meanwhile.
            outboxes.remove(origin, this)
            queue.close()
            for (pending in queue) {
                dispatch(batch(pending))
            }
        }

        private suspend fun receiveOrIdle(): Pending? {
            var pending: Pending? = null
            try {
                withTimeoutOrNull(options.idleTimeout) {
                    pending = queue.receive()
                }
            } catch (cancelled: CancellationException) {
                pending?.forEach { drop(origin, it.signal, Reason.CLOSED) }
                throw cancelled
            }
            return pending
        }

        /**
         * [first] and what the queue holds behind it, until [maxBatch] signals: an entry is never split, so the last
         * one may take a batch past it by the few signals of a [sendAll].
         */
        private fun batch(first: Pending): List<Pending> {
            if (first.group == null) {
                val second = if (options.maxBatch > 1) queue.tryReceive().getOrNull() else null
                if (second == null) {
                    return listOf(first)
                }
                val batch = ArrayList<Pending>(minOf(options.maxBatch, INITIAL_BATCH_CAPACITY))
                batch += first
                second.forEach { batch += it }
                while (batch.size < options.maxBatch) {
                    (queue.tryReceive().getOrNull() ?: break).forEach { batch += it }
                }
                return batch
            }
            val batch = ArrayList<Pending>(minOf(options.maxBatch, INITIAL_BATCH_CAPACITY))
            first.forEach { batch += it }
            while (batch.size < options.maxBatch) {
                (queue.tryReceive().getOrNull() ?: break).forEach { batch += it }
            }
            return batch
        }

        @Suppress("ThrowsCount") // Each rethrow settles what it holds first.
        private suspend fun dispatch(batch: List<Pending>) {
            try {
                permits.acquire()
            } catch (cancelled: CancellationException) {
                dropClosed(origin, batch)
                throw cancelled
            }
            val settled = AtomicBoolean(false)
            val delivery = try {
                scope.launch {
                    if (!settled.compareAndSet(false, true)) return@launch
                    try {
                        deliver(this@Outbox, batch)
                    } finally {
                        permits.release()
                    }
                }
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                if (settled.compareAndSet(false, true)) {
                    permits.release()
                    dropClosed(origin, batch)
                }
                throw failure
            }
            delivery.invokeOnCompletion {
                if (settled.compareAndSet(false, true)) {
                    permits.release()
                    dropClosed(origin, batch)
                }
            }
        }
    }

    /**
     * Resolves [outbox]'s origin and sends [pending] in one request, given until the latest of their waits' deadlines;
     * a signal whose wait is over is dropped unsent. A batch the origin refuses as malformed is sent again one signal a
     * request, once, and one it refuses as too large as its two halves. A request that fails for a while only is sent
     * again, as [attempt] + 1, after its backoff ([retry]), invalidating the resolved address on connection failure.
     */
    private suspend fun deliver(outbox: Outbox, pending: List<Pending>, attempt: Int = 1) {
        val now = clock()
        val live = filterLive(outbox, pending, now) ?: return
        var latest = live[0].deadline
        for (i in 1 until live.size) {
            latest = maxOf(latest, live[i].deadline)
        }
        val address = try {
            currentCoroutineContext().ensureActive()
            resolveOrigin(outbox.origin)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            dropClosed(outbox.origin, live)
            throw failure
        }
        if (address == null) {
            dropUnresolved(outbox.origin, live, "its origin could not be resolved")
            return
        }
        val uri = outbox.uriFor(address)
        if (uri == null) {
            dropUnresolved(outbox.origin, live, "its resolved address is not a host and a port")
            return
        }
        when (val sent = post(outbox.origin, uri, address, live, latest - now)) {
            is Sent.Answered -> answered(outbox, address, live, sent.status, attempt, latest)
            is Sent.Failed -> if (sent.failure.isTransient()) {
                if (!sent.failure.isStreamLimit()) {
                    origins.unreachable(outbox.origin, address)
                }
                retry(outbox, live, attempt, latest, Reason.FAILED, detailOf(sent.failure))
            } else {
                live.forEach { drop(outbox.origin, it.signal, Reason.FAILED, detailOf(sent.failure)) }
            }
        }
    }

    /** Drops expired entries from [pending] and returns the remaining live entries, or null if none remain. */
    private fun filterLive(outbox: Outbox, pending: List<Pending>, now: Long): List<Pending>? {
        if (pending.size == 1) {
            val single = pending[0]
            if (single.deadline <= now) {
                drop(outbox.origin, single.signal, Reason.EXPIRED, "its wait was over before it was sent")
                return null
            }
            return pending
        }
        val active = ArrayList<Pending>(pending.size)
        for (entry in pending) {
            if (entry.deadline > now) {
                active += entry
            } else {
                drop(outbox.origin, entry.signal, Reason.EXPIRED, "its wait was over before it was sent")
            }
        }
        return active.ifEmpty { null }
    }

    private fun encodeLive(live: List<Pending>): ByteArray {
        if (live.size == 1) {
            return ClusterCodec.encode(live[0].signal)
        }
        val signals = ArrayList<WaitSignal>(live.size)
        for (entry in live) {
            signals += entry.signal
        }
        return ClusterCodec.encodeSignals(signals)
    }

    @Suppress("TooGenericExceptionCaught") // Resolver failures drop the signal cleanly; a fatal error is thrown on.
    private suspend fun resolveOrigin(origin: Origin): String? = try {
        origins.resolve(origin)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        logger.debug(failure) { "Resolving ${origin.node} of ${origin.service} failed." }
        null
    }

    /** Acts on [status], the origin's answer to [live]: done, sent one by one or by halves, sent again, or dropped. */
    private suspend fun answered(
        outbox: Outbox,
        address: String,
        live: List<Pending>,
        status: Int,
        attempt: Int,
        latest: Long,
    ) {
        when {
            status in SUCCESS -> Unit
            status == BAD_REQUEST && live.size > 1 -> {
                logger.warn {
                    "$address refused a batch of ${live.size} signals as malformed (HTTP $status): sending " +
                        "each alone, so that one it cannot read costs only itself."
                }
                for (index in live.indices) {
                    try {
                        deliver(outbox, listOf(live[index]))
                    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                        if (index + 1 < live.size) {
                            dropClosed(outbox.origin, live.subList(index + 1, live.size))
                        }
                        throw failure
                    }
                }
            }

            status == CONTENT_TOO_LARGE && live.size > 1 -> {
                logger.debug { "$address refused a batch of ${live.size} signals as too large: halving it." }
                val half = live.size / 2
                try {
                    deliver(outbox, live.subList(0, half))
                } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                    dropClosed(outbox.origin, live.subList(half, live.size))
                    throw failure
                }
                deliver(outbox, live.subList(half, live.size))
            }

            status in BUSY -> retry(outbox, live, attempt, latest, Reason.REFUSED, "it answered HTTP $status")
            else -> live.forEach { drop(outbox.origin, it.signal, Reason.REFUSED, "it answered HTTP $status") }
        }
    }

    /**
     * Sends [live] again after the backoff of [attempt], when an attempt is left and the backoff ends before
     * [latest], the latest of their waits' deadlines; drops them for [reason] otherwise.
     */
    private suspend fun retry(
        outbox: Outbox,
        live: List<Pending>,
        attempt: Int,
        latest: Long,
        reason: Reason,
        detail: String,
    ) {
        val backoff = backoffOf(attempt)
        if (attempt < options.maxAttempts && clock() + backoff.inWholeMilliseconds < latest) {
            try {
                delay(backoff)
            } catch (cancelled: CancellationException) {
                dropClosed(outbox.origin, live)
                throw cancelled
            }
            deliver(outbox, live, attempt + 1)
        } else {
            live.forEach { drop(outbox.origin, it.signal, reason, "$detail, after $attempt attempts") }
        }
    }

    /** The wait after [attempt] failed: [retryBackoff], doubled each attempt, at most [MAX_RETRY_BACKOFF]. */
    private fun backoffOf(attempt: Int): Duration =
        minOf(
            options.retryBackoff * (1 shl minOf(attempt - 1, MAX_DOUBLINGS)),
            maxOf(MAX_RETRY_BACKOFF, options.retryBackoff),
        )

    /** What a request came to: the origin's answer, or the failure that left it without one. */
    private sealed interface Sent {
        class Answered(val status: Int) : Sent

        class Failed(val failure: Throwable) : Sent
    }

    /**
     * What a drop says of [failure]: a transport's own [IOException] as it is, anything else by its class alone, as
     * its message may quote what the signals hold.
     */
    private fun detailOf(failure: Throwable): String =
        if (failure is IOException) failure.toString() else failure.javaClass.name

    /** The answer from [address] ([uri]) to [live], given [timeoutMillis], or the failure of the request. */
    @Suppress("TooGenericExceptionCaught") // Whatever fails a request is retried or drops its signals.
    private suspend fun post(
        origin: Origin,
        uri: URI,
        address: String,
        live: List<Pending>,
        timeoutMillis: Long,
    ): Sent = try {
        val body = encodeLive(live)
        val timeout = timeoutMillis.milliseconds
        val builder = HttpRequest.newBuilder(uri)
            .timeout(JavaDuration.ofMillis(timeoutMillis))
            .header("Content-Type", InternalHttp.JSON)
        service?.let { builder.header(WowHeaders.SERVICE, it) }
        val request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        val response = BoundedHttpExchange.sendDiscarding(
            client = client,
            request = request,
            timeout = timeout,
            maxBytes = MAX_RESPONSE_BYTES,
        ) { "Signal delivery to $address timed out after $timeout." }
        Sent.Answered(response.statusCode())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let {
            dropClosed(origin, live)
            throw it
        }
        Sent.Failed(failure)
    }

    @InternalWowApi
    companion object {
        /** The longest wait between two attempts of a request. */
        val MAX_RETRY_BACKOFF: Duration = 800.milliseconds
        private const val MAX_DOUBLINGS = 16
        private const val INITIAL_BATCH_CAPACITY = 8

        /** The answers of an origin that takes no signal for a while: unavailable, too many requests. */
        private val BUSY = setOf(503, 429)

        /** A drop is logged at WARN the first time and every this many times after. */
        const val WARN_EVERY: Long = 100

        private const val BAD_REQUEST = 400
        private const val CONTENT_TOO_LARGE = 413
        private const val MAX_RESPONSE_BYTES = 64 * 1024
        private val SUCCESS = 200..299
        private val logger = KotlinLogging.logger {}
    }
}

/**
 * Whether this failure of a request is one that passes: the origin's address does not resolve yet, it refuses the
 * connection, or the connection times out, as while a node starts or is replaced; or the origin's connection has all
 * its streams taken ([isStreamLimit]), the request not sent. A request that timed out after it was sent outlived its
 * waits, and is not sent again.
 */
internal fun Throwable.isTransient(): Boolean = generateSequence(this) { it.cause }.take(MAX_CAUSES).any {
    it is ConnectException || it is HttpConnectTimeoutException || it is UnresolvedAddressException ||
        it is UnknownHostException || it.isStreamLimit()
}

private const val MAX_CAUSES = 8
