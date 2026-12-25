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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import reactor.netty.ChannelBindException
import tools.jackson.databind.node.ObjectNode
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The forward route and [HttpClusterChannel] over real HTTP on bare Reactor Netty (decisions D89, D109). */
class HttpClusterChannelTest {
    private val received = CopyOnWriteArrayList<ForwardCommand>()
    private val parked = CopyOnWriteArrayList<ParkedNotification>()
    private val signals = CopyOnWriteArrayList<WaitSignal>()

    /** Executes every forward as committed, except the commands of context `slow`, which wait for [release]. */
    private val release = CompletableDeferred<Unit>()
    private val bank = object : ClusterChannelHandler {
        override suspend fun forward(request: ForwardCommand): ForwardReply {
            received += request
            return ForwardReply(result = committed(request.command.id))
        }

        override suspend fun parked(notification: ParkedNotification) {
            parked += notification
        }
    }
    private val slow = ClusterChannelHandler { request ->
        release.await()
        ForwardReply(result = committed(request.command.id, "slow"))
    }
    private val server = InternalServer(
        internalRoutes(
            object : ClusterChannelHandler {
                override suspend fun forward(request: ForwardCommand): ForwardReply =
                    if (request.command.ref.type.context == "slow") slow.forward(request) else bank.forward(request)

                override suspend fun parked(notification: ParkedNotification) = bank.parked(notification)
            },
            { signals += it },
        ),
    )
    private val client = InternalHttp.client()
    private val channel = HttpClusterChannel(client)

    @AfterEach
    fun close() {
        release.complete(Unit)
        server.close()
    }

    @Test
    fun `a forward is answered with the owner's reply over HTTP2`(): Unit = runBlocking {
        val request = forwardCommand()
        val reply = channel.forward(server.address, request)
        reply.result.assert().isEqualTo(committed("c-1"))
        reply.refused.assert().isNull()
        received.assert().containsExactly(request)

        channel.forward(server.address, forwardCommand("c-2")).result!!.commandId.assert().isEqualTo("c-2")
        server.versions.assert().containsOnly("HTTP/2.0")
    }

    @Test
    fun `a forward reaches an owner on the IPv6 loopback at its bracketed address`(): Unit = runBlocking {
        assumeIpv6Loopback()
        InternalServer(internalRoutes(bank, {}), host = "::1").use { owner ->
            owner.address.assert().startsWith("[::1]:")
            channel.forward(owner.address, forwardCommand()).result!!.commandId.assert().isEqualTo("c-1")
            owner.versions.assert().containsOnly("HTTP/2.0")
        }
    }

    @Test
    fun `connect opens the HTTP2 connection a forward then uses, once for any number of callers`(): Unit =
        runBlocking {
            coroutineScope { repeat(4) { launch { channel.connect(server.address) } } }
            channel.connect(server.address)
            // One request opened and upgraded the connection; the forward is the next one on it.
            server.versions.assert().hasSize(1)
            received.assert().isEmpty()
            channel.forward(server.address, forwardCommand()).result!!.commandId.assert().isEqualTo("c-1")
            server.versions.assert().hasSize(2)
            server.versions.last().assert().isEqualTo("HTTP/2.0")
        }

    @Test
    fun `once connected, a forward does not depend on the server taking a body on an upgrade request`(): Unit =
        runBlocking {
            InternalServer(internalRoutes(bank, {}), upgradeBody = 0).use { strict ->
                channel.connect(strict.address)
                channel.forward(strict.address, forwardCommand()).result!!.commandId.assert().isEqualTo("c-1")
            }
        }

    @Test
    fun `a peer that cannot be connected to fails, and the next connect tries again`(): Unit = runBlocking {
        // The server binds the port once the reservation is released; another process may take it in between, so
        // that is retried on a new port.
        var started: InternalServer? = null
        var attempts = 0
        while (started == null) {
            attempts++
            val port = withRefusingPort { port ->
                val address = "127.0.0.1:$port"
                failsWith<ClusterChannelException> { channel.connect(address) }.let { failure ->
                    failure.message.assert().contains(address)
                    failure.unsent.assert().isTrue()
                }
                port
            }
            started = try {
                InternalServer(internalRoutes(bank, {}), port = port)
            } catch (taken: ChannelBindException) {
                if (attempts == BIND_ATTEMPTS) throw taken
                null
            }
        }
        started.use {
            channel.connect(it.address)
            it.versions.assert().hasSize(1)
        }
    }

