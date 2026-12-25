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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.announce
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [HttpClusterChannel.pooled] (Reactor Netty HTTP/1.1 keep-alive pool) and [FastForwardHandler] on
 * [InternalPort]: >84 concurrent in-flight forwards per peer without an 84-stream stall, fast-path warm connection
 * and reservation checks, and full security/limit/error/detachment parity with [internalRoutes].
 */
class PooledClusterChannelTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ports = CopyOnWriteArrayList<InternalPort>()
    private val channels = CopyOnWriteArrayList<HttpClusterChannel>()

    private fun startPort(
        handler: ClusterChannelHandler,
        service: String? = null,
        maxMessageSize: Int = InternalHttp.MAX_UPGRADE_BODY,
        bindHost: String = "127.0.0.1",
    ): InternalPort {
        val routes = internalRoutes(handler, {}, scope = scope, service = service)
        val fast = FastForwardHandler(handler, scope, service = service)
        return InternalPort.of(
            InternalPortSettings(port = 0, bindHost = bindHost, maxMessageSize = maxMessageSize),
            routes,
            fastForward = fast,
        ).also {
            it.start()
            ports += it
        }
    }

    private fun pooledChannel(
        service: String? = null,
        maxConnections: Int = HttpClusterChannel.DEFAULT_POOLED_STREAMS,
        streams: Int = maxConnections,
        answerGrace: kotlin.time.Duration = 2.seconds,
    ): HttpClusterChannel = HttpClusterChannel.pooled(
        service = service,
        maxConnections = maxConnections,
        streams = streams,
        answerGrace = answerGrace,
    ).also { channels += it }

    @AfterEach
    fun tearDown() {
        channels.forEach { it.close() }
        ports.forEach { it.stop() }
        scope.cancel()
    }

    @Test
    fun `pooled channel sustains 256 concurrent in-flight forwards to one peer without an 84-stream stall`(): Unit =
        runBlocking {
            val total = 256
            val waveSize = 64
            val waveCount = total / waveSize
            val inFlight = AtomicInteger()
            val peak = AtomicInteger()
            val waveReached = List(waveCount) { CompletableDeferred<Unit>() }
            val gate = CompletableDeferred<Unit>()
            val handler = ClusterChannelHandler { request ->
                val current = inFlight.incrementAndGet()
                peak.accumulateAndGet(current, ::maxOf)
                val completedWave = current / waveSize - 1
                if (current % waveSize == 0 && completedWave in waveReached.indices) {
                    waveReached[completedWave].complete(Unit)
                }
                if (current >= total) {
                    gate.complete(Unit)
                }
                gate.await()
                inFlight.decrementAndGet()
                ForwardReply(result = committed(request.command.id))
            }
            val port = startPort(handler, service = SERVICE)
            val address = "127.0.0.1:${port.boundPort}"
            val channel = pooledChannel(service = SERVICE)

            channel.isConnected(address).assert().isFalse()
            channel.connect(address)
            channel.isConnected(address).assert().isTrue()

            // Open connections in waves below OS somaxconn (128 on macOS / default containers) while keeping every
            // wave parked at `gate`, so all 256 forwards stay genuinely in flight concurrently without SYN overflow.
            val jobs = (0 until waveCount).flatMap { wave ->
                val start = wave * waveSize + 1
                val batch = (start until start + waveSize).map { n ->
                    async { channel.forward(address, forwardCommand("c-$n")) }
                }
                waveReached[wave].await()
                batch
            }
            val replies = jobs.awaitAll()

            // All 256 forwards were genuinely in flight concurrently on the peer (well past the old 84-stream wall).
            peak.get().assert().isEqualTo(total)
            replies.map { it.result!!.commandId }.assert()
                .containsExactlyInAnyOrderElementsOf((1..total).map { "c-$it" })
        }

    @Test
    fun `tryReserve fast path takes and releases permits without suspending when free`(): Unit = runBlocking {
        val channel = pooledChannel(maxConnections = 2, streams = 2)
        val first = channel.tryReserve("127.0.0.1:19090")
        val second = channel.tryReserve("127.0.0.1:19090")
        first.assert().isNotNull()
        second.assert().isNotNull()
        channel.tryReserve("127.0.0.1:19090").assert().isNull()

        first!!.release()
        val third = channel.tryReserve("127.0.0.1:19090")
        third.assert().isNotNull()
        second!!.release()
        third!!.release()
    }

    @Test
    fun `fast forward handler enforces service authorization and size limits`(): Unit = runBlocking {
        val handler = ClusterChannelHandler { request ->
            ForwardReply(result = committed(request.command.id, request.command.ref.type.context))
        }
        val port = startPort(handler, service = SERVICE)
        val address = "127.0.0.1:${port.boundPort}"

        // Matching service succeeds.
        val valid = pooledChannel(service = SERVICE)
        valid.forward(address, forwardCommand("c-ok")).result!!.commandId.assert().isEqualTo("c-ok")

        // Missing or mismatched service is refused unsent (401 / 403).
        failsWith<ClusterChannelException> {
            pooledChannel(service = null).forward(address, forwardCommand("c-401"))
        }.let {
            it.unsent.assert().isTrue()
            it.message.assert().contains("401")
        }
        failsWith<ClusterChannelException> {
            pooledChannel(service = "other-service").forward(address, forwardCommand("c-403"))
        }.let {
            it.unsent.assert().isTrue()
            it.message.assert().contains("403")
        }

        // Oversized Content-Length announced with Expect: 100-continue is answered 200 Refusal.TOO_LARGE.
        val serviceHeaders = listOf("${WowHeaders.SERVICE}: $SERVICE")
        val announced = announce(port.boundPort, InternalHttp.FORWARD_PATH, headers = serviceHeaders)
        announced.statusLine.assert().startsWith("HTTP/1.1 200")
        ClusterCodec.decodeReply(announced.bytes).refused.assert().isEqualTo(Refusal.TOO_LARGE)

        // Oversized POST body is answered 200 Refusal.TOO_LARGE.
        val jdkHttp1 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
        val oversized = ("{\"x\":\"" + "a".repeat(300 * 1024) + "\"}").toByteArray()
        val oversizedReply = jdkHttp1.send(
            HttpRequest.newBuilder(URI.create("http://$address${InternalHttp.FORWARD_PATH}"))
                .header(WowHeaders.SERVICE, SERVICE)
                .header("Content-Type", InternalHttp.JSON)
                .POST(HttpRequest.BodyPublishers.ofByteArray(oversized))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )
        oversizedReply.statusCode().assert().isEqualTo(200)
        ClusterCodec.decodeReply(oversizedReply.body()).refused.assert().isEqualTo(Refusal.TOO_LARGE)
    }

    @Test
    fun `fast forward handler emits RFC 9457 catalog titles on 401 and 403 service refusals`() {
        val handler = ClusterChannelHandler { request ->
            ForwardReply(result = committed(request.command.id, request.command.ref.type.context))
        }
        val port = startPort(handler, service = SERVICE)
        val address = "127.0.0.1:${port.boundPort}"
        val jdkHttp1 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
        val body = ClusterCodec.encode(forwardCommand("c-raw"))

        val raw401 = jdkHttp1.send(
            HttpRequest.newBuilder(URI.create("http://$address${InternalHttp.FORWARD_PATH}"))
                .header("Content-Type", InternalHttp.JSON)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )
        raw401.statusCode().assert().isEqualTo(401)
        me.ahoo.wow.http.HttpJson.mapper.readTree(raw401.body()).let { problem ->
            problem["code"].asString().assert().isEqualTo("wow.auth.unauthenticated")
            problem["title"].asString().assert().isEqualTo("Unauthenticated")
        }

        val raw403 = jdkHttp1.send(
            HttpRequest.newBuilder(URI.create("http://$address${InternalHttp.FORWARD_PATH}"))
                .header(WowHeaders.SERVICE, "other-service")
                .header("Content-Type", InternalHttp.JSON)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )
        raw403.statusCode().assert().isEqualTo(403)
        me.ahoo.wow.http.HttpJson.mapper.readTree(raw403.body()).let { problem ->
            problem["code"].asString().assert().isEqualTo("wow.auth.forbidden")
            problem["title"].asString().assert().isEqualTo("Forbidden")
        }
    }

    @Test
    fun `fast forward handler refuses unknown format, logs malformed without secrets, and keeps detached execution running`():
        Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        val executed = CompletableDeferred<String>()
        val handler = ClusterChannelHandler { request ->
            if (request.command.ref.type.context == "slow") {
                release.await()
                executed.complete(request.command.id)
            }
            ForwardReply(result = committed(request.command.id, request.command.ref.type.context))
        }
        val port = startPort(handler, service = SERVICE)
        val address = "127.0.0.1:${port.boundPort}"
        val valid = pooledChannel(service = SERVICE)

        // Unknown format is refused with Refusal.UNKNOWN_FORMAT.
        valid.forward(address, forwardCommand("c-fmt").copy(format = 2)).refused.assert()
            .isEqualTo(Refusal.UNKNOWN_FORMAT)

        // Malformed body logs field name without leaking secret values (#8115).
        val secret = "secret-fast-9876"
        val logger = LoggerFactory.getLogger("me.ahoo.wow.http.internal") as Logger
        val previousLevel = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            val jdkHttp1 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
            val malformedReply = jdkHttp1.send(
                HttpRequest.newBuilder(URI.create("http://$address${InternalHttp.FORWARD_PATH}"))
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header("Content-Type", InternalHttp.JSON)
                    .POST(HttpRequest.BodyPublishers.ofString("""{"format":"$secret"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
            malformedReply.statusCode().assert().isEqualTo(200)
            ClusterCodec.decodeReply(malformedReply.body()).refused.assert().isEqualTo(Refusal.MALFORMED)
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
        val logged = appender.list.single { it.formattedMessage.contains("Malformed body on") }
        logged.formattedMessage.assert().contains("format").doesNotContain(secret)

        // Caller giving up leaves the detached owner execution running.
        withTimeoutOrNull(200.milliseconds) {
            valid.forward(address, forwardCommand("c-detached", context = "slow"))
        }.assert().isNull()
        release.complete(Unit)
        withTimeoutOrNull(5.seconds) { executed.await() }.assert().isEqualTo("c-detached")
    }

    @Test
    fun `pooled channel maps connect failures unsent, response timeouts unknown, parked notifications, and IPv6`():
        Unit = runBlocking {
        // Unreachable peer -> unsent = true.
        val channel = pooledChannel(service = SERVICE, answerGrace = 200.milliseconds)
        withRefusingPort { port ->
            failsWith<ClusterChannelException> {
                channel.connect("127.0.0.1:$port")
            }.unsent.assert().isTrue()
            failsWith<ClusterChannelException> {
                channel.forward("127.0.0.1:$port", forwardCommand("c-down"))
            }.unsent.assert().isTrue()
        }

        // Slow owner past deadline + answerGrace -> unsent = false.
        val parked = CopyOnWriteArrayList<ParkedNotification>()
        val hold = CompletableDeferred<Unit>()
        val handler = object : ClusterChannelHandler {
            override suspend fun forward(request: me.ahoo.wow.runtime.cluster.ForwardCommand): ForwardReply {
                hold.await()
                return ForwardReply(result = committed(request.command.id))
            }

            override suspend fun parked(notification: ParkedNotification) {
                parked += notification
            }
        }
        val port = startPort(handler, service = SERVICE)
        val address = "127.0.0.1:${port.boundPort}"
        val started = System.currentTimeMillis()
        failsWith<ClusterChannelException> {
            channel.forward(address, forwardCommand("c-slow", deadline = started + 150))
        }.unsent.assert().isFalse()
        (System.currentTimeMillis() - started).assert().isGreaterThanOrEqualTo(300L)
        hold.complete(Unit)

        // Parked notification succeeds over pooled transport.
        val notification = ParkedNotification(
            subscription = SubscriptionId(TEST_CONTEXT, "OrderSaga.onOrderPlaced"),
            ref = ref("o-1"),
            partition = 2,
        )
        channel.notifyParked(address, notification)
        parked.assert().containsExactly(notification)

        // IPv6 loopback support.
        assumeIpv6Loopback()
        val ipv6Port = startPort(
            ClusterChannelHandler { ForwardReply(result = committed(it.command.id)) },
            service = SERVICE,
            bindHost = "::1",
        )
        val ipv6Address = "[::1]:${ipv6Port.boundPort}"
        channel.forward(ipv6Address, forwardCommand("c-v6")).result!!.commandId.assert().isEqualTo("c-v6")
    }

    @Test
    fun `fast forward handler handles empty body, multi-chunk streaming, chunked oversize, service-less mode, and handler failures`():
        Unit = runBlocking {
        val failNext = AtomicInteger()
        val handler = ClusterChannelHandler { request ->
            when (failNext.getAndSet(0)) {
                1 -> throw IllegalStateException("boom")
                2 -> throw kotlinx.coroutines.CancellationException("cancelled-by-owner")
                else -> ForwardReply(result = committed(request.command.id, request.command.ref.type.context))
            }
        }
        // Service-less fast forward handler accepts requests without Wow-Service header.
        val openPort = startPort(handler, service = null, maxMessageSize = 4096)
        val openAddr = "127.0.0.1:${openPort.boundPort}"
        val jdkHttp1 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

        // Empty body -> 200 Refusal.MALFORMED.
        val emptyReply = jdkHttp1.send(
            HttpRequest.newBuilder(URI.create("http://$openAddr${InternalHttp.FORWARD_PATH}"))
                .header("Content-Type", InternalHttp.JSON)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )
        emptyReply.statusCode().assert().isEqualTo(200)
        ClusterCodec.decodeReply(emptyReply.body()).refused.assert().isEqualTo(Refusal.MALFORMED)

        // Multi-chunk transfer-encoding body within maxMessageSize is reassembled and forwarded cleanly.
        val validBytes = ClusterCodec.encode(forwardCommand("c-chunked"))
        val half = validBytes.size / 2
        val multiChunkReply = sendChunked(
            openPort.boundPort,
            listOf(validBytes.copyOfRange(0, half), validBytes.copyOfRange(half, validBytes.size)),
        )
        multiChunkReply.first.assert().isEqualTo(200)
        ClusterCodec.decodeReply(multiChunkReply.second).result!!.commandId.assert().isEqualTo("c-chunked")

        // Chunked body exceeding maxMessageSize (no Content-Length) -> 200 Refusal.TOO_LARGE.
        val chunk1 = ByteArray(2500) { 'a'.code.toByte() }
        val chunk2 = ByteArray(2500) { 'b'.code.toByte() }
        val oversizeChunked = sendChunked(openPort.boundPort, listOf(chunk1, chunk2))
        oversizeChunked.first.assert().isEqualTo(200)
        ClusterCodec.decodeReply(oversizeChunked.second).refused.assert().isEqualTo(Refusal.TOO_LARGE)

        // Unexpected handler exception & cancellation propagate as transport/server error.
        val channel = pooledChannel(service = null)
        failNext.set(1)
        failsWith<ClusterChannelException> {
            channel.forward(openAddr, forwardCommand("c-fail"))
        }.unsent.assert().isFalse()

        failNext.set(2)
        failsWith<ClusterChannelException> {
            channel.forward(openAddr, forwardCommand("c-cancel"))
        }.unsent.assert().isFalse()

        // Already-expired deadline before sending fails immediately with unsent = true.
        failsWith<ClusterChannelException> {
            channel.forward(openAddr, forwardCommand("c-expired", deadline = 1L))
        }.unsent.assert().isTrue()

        // Peer dropping connection mid-response marks disconnected with unsent = false.
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { dropServer ->
            val dropJob = async(Dispatchers.IO) {
                dropServer.accept().use { socket ->
                    socket.getInputStream().read(ByteArray(256))
                    socket.close()
                }
            }
            failsWith<ClusterChannelException> {
                channel.forward("127.0.0.1:${dropServer.localPort}", forwardCommand("c-drop"))
            }.unsent.assert().isFalse()
            dropJob.await()
        }
    }

    private fun sendChunked(port: Int, chunks: List<ByteArray>): Pair<Int, ByteArray> {
        java.net.Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            val header = buildString {
                append("POST ${InternalHttp.FORWARD_PATH} HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Content-Type: ${InternalHttp.JSON}\r\n")
                append("Transfer-Encoding: chunked\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()
            for (chunk in chunks) {
                out.write("${chunk.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                out.write(chunk)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                Thread.sleep(10)
            }
            out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val raw = socket.getInputStream().readAllBytes()
            val sep = raw.indexOfHeaderEnd()
            val statusLine = String(raw, 0, sep, Charsets.US_ASCII).lineSequence().first()
            val status = statusLine.split(' ')[1].toInt()
            val body = raw.copyOfRange(sep + 4, raw.size)
            return status to body
        }
    }

    private fun ByteArray.indexOfHeaderEnd(): Int =
        String(this, Charsets.ISO_8859_1).indexOf("\r\n\r\n").takeIf { it >= 0 } ?: size

    private companion object {
        const val SERVICE = "bank-service"
    }
}
