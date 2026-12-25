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

import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.send
import me.ahoo.wow.api.client.stream
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.NodeRouteCommandNames
import me.ahoo.wow.spi.call.RouteCallRequests
import me.ahoo.wow.spi.call.requestIdOf
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A service route's handler is given the caller the edge authenticated, and the tenant and scope its call acts in
 * beside it (#7526). A command it sends acts there as that caller: admission records the caller as the operator, in
 * its own tenant, acting elsewhere, and asks the caller itself whether it may act there, as for the same command on
 * the command route under the same `Wow-Scope`. Its reads act in that tenant and scope as the caller, as they did.
 * Through #7526 the handler was given the caller rewritten into the target, so its commands recorded an operator of
 * the target's tenant acting in its own scope, and passed the platform tenant's backstop (#7346).
 */
class ServiceRouteCommandsTest {
    /** The callers (and targets, when named) a reading handler runs its queries as. */
    private val readers = CopyOnWriteArrayList<Pair<Caller, TargetScope?>>()
    private val queryApi = object : QueryApi {
        override fun of(caller: Caller): Queries = mockk<Queries>(relaxed = true).also { readers += caller to null }
        override fun of(caller: Caller, target: TargetScope): Queries =
            mockk<Queries>(relaxed = true).also { readers += caller to target }
    }

    /** The node's own command client, over the gateway of the node [of] gives, as the host gives its service routes one. */
    private class NodeCommands(private val of: () -> HttpNode) : CommandClient {
        private val client get() = InProcessCommandClient(of().gateway)
        override fun of(caller: Caller): CommandClient = client.of(caller)
        override suspend fun send(request: CommandRequest<*>): CommandResult = client.send(request)
        override suspend fun wait(request: CommandRequest<*>): CommandResult = client.wait(request)
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = client.stream(request)
    }

    private val manifest: Manifest = cartManifest().let { manifest ->
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(
                context.copyWith(
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "relay",
                            route = RouteManifest("POST", "/$CONTEXT/relay/{how}/{id}"),
                        ),
                        ServiceRouteManifest(name = "read", route = RouteManifest("GET", "/$CONTEXT/read")),
                        ServiceRouteManifest(name = "pair", route = RouteManifest("POST", "/$CONTEXT/pair")),
                        ServiceRouteManifest(name = "add", route = RouteManifest("POST", "/$CONTEXT/add/{how}")),
                    ),
                ),
            ),
        )
    }

    /** What a handler sees of its call: the caller's own tenant and owner, and the tenant and owner the call acts in. */
    private fun RouteCall.seen() = mapOf(
        "caller" to caller.tenantId,
        "callerOwner" to caller.scope.ownerId,
        "tenant" to tenantId,
        "owner" to scope.ownerId,
    )

    /** A service identity of another tenant, which may not act across scopes. */
    private val billing = Caller.ofService("billing", "ops")

    private val handlers = listOf(
        handler("relay") { call, request ->
            val id = request.path("id", String::class)
            when (request.path("how", String::class)) {
                // A client of the handler's own caller, as a relay builds one.
                "as-caller" -> call.commands.of(call.caller).wait(AddItem("pear"), id)
                // A client of another caller.
                "as-service" -> call.commands.of(billing).wait(AddItem("date"), id)
                // A request that names a tenant of its own, and no scope.
                "elsewhere" -> call.commands.wait(AddItem("fig"), id) { targetTenant("third") }
                // A request that names its caller's own tenant alone.
                "own-tenant" -> call.commands.wait(AddItem("kiwi"), id) { targetTenant(call.caller.tenantId) }
                // A request that names a request id of its own.
                "named" -> call.commands.wait(AddItem("plum"), id) { requestId("business-1") }
                else -> call.commands.wait(AddItem("apple"), id)
            }
            call.seen()
        },
        handler("read") { call, _ -> call.queries.let { call.seen() } },
        // Two commands, to two carts; the first call fails between them when [failBetween] says so.
        handler("pair") { call, _ ->
            call.commands.wait(AddItem("apple"), "c-1")
            check(!failBetween.getAndSet(false)) { "The call failed after its first command." }
            call.commands.wait(AddItem("pear"), "c-2")
            call.seen()
        },
        // An item for the open cart, which the handler finds and names, or leaves to [finder].
        handler("add") { call, request ->
            val cart = openCart.takeIf { request.path("how", String::class) == "named" }
            val result = call.commands.wait(AddItem("apple"), cart)
            mapOf("cart" to result.ref.id, "duplicate" to result.duplicate)
        },
    )

    /** Whether the next call of `pair` fails between its two commands. */
    private val failBetween = AtomicBoolean()

    /** The cart a query for the caller's open cart finds now, for the handler of `add` or for [finder]; null for none. */
    @Volatile
    private var openCart: String? = "c-1"

    /** Sends an [AddItem] whose request names no cart to the open one, and rejects it when none is. */
    private val finder = object : CommandTransformer {
        override val input = CommandType("$CONTEXT.cart.AddItem", AddItem::class.java)

        override suspend fun transform(input: CommandInput): CommandTarget {
            val cart = input.aggregateId ?: openCart ?: reject("none-open", "No cart is open.")
            return CommandTarget(input.type, input.body, cart, input.headers)
        }
    }

    private fun handler(name: String, handle: suspend (RouteCall, RouteRequest) -> Any?) = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = name
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? = handle(call, request)
    }

    /** A node of [tenants] serving [handlers], whose commands go through its own client. */
    private fun nodeOf(
        tenants: TenantPolicy = TenantPolicy.CALLERS,
        callers: CallerResolver = headerCallers,
        transformers: List<CommandTransformer> = emptyList(),
    ): HttpNode {
        lateinit var built: HttpNode
        built = HttpNode(
            manifest = manifest,
            tenants = tenants,
            callers = callers,
            transformers = transformers,
            serviceRoutes = ServiceRoutes(handlers, commands = NodeCommands { built }, queries = queryApi),
        )
        return built
    }

    private val node: HttpNode = nodeOf()

    /** `alice` of [TENANT], who may act across scopes, naming another tenant's owner `bob` in `Wow-Scope`. */
    private val elsewhere = mapOf("X-Admin" to "true", WowHeaders.SCOPE to "tenant=\"other\", owner=\"bob\"")

    /** The target [elsewhere] names. */
    private val bobOfOther = TargetScope.of("other", Scope("bob"))

    private fun Command<*>.where() = listOf(ref.tenantId, scope.ownerId)

    private fun Command<*>.recorded() = operator!!.let { listOf(it.id, it.tenantId, it.actedElsewhere) }

    @Test
    fun `a command a handler sends under Wow-Scope records the authenticated caller, acting elsewhere, as the command route does`() {
        val routed = node.post("/$CONTEXT/relay/plain/c-1", null, headers = elsewhere)
        routed.status.assert().describedAs(routed.body.toString()).isEqualTo(200)
        // The handler is given the caller in its own tenant, and the target beside it.
        routed.body!!["caller"].asString().assert().isEqualTo(TENANT)
        routed.body["tenant"].asString().assert().isEqualTo("other")
        routed.body["owner"].asString().assert().isEqualTo("bob")
        node.post("/$CONTEXT/cart/c-2/add-item", """{"sku":"apple"}""", headers = elsewhere).status
            .assert().isEqualTo(200)
        val (viaRoute, direct) = node.commands.toList()
        viaRoute.where().assert().isEqualTo(listOf("other", "bob"))
        viaRoute.recorded().assert().isEqualTo(listOf("alice", TENANT, true))
        viaRoute.recorded().assert().isEqualTo(direct.recorded())
        viaRoute.where().assert().isEqualTo(direct.where())
    }

    @Test
    fun `a command a handler sends without Wow-Scope acts as its caller in its own tenant and scope, as the command route's`() {
        val routed = node.post("/$CONTEXT/relay/plain/c-1", null)
        routed.status.assert().describedAs(routed.body.toString()).isEqualTo(200)
        routed.body!!["tenant"].asString().assert().isEqualTo(TENANT)
        node.post("/$CONTEXT/cart/c-2/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        val (viaRoute, direct) = node.commands.toList()
        viaRoute.where().assert().isEqualTo(listOf(TENANT, "alice"))
        viaRoute.recorded().assert().isEqualTo(listOf("alice", TENANT, false))
        viaRoute.recorded().assert().isEqualTo(direct.recorded())
        viaRoute.where().assert().isEqualTo(direct.where())
    }

    @Test
    fun `a client of another caller sends in that caller's own tenant and scope, not in the call's target`() {
        val routed = node.post("/$CONTEXT/relay/as-service/c-1", null, headers = elsewhere)
        routed.status.assert().describedAs(routed.body.toString()).isEqualTo(200)
        val sent = node.commands.single()
        // The target was the call's caller's to name, not the service's: it acts where it would anywhere else.
        sent.where().assert().isEqualTo(listOf("ops", null))
        sent.recorded().assert().isEqualTo(listOf(billing.subject, "ops", false))
    }

    @Test
    fun `a client of the handler's caller, or a request naming a tenant alone, still acts in the call's scope`() {
        node.post("/$CONTEXT/relay/as-caller/c-1", null, headers = elsewhere).status.assert().isEqualTo(200)
        node.post("/$CONTEXT/relay/elsewhere/c-2", null, headers = elsewhere).status.assert().isEqualTo(200)
        val (asCaller, named) = node.commands.toList()
        asCaller.where().assert().isEqualTo(listOf("other", "bob"))
        asCaller.recorded().assert().isEqualTo(listOf("alice", TENANT, true))
        // The tenant the request names replaces the call's; the scope it leaves out is the call's, not the caller's.
        named.where().assert().isEqualTo(listOf("third", "bob"))
        named.recorded().assert().isEqualTo(listOf("alice", TENANT, true))
    }

    /**
     * A request naming its caller's own tenant alone (#7564) acts in the call's scope with the caller's own tenant. That
     * tenant is written beside the call's scope only where the call's target holds it there: then the request is
     * answered as the call's own target is, and a type fixed to another tenant refuses it (C). Otherwise it is left
     * unwritten, so a fixed type is in its fixed tenant, as on `main`.
     */
    @Test
    fun `a request naming its caller's own tenant alone acts in the call's scope, and a fixed type is in its tenant`() {
        val bob = mapOf("X-Admin" to "true", WowHeaders.SCOPE to "owner=\"bob\"")
        node.post("/$CONTEXT/relay/own-tenant/c-1", null, headers = bob).status.assert().isEqualTo(200)
        node.post("/$CONTEXT/relay/own-tenant/c-2", null, headers = elsewhere).status.assert().isEqualTo(200)
        val (inScope, overOther) = node.commands.toList()
        inScope.where().assert().isEqualTo(listOf(TENANT, "bob"))
        inScope.recorded().assert().isEqualTo(listOf("alice", TENANT, true))
        // The tenant the request names, its own, replaces the call's; the scope is the call's.
        overOther.where().assert().isEqualTo(listOf(TENANT, "bob"))
        overOther.recorded().assert().isEqualTo(listOf("alice", TENANT, true))
        val fixed = nodeOf(TenantPolicy.fixed(mapOf(cartType to "warehouse")))
        val routed = fixed.post("/$CONTEXT/relay/own-tenant/c-1", null, headers = bob)
        routed.status.assert().describedAs(routed.body.toString()).isEqualTo(200)
        // In a call of another tenant too: the caller's own tenant is not the call's, so it is not written.
        val routedOverOther = fixed.post("/$CONTEXT/relay/own-tenant/c-3", null, headers = elsewhere)
        routedOverOther.status.assert().describedAs(routedOverOther.body.toString()).isEqualTo(200)
        val (sent, sentOverOther) = fixed.commands.toList()
        for (command in listOf(sent, sentOverOther)) {
            command.where().assert().isEqualTo(listOf("warehouse", "bob"))
            command.recorded().assert().isEqualTo(listOf("alice", TENANT, true))
        }
        // A call that writes the caller's own tenant beside its scope: the request is answered as the call's own
        // target is, refused by the fixed type as a request naming nothing is (C).
        val bobOfAcme = mapOf("X-Admin" to "true", WowHeaders.SCOPE to "tenant=\"$TENANT\", owner=\"bob\"")
        for (how in listOf("own-tenant", "plain")) {
            val refused = fixed.post("/$CONTEXT/relay/$how/c-2", null, headers = bobOfAcme)
            refused.body!!["code"].asString().assert().describedAs(how).isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        }
        fixed.commands.toList().assert().containsExactly(sent, sentOverOther)
    }

    @Test
    fun `a command a handler sends into the platform tenant for a caller of another is refused as the command route refuses it`() {
        val platform = mapOf("X-Admin" to "true", WowHeaders.SCOPE to "tenant=\"(platform)\"")
        val direct = node.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"apple"}""", headers = platform)
        direct.status.assert().isEqualTo(403)
        direct.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        val routed = node.post("/$CONTEXT/relay/plain/c-1", null, headers = platform)
        routed.status.assert().describedAs(routed.body.toString()).isEqualTo(403)
        routed.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        routed.body["detail"].asString().assert().isEqualTo(direct.body["detail"].asString())
        node.commands.assert().isEmpty()
    }

    @Test
    fun `a command a handler sends into a platform target the service reserves is refused for a caller of another tenant`() {
        val reserved = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val node = nodeOf(TenantPolicy.CALLERS.withReserved(listOf(reserved)))
        // alice of acme may not act across scopes, but names the target the service reserves.
        val platform = mapOf(WowHeaders.SCOPE to "tenant=\"(platform)\", owner=\"(system)\"")
        val direct = node.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"apple"}""", headers = platform)
        direct.status.assert().isEqualTo(403)
        direct.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        val routed = node.post("/$CONTEXT/relay/plain/c-1", null, headers = platform)
        routed.status.assert().describedAs(routed.body.toString()).isEqualTo(403)
        routed.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        routed.body["detail"].asString().assert().isEqualTo(direct.body["detail"].asString())
        node.commands.assert().isEmpty()
    }

    @Test
    fun `every way a handler sends takes the call's target, and a request's own scope replaces the call's`() {
        val sent = CopyOnWriteArrayList<Pair<Caller?, CommandRequest<*>>>()
        val ids = CopyOnWriteArrayList<String?>()
        val recording = HttpNode(
            manifest = manifest,
            serviceRoutes = ServiceRoutes(
                handlers.filter { it.name != "relay" } + sender,
                commands = RecordingClient(sent, ids),
                queries = queryApi,
            ),
        )
        listOf("send", "wait", "stream", "scoped").forEach { how ->
            recording.post("/$CONTEXT/relay/$how/c-1", null, headers = elsewhere + (WowHeaders.REQUEST_ID to "r-$how"))
                .status.assert().describedAs(how).isEqualTo(200)
        }
        // Each takes the id its call derives, which the client reads where it sends (#8973).
        ids.assert().containsExactly(
            routeId("relay", "r-send", "c-1", target = bobOfOther),
            routeId("relay", "r-wait", "c-1", target = bobOfOther),
            routeId("relay", "r-stream", "c-1", target = bobOfOther),
            routeId("relay", "r-scoped", "c-1", target = bobOfOther, own = TargetScope.of(scope = Scope("carol"))),
        )
        sent.map { (caller, _) -> caller?.tenantId to caller?.subject }.distinct().assert()
            .containsExactly(TENANT to "alice")
        sent.map { (_, request) -> request.targetScope.let { listOf(it?.tenantId, it?.scope?.ownerId) } }.assert()
            .containsExactly(
                listOf("other", "bob"),
                listOf("other", "bob"),
                listOf("other", "bob"),
                listOf("other", "carol"),
            )
    }

    /** `relay` sending through each of the client's calls, and with a scope of the request's own. */
    private val sender = handler("relay") { call, request ->
        val id = request.path("id", String::class)
        when (request.path("how", String::class)) {
            "send" -> call.commands.send(AddItem("kiwi"), id)
            "stream" -> call.commands.stream(AddItem("lime"), id).toList()
            "scoped" -> call.commands.wait(AddItem("plum"), id) { targetScope(TargetScope.of(scope = Scope("carol"))) }
            else -> call.commands.wait(AddItem("pear"), id)
        }
        call.seen()
    }

    /**
     * A client that answers nothing and keeps each request it is given, with the caller it sends as, in [sent], and the
     * request id a Wow client would send it under in [ids].
     */
    private class RecordingClient(
        private val sent: MutableList<Pair<Caller?, CommandRequest<*>>>,
        private val ids: MutableList<String?>,
        private val caller: Caller? = null,
    ) : CommandClient {
        override fun of(caller: Caller): CommandClient = RecordingClient(sent, ids, caller)
        override suspend fun send(request: CommandRequest<*>): CommandResult = record(request)
        override suspend fun wait(request: CommandRequest<*>): CommandResult = record(request)
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = flow { emit(record(request)) }

        private suspend fun record(request: CommandRequest<*>): CommandResult {
            sent += caller to request
            ids += currentCoroutineContext().requestIdOf(request)
            return mockk(relaxed = true)
        }
    }

    /**
     * A route called again with the request id of a call whose answer was lost (`retry: 'same-request'`) sends its
     * command under the same request id, so the aggregate answers the repeat with the first commit and does not decide
     * it again, even after another request changed the aggregate in between (#8973).
     */
    @Test
    fun `a route called again with the same request id does not decide its command twice`() {
        val first = node.post("/$CONTEXT/relay/plain/c-1", null, headers = mapOf(WowHeaders.REQUEST_ID to "r-1"))
        first.status.assert().describedAs(first.body.toString()).isEqualTo(200)
        node.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"apple"}""", headers = mapOf(WowHeaders.REQUEST_ID to "s-1"))
            .status.assert().isEqualTo(200)
        val again = node.post("/$CONTEXT/relay/plain/c-1", null, headers = mapOf(WowHeaders.REQUEST_ID to "r-1"))
        again.status.assert().describedAs(again.body.toString()).isEqualTo(200)
        node.commands.map { (it.body as AddItem).sku }.assert().containsExactly("apple", "apple")
        // The route's command took the id derived from the call, under the framework's namespace.
        node.commands.first().requestId.assert().isEqualTo(routeId("relay", "r-1", "c-1"))
    }

    private val routeNames by lazy {
        NodeRouteCommandNames(ModelRegistry(listOf(cartModel)), ContractDirectory(manifest))
    }

    /**
     * The id the call [requestId] of [route] by [subject], acting in [target], derives for its [index]-th `AddItem` to
     * one target. That `AddItem` names the cart [cart], or no cart when [cart] is null, and [own] as its target scope.
     */
    @Suppress("LongParameterList")
    private fun routeId(
        route: String,
        requestId: String,
        cart: String?,
        index: Int = 0,
        subject: String = "alice",
        target: TargetScope? = null,
        own: TargetScope? = null,
    ) = RouteCallRequests.requestIdOf(
        "$CONTEXT.$route",
        TENANT,
        subject,
        target,
        requestId,
        CommandRequest.of(AddItem("any"), cart, targetScope = own),
        index,
        routeNames,
    )

    private val r2 = mapOf(WowHeaders.REQUEST_ID to "r-2")

    @Test
    fun `a call's commands take one id each, and a retry after the first committed decides only the second`() {
        failBetween.set(true)
        val failed = node.post("/$CONTEXT/pair", null, headers = r2)
        failed.status.assert().describedAs(failed.body.toString()).isEqualTo(500)
        val again = node.post("/$CONTEXT/pair", null, headers = r2)
        again.status.assert().describedAs(again.body.toString()).isEqualTo(200)
        node.commands.map { (it.body as AddItem).sku }.assert().containsExactly("apple", "pear")
        node.commands.map { it.requestId }.assert()
            .containsExactly(routeId("pair", "r-2", "c-1"), routeId("pair", "r-2", "c-2"))
        // Called once more, both are the duplicates they are.
        node.post("/$CONTEXT/pair", null, headers = r2).status.assert().isEqualTo(200)
        node.commands.size.assert().isEqualTo(2)
    }

    /**
     * Calls `add` under one request id, as a caller whose answer was lost does again, asserts that it answers [cart]
     * (any when null) and [duplicate], and returns the cart it answers.
     */
    private fun HttpNode.add(how: String, cart: String?, duplicate: Boolean): String {
        val answer = post("/$CONTEXT/add/$how", null, headers = mapOf(WowHeaders.REQUEST_ID to "r-6"))
        answer.status.assert().describedAs(answer.body.toString()).isEqualTo(200)
        val answered = answer.body!!["cart"].asString()
        answered.assert().isEqualTo(cart ?: answered)
        answer.body["duplicate"].asBoolean().assert().isEqualTo(duplicate)
        return answered
    }

    /** The commits in the log of [cart]. */
    private fun HttpNode.commits(cart: String): Int =
        runBlocking { log.read(cartType.ref(TENANT, cart), 1, Int.MAX_VALUE).toList() }.size

    /**
     * The condition of a retry (#10899): the id holds the aggregate the request names, which alone tells a call's
     * commands to several aggregates apart in any order, so a handler whose query finds another one at the retry sends
     * another request.
     */
    @Test
    fun `a retry whose handler finds another aggregate by its query commits there too`() {
        node.add("named", cart = "c-1", duplicate = false)
        openCart = "c-2"
        node.add("named", cart = "c-2", duplicate = false)
        node.commands.map { it.requestId }.assert()
            .containsExactly(routeId("add", "r-6", "c-1"), routeId("add", "r-6", "c-2"))
        listOf("c-1", "c-2").map { node.commits(it) }.assert().containsExactly(1, 1)
    }

    /** Naming none and naming the cart that made are two ids too, so the one cart commits twice (#10899). */
    @Test
    fun `a retry whose handler finds the aggregate its first call created commits on it twice`() {
        openCart = null
        val created = node.add("named", cart = null, duplicate = false)
        openCart = created
        node.add("named", cart = created, duplicate = false)
        node.commands.map { it.requestId }.assert()
            .containsExactly(routeId("add", "r-6", cart = null), routeId("add", "r-6", created))
        node.commands.map { it.ref.id }.assert().containsExactly(created, created)
        node.commits(created).assert().isEqualTo(2)
    }

    @Test
    fun `a retry whose handler finds the same aggregate by its query is answered as a duplicate`() {
        node.add("named", cart = "c-1", duplicate = false)
        node.add("named", cart = "c-1", duplicate = true)
        node.commands.single().requestId.assert().isEqualTo(routeId("add", "r-6", "c-1"))
        node.commits("c-1").assert().isEqualTo(1)
    }

    /** A request that names no aggregate keeps its id, so admission answers its retry from the first commit (#10876). */
    @Test
    fun `a retry that leaves its aggregate to a transformer is a duplicate, though the transformer finds another or none`() {
        val node = nodeOf(transformers = listOf(finder))
        node.add("unaddressed", cart = "c-1", duplicate = false)
        listOf("c-2", null).forEach { now ->
            openCart = now
            node.add("unaddressed", cart = "c-1", duplicate = true)
        }
        node.commands.single().requestId.assert().isEqualTo(routeId("add", "r-6", cart = null))
        listOf("c-1", "c-2").map { node.commits(it) }.assert().containsExactly(1, 0)
    }

    @Test
    fun `a command sent as another caller takes the call's id, not one of the caller it is sent as`() {
        repeat(2) {
            val r3 = mapOf(WowHeaders.REQUEST_ID to "r-3")
            val routed = node.post("/$CONTEXT/relay/as-service/c-1", null, headers = r3)
            routed.status.assert().describedAs(routed.body.toString()).isEqualTo(200)
        }
        node.commands.single().requestId.assert().isEqualTo(routeId("relay", "r-3", "c-1"))
    }

    @Test
    fun `a request id the handler names wins, and a call without Wow-Request-Id derives a new id each time`() {
        node.post("/$CONTEXT/relay/named/c-1", null, headers = mapOf(WowHeaders.REQUEST_ID to "r-4")).status
            .assert().isEqualTo(200)
        repeat(2) { node.post("/$CONTEXT/relay/plain/c-2", null).status.assert().isEqualTo(200) }
        val (named, first, second) = node.commands.toList()
        named.requestId.assert().isEqualTo("business-1")
        first.requestId.assert().isNotEqualTo(second.requestId)
    }

    @Test
    fun `another caller, or another route, sending the same request id derives another id`() {
        val r5 = mapOf(WowHeaders.REQUEST_ID to "r-5", "X-Admin" to "true")
        node.post("/$CONTEXT/relay/plain/c-1", null, headers = r5).status.assert().isEqualTo(200)
        node.post("/$CONTEXT/relay/plain/c-6", null, user = "bob", headers = r5).status.assert().isEqualTo(200)
        node.commands.map { it.requestId }.assert()
            .containsExactly(routeId("relay", "r-5", "c-1"), routeId("relay", "r-5", "c-6", subject = "bob"))
        routeId("relay", "r-5", "c-1").assert().isNotEqualTo(routeId("pair", "r-5", "c-1"))
    }

    /**
     * A caller with no subject is not told apart from another: a call of the anonymous caller derives no id, so two
     * such callers sending one request id are each decided, and neither is answered with the other's commit.
     */
    @Test
    fun `a caller with no subject derives no id, and each call of it is decided`() {
        // A caller the application resolves with no subject: its tenant and scope alone.
        val node = nodeOf(callers = { Caller(tenantId = TENANT, scope = Scope("alice")) })
        repeat(2) {
            val routed = node.post("/$CONTEXT/relay/plain/c-1", null, headers = r2)
            routed.status.assert().describedAs(routed.body.toString()).isEqualTo(200)
        }
        node.commands.size.assert().isEqualTo(2)
        node.commands.none { it.requestId.startsWith("wow:") }.assert().isTrue()
    }

    @Test
    fun `a handler is given its caller in its own tenant and scope, and the call's tenant and scope beside it`() {
        val elsewhereCall = node.get("/$CONTEXT/read", headers = elsewhere).body!!
        elsewhereCall["caller"].asString().assert().isEqualTo(TENANT)
        elsewhereCall["callerOwner"].asString().assert().isEqualTo("alice")
        elsewhereCall["tenant"].asString().assert().isEqualTo("other")
        elsewhereCall["owner"].asString().assert().isEqualTo("bob")
        // Without Wow-Scope, the call acts in the caller's own.
        val ownCall = node.get("/$CONTEXT/read").body!!
        listOf("caller", "tenant").forEach { ownCall[it].asString().assert().describedAs(it).isEqualTo(TENANT) }
        listOf("callerOwner", "owner").forEach { ownCall[it].asString().assert().describedAs(it).isEqualTo("alice") }
    }

    @Test
    fun `a handler reads as its caller with the route target instead of a rewritten caller`() {
        node.get("/$CONTEXT/read", headers = elsewhere).status.assert().isEqualTo(200)
        val (reader, target) = readers.single()
        reader.subject.assert().isEqualTo("alice")
        reader.tenantId.assert().isEqualTo(TENANT)
        reader.scope.ownerId.assert().isEqualTo("alice")
        target.assert().isEqualTo(TargetScope.of("other", Scope("bob")))
        readers.clear()
        // Without Wow-Scope, in the caller's own with no target.
        node.get("/$CONTEXT/read").body!!["tenant"].asString().assert().isEqualTo(TENANT)
        readers.single().first.tenantId.assert().isEqualTo(TENANT)
        readers.single().first.scope.ownerId.assert().isEqualTo("alice")
        readers.single().second.assert().isNull()
    }
}