    @Test
    fun `a server that takes no body on an upgrade request fails the forward that opens a connection`(): Unit =
        runBlocking {
            InternalServer(internalRoutes(bank, {}), upgradeBody = 0).use { strict ->
                failsWith<ClusterChannelException> { channel.forward(strict.address, forwardCommand()) }
                    .message.assert().contains("413")
            }
        }

    @Test
    fun `a forward with fields this version does not know is read (D48)`(): Unit = runBlocking {
        val json = String(ClusterCodec.encode(forwardCommand()))
            .replaceFirst("{", """{"next":{"x":1},""")
            .replace(""""requestId":""", """"priority":3,"requestId":""")
        val response = post(InternalHttp.FORWARD_PATH, json)
        response.statusCode().assert().isEqualTo(200)
        ClusterCodec.decodeReply(response.body()).result!!.commandId.assert().isEqualTo("c-1")
        received.single().command.requestId.assert().isEqualTo("r-c-1")
    }

    @Test
    fun `a reply with fields this version does not know is read (D48)`(): Unit = runBlocking {
        val reply = String(ClusterCodec.encode(ForwardReply(result = committed("c-1"))))
            .replaceFirst("{", """{"next":[1,2],""")
        InternalServer(
            coRouter {
                POST(InternalHttp.FORWARD_PATH) {
                    ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(reply)
                }
            },
        ).use { newer ->
            channel.forward(newer.address, forwardCommand()).result.assert().isEqualTo(committed("c-1"))
        }
    }

    @Test
    fun `a body that is not a forward is refused as malformed, never answered 400, as it did not run`(): Unit =
        runBlocking {
            listOf("not json", """{"format":1}""", "null", "").forEach { body ->
                refusalOf(post(InternalHttp.FORWARD_PATH, body)).assert().isEqualTo(Refusal.MALFORMED)
            }
            received.assert().isEmpty()
        }

    /** #8133: its sender surely did not run it, so it is the sender's to answer, never a 500 or a decided command. */
    @Test
    fun `a forward whose reply cannot name its execution is refused as malformed, and runs nothing`(): Unit =
        runBlocking {
            val reply = """{"context": "sales", "subscription": "OrderSaga.onOrderPlaced",""" +
                """ "ref": {"type": {"context": "sales", "name": "order"}, "tenantId": "t", "id": "o-1"}, "version": 1}"""
            val written = HttpJson.mapper.readTree(ClusterCodec.encode(forwardCommand())) as ObjectNode
            listOf("context" to "\"sales.x\"", "version" to "0").forEach { (field, value) ->
                val replyTo = HttpJson.mapper.readTree(reply) as ObjectNode
                replyTo.set(field, HttpJson.mapper.readTree(value))
                (written["command"] as ObjectNode).set("replyTo", replyTo)
                refusalOf(post(InternalHttp.FORWARD_PATH, written.toString())).assert().isEqualTo(Refusal.MALFORMED)
            }
            received.assert().isEmpty()
        }

    @Test
    fun `a forward of another format is refused, never read as this one`(): Unit = runBlocking {
        val later = (HttpJson.mapper.readTree(ClusterCodec.encode(forwardCommand())) as ObjectNode).put("format", 2)
        refusalOf(post(InternalHttp.FORWARD_PATH, later.toString())).assert().isEqualTo(Refusal.UNKNOWN_FORMAT)
        received.assert().isEmpty()
        // Through the channel: a refusal, the sender's to run.
        InternalServer(internalRoutes(bank, {})).use { owner ->
            val reply = channel.forward(owner.address, forwardCommand().copy(format = 2))
            reply.refused.assert().isEqualTo(Refusal.UNKNOWN_FORMAT)
        }
        received.assert().isEmpty()
    }

