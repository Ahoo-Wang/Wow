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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * An internal command (`@InternalCommand`, decision D388): the public port serves no route of it, and answers one as it
 * answers any unknown path, while the internal port's call routes send it as any command; its OpenAPI document leaves
 * it out.
 */
class InternalCommandRoutesTest {
    @InternalCommand
    data class Checkout(val note: String = "")

    private fun internalCart(commands: MutableList<Command<*>>, mounted: Boolean = false) =
        aggregate<Cart>(CONTEXT, "cart") {
            initial { Cart() }
            decide<OpenCart>(Creation.REQUIRED) { _, body ->
                commands += command
                Decision.events(CartOpened(body.note))
            }
            decide<AddItem>(Creation.ALLOWED) { _, body ->
                commands += command
                Decision.events(ItemAdded(body.sku, body.quantity))
            }
            if (mounted) {
                mount<ImportCart>()
            }
            decide<Checkout> { state, _ ->
                commands += command
                if (state.items == 0) Decision.reject(CART_EMPTY, "The cart is empty.") else Decision.NoOp
            }
            alias<Checkout>("$CONTEXT.cart.CloseCart")
            evolve<CartOpened> { note = it.note }
            evolve<ItemAdded> { items += it.quantity }
        }

    private val manifest = cartManifest(internal = setOf("Checkout"))
    private val node = HttpNode(manifest = manifest, cart = { internalCart(it) })
    private val calls = callRoutes(manifest, node.gateway, DeclaredServices.resolver(TENANT))
    private val internal: WebTestClient = WebTestClient.bindToRouterFunction(calls).build()

    /** The service's own call, a saga's. */
    private val ownCall = CallContext(
        "call-1",
        TENANT,
        Scope("alice"),
        Causation("root-1", "basket/acme/alice@2"),
        Operator("alice", TENANT),
    )

    private fun call(
        path: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        root: CallContext = ownCall,
    ): Answer = internal.post()
        .uri(path)
        .headers { http -> headers.forEach { (name, value) -> http.set(name, value) } }
        .header(WowHeaders.SERVICE, SERVICE)
        .header(WowHeaders.CALL, CallHeaders.format(root))
        .header("Content-Type", "application/json")
        .bodyValue(body)
        .answer()

    @Test
    fun `the public port should answer an internal command's route as an unknown path`() {
        node.post("/shop/cart/cart-1/add-item", """{"sku":"mug"}""").status.assert().isEqualTo(200)
        val internal = node.post("/shop/cart/cart-1/checkout", "{}")
        val unknown = node.post("/shop/cart/cart-1/no-such-command", "{}")
        internal.status.assert().isEqualTo(404)
        internal.contentType.assert().isEqualTo(unknown.contentType)
        internal.body!!.propertyNames().assert().isEqualTo(unknown.body!!.propertyNames())
        internal.body!!["detail"].asString().assert().isEqualTo("No route POST /shop/cart/cart-1/checkout.")
        node.commands.map { it.body }.assert().containsExactly(AddItem("mug"))
    }

    @Test
    fun `the internal port should send an internal command a service calls`() {
        node.post("/shop/cart/cart-1/add-item", """{"sku":"mug"}""").status.assert().isEqualTo(200)
        call("/shop/cart/cart-1/checkout", "{}").status.assert().isEqualTo(200)
        node.commands.map { it.body }.assert().containsExactly(AddItem("mug"), Checkout())
    }

    /** #7692: a call made for a caller's request is answered as the public port answers that caller. */
    @Test
    fun `the internal port should answer a caller's request for an internal command as the public port does`() {
        node.post("/shop/cart/cart-1/add-item", """{"sku":"mug"}""").status.assert().isEqualTo(200)
        val request = CallContext(
            "call-2",
            TENANT,
            Scope("alice"),
            causation = null,
            operator = Operator("alice", TENANT),
            request = CallRequest(),
        )
        val refused = call("/shop/cart/cart-1/checkout", "{}", root = request)
        val public = node.post("/shop/cart/cart-1/checkout", "{}")
        refused.status.assert().isEqualTo(404)
        refused.contentType.assert().isEqualTo(public.contentType)
        refused.body!!.propertyNames().assert().isEqualTo(public.body!!.propertyNames())
        refused.body["detail"].asString().assert().isEqualTo(public.body["detail"].asString())
        node.commands.map { it.body }.assert().containsExactly(AddItem("mug"))
    }

