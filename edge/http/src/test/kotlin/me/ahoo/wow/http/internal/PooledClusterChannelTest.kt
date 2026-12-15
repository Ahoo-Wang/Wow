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
            val inFlight = AtomicInteger()
            val peak = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val handler = ClusterChannelHandler { request ->
                val current = inFlight.incrementAndGet()
                peak.accumulateAndGet(current, ::maxOf)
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

            val replies = (1..total).map { n ->
                async { channel.forward(address, forwardCommand("c-$n")) }
            }.awaitAll()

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

    private companion object {
        const val SERVICE = "bank-service"
    }
}
