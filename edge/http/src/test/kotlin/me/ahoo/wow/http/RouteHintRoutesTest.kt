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

package me.ahoo.wow.http

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.command.CommandHandler
import me.ahoo.wow.http.command.FastCommandHandler
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.RoutingHintSlot
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunctions
import reactor.netty.http.server.HttpServer
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Passive mismatch `Wow-Route-Hint` response header on both WebFlux ([me.ahoo.wow.http.command.CommandHandler]) and
 * direct Reactor Netty ([FastCommandHandler]) command ingress paths.
 */
class RouteHintRoutesTest {
    private val modulus = 64
    private val ownerNode = "node-2"

    private fun forwardingRouter(forwarded: AtomicBoolean): CommandRouter = CommandRouter { _, command, _, local ->
        val settlement = local()
        if (forwarded.get()) {
            val slot = Partitioner.slotOf(command.ref)
            currentCoroutineContext()[RoutingHintSlot]?.record(
                command.ref.type.context,
                slot,
                modulus,
                ownerNode,
            )
        }
        settlement
    }

    private fun snapshotSubscription(): Subscription = Subscription(
        SystemSubscriptions.SNAPSHOT,
        SubscriptionFilter(CONTEXT, setOf("cart")),
        kind = FunctionKind.SYSTEM,
    ) {}

    private fun expectedHint(cartId: String): String {
        val slot = Partitioner.slotOf(AggregateType(CONTEXT, "cart").ref(TENANT, cartId))
        return "c=$CONTEXT;s=$slot;m=$modulus;o=$ownerNode"
    }

    @Test
    fun `WebFlux emits Wow-Route-Hint on forwarded COMMITTED and SNAPSHOT commands and omits on local hits`(): Unit =
        runBlocking {
            val forwarded = AtomicBoolean(true)
            val node = HttpNode(
                options = WowHttpOptions(routeHint = true),
                subscriptions = listOf(snapshotSubscription()),
                router = forwardingRouter(forwarded),
            )
            node.startSubscriptions()
            try {
                val committed = node.post(
                    "/shop/cart/c-1/open-cart",
                    """{"note":"hi"}""",
                    headers = mapOf(WowHeaders.WAIT to "committed"),
                )
                committed.status.assert().isEqualTo(200)
                committed.headers.getFirst(RoutingHintSlot.HEADER).assert().isEqualTo(expectedHint("c-1"))

                val snapshot = node.post("/shop/cart/c-1/add-item", """{"sku":"book"}""")
                snapshot.status.assert().isEqualTo(200)
                snapshot.body!!["hop"]["stage"].asString().assert().isEqualTo("handled")
                snapshot.body["hop"]["subscription"].asString().assert().isEqualTo(SystemSubscriptions.SNAPSHOT)
                snapshot.headers.getFirst(RoutingHintSlot.HEADER).assert().isEqualTo(expectedHint("c-1"))

                forwarded.set(false)
                val local = node.post(
                    "/shop/cart/c-1/add-item",
                    """{"sku":"pen"}""",
                    headers = mapOf(WowHeaders.WAIT to "committed"),
                )
                local.status.assert().isEqualTo(200)
                local.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()
            } finally {
                node.stopSubscriptions()
            }
        }