    /** A call [SERVICE] makes for the request of [subject], naming no causation. */
    private fun requestOf(subject: String) = CallContext(
        "call-r",
        TENANT,
        Scope("alice"),
        causation = null,
        operator = Operator(subject, TENANT),
        request = CallRequest(),
    )

    /**
     * #7692: the internal port's catch-all routes take a service's own call by a name no route of the Manifest carries.
     * A caller's request there is answered as the public port answers a path it has no route for, the 404 an internal
     * command's Manifest route gives it, and nothing runs: an internal command named by its name, its full name or a
     * former name, any other command named so, by id and with none, a system command the Manifest does not route, a
     * mounted command, and an aggregate the context does not have.
     */
    @Test
    fun `a caller's request through the catch-all routes should be the 404 of a path the public port has no route for`() {
        val mountedManifest = cartManifest(internal = setOf("Checkout"), mounted = true)
        // The mounted import, which becomes an OpenCart, as the transformed routes' own fixture has it.
        val importer = object : CommandTransformer {
            override val input = CommandType("$CONTEXT.cart.ImportCart", ImportCart::class.java)

            override suspend fun transform(input: CommandInput) = CommandTarget(
                CommandType("$CONTEXT.cart.OpenCart", OpenCart::class.java),
                OpenCart((input.body as ImportCart).legacyNote),
                input.aggregateId,
                input.headers,
            )
        }
        val mountedNode = HttpNode(
            manifest = mountedManifest,
            transformers = listOf(importer),
            mounted = true,
            cart = { internalCart(it, mounted = true) },
        )
        val routes = WebTestClient
            .bindToRouterFunction(callRoutes(mountedManifest, mountedNode.gateway, DeclaredServices.resolver(TENANT)))
            .build()
        mountedNode.post("/shop/cart/cart-1/add-item", """{"sku":"mug"}""").status.assert().isEqualTo(200)
        val paths = mapOf(
            "/shop/cart/cart-1/Checkout" to "{}",
            "/shop/cart/cart-1/shop.cart.Checkout" to "{}",
            "/shop/cart/cart-1/CloseCart" to "{}",
            "/shop/cart/cart-1/AddItem" to """{"sku":"cup"}""",
            "/shop/cart/OpenCart" to "{}",
            "/shop/cart/cart-1/wow.schedule.SetSchedule" to "{}",
            "/shop/cart/ImportCart" to "{}",
            "/shop/nothing/n-1/AddItem" to """{"sku":"cup"}""",
        )
        val answers = paths.mapValues { (path, body) ->
            routes.post().uri(path)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(WowHeaders.CALL, CallHeaders.format(requestOf("alice")))
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .answer()
        }
        answers.mapValues { it.value.status }.assert().isEqualTo(paths.mapValues { 404 })
        answers.forEach { (path, answer) ->
            answer.body!!["detail"].asString().assert().isEqualTo("No route POST $path.")
        }
        mountedNode.commands.map { it.body }.assert().containsExactly(AddItem("mug"))
    }

    /**
     * #7692: a request root naming the calling service's own subject is a caller's request, not the service's own
     * call ([CallContext.isOwn]), so it meets the public port's refusals: an internal command is its 404.
     */
    @Test
    fun `a request root naming the calling service's own subject should meet the public port's refusals`() {
        node.post("/shop/cart/cart-1/add-item", """{"sku":"mug"}""").status.assert().isEqualTo(200)
        val itself = requestOf(Caller.SERVICE_SUBJECT_PREFIX + SERVICE)
        val refused = call("/shop/cart/cart-1/checkout", "{}", root = itself)
        refused.status.assert().isEqualTo(404)
        refused.body!!["detail"].asString().assert().isEqualTo("No route POST /shop/cart/cart-1/checkout.")
        node.commands.map { it.body }.assert().containsExactly(AddItem("mug"))
    }

