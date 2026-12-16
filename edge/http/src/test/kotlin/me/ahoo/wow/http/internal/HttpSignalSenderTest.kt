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

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.wait.OriginResolver
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.awaitBody
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.math.BigDecimal
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** [HttpSignalSender] against the signal route on bare Reactor Netty (design 04 §6.3, decisions D65, D109). */
class HttpSignalSenderTest {
    private val received = CopyOnWriteArrayList<WaitSignal>()
    private val refusing = ClusterChannelHandler { ForwardReply.refused(Refusal.NOT_OWNER) }
    private val server = InternalServer(internalRoutes(refusing, { received += it }))
    private val senders = CopyOnWriteArrayList<HttpSignalSender>()

    private fun sender(
        address: String = server.address,
        queueCapacity: Int = HttpSignalSenderOptions.DEFAULT_QUEUE_CAPACITY,
        concurrency: Int = HttpSignalSenderOptions.DEFAULT_CONCURRENCY,
        idle: Duration = HttpSignalSenderOptions.DEFAULT_IDLE_TIMEOUT,
        maxBatch: Int = HttpSignalSenderOptions.DEFAULT_MAX_BATCH,
        client: java.net.http.HttpClient = InternalHttp.client(),
    ) = HttpSignalSender(
        client = client,
        options = HttpSignalSenderOptions(
            queueCapacity = queueCapacity,
            concurrency = concurrency,
            idleTimeout = idle,
            maxBatch = maxBatch,
        ),
        origins = OriginResolver { address },
    )
        .also { senders += it }

    @AfterEach
    fun close() {
        senders.forEach { it.close() }
        server.close()
    }

    private fun origin() = Origin("bank-service", "node-1")

    private fun signal(n: Int) = WaitSignal(waitId = "w-$n", result = committed("c-$n"))

    @Test
    fun `a signal reaches an origin on the IPv6 loopback at its bracketed address`(): Unit = runBlocking {
        assumeIpv6Loopback()
        InternalServer(internalRoutes(refusing, { received += it }), host = "::1").use { origin ->
            origin.address.assert().startsWith("[::1]:")
            sender(origin.address).send(origin(), signal(1), deadline())
            eventually { received.isNotEmpty() }
            received.assert().containsExactly(signal(1))
        }
    }

    @Test
    fun `signals reach the origin's signal entry over HTTP2`(): Unit = runBlocking {
        val sender = sender()
        val signals = (1..20).map(::signal)
        signals.forEach { sender.send(origin(), it, deadline()) }
        eventually { received.size == signals.size }
        received.assert().containsExactlyInAnyOrderElementsOf(signals)
        sender.dropped.assert().isEqualTo(0)
        server.versions.assert().containsOnly("HTTP/2.0")
    }

    @Test
    fun `a signal round-trips exactly over HTTP, its numbers as they were (D122)`(): Unit = runBlocking {
        val sender = sender()
        val signal = WaitSignal(
            waitId = "w-exact",
            result = committed("c-exact").copyWith(
                hop = Hop.handled("order.saga", "order"),
                status = CommandResult.Status.FAILED,
                duplicate = true,
                error = ErrorInfo("bank.account.frozen", "Frozen.", listOf(Violation("amount", "min", "Too low."))),
                results = mapOf(
                    "price" to BigDecimal("2.50"),
                    "precise" to BigDecimal("12345678901234567890.123456789"),
                    "count" to Long.MAX_VALUE,
                    "huge" to BigInteger("123456789012345678901234567890"),
                    "lines" to listOf(mapOf("sku" to "apple", "quantity" to 2)),
                ),
                derived = listOf("c-2", "c-3"),
            ),
        )
        sender.send(origin(), signal, deadline())
        eventually { received.size == 1 }
        received.single().assert().isEqualTo(signal)
        (received.single().result.results["price"] as BigDecimal).scale().assert().isEqualTo(2)
        ClusterCodec.decodeSignal(ClusterCodec.encode(signal)).assert().isEqualTo(signal)
    }

