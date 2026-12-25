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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.http.server.reactive.MockServerHttpResponse
import org.springframework.web.reactive.function.server.RouterFunctions
import reactor.core.publisher.SignalType
import reactor.netty.http.HttpProtocol
import reactor.netty.http.server.HttpServer
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * Detached internal forward and parked route executions must record fatal [VirtualMachineError]s (excluding
 * [StackOverflowError]) on [NodeFatals] whether the HTTP caller stays connected or disconnects (#11179).
 */
class InternalFatalsTest {
    private enum class RouteKind { FAST_FORWARD, WEBFLUX_FORWARD, WEBFLUX_PARKED }

    private fun parkedNotification(): ParkedNotification = ParkedNotification(
        subscription = SubscriptionId(TEST_CONTEXT, "audit"),
        ref = ref("acc-1"),
        partition = 0,
    )

    private fun fatalErrors(): List<VirtualMachineError> = listOf(
        OutOfMemoryError("Java heap space"),
        InternalError("internal vm error"),
        UnknownError("unknown vm error"),
    )

    private suspend fun joinChildren(scope: CoroutineScope) {
        withTimeout(10.seconds) {
            for (child in scope.coroutineContext.job.children.toList()) {
                child.join()
            }
        }
    }

    private fun throwingHandler(
        error: () -> Throwable,
        entered: CompletableDeferred<Unit>? = null,
        release: CompletableDeferred<Unit>? = null,
    ): ClusterChannelHandler = object : ClusterChannelHandler {
        override suspend fun forward(request: ForwardCommand): ForwardReply {
            entered?.complete(Unit)
            release?.await()
            throw error()
        }

        override suspend fun parked(notification: ParkedNotification) {
            entered?.complete(Unit)
            release?.await()
            throw error()
        }
    }

    private fun unencodableReplyHandler(error: () -> Throwable): ClusterChannelHandler = ClusterChannelHandler {
        val failingValue = object {
            @Suppress("unused")
            val trigger: String
                get() = throw error()
        }
        ForwardReply(
            result = CommandResult(
                commandId = "c-encode",
                requestId = "r-encode",
                correlationId = "c-encode",
                ref = ref("acc-1"),
                hop = Hop.committed(TEST_CONTEXT),
                function = FunctionInfo(FunctionKind.COMMAND, TEST_CONTEXT, "account", "deposit"),
                status = CommandResult.Status.SUCCEEDED,
                results = mapOf("boom" to failingValue),
                signalTime = 1_000L,
            ),
        )
    }

    private suspend fun invokeConnected(
        kind: RouteKind,
        handler: ClusterChannelHandler,
        scope: CoroutineScope,
    ) {
        when (kind) {
            RouteKind.FAST_FORWARD -> {
                val fast = FastForwardHandler(handler, scope)
                val server = HttpServer.create()
                    .host("127.0.0.1")
                    .port(0)
                    .protocol(HttpProtocol.HTTP11)
                    .handle { req, res -> fast.handle(req, res, InternalHttp.MAX_UPGRADE_BODY) }
                    .bindNow()
                try {
                    val uri = URI.create("http://127.0.0.1:${server.port()}${InternalHttp.FORWARD_PATH}")
                    runCatching {
                        InternalHttp.client().send(
                            HttpRequest.newBuilder(uri)
                                .header("Content-Type", InternalHttp.JSON)
                                .POST(HttpRequest.BodyPublishers.ofByteArray(ClusterCodec.encode(forwardCommand())))
                                .build(),
                            HttpResponse.BodyHandlers.ofByteArray(),
                        )
                    }
                } finally {
                    server.disposeNow()
                }
            }

            RouteKind.WEBFLUX_FORWARD, RouteKind.WEBFLUX_PARKED -> {
                val path = if (kind == RouteKind.WEBFLUX_FORWARD) {
                    InternalHttp.FORWARD_PATH
                } else {
                    InternalHttp.PARKED_PATH
                }
                val body = if (kind == RouteKind.WEBFLUX_FORWARD) {
                    ClusterCodec.encode(forwardCommand())
                } else {
                    ClusterCodec.encode(parkedNotification())
                }
                val httpHandler = RouterFunctions.toHttpHandler(internalRoutes(handler, {}, scope = scope))
                val request = MockServerHttpRequest.post(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(String(body, Charsets.UTF_8))
                val response = MockServerHttpResponse()
                runCatching { httpHandler.handle(request, response).block(java.time.Duration.ofSeconds(10)) }
            }
        }
        joinChildren(scope)
    }

    private suspend fun invokeDisconnected(
        kind: RouteKind,
        handler: ClusterChannelHandler,
        scope: CoroutineScope,
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
    ) {
        when (kind) {
            RouteKind.FAST_FORWARD -> invokeFastForwardDisconnected(handler, scope, entered, release)
            RouteKind.WEBFLUX_FORWARD, RouteKind.WEBFLUX_PARKED ->
                invokeWebFluxDisconnected(kind, handler, scope, entered, release)
        }
    }

    private suspend fun invokeFastForwardDisconnected(
        handler: ClusterChannelHandler,
        scope: CoroutineScope,
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
    ) {
        val fast = FastForwardHandler(handler, scope)
        val cancelled = CompletableDeferred<Unit>()
        val server = HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .protocol(HttpProtocol.HTTP11)
            .handle { req, res ->
                fast.handle(req, res, InternalHttp.MAX_UPGRADE_BODY)
                    .doFinally { signal ->
                        if (signal == SignalType.CANCEL) cancelled.complete(Unit)
                    }
            }
            .bindNow()
        try {
            val body = ClusterCodec.encode(forwardCommand())
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", server.port()), 2_000)
                val raw = buildString {
                    append("POST ${InternalHttp.FORWARD_PATH} HTTP/1.1\r\n")
                    append("Host: 127.0.0.1\r\n")
                    append("Content-Type: ${InternalHttp.JSON}\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                socket.getOutputStream().apply {
                    write(raw.toByteArray())
                    write(body)
                    flush()
                }
                withTimeout(10.seconds) { entered.await() }
            }
            withTimeout(10.seconds) { cancelled.await() }
            release.complete(Unit)
            joinChildren(scope)
        } finally {
            server.disposeNow()
        }
    }

    private suspend fun invokeWebFluxDisconnected(
        kind: RouteKind,
        handler: ClusterChannelHandler,
        scope: CoroutineScope,
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
    ) {
        val path = if (kind == RouteKind.WEBFLUX_FORWARD) {
            InternalHttp.FORWARD_PATH
        } else {
            InternalHttp.PARKED_PATH
        }
        val body = if (kind == RouteKind.WEBFLUX_FORWARD) {
            ClusterCodec.encode(forwardCommand())
        } else {
            ClusterCodec.encode(parkedNotification())
        }
        val httpHandler = RouterFunctions.toHttpHandler(internalRoutes(handler, {}, scope = scope))
        val request = MockServerHttpRequest.post(path)
            .contentType(MediaType.APPLICATION_JSON)
            .body(String(body, Charsets.UTF_8))
        val response = MockServerHttpResponse()
        val cancelled = CompletableDeferred<Unit>()
        val subscription = httpHandler.handle(request, response)
            .doFinally { signal ->
                if (signal == SignalType.CANCEL) cancelled.complete(Unit)
            }
            .subscribe({}, {})
        withTimeout(10.seconds) { entered.await() }
        subscription.dispose()
        withTimeout(10.seconds) { cancelled.await() }
        release.complete(Unit)
        joinChildren(scope)
    }

    @Test
    fun `fatal VirtualMachineError is recorded on NodeFatals for connected callers across all internal routes`(): Unit =
        runBlocking {
            for (kind in RouteKind.entries) {
                for (error in fatalErrors()) {
                    val fatals = NodeFatals("node-1")
                    val scope = CoroutineScope(
                        SupervisorJob() + Dispatchers.Default + fatals.contextOf(Component.NODE, "routes"),
                    )
                    try {
                        invokeConnected(kind, throwingHandler({ error }), scope)
                        fatals.isFatal.assert().describedAs("$kind / ${error.javaClass.simpleName}").isTrue()
                        fatals.first!!.component.assert().isEqualTo(Component.NODE)
                        fatals.first!!.name.assert().isEqualTo("routes")
                        fatals.first!!.error.assert().isEqualTo(error.javaClass.name)
                        fatals.count.assert().isEqualTo(1)
                    } finally {
                        scope.cancel()
                    }
                }
            }
        }

    @Test
    fun `fatal VirtualMachineError is recorded on NodeFatals when HTTP caller disconnects before completion`(): Unit =
        runBlocking {
            for (kind in RouteKind.entries) {
                val fatals = NodeFatals("node-1")
                val scope = CoroutineScope(
                    SupervisorJob() + Dispatchers.Default + fatals.contextOf(Component.NODE, "routes"),
                )
                try {
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val oom = OutOfMemoryError("detached oom for $kind")
                    invokeDisconnected(kind, throwingHandler({ oom }, entered, release), scope, entered, release)
                    fatals.isFatal.assert().describedAs("$kind disconnected").isTrue()
                    fatals.first!!.component.assert().isEqualTo(Component.NODE)
                    fatals.first!!.name.assert().isEqualTo("routes")
                    fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
                    fatals.count.assert().isEqualTo(1)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun `fatal VirtualMachineError while encoding ForwardReply is recorded on NodeFatals for both forward routes`(): Unit =
        runBlocking {
            for (kind in listOf(RouteKind.FAST_FORWARD, RouteKind.WEBFLUX_FORWARD)) {
                val fatals = NodeFatals("node-1")
                val scope = CoroutineScope(
                    SupervisorJob() + Dispatchers.Default + fatals.contextOf(Component.NODE, "routes"),
                )
                try {
                    val oom = OutOfMemoryError("encode oom for $kind")
                    invokeConnected(kind, unencodableReplyHandler { oom }, scope)
                    fatals.isFatal.assert().describedAs("$kind encode").isTrue()
                    fatals.first!!.component.assert().isEqualTo(Component.NODE)
                    fatals.first!!.name.assert().isEqualTo("routes")
                    fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
                    fatals.count.assert().isEqualTo(1)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun `non-fatal StackOverflowError is not recorded on NodeFatals for connected or disconnected callers`(): Unit =
        runBlocking {
            for (kind in RouteKind.entries) {
                val connectedFatals = NodeFatals("node-1")
                val connectedScope = CoroutineScope(
                    SupervisorJob() + Dispatchers.Default + connectedFatals.contextOf(Component.NODE, "routes"),
                )
                try {
                    invokeConnected(kind, throwingHandler({ StackOverflowError("deep recursion") }), connectedScope)
                    connectedFatals.isFatal.assert().describedAs("$kind connected SOE").isFalse()
                    connectedFatals.count.assert().isEqualTo(0)
                } finally {
                    connectedScope.cancel()
                }

                val disconnectedFatals = NodeFatals("node-1")
                val disconnectedScope = CoroutineScope(
                    SupervisorJob() + Dispatchers.Default + disconnectedFatals.contextOf(Component.NODE, "routes"),
                )
                try {
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    invokeDisconnected(
                        kind,
                        throwingHandler({ StackOverflowError("detached recursion") }, entered, release),
                        disconnectedScope,
                        entered,
                        release,
                    )
                    disconnectedFatals.isFatal.assert().describedAs("$kind disconnected SOE").isFalse()
                    disconnectedFatals.count.assert().isEqualTo(0)
                } finally {
                    disconnectedScope.cancel()
                }
            }
        }

    @Test
    fun `synchronous dispatcher VirtualMachineError on scope dispatch is recorded on NodeFatals`(): Unit =
        runBlocking {
            for (kind in RouteKind.entries) {
                val fatals = NodeFatals("node-1")
                val oom = OutOfMemoryError("cannot start thread for $kind")
                val failingDispatcher = object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable): Unit = throw oom
                }
                val scope = CoroutineScope(
                    SupervisorJob() + failingDispatcher + fatals.contextOf(Component.NODE, "routes"),
                )
                val noop = ClusterChannelHandler { ForwardReply.refused(me.ahoo.wow.runtime.cluster.Refusal.NOT_OWNER) }
                try {
                    invokeConnected(kind, noop, scope)
                    fatals.isFatal.assert().describedAs("$kind dispatcher OOM").isTrue()
                    fatals.first!!.component.assert().isEqualTo(Component.NODE)
                    fatals.first!!.name.assert().isEqualTo("routes")
                    fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
                    fatals.count.assert().isEqualTo(1)
                } finally {
                    scope.cancel()
                }
            }
        }
}