    /**
     * #7692: the public port has no route for an internal command, so it answers the 404 before it reads a query
     * parameter, and so does the internal port for a caller's request.
     */
    @Test
    fun `a caller's request with a query parameter to an internal command should be the 404, not malformed`() {
        val refused = call("/shop/cart/cart-1/checkout?x=1", "{}", root = requestOf("alice"))
        refused.status.assert().isEqualTo(404)
        refused.body!!["detail"].asString().assert().isEqualTo("No route POST /shop/cart/cart-1/checkout.")
        node.commands.assert().isEmpty()
    }

    /**
     * #7692, between releases: a root as the release before writes it, a causation and no request whomever it is made
     * for, is the service's own call, exempt from the three refusals the public port gives a caller's request until
     * its sender is upgraded: an internal command, an operational command no authorizer decides, and a request id in
     * the framework's namespace.
     */
    @Test
    fun `an older sender's root should be exempt from the public port's refusals`() {
        val rebuilding = HttpNode(manifest = manifest, rebuilds = true, cart = { internalCart(it) })
        val permits = CallPermits(mapOf(SERVICE to listOf(SnapshotRebuilds.REBUILD_SNAPSHOT)))
        val routes = WebTestClient
            .bindToRouterFunction(
                callRoutes(manifest, rebuilding.gateway, DeclaredServices.resolver(TENANT), permits = permits),
            )
            .build()
        rebuilding.post("/shop/cart/cart-1/add-item", """{"sku":"mug"}""").status.assert().isEqualTo(200)
        fun older(id: String) = CallHeader.encode(
            (
                """{"format":1,"commandId":"$id","tenantId":"$TENANT","ownerId":"alice",""" +
                    """"causation":{"correlationId":"$id","causationId":"$id"},""" +
                    """"operator":{"id":"alice","tenantId":"$TENANT"}}"""
                ).toByteArray(),
        )
        fun post(path: String, body: String, id: String): Answer = routes.post().uri(path)
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, older(id))
            .header(WowHeaders.REQUEST_ID, "wow:$id")
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .answer()
        val checkout = post("/shop/cart/cart-1/checkout", "{}", "older-1")
        checkout.status.assert().withFailMessage { checkout.body.toString() }.isEqualTo(200)
        val rebuild = post("/shop/cart/wow.snapshot.rebuild-snapshot", """{"ids":["cart-1"]}""", "older-2")
        rebuild.status.assert().withFailMessage { rebuild.body.toString() }.isEqualTo(200)
        rebuilding.commands.map { it.requestId }.assert().contains("wow:older-1")
    }

    /**
     * #7053: a command route takes no query parameter, on either port: one is refused, naming it, and the command does
     * not run. A misspelled parameter, or one a proxy appends to the URL (a cache-buster, a signature), is not dropped.
     */
    @Test
    fun `a command route should refuse a query parameter on either port, naming it, and not run the command`() {
        listOf(
            node.post("/shop/cart/cart-1/add-item?x=1", """{"sku":"mug"}""") to "x",
            call("/shop/cart/cart-1/checkout?_=1700000000", "{}") to "_",
        ).forEach { (refused, parameter) ->
            refused.status.assert().isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            refused.body["violations"][0]["path"].asString().assert().isEqualTo(parameter)
            refused.body["detail"].asString().assert().startsWith("'$parameter' is a query parameter")
        }
        node.commands.assert().isEmpty()
    }

    @Test
    fun `a call whose Wow-Scope does not parse should be a malformed request, as on the public port`() {
        val refused = call("/shop/cart/cart-1/checkout", "{}", mapOf(WowHeaders.SCOPE to "owner"))
        refused.status.assert().isEqualTo(400)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        node.commands.assert().isEmpty()
    }

    @Test
    fun `the public port's OpenAPI document should leave an internal command out`() {
        val paths = node.get(WowPaths.OPENAPI).body!!["paths"].propertyNames()
        paths.assert().contains("/shop/cart/{id}/add-item").doesNotContain("/shop/cart/{id}/checkout")
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