    @Test
    fun `WebFlux omits Wow-Route-Hint on ACCEPTED, SSE, domain rejections, and internal port calls`(): Unit =
        runBlocking {
            val node = HttpNode(
                options = WowHttpOptions(routeHint = true),
                subscriptions = listOf(snapshotSubscription()),
                router = forwardingRouter(AtomicBoolean(true)),
            )
            node.startSubscriptions()
            try {
                node.post(
                    "/shop/cart/c-1/open-cart",
                    """{"note":"hi"}""",
                    headers = mapOf(WowHeaders.WAIT to "committed"),
                ).status.assert().isEqualTo(200)

                val accepted = node.post(
                    "/shop/cart/c-1/add-item",
                    """{"sku":"ink"}""",
                    headers = mapOf(WowHeaders.WAIT to "accepted"),
                )
                accepted.status.assert().isEqualTo(202)
                accepted.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()

                val sse = node.client.post()
                    .uri("/shop/cart/c-1/add-item")
                    .header("X-User", "alice")
                    .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE)
                    .bodyValue("""{"sku":"paper"}""")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .returnResult()
                sse.responseHeaders.getFirst(RoutingHintSlot.HEADER).assert().isNull()

                node.post(
                    "/shop/cart/c-empty/open-cart",
                    """{"note":"empty"}""",
                    headers = mapOf(WowHeaders.WAIT to "committed"),
                ).status.assert().isEqualTo(200)
                val rejected = node.post(
                    "/shop/cart/c-empty/checkout",
                    "{}",
                    headers = mapOf(WowHeaders.WAIT to "committed"),
                )
                rejected.status.assert().isEqualTo(409)
                rejected.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()

                val internalAnswer = postInternalCall(node)
                internalAnswer.status.assert().isEqualTo(200)
                internalAnswer.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()
            } finally {
                node.stopSubscriptions()
            }
        }

    @Test
    fun `WebFlux emits state=unavailable only on node lifecycle 503 refusals when routeHint is enabled`(): Unit =
        runBlocking {
            val enabled = HttpNode(options = WowHttpOptions(routeHint = true))
            enabled.gateway.standby = true
            val standby = enabled.post("/shop/cart/c-s/open-cart", """{"note":"s"}""")
            standby.status.assert().isEqualTo(503)
            standby.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("1")
            standby.headers.getFirst(RoutingHintSlot.HEADER).assert().isEqualTo(RoutingHintSlot.UNAVAILABLE_VALUE)

            // Internal port never emits state=unavailable even on standby with routeHint=true.
            val internalStandby = postInternalCall(enabled)
            internalStandby.status.assert().isEqualTo(503)
            internalStandby.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()

            // Transient storage 503 must NOT emit state=unavailable.
            enabled.gateway.standby = false
            enabled.unavailable = true
            val storageDown = enabled.post(
                "/shop/cart/c-db/open-cart",
                """{"note":"db"}""",
                headers = mapOf(WowHeaders.WAIT to "committed"),
            )
            storageDown.status.assert().isEqualTo(503)
            storageDown.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()

            // Node closing 503 emits state=unavailable.
            enabled.unavailable = false
            enabled.gateway.close(1.seconds)
            val closing = enabled.post("/shop/cart/c-c/open-cart", """{"note":"c"}""")
            closing.status.assert().isEqualTo(503)
            closing.headers.getFirst(RoutingHintSlot.HEADER).assert().isEqualTo(RoutingHintSlot.UNAVAILABLE_VALUE)

            // Disabled by default: standby 503 carries no Wow-Route-Hint.
            val disabled = HttpNode(options = WowHttpOptions())
            disabled.gateway.standby = true
            val standbyOff = disabled.post("/shop/cart/c-off/open-cart", """{"note":"off"}""")
            standbyOff.status.assert().isEqualTo(503)
            standbyOff.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()
        }

    @Test
    fun `WebFlux omits Wow-Route-Hint by default when routeHint is disabled`() {
        val node = HttpNode(
            options = WowHttpOptions(),
            router = forwardingRouter(AtomicBoolean(true)),
        )
        val answer = node.post(
            "/shop/cart/c-off/open-cart",
            """{"note":"off"}""",
            headers = mapOf(WowHeaders.WAIT to "committed"),
        )
        answer.status.assert().isEqualTo(200)
        answer.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()
    }

    @Test
    fun `isNodeUnavailable matches only node lifecycle refusal codes`() {
        val ref = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")
        val fn = FunctionInfo(FunctionKind.COMMAND, CONTEXT, "cart", "OpenCart")
        fun resultWith(code: String?): CommandResult = CommandResult(
            commandId = "cmd-1",
            requestId = "req-1",
            correlationId = "corr-1",
            ref = ref,
            hop = Hop.accepted(CONTEXT),
            function = fn,
            status = if (code == null) CommandResult.Status.SUCCEEDED else CommandResult.Status.FAILED,
            signalTime = 0L,
            error = code?.let { ErrorInfo(it, "msg") },
        )

        CommandHandler.isNodeUnavailable(resultWith(FrameworkCodes.NODE_STANDBY)).assert().isTrue()
        CommandHandler.isNodeUnavailable(resultWith(FrameworkCodes.NODE_STARTING)).assert().isTrue()
        CommandHandler.isNodeUnavailable(resultWith(FrameworkCodes.NODE_CLOSING)).assert().isTrue()
        CommandHandler.isNodeUnavailable(resultWith(FrameworkCodes.STORAGE_UNAVAILABLE)).assert().isFalse()
        CommandHandler.isNodeUnavailable(resultWith(null)).assert().isFalse()
    }

    @Test
    fun `FastCommandHandler has full parity with WebFlux for direct and custom caller paths`(): Unit = runBlocking {
        verifyFastPath(routeHint = true, useDirectCaller = true)
        verifyFastPath(routeHint = true, useDirectCaller = false)
        verifyFastPath(routeHint = false, useDirectCaller = true)
    }

    private fun postInternalCall(node: HttpNode): Answer {
        val internalRouter = callRoutes(
            node.manifest,
            node.gateway,
            DeclaredServices.resolver(TENANT),
            options = WowHttpOptions(routeHint = true),
        )
        val internalClient = WebTestClient.bindToRouterFunction(internalRouter).build()
        val ownCall = CallContext(
            "call-hint-1",
            TENANT,
            Scope("alice"),
            Causation("root-1", "basket/acme/alice@1"),
            Operator("alice", TENANT),
        )
        return internalClient.post()
            .uri("/shop/cart/c-1/add-item")
            .header(WowHeaders.SERVICE, "order-service")
            .header(WowHeaders.CALL, CallHeaders.format(ownCall))
            .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
            .bodyValue("""{"sku":"clip"}""")
            .answer()
    }

    private suspend fun verifyFastPath(routeHint: Boolean, useDirectCaller: Boolean) {
        val forwarded = AtomicBoolean(true)
        val options = WowHttpOptions(routeHint = routeHint)
        val node = HttpNode(
            options = options,
            subscriptions = listOf(snapshotSubscription()),
            router = forwardingRouter(forwarded),
        )
        node.startSubscriptions()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fastHits = AtomicInteger()
        val server = startFastServer(node, options, scope, useDirectCaller, fastHits)
        try {
            val client = WebTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:${server.port()}")
                .responseTimeout(Duration.ofSeconds(10))
                .build()
            assertFastSuccessAndFallbackCases(client, node, forwarded, routeHint)
            assertFastUnavailableCases(client, node, routeHint)
            fastHits.get().assert().isEqualTo(7)
        } finally {
            server.disposeNow()
            scope.cancel()
            node.stopSubscriptions()
        }
    }

    private fun assertFastSuccessAndFallbackCases(
        client: WebTestClient,
        node: HttpNode,
        forwarded: AtomicBoolean,
        routeHint: Boolean,
    ) {
        val committed = postFast(client, "/shop/cart/fc-1/open-cart", """{"note":"fast"}""", wait = "committed")
        committed.status.assert().isEqualTo(200)
        committed.headers.getFirst(RoutingHintSlot.HEADER).assert()
            .isEqualTo(if (routeHint) expectedHint("fc-1") else null)

        val snapshot = postFast(client, "/shop/cart/fc-1/add-item", """{"sku":"cup"}""")
        snapshot.status.assert().isEqualTo(200)
        snapshot.body!!["hop"]["stage"].asString().assert().isEqualTo("handled")
        snapshot.body["hop"]["subscription"].asString().assert().isEqualTo(SystemSubscriptions.SNAPSHOT)
        snapshot.headers.getFirst(RoutingHintSlot.HEADER).assert()
            .isEqualTo(if (routeHint) expectedHint("fc-1") else null)

        forwarded.set(false)
        val local = postFast(client, "/shop/cart/fc-1/add-item", """{"sku":"tea"}""", wait = "committed")
        local.status.assert().isEqualTo(200)
        local.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()

        forwarded.set(true)
        val accepted = postFast(client, "/shop/cart/fc-1/add-item", """{"sku":"mug"}""", wait = "accepted")
        accepted.status.assert().isEqualTo(202)
        accepted.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()

        val failed = postFast(client, "/shop/cart/fc-missing/checkout", "{}", wait = "committed")
        failed.status.assert().isEqualTo(404)
        failed.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()
        node.gateway.standby.assert().isFalse()
    }

    private fun assertFastUnavailableCases(client: WebTestClient, node: HttpNode, routeHint: Boolean) {
        node.gateway.standby = true
        val standby = postFast(client, "/shop/cart/fc-standby/open-cart", """{"note":"s"}""", wait = "committed")
        standby.status.assert().isEqualTo(503)
        standby.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isEqualTo("1")
        standby.headers.getFirst(RoutingHintSlot.HEADER).assert()
            .isEqualTo(if (routeHint) RoutingHintSlot.UNAVAILABLE_VALUE else null)

        node.gateway.standby = false
        node.unavailable = true
        val storageDown = postFast(client, "/shop/cart/fc-db/open-cart", """{"note":"db"}""", wait = "committed")
        storageDown.status.assert().isEqualTo(503)
        storageDown.headers.getFirst(RoutingHintSlot.HEADER).assert().isNull()
        node.unavailable = false
    }

    private fun postFast(client: WebTestClient, path: String, body: String, wait: String? = null): Answer =
        client.post()
            .uri(path)
            .header("X-User", "alice")
            .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
            .apply { if (wait != null) header(WowHeaders.WAIT, wait) }
            .bodyValue(body)
            .answer()

    private fun startFastServer(
        node: HttpNode,
        options: WowHttpOptions,
        scope: CoroutineScope,
        useDirectCaller: Boolean,
        fastHits: AtomicInteger,
    ) = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .route { routes ->
            val adapter = ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(node.routes))
            val fast = FastCommandHandler(
                manifest = node.manifest,
                gateway = node.gateway,
                callerResolver = headerCallers,
                options = options,
                scope = scope,
                directCaller = if (useDirectCaller) {
                    { headers ->
                        headers.get("X-User")?.let { user ->
                            Caller(tenantId = TENANT, scope = Scope(user), subject = user)
                        }
                    }
                } else {
                    null
                },
                fallback = { req, res -> adapter.apply(req, res) },
            )
            routes.route(
                { req -> fast.matches(req) },
                { req, res ->
                    fastHits.incrementAndGet()
                    fast.handle(req, res)
                },
            )
            routes.route({ true }, { req, res -> adapter.apply(req, res) })
        }
        .bindNow()
}