    @Test
    fun `a full queue drops the signal without waiting`(): Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        val arrived = AtomicInteger()
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) { request ->
                    arrived.addAndGet(ClusterCodec.decodeSignals(request.awaitBody<ByteArray>()).size)
                    release.await()
                    ServerResponse.noContent().buildAndAwait()
                }
            },
        ).use { stuck ->
            // One signal a request: a batch drains the queue while the sends refill it, so how many signals a batch
            // takes from a queue of one depends on how the two interleave (review A5-12); the batches have their test.
            val sender = sender(stuck.address, queueCapacity = 1, concurrency = 1, maxBatch = 1)
            val elapsed = measureTimeMillis {
                (1..10).forEach { sender.send(origin(), signal(it), deadline()) }
            }
            elapsed.assert().isLessThan(1_000)
            // At most one is in flight, one taken off the queue for the next request and one queued; the rest are
            // dropped at once.
            sender.dropped.assert().isGreaterThanOrEqualTo(7)
            release.complete(Unit)
            eventually { arrived.get() + sender.dropped == 10L }
            arrived.get().assert().isLessThanOrEqualTo(3)
        }
    }

    @Test
    fun `a burst to one origin goes in batches, each a request`(): Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val signals = CopyOnWriteArrayList<WaitSignal>()
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) { request ->
                    requests.incrementAndGet()
                    signals += ClusterCodec.decodeSignals(request.awaitBody<ByteArray>())
                    release.await()
                    ServerResponse.noContent().buildAndAwait()
                }
            },
        ).use { origin ->
            val sender = sender(origin.address, concurrency = 1)
            sender.send(origin(), signal(0), deadline())
            eventually { requests.get() == 1 }
            (1..30).forEach { sender.send(origin(), signal(it), deadline()) }
            release.complete(Unit)
            eventually { signals.size == 31 }
            requests.get().assert().isLessThan(5)
            sender.dropped.assert().isEqualTo(0)
        }
    }

    @Test
    fun `a batch refused as malformed should cost only the signal the origin cannot read, and batches go on`(): Unit =
        runBlocking {
            // Each burst is held at the origin until it is all queued, so that it goes in batches.
            val gate = AtomicReference(CompletableDeferred<Unit>())
            val received = CopyOnWriteArrayList<WaitSignal>()
            val batches = AtomicInteger()
            InternalServer(
                coRouter {
                    POST(InternalHttp.SIGNALS_PATH) { request ->
                        gate.get().await()
                        val signals = ClusterCodec.decodeSignals(request.awaitBody<ByteArray>())
                        // One signal the origin cannot read fails the whole request it is in.
                        if (signals.any { it.waitId == "w-3" }) {
                            return@POST ServerResponse.badRequest().buildAndAwait()
                        }
                        if (signals.size > 1) {
                            batches.incrementAndGet()
                        }
                        received += signals
                        ServerResponse.noContent().buildAndAwait()
                    }
                },
            ).use { origin ->
                val sender = sender(origin.address, concurrency = 1)
                (1..6).forEach { sender.send(origin(), signal(it), deadline()) }
                gate.get().complete(Unit)
                eventually { received.size == 5 && sender.dropped == 1L }
                received.map { it.waitId }.assert().containsExactlyInAnyOrder("w-1", "w-2", "w-4", "w-5", "w-6")
                // The origin is not marked: the next burst goes in batches again.
                val before = batches.get()
                gate.set(CompletableDeferred())
                (7..12).forEach { sender.send(origin(), signal(it), deadline()) }
                gate.get().complete(Unit)
                eventually { received.size == 11 }
                batches.get().assert().isGreaterThan(before)
            }
        }

    @Test
    fun `a batch refused as too large should be sent again by halves, and only a signal too large alone dropped`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val arrived = AtomicInteger()
            val received = CopyOnWriteArrayList<WaitSignal>()
            val sizes = CopyOnWriteArrayList<Int>()
            InternalServer(
                coRouter {
                    POST(InternalHttp.SIGNALS_PATH) { request ->
                        arrived.incrementAndGet()
                        gate.await()
                        val signals = ClusterCodec.decodeSignals(request.awaitBody<ByteArray>())
                        sizes += signals.size
                        // The origin's port takes two signals a request, and w-5 is too large even alone.
                        if (signals.size > 2 || signals.any { it.waitId == "w-5" }) {
                            return@POST ServerResponse.status(CONTENT_TOO_LARGE).buildAndAwait()
                        }
                        received += signals
                        ServerResponse.noContent().buildAndAwait()
                    }
                },
            ).use { origin ->
                val sender = sender(origin.address, concurrency = 1)
                // w-0 holds the one request at the gate while the burst queues behind it, so that the burst goes in
                // batches, one of them at least three signals.
                sender.send(origin(), signal(0), deadline())
                eventually { arrived.get() == 1 }
                (1..6).forEach { sender.send(origin(), signal(it), deadline()) }
                gate.complete(Unit)
                eventually { received.size == 6 && sender.dropped == 1L }
                received.map { it.waitId }.assert()
                    .containsExactlyInAnyOrder("w-0", "w-1", "w-2", "w-3", "w-4", "w-6")
                sizes.max().assert().isGreaterThan(2)
            }
        }

    @Test
    fun `every dropped signal is observed by its reason`(): Unit = runBlocking {
        val reasons = CopyOnWriteArrayList<ObservedEvent.SignalDropped.Reason>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                when (event) {
                    is ObservedEvent.SignalDropped -> reasons += event.reason
                    else -> Unit
                }
            }
        }
        withRefusingPort { gone ->
            val sender = HttpSignalSender(
                client = InternalHttp.client(connectTimeout = 200.milliseconds),
                observer = observer,
                origins = OriginResolver { "127.0.0.1:$gone" },
            ).also { senders += it }
            sender.send(origin(), signal(1), deadline())
            eventually { reasons.size == 1 }
            sender.close()
            sender.send(origin(), signal(2), deadline())
        }
        reasons.assert().containsExactly(
            ObservedEvent.SignalDropped.Reason.FAILED,
            ObservedEvent.SignalDropped.Reason.CLOSED
        )
    }

    @Test
    fun `a signal the origin cannot take is dropped`(): Unit = runBlocking {
        InternalServer(coRouter { POST(InternalHttp.SIGNALS_PATH) { ServerResponse.status(503).buildAndAwait() } })
            .use { failing ->
                val sender = sender(failing.address)
                sender.send(origin(), signal(1), deadline())
                eventually { sender.dropped == 1L }
            }
        withRefusingPort { gone ->
            val sender = sender("127.0.0.1:$gone", client = InternalHttp.client(connectTimeout = 200.milliseconds))
            sender.send(origin(), signal(2), deadline())
            eventually { sender.dropped == 1L }
        }
    }

    @Test
    fun `a signal waits on a lagging origin as long as its wait does`(): Unit = runBlocking {
        // The origin answers after 1.5 s, as one whose event loops lag under load did: the
        // wait has 5 s left, so its signal is still worth delivering.
        val taken = CopyOnWriteArrayList<WaitSignal>()
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) { request ->
                    val batch = ClusterCodec.decodeSignals(request.awaitBody<ByteArray>())
                    delay(1_500)
                    taken += batch
                    ServerResponse.noContent().buildAndAwait()
                }
            },
        ).use { lagging ->
            val sender = sender(lagging.address)
            sender.send(origin(), signal(1), deadline())
            eventually(5.seconds) { taken.size == 1 }
            delay(200)
            sender.dropped.assert().isEqualTo(0)
        }
    }

    @Test
    fun `a signal whose wait is over is dropped unsent`(): Unit = runBlocking {
        val reasons = CopyOnWriteArrayList<ObservedEvent.SignalDropped.Reason>()
        val sender = HttpSignalSender(
            observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    when (event) {
                        is ObservedEvent.SignalDropped -> reasons += event.reason
                        else -> Unit
                    }
                }
            },
            origins = OriginResolver { server.address },
        ).also { senders += it }
        sender.send(origin(), signal(1), System.currentTimeMillis() - 1)
        eventually { reasons.size == 1 }
        reasons.assert().containsExactly(ObservedEvent.SignalDropped.Reason.EXPIRED)
        received.assert().isEmpty()
    }

    @Test
    fun `a request is given until its wait's deadline and no longer`(): Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) {
                    release.await()
                    ServerResponse.noContent().buildAndAwait()
                }
            },
        ).use { stuck ->
            val sender = sender(stuck.address)
            val elapsed = measureTimeMillis {
                sender.send(origin(), signal(1), deadline(300.milliseconds))
                eventually(5.seconds) { sender.dropped == 1L }
            }
            elapsed.assert().isLessThan(3_000)
            release.complete(Unit)
        }
    }

    @Test
    fun `an idle origin's queue goes away and a new one takes its next signals`(): Unit = runBlocking {
        val sender = sender(idle = 50.milliseconds)
        sender.send(origin(), signal(1), deadline())
        eventually { received.size == 1 }
        delay(200)
        sender.send(origin(), signal(2), deadline())
        eventually { received.size == 2 }
        sender.dropped.assert().isEqualTo(0)
    }

    @Test
    fun `an origin that answers 503 is sent the signal again, which it then takes twice`(): Unit = runBlocking {
        // Decision D320: the origin took the signal, then answered 503; the retry lands it again, and the origin's
        // wait deduplicates it (WaitRedeliveryTest), so the wait ends once.
        val landed = CopyOnWriteArrayList<WaitSignal>()
        val requests = AtomicInteger()
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) { request ->
                    landed += ClusterCodec.decodeSignals(request.awaitBody<ByteArray>())!!
                    ServerResponse.status(if (requests.incrementAndGet() == 1) 503 else 204).buildAndAwait()
                }
            },
        ).use { origin ->
            val sender = HttpSignalSender(
                options = HttpSignalSenderOptions(retryBackoff = 10.milliseconds),
                origins = OriginResolver { origin.address },
            ).also { senders += it }
            sender.send(origin(), signal(1), deadline())
            eventually { landed.size == 2 }
            landed.assert().containsExactly(signal(1), signal(1))
            delay(100)
            requests.get().assert().isEqualTo(2)
            sender.dropped.assert().isZero()
        }
    }

    @Test
    fun `a refused connection is tried again until the origin is up`(): Unit = runBlocking {
        // A node being replaced: its port refuses connections, then the new one takes the signal.
        val port = withRefusingPort { it }
        val sender = HttpSignalSender(
            options = HttpSignalSenderOptions(retryBackoff = 100.milliseconds, maxAttempts = 10),
            origins = OriginResolver { "127.0.0.1:$port" },
        )
            .also { senders += it }
        sender.send(origin(), signal(1), deadline())
        delay(150)
        InternalServer(internalRoutes(refusing, { received += it }), port = port).use {
            eventually { received.size == 1 }
        }
        received.single().assert().isEqualTo(signal(1))
        sender.dropped.assert().isZero()
    }

    @Test
    fun `a request is sent at most its attempts, and a definite answer once`(): Unit = runBlocking {
        val reasons = CopyOnWriteArrayList<ObservedEvent.SignalDropped.Reason>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                when (event) {
                    is ObservedEvent.SignalDropped -> reasons += event.reason
                    else -> Unit
                }
            }
        }
        val requests = AtomicInteger()
        var status = 503
        InternalServer(
            coRouter {
                POST(InternalHttp.SIGNALS_PATH) {
                    requests.incrementAndGet()
                    ServerResponse.status(status).buildAndAwait()
                }
            },
        ).use { origin ->
            val sender = HttpSignalSender(
                observer = observer,
                options = HttpSignalSenderOptions(retryBackoff = 10.milliseconds, maxAttempts = 3),
                origins = OriginResolver { origin.address },
            )
                .also { senders += it }
            sender.send(origin(), signal(1), deadline())
            eventually { sender.dropped == 1L }
            requests.get().assert().isEqualTo(3)
            status = 404
            sender.send(origin(), signal(2), deadline())
            eventually { sender.dropped == 2L }
            requests.get().assert().isEqualTo(4)
            // A lone signal refused as malformed has nothing to split: it is dropped, not sent again.
            status = 400
            sender.send(origin(), signal(3), deadline())
            eventually { sender.dropped == 3L }
            requests.get().assert().isEqualTo(5)
        }
        reasons.assert().containsExactly(
            ObservedEvent.SignalDropped.Reason.REFUSED,
            ObservedEvent.SignalDropped.Reason.REFUSED,
            ObservedEvent.SignalDropped.Reason.REFUSED
        )
    }

    @Test
    fun `a failing request is never sent again past its wait's deadline`(): Unit = runBlocking {
        withRefusingPort { gone ->
            val sender = HttpSignalSender(
                options = HttpSignalSenderOptions(retryBackoff = 100.milliseconds, maxAttempts = 100),
                origins = OriginResolver { "127.0.0.1:$gone" },
            )
                .also { senders += it }
            val elapsed = measureTimeMillis {
                sender.send(origin(), signal(1), deadline(500.milliseconds))
                eventually { sender.dropped == 1L }
            }
            elapsed.assert().isLessThan(1_500)
        }
    }

    @Test
    fun `a failure that passes is told from one that does not`() {
        java.io.IOException(java.nio.channels.UnresolvedAddressException()).isTransient().assert().isTrue()
        java.net.ConnectException("refused").isTransient().assert().isTrue()
        java.net.UnknownHostException("node-2").isTransient().assert().isTrue()
        java.net.http.HttpConnectTimeoutException("connect").isTransient().assert().isTrue()
        // The JDK client's refusal past the connection's streams: the request was not sent.
        java.io.IOException("too many concurrent streams").isTransient().assert().isTrue()
        java.net.http.HttpTimeoutException("request").isTransient().assert().isFalse()
        java.io.EOFException("EOF reached while reading").isTransient().assert().isFalse()
        IllegalStateException("bug").isTransient().assert().isFalse()
    }

    @Test
    fun `a closed sender drops what it is given`(): Unit = runBlocking {
        val sender = sender()
        sender.close()
        sender.send(origin(), signal(1), deadline())
        sender.dropped.assert().isEqualTo(1)
        received.assert().isEmpty()
    }

    @Test
    fun `cached origin URI updates cleanly when the resolved address changes`(): Unit = runBlocking {
        val secondReceived = CopyOnWriteArrayList<WaitSignal>()
        InternalServer(internalRoutes(refusing, { secondReceived += it })).use { second ->
            val current = AtomicReference(server.address)
            val sender = HttpSignalSender(
                origins = OriginResolver { current.get() },
            ).also { senders += it }

            sender.send(origin(), signal(1), deadline())
            eventually { received.size == 1 }
            received.single().waitId.assert().isEqualTo("w-1")

            current.set(second.address)
            sender.send(origin(), signal(2), deadline())
            eventually { secondReceived.size == 1 }
            secondReceived.single().waitId.assert().isEqualTo("w-2")
            sender.dropped.assert().isZero()
        }
    }

    @Test
    fun `a stalled response body past the wait deadline times out, drops the signal, releases the permit, and does not hang close`(): Unit =
        runBlocking {
            val client = InternalHttp.client()
            try {
                StallingSignalOrigin().use { stalling ->
                    val target = AtomicReference(stalling.address)
                    val sender = HttpSignalSender(
                        client = client,
                        options = HttpSignalSenderOptions(concurrency = 1, maxAttempts = 1),
                        origins = OriginResolver { target.get() },
                    ).also { senders += it }

                    sender.send(origin(), signal(1), deadline(200.milliseconds))
                    stalling.stalled.await(5, TimeUnit.SECONDS).assert().isTrue()
                    val dropped = withTimeoutOrNull(3.seconds) {
                        while (sender.dropped == 0L) {
                            delay(25)
                        }
                        sender.dropped
                    }
                    dropped.assert().isEqualTo(1L)

                    // The single concurrency permit was released, so the next signal to a healthy target succeeds.
                    target.set(server.address)
                    sender.send(origin(), signal(2), deadline())
                    eventually(3.seconds) { received.size == 1 }
                    received.single().waitId.assert().isEqualTo("w-2")

                    sender.close()
                    assertClientClosesPromptly(client)
                }
            } finally {
                client.shutdownNow()
                client.close()
            }
        }

    @Test
    fun `closing HttpSignalSender while a response body stalls cancels the exchange so shared client close returns`(): Unit =
        runBlocking {
            val client = InternalHttp.client()
            try {
                StallingSignalOrigin().use { stalling ->
                    val sender = HttpSignalSender(
                        client = client,
                        options = HttpSignalSenderOptions(concurrency = 1, maxAttempts = 1),
                        origins = OriginResolver { stalling.address },
                    ).also { senders += it }

                    sender.send(origin(), signal(1), deadline(30.seconds))
                    stalling.stalled.await(5, TimeUnit.SECONDS).assert().isTrue()
                    sender.close()
                    assertClientClosesPromptly(client)
                }
            } finally {
                client.shutdownNow()
                client.close()
            }
        }

    @Test
    fun `an oversized 503 response body is bounded and still retries to completion`(): Unit = runBlocking {
        val hugeError = "e".repeat(128 * 1024).toByteArray()
        val attempts = AtomicInteger(0)
        val originServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(InternalHttp.SIGNALS_PATH) { exchange ->
                exchange.requestBody.readBytes()
                if (attempts.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, hugeError.size.toLong())
                    runCatching { exchange.responseBody.use { it.write(hugeError) } }
                } else {
                    exchange.sendResponseHeaders(204, -1)
                    exchange.close()
                }
            }
            start()
        }
        val client = InternalHttp.client()
        try {
            val sender = HttpSignalSender(
                client = client,
                options = HttpSignalSenderOptions(retryBackoff = 20.milliseconds, maxAttempts = 3),
                origins = OriginResolver { "127.0.0.1:${originServer.address.port}" },
            ).also { senders += it }
            sender.send(origin(), signal(1), deadline())
            eventually(3.seconds) { attempts.get() == 2 }
            delay(100)
            sender.dropped.assert().isZero()
            sender.close()
            assertClientClosesPromptly(client)
        } finally {
            originServer.stop(0)
            client.shutdownNow()
            client.close()
        }
    }

    private fun assertClientClosesPromptly(client: java.net.http.HttpClient) {
        val closed = AtomicBoolean(false)
        val closer = thread(isDaemon = true, name = "signal-sender-client-close") {
            client.close()
            closed.set(true)
        }
        closer.join(5_000)
        closed.get().assert().describedAs("HttpClient.close() returned within 5s").isTrue()
    }

    private class StallingSignalOrigin : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val stalled = CountDownLatch(1)
        val address: String = "127.0.0.1:${server.localPort}"
        private val thread = thread(isDaemon = true, name = "stalling-signal-origin") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                runCatching {
                    val input = socket.getInputStream()
                    val buffer = ByteArray(8 * 1024)
                    var read = 0
                    while (read < buffer.size) {
                        val n = input.read(buffer, read, buffer.size - read)
                        if (n < 0 || String(buffer, 0, read + n, Charsets.US_ASCII).contains("\r\n\r\n")) break
                        read += n
                    }
                    socket.getOutputStream().apply {
                        write(
                            "HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/plain\r\nContent-Length: 64\r\n\r\n"
                                .toByteArray(Charsets.US_ASCII),
                        )
                        write('e'.code)
                        flush()
                    }
                    stalled.countDown()
                }
            }
        }

        override fun close() {
            sockets.forEach { runCatching { it.close() } }
            runCatching { server.close() }
            thread.join(5_000)
        }
    }
}

private const val CONTENT_TOO_LARGE = 413