    @Test
    fun `a reply of another format fails the forward, its outcome unknown`(): Unit = runBlocking {
        val reply = HttpJson.mapper.readTree(ClusterCodec.encode(ForwardReply(result = committed("c-1")))) as ObjectNode
        val later = reply.put("format", 2).toString()
        InternalServer(
            coRouter {
                POST(InternalHttp.FORWARD_PATH) {
                    ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(later)
                }
            },
        ).use { newer ->
            val failure = failsWith<ClusterChannelException> { channel.forward(newer.address, forwardCommand()) }
            failure.message.assert().contains("another format", "format 2")
            // The owner answered: it may have run the command.
            failure.unsent.assert().isFalse()
        }
    }

    @Test
    fun `a signal is handed over and answered 204`(): Unit = runBlocking {
        val signal = WaitSignal(waitId = "w-1", result = committed("c-1"))
        val json = String(ClusterCodec.encode(signal)).replaceFirst("{", """{"next":true,""")
        post(InternalHttp.SIGNALS_PATH, json).statusCode().assert().isEqualTo(204)
        signals.assert().containsExactly(signal)

        post(InternalHttp.SIGNALS_PATH, """{"waitId":" "}""").assertMalformedSignals()
        signals.assert().hasSize(1)
    }

    /** The 400 of a body of signals this node cannot read: a problem with its code (#8636), not a bare status. */
    private fun HttpResponse<ByteArray>.assertMalformedSignals() {
        statusCode().assert().isEqualTo(400)
        headers().firstValue("Content-Type").orElse("").assert().startsWith("application/problem+json")
        HttpJson.mapper.readTree(body()).let { problem ->
            problem["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            problem["title"].asString().assert().isEqualTo("Malformed request")
        }
    }

    @Test
    fun `signals of another format, or with a result of another, are answered 400, none handed over`(): Unit =
        runBlocking {
            val written = ClusterCodec.encode(WaitSignal(waitId = "w-1", result = committed("c-1")))
            val signal = HttpJson.mapper.readTree(written) as ObjectNode
            val later = (signal.deepCopy() as ObjectNode).put("format", 2)
            val laterResult = (signal.deepCopy() as ObjectNode).also { (it["result"] as ObjectNode).put("format", 2) }
            post(InternalHttp.SIGNALS_PATH, later.toString()).assertMalformedSignals()
            post(InternalHttp.SIGNALS_PATH, "[$signal,$laterResult]").assertMalformedSignals()
            signals.assert().isEmpty()
        }

    @Test
    fun `a status other than 200 fails the forward`(): Unit = runBlocking {
        InternalServer(coRouter { POST(InternalHttp.FORWARD_PATH) { ServerResponse.status(503).buildAndAwait() } })
            .use { failing ->
                val failure = failsWith<ClusterChannelException> { channel.forward(failing.address, forwardCommand()) }
                failure.message.assert().contains("503")
                // The peer answered: the request may have run there (decision D223).
                failure.unsent.assert().isFalse()
            }
        InternalServer(
            coRouter {
                POST(InternalHttp.FORWARD_PATH) {
                    ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait("""{"format":1}""")
                }
            },
        ).use { malformed ->
            failsWith<ClusterChannelException> { channel.forward(malformed.address, forwardCommand()) }
                .message.assert().contains("malformed")
        }
    }

    @Test
    fun `a peer that is not listening fails the forward`(): Unit = runBlocking {
        withRefusingPort { port ->
            failsWith<ClusterChannelException> { channel.forward("127.0.0.1:$port", forwardCommand()) }
                .unsent.assert().isTrue()
        }
    }

    @Test
    fun `a forward the owner does not answer fails by itself, its grace after its deadline`(): Unit = runBlocking {
        val graced = HttpClusterChannel(client, answerGrace = 300.milliseconds)
        graced.answerGrace.assert().isEqualTo(300.milliseconds)
        val started = System.currentTimeMillis()
        val request = forwardCommand(context = "slow", deadline = started + 200)
        failsWith<ClusterChannelException> { graced.forward(server.address, request) }.unsent.assert().isFalse()
        (System.currentTimeMillis() - started).assert().isGreaterThanOrEqualTo(500L)
    }

    @Test
    fun `a caller that gives up leaves the owner's execution running`(): Unit = runBlocking {
        val executed = CompletableDeferred<String>()
        val owner = ClusterChannelHandler { request ->
            release.await()
            executed.complete(request.command.id)
            ForwardReply(result = committed(request.command.id))
        }
        InternalServer(internalRoutes(owner, {})).use { peer ->
            withTimeoutOrNull(200.milliseconds) { channel.forward(peer.address, forwardCommand()) }.assert().isNull()
            release.complete(Unit)
            withTimeoutOrNull(5.seconds) { executed.await() }.assert().isEqualTo("c-1")
        }
    }

    @Test
    fun `a parked notification is delivered over HTTP2 and answered 204`(): Unit = runBlocking {
        val notification = ParkedNotification(
            subscription = SubscriptionId(TEST_CONTEXT, "OrderSaga.onOrderPlaced"),
            ref = ref("o-1"),
            partition = 3,
        )
        channel.notifyParked(server.address, notification)
        parked.assert().containsExactly(notification)
        server.versions.assert().containsOnly("HTTP/2.0")

        // Unknown future fields are ignored leniently (#8637).
        val extended = String(ClusterCodec.encode(notification)).replaceFirst("{", """{"futureFlag":true,""")
        post(InternalHttp.PARKED_PATH, extended).statusCode().assert().isEqualTo(204)
        parked.assert().containsExactly(notification, notification)
    }

    @Test
    fun `parked route rejects malformed, unknown-format, and unauthorized requests and channel maps errors`(): Unit =
        runBlocking {
            val notification = ParkedNotification(
                subscription = SubscriptionId(TEST_CONTEXT, "OrderSaga.onOrderPlaced"),
                ref = ref("o-err"),
                partition = 1,
            )
            // Malformed and negative partition -> 400 wow.request.malformed.
            listOf("not json", """{"format":1}""", "null", "").forEach { body ->
                post(InternalHttp.PARKED_PATH, body).assertMalformedSignals()
            }
            val negative = (HttpJson.mapper.readTree(ClusterCodec.encode(notification)) as ObjectNode)
                .put("partition", -1)
            post(InternalHttp.PARKED_PATH, negative.toString()).assertMalformedSignals()
            // Unknown format -> 400 wow.request.malformed.
            val later = (HttpJson.mapper.readTree(ClusterCodec.encode(notification)) as ObjectNode).put("format", 2)
            post(InternalHttp.PARKED_PATH, later.toString()).assertMalformedSignals()
            parked.assert().isEmpty()

            // Service guard: wrong service -> 403 -> unsent ClusterChannelException.
            InternalServer(internalRoutes(bank, {}, service = "sales-service")).use { guarded ->
                val wrongService = HttpClusterChannel(client, service = "other-service")
                val refused = failsWith<ClusterChannelException> {
                    wrongService.notifyParked(guarded.address, notification)
                }
                refused.unsent.assert().isTrue()
                refused.message.assert().contains("403")
            }

            // Older peer without /wow/internal/parked -> 404 -> unsent ClusterChannelException.
            InternalServer(coRouter { GET("/other") { ServerResponse.ok().buildAndAwait() } }).use { older ->
                val missing = failsWith<ClusterChannelException> {
                    channel.notifyParked(older.address, notification)
                }
                missing.unsent.assert().isTrue()
                missing.message.assert().contains("404")
            }

            // 503 -> ClusterChannelException(unsent = false).
            InternalServer(coRouter { POST(InternalHttp.PARKED_PATH) { ServerResponse.status(503).buildAndAwait() } })
                .use { failing ->
                    val err = failsWith<ClusterChannelException> {
                        channel.notifyParked(failing.address, notification)
                    }
                    err.unsent.assert().isFalse()
                    err.message.assert().contains("503")
                }

            // Unreachable peer -> unsent ClusterChannelException.
            withRefusingPort { port ->
                failsWith<ClusterChannelException> {
                    channel.notifyParked("127.0.0.1:$port", notification)
                }.unsent.assert().isTrue()
            }
        }

    /** The refusal code of [response], a forward's 200 reply that refused it. */
    private fun refusalOf(response: HttpResponse<ByteArray>): String? {
        response.statusCode().assert().isEqualTo(200)
        return ClusterCodec.decodeReply(response.body()).refused
    }

    private fun post(path: String, body: String): HttpResponse<ByteArray> = client.send(
        HttpRequest.newBuilder(InternalHttp.uri(server.address, path))
            .header("Content-Type", InternalHttp.JSON)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofByteArray(),
    )
}
