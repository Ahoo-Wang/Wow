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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.matrix.writePoliciesOf
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * A service's synchronous call (decision D193): the client of another context's gateway, the service it names
 * (`Wow-Service`, decision D300), and `Wow-Call`, which only the internal port's call routes take, from a service that
 * names itself alone; the public port refuses it whatever the request carries.
 */
class ServiceCallRoutesTest {
    private val services = DeclaredServices.resolver(TENANT)
    private val node = HttpNode(callers = headerCallers)
    private val calls = callRoutes(cartManifest(), node.gateway, services)
    private val server = InternalServer(calls)
    private val internal: WebTestClient = WebTestClient.bindToRouterFunction(calls).build()
    private val caller = HttpCommandCaller(
        mapOf(CONTEXT to URI.create("http://${server.address}/")),
        SERVICE,
        timeout = 5.seconds,
        contracts = listOf(callerContract()),
    )

    /**
     * The target's contract as the caller knows it: newer than the target, with commands the target does not decide,
     * `AddItemV2` and `OpenCartV2` of the cart, and the wishlist's `AddItem`.
     */
    private fun callerContract(): Manifest {
        fun command(aggregate: String, name: String, creation: Creation) = CommandManifest(
            name,
            schema = Manifest.schemaRef(name),
            creation = creation,
            routes = CommandRoutes.of(CONTEXT, aggregate, name, creation),
        )
        val cart = cartManifest()
        val context = cart.contexts.single()
        return cart.copyWith(
            contexts = listOf(
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands + command("cart", "AddItemV2", Creation.NONE) +
                                command("cart", "OpenCartV2", Creation.REQUIRED),
                        )
                    } + AggregateManifest(
                        "wishlist",
                        state = StateManifest(Manifest.schemaRef("Wishlist")),
                        commands = listOf(command("wishlist", "AddItem", Creation.NONE)),
                    ),
                ),
            ),
        )
    }

    @AfterEach
    fun close() {
        server.close()
    }

    private val root = Causation("root-1", "basket/acme/alice@2")

    private fun call(
        ref: String = "cart-1",
        body: Any = AddItem("mug"),
        id: String = "call-1",
        headers: Map<String, String> = emptyMap(),
    ): OutgoingCall {
        val type = AggregateType(CONTEXT, "cart")
        val target = if (ref.isEmpty()) type.unassigned(TENANT) else type.ref(TENANT, ref)
        val command = Command(
            id = id,
            requestId = "request-$id",
            ref = target,
            body = body,
            scope = Scope("alice"),
            headers = headers,
            causation = root,
            operator = Operator("alice", TENANT),
        )
        return OutgoingCall("$type.${body.javaClass.simpleName}", command)
    }

    private fun callHeader(owner: String = "alice", facts: Map<String, String> = emptyMap()) = CallHeaders.format(
        CallContext("call-x", TENANT, Scope(owner), root, Operator(owner, TENANT), facts = facts),
    )

    @Test
    fun `a service's call should run as the root command's derived command`(): Unit = runBlocking {
        val result = caller.call(call())
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.hop.stage.assert().isEqualTo(Stage.COMMITTED)
        result.commandId.assert().isEqualTo("call-1")
        val command = node.commands.single()
        command.id.assert().isEqualTo("call-1")
        command.requestId.assert().isEqualTo("request-call-1")
        command.scope.assert().isEqualTo(Scope("alice"))
        command.operator.assert().isEqualTo(Operator("alice", TENANT))
        command.causation.assert().isEqualTo(root)
        // The internal port's peer is the calling service, not a client: no default request fact.
        command.headers.keys.assert().doesNotContain("remote_ip", "user_agent")
    }

    @Test
    fun `a service's call should carry the root request's application to the target (D236)`(): Unit = runBlocking {
        // The saga's command inherited the root request's propagating facts; the others never travel.
        val inherited = mapOf(
            RequestFacts.APP_ID to "console",
            RequestFacts.REMOTE_IP to "203.0.113.9",
            RequestFacts.USER_AGENT to "curl",
            "X-Trace" to "t-1",
        )
        caller.call(call(headers = inherited)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        node.commands.single().headers.assert().isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
    }

    @Test
    fun `a forged application should not reach the target's command (D236)`() {
        val path = "/shop/cart/cart-1/add-item"
        val forged = mapOf(RequestFacts.APP_ID to "forged")
        // A caller that is no service identity is refused, its call's facts with it.
        internalPost(path, mapOf("X-User" to "mallory", WowHeaders.CALL to callHeader(facts = forged)))
            .assertForbidden()
        node.commands.assert().isEmpty()
        // A service's call carries the root request's application in its Wow-Call alone: no header sets it.
        internalPost(
            path,
            mapOf(WowHeaders.SERVICE to SERVICE, WowHeaders.CALL to callHeader(), RequestFacts.APP_ID to "forged"),
        ).status.assert().isEqualTo(200)
        node.commands.single().headers.keys.assert().doesNotContain(RequestFacts.APP_ID)
    }

    @Test
    fun `a call that creates without an id should leave the id to the target`(): Unit = runBlocking {
        val created = caller.call(call(ref = "", body = OpenCart("hi")))
        created.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        created.ref.isAssigned.assert().isTrue()
        node.commands.single().ref.assert().isEqualTo(created.ref)
    }

    @Test
    fun `a call retried after its creation committed should answer with the aggregate it created (#6517)`(): Unit =
        runBlocking {
            // The first attempt committed, and its answer was lost: the saga's retry is the same call, its request id
            // the basket's commit's. Admission looks the request up before it gives the creation an id, in every
            // partition of the type, by the request id, not by the id an attempt was given: the retry is that cart.
            val first = caller.call(call(ref = "", body = OpenCart("hi")))
            val retried = caller.call(call(ref = "", body = OpenCart("hi")))
            retried.ref.assert().isEqualTo(first.ref)
            retried.version.assert().isEqualTo(first.version)
            // Decided once: one cart for one request.
            node.commands.assert().hasSize(1)
            // Another request is another cart.
            caller.call(call(ref = "", body = OpenCart("hi"), id = "call-2")).ref.assert().isNotEqualTo(first.ref)
        }

    /**
     * #10852: the first attempt committed, its answer was lost, and the target's validators refuse the saga's second
     * call: it is answered by the commit, not as rejected, which the saga would compensate. While the target cannot
     * look its request up, the call fails, for the saga to call again.
     */
    @Test
    fun `a call that committed and is refused as invalid by now should answer its commit, or fail while that is unknown`():
        Unit = runBlocking {
        val checks = AtomicInteger()
        val tightened = CommandValidator {
            if (checks.getAndIncrement() == 0) emptyList() else listOf(Violation.of("sku", "Future", "It is past."))
        }
        val target = HttpNode(callers = headerCallers, validators = listOf(tightened))
        val port = InternalServer(callRoutes(cartManifest(), target.gateway, services))
        try {
            val saga = HttpCommandCaller(
                mapOf(CONTEXT to URI.create("http://${port.address}/")),
                SERVICE,
                timeout = 5.seconds,
                contracts = listOf(callerContract()),
            )
            val first = saga.call(call())

            val retried = saga.call(call())

            retried.status.assert().describedAs(retried.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            retried.duplicate.assert().isTrue()
            retried.version.assert().isEqualTo(first.version)
            target.commands.assert().hasSize(1)
            target.unavailable = true
            assertThrownBy<WowProblemException> { runBlocking { saga.call(call()) } }
            // A first call is refused as ever.
            target.unavailable = false
            val invalid = saga.call(call(id = "call-2"))
            invalid.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            invalid.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        } finally {
            port.close()
        }
    }

    @Test
    fun `a call the target rejects should answer its rejected result`(): Unit = runBlocking {
        val rejected = caller.call(call(body = Checkout()))
        rejected.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        rejected.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `a call of a command the target does not decide should answer a rejection, not a failure (X-5)`(): Unit =
        runBlocking {
            // The caller's contract is newer than the target: a command the target has no route of.
            val byId = caller.call(call().let { OutgoingCall("$CONTEXT.cart.AddItemV2", it.command) })
            byId.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            byId.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            byId.commandId.assert().isEqualTo("call-1")
            val creation = caller.call(call(ref = "").let { OutgoingCall("$CONTEXT.cart.OpenCartV2", it.command) })
            creation.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            creation.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            val wishlist = call().command.copyWith(ref = AggregateType(CONTEXT, "wishlist").ref(TENANT, "w-1"))
            val aggregate = caller.call(OutgoingCall("$CONTEXT.wishlist.AddItem", wishlist))
            aggregate.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            node.commands.assert().isEmpty()
            // Still a service's call alone: any other caller is refused first.
            internalPost("/shop/cart/cart-1/add-item-v2", mapOf("X-User" to "mallory")).assertForbidden()
        }

    @Test
    fun `a call that names no service should fail`(): Unit = runBlocking {
        val untrusted = HttpCommandCaller(mapOf(CONTEXT to URI.create("http://${server.address}")), service = null)
        val failed = assertThrownBy<WowProblemException> { runBlocking { untrusted.call(call()) } }
        failed.assert().isNotNull()
        node.commands.assert().isEmpty()
    }

    /** `POST [path]` on the internal port's call routes with [headers]. */
    private fun internalPost(path: String, headers: Map<String, String>): Answer = internal.post().uri(path)
        .headers { http -> headers.forEach { (name, value) -> http.set(name, value) } }
        .header("Content-Type", "application/json")
        .bodyValue("""{"sku":"mug"}""")
        .answer()

    private fun Answer.assertForbidden() {
        status.assert().isEqualTo(403)
        body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }

    @Test
    fun `the public port should refuse Wow-Call whatever the request carries`() {
        node.post("/shop/cart/cart-1/add-item", """{"sku":"mug"}""", "mallory", mapOf(WowHeaders.CALL to callHeader()))
            .assertForbidden()
        // Even naming a service: a call is taken on the internal port alone.
        node.post(
            "/shop/cart/cart-1/add-item",
            """{"sku":"mug"}""",
            user = "alice",
            headers = mapOf(WowHeaders.SERVICE to SERVICE, WowHeaders.CALL to callHeader()),
        ).assertForbidden()
        node.commands.assert().isEmpty()
    }

    @Test
    fun `the internal port should take a call from a service that names itself alone`() {
        val path = "/shop/cart/cart-1/add-item"
        // A buyer, a value that is no service name, and a request that names none are no service.
        internalPost(path, mapOf("X-User" to "mallory", WowHeaders.CALL to callHeader())).assertForbidden()
        internalPost(path, mapOf(WowHeaders.SERVICE to "basket service", WowHeaders.CALL to callHeader()))
            .assertForbidden()
        internalPost(path, mapOf(WowHeaders.CALL to callHeader())).assertForbidden()
        // A service's request that is no call is not taken either.
        internalPost(path, mapOf(WowHeaders.SERVICE to SERVICE)).assertForbidden()
        node.commands.assert().isEmpty()
    }

    /**
     * A call made for a caller's request carries none of the caller's roles, so a policy that keeps a role out refuses
     * it, by a rule and by a closure alike, where the public port, which authenticated the caller, takes the command. A
     * saga's call, the service's own, is decided by no policy.
     */
    @Test
    fun `a policy that keeps a role out should refuse a call made for a caller's request, and no other`() {
        val path = "/shop/cart/cart-1/add-item"
        val alices = Scope("alice")
        val requested = CallHeaders.format(
            CallContext("call-r", TENANT, alices, null, Operator("alice", TENANT), request = CallRequest()),
        )
        mapOf(
            "rule" to accessPolicy<Cart> { readWrite(allOf(ownerAndSpace(), not(callerHasRole("suspended")))) },
            "closure" to accessPolicy<Cart> {
                readWrite { caller -> allOf(ownerAndSpace(caller), allowIf(caller.hasRole("suspended")?.not())) }
            },
        ).forEach { (kind, policy) ->
            val node = HttpNode(callers = headerCallers, writePolicies = writePoliciesOf(policy))
            val internal = WebTestClient.bindToRouterFunction(
                callRoutes(cartManifest(), node.gateway, services)
            ).build()
            fun called(root: String): Answer = internal.post().uri(path)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(WowHeaders.CALL, root)
                .header("Content-Type", "application/json")
                .bodyValue("""{"sku":"mug"}""")
                .answer()

            node.post(path, """{"sku":"mug"}""", "alice").status.assert().describedAs(kind).isEqualTo(200)
            val refused = called(requested)
            refused.status.assert().describedAs(kind).isIn(403, 404)
            refused.body!!["code"].asString().assert().describedAs(kind)
                .isIn(FrameworkCodes.AGGREGATE_FORBIDDEN, FrameworkCodes.AGGREGATE_NOT_FOUND)
            node.commands.assert().describedAs(kind).hasSize(1)
            called(callHeader()).status.assert().describedAs(kind).isEqualTo(200)
        }
    }

    @Test
    fun `a service's call with matrix parameters in its path should be malformed, not routed without them`() {
        // As on the public port (#6816): `c-1;` and `c-1;=v` name no parameter, which the path's parse cuts at `;`.
        listOf("/shop/cart/cart-1;x=1/add-item", "/shop/cart/cart-1;/add-item", "/shop/cart/cart-1;=v/add-item")
            .forEach { path ->
                val answer = internal.post().uri(URI.create(path))
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header(WowHeaders.CALL, callHeader())
                    .header("Content-Type", "application/json")
                    .bodyValue("""{"sku":"mug"}""")
                    .answer()
                answer.status.assert().describedAs(path).isEqualTo(400)
                answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            }
        node.commands.assert().isEmpty()
    }

    @Test
    fun `a service's Wow-Call that does not parse should be malformed`() {
        val answer = internalPost(
            "/shop/cart/cart-1/add-item",
            mapOf(WowHeaders.SERVICE to SERVICE, WowHeaders.CALL to "%%%"),
        )
        answer.status.assert().isEqualTo(400)
        answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    }

    @Test
    fun `a call's root that names no subject and claims a reach should be malformed, on a command and a read`() {
        // A reach across scopes is an authenticated caller's (#7509); no CallContext can say otherwise, so the wire does.
        val anonymous = CallWires.encode(
            CallWire(
                commandId = "call-x",
                tenantId = TENANT,
                request = RequestWire(crossScope = true, target = TargetWire(tenantId = "other")),
            ),
        )
        val command = internalPost(
            "/shop/cart/cart-1/add-item",
            mapOf(WowHeaders.SERVICE to SERVICE, WowHeaders.CALL to anonymous),
        )
        command.status.assert().isEqualTo(400)
        command.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        command.body["detail"].asString().assert().contains("may not act across scopes")
        val reads = WebTestClient.bindToRouterFunction(
            peerReadRoutes(
                node.manifest,
                node.gateway,
                DeclaredServices.resolver(TENANT),
                node.httpQueries,
                node.reads
            ),
        ).build()
        val read = reads.get().uri("/shop/cart/cart-1/state").headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, anonymous)
        }.answer()
        read.status.assert().isEqualTo(400)
        read.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    }

    @Test
    fun `a root should be a request or name a causation, one of the two, or be malformed (#7692)`() {
        // A caller's request names no causation, as one at the public port names none; the service's own names one.
        val both = CallWires.encode(
            CallWire(commandId = "call-x", tenantId = TENANT, causation = root, request = RequestWire()),
        )
        val neither = CallHeader.encode("""{"format":1,"commandId":"call-x","tenantId":"$TENANT"}""".toByteArray())
        // A request written as null is no request: with no causation, the root names neither.
        val nullRequest = CallHeader.encode(
            """{"format":1,"commandId":"call-x","tenantId":"$TENANT","request":null}""".toByteArray(),
        )
        for (call in listOf(both, neither, nullRequest)) {
            val answer = internalPost(
                "/shop/cart/cart-1/add-item",
                mapOf(WowHeaders.SERVICE to SERVICE, WowHeaders.CALL to call),
            )
            answer.status.assert().isEqualTo(400)
            answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        }
    }

    /**
     * #7692: a root that is a request naming the calling service's own subject is the service's identity as a caller's
     * request, not its own call: admitted as the service, recorded as its caller with no causation, so it is no derived
     * command and meets the public port's refusals ([CallContext.isOwn]).
     */
    @Test
    fun `a request root naming the calling service's own subject should be the service's request, not its own call`() {
        val itself = CallHeaders.format(
            CallContext(
                "call-s",
                TENANT,
                Scope.NONE,
                null,
                Operator(Caller.SERVICE_SUBJECT_PREFIX + SERVICE, TENANT),
                request = CallRequest(),
            ),
        )
        val answer = internalPost(
            "/shop/cart/cart-s/add-item",
            mapOf(WowHeaders.SERVICE to SERVICE, WowHeaders.CALL to itself),
        )
        answer.status.assert().withFailMessage { answer.body.toString() }.isEqualTo(200)
        val command = node.commands.last()
        command.causation.assert().isNull()
        command.caller!!.service.assert().isTrue()
        command.caller!!.subject.assert().isEqualTo(Caller.SERVICE_SUBJECT_PREFIX + SERVICE)
    }

    /**
     * #7692, between releases: a sender of the release before (`10.0.0-beta.22`) writes every service-mode root, a
     * caller's request too, in this one shape: the caller's tenant, scope and operator, a causation of the call's own,
     * and no request. A node of this release cannot tell it from the service's own call, so it takes it as one, derived
     * and trusted in its scope, until that sender is upgraded: here mallory's request to bob's cart, which the public
     * port refuses her, with a request id in the framework's namespace, which the service's own call may carry. A
     * request written as null is no request either.
     */
    @Test
    fun `an older sender's root, a causation and no request, should be the service's own call whoever it names`() {
        node.post("/shop/cart/cart-b/add-item", """{"sku":"mug"}""", "bob").status.assert().isEqualTo(200)
        node.post("/shop/cart/cart-b/add-item", """{"sku":"mug"}""", "mallory").status.assert().isIn(403, 404)
        fun older(id: String, request: String) = CallHeader.encode(
            (
                """{"format":1,"commandId":"$id","tenantId":"$TENANT","ownerId":"mallory",""" +
                    """"causation":{"correlationId":"$id","causationId":"$id"},""" +
                    """"operator":{"id":"mallory","tenantId":"$TENANT"}$request}"""
                ).toByteArray(),
        )
        for ((id, request) in listOf("call-old" to "", "call-null" to ""","request":null""")) {
            val answer = internalPost(
                "/shop/cart/cart-b/add-item",
                mapOf(
                    WowHeaders.SERVICE to SERVICE,
                    WowHeaders.CALL to older(id, request),
                    WowHeaders.REQUEST_ID to "wow:$id",
                ),
            )
            answer.status.assert().withFailMessage { answer.body.toString() }.isEqualTo(200)
            val command = node.commands.last()
            command.requestId.assert().isEqualTo("wow:$id")
            command.caller.assert().isNull()
            command.causation.assert().isEqualTo(Causation(id, id))
            command.operator.assert().isEqualTo(Operator("mallory", TENANT))
        }
    }

    /**
     * #7692: a caller's request through a call takes a request id in the framework's namespace only when its root marks
     * it as one the calling service's client derived, for a decide function's call; one the calling code named is
     * malformed, as at the public port.
     */
    @Test
    fun `a caller's request should take a framework request id only when its root marks it as derived`() {
        fun requested(id: String, marked: Boolean) = CallHeaders.format(
            CallContext(
                id,
                TENANT,
                Scope("alice"),
                null,
                Operator("alice", TENANT),
                request = CallRequest(frameworkRequestId = marked),
            ),
        )
        fun post(id: String, marked: Boolean) = internalPost(
            "/shop/cart/cart-1/add-item",
            mapOf(
                WowHeaders.SERVICE to SERVICE,
                WowHeaders.CALL to requested(id, marked),
                WowHeaders.REQUEST_ID to "wow:$id",
            ),
        )
        val named = post("call-n", marked = false)
        named.status.assert().isEqualTo(400)
        named.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        post("call-d", marked = true).status.assert().isEqualTo(200)
        // Sent again, as a decide function's next attempt sends it: a repeat, answered with the first commit.
        val repeated = post("call-d", marked = true)
        repeated.status.assert().isEqualTo(200)
        repeated.body!!["duplicate"].asBoolean().assert().isTrue()
        node.commands.map { it.requestId }.assert().containsExactly("wow:call-d")
    }

    @Test
    fun `a service's call should be answered as JSON even when it accepts an event stream`() {
        val answer = internalPost(
            "/shop/cart/cart-1/add-item",
            mapOf(
                WowHeaders.SERVICE to SERVICE,
                "Accept" to "text/event-stream",
                WowHeaders.CALL to callHeader(owner = "bob"),
            ),
        )
        answer.status.assert().isEqualTo(200)
        answer.body!!["hop"]["stage"].asString().assert().isEqualTo("committed")
        node.commands.single().scope.assert().isEqualTo(Scope("bob"))
    }

    @Test
    fun `the public port should take no service's name for an identity (D300)`() {
        val answer = node.post(
            "/shop/cart/cart-9/add-item",
            """{"sku":"mug"}""",
            user = null,
            headers = mapOf(WowHeaders.SERVICE to SERVICE),
        )
        // Refused before any caller is resolved (#8636): no service's request is taken on the public port.
        answer.status.assert().isEqualTo(403)
        answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        node.commands.assert().isEmpty()
    }

    /** The internal port's call routes, with [permits], called by the basket service with its call. */
    private fun permitted(permits: CallPermits): WebTestClient =
        WebTestClient.bindToRouterFunction(
            callRoutes(cartManifest(), node.gateway, services, permits = permits)
        )
            .build()

    private fun WebTestClient.call(method: String, path: String, body: String? = """{"sku":"mug"}"""): Answer =
        method(org.springframework.http.HttpMethod.valueOf(method)).uri(path)
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, callHeader())
            .header("Content-Type", "application/json")
            .let { if (body == null) it else it.bodyValue(body) }
            .answer()

    private fun Answer.assertCommandForbidden() {
        status.assert().isEqualTo(403)
        body!!["code"].asString().assert().isEqualTo(CallPermits.COMMAND_FORBIDDEN)
        body!!["type"].asString().assert().isEqualTo("urn:wow:error:${CallPermits.COMMAND_FORBIDDEN}")
        body!!["title"].asString().assert().isEqualTo("Call forbidden")
    }

    @Test
    fun `a service's call of a system command should be refused unless its commands list it (D226)`() {
        // By default: the domain commands alone.
        val defaults = permitted(CallPermits(emptyMap()))
        defaults.call("DELETE", "/shop/cart/cart-1", body = null).assertCommandForbidden()
        defaults.call("POST", "/shop/cart/cart-1/wow.lifecycle.transfer-owner", """{"ownerId":"mallory"}""")
            .assertCommandForbidden()
        defaults.call("POST", "/shop/cart/cart-1/wow.lifecycle.transfer-space", """{"spaceId":"gold"}""")
            .assertCommandForbidden()
        // A wildcard alone opens no system command.
        permitted(CallPermits(mapOf("basket-service" to listOf("*")))).call("DELETE", "/shop/cart/cart-1", body = null)
            .assertCommandForbidden()
        node.commands.assert().isEmpty()
        // Listed, the system command is the gateway's: this cart does not exist.
        val listed = permitted(CallPermits(mapOf("basket-service" to listOf("wow.lifecycle.DeleteAggregate"))))
        listed.call("DELETE", "/shop/cart/cart-1", body = null).status.assert().isEqualTo(404)
        listed.call("POST", "/shop/cart/cart-1/wow.lifecycle.restore-aggregate", body = null).assertCommandForbidden()
        // The domain commands stay allowed beside a listed system command.
        listed.call("POST", "/shop/cart/cart-1/add-item").status.assert().isEqualTo(200)
    }

    @Test
    fun `a service's commands should narrow its domain commands to an allowlist (D226)`() {
        val narrowed = permitted(CallPermits(mapOf("basket-service" to listOf("shop.cart.Checkout", "Open*"))))
        narrowed.call("POST", "/shop/cart/cart-1/add-item").assertCommandForbidden()
        node.commands.assert().isEmpty()
        narrowed.call("POST", "/shop/cart/open-cart", """{"note":"hi"}""").status.assert().isEqualTo(200)
        // Another service's list is not this one's: the gateway decides (the call's command id is taken already).
        permitted(
            CallPermits(mapOf("ordering-service" to listOf("Checkout")))
        ).call("POST", "/shop/cart/cart-1/add-item")
            .body!!["code"].asString().assert().isNotEqualTo(CallPermits.COMMAND_FORBIDDEN)
    }

    @Test
    fun `a service whose name has entries only as Spring's binding compares names should be refused its calls`() {
        // Basket_Service is basket-service to Spring's binding: the caller has no entry of its own (#7515).
        val misnamed = permitted(CallPermits(mapOf("Basket_Service" to listOf("AddItem"))))
        val answer = misnamed.call("POST", "/shop/cart/cart-1/add-item")
        answer.assertCommandForbidden()
        answer.body!!["detail"].asString().assert()
            .contains("Service basket-service may not call shop.cart.AddItem", "Basket_Service", "wow.callers")
        node.commands.assert().isEmpty()
    }

    @Test
    fun `command permit refusal should respect configured errorStatuses overrides`() {
        val routes = callRoutes(
            cartManifest(),
            node.gateway,
            services,
            options = WowHttpOptions(errorStatuses = mapOf(CallPermits.COMMAND_FORBIDDEN to 451)),
            permits = CallPermits(mapOf("basket-service" to listOf("Checkout"))),
        )
        val answer = WebTestClient.bindToRouterFunction(routes).build()
            .call("POST", "/shop/cart/cart-1/add-item")
        answer.status.assert().isEqualTo(451)
        answer.body!!["code"].asString().assert().isEqualTo(CallPermits.COMMAND_FORBIDDEN)
        answer.body!!["title"].asString().assert().isEqualTo("Call forbidden")
    }

    @Test
    fun `a call header should carry the root command and the wait`() {
        val wait = WaitContext("w-1", Origin("basket", "n-1"), listOf(Hop.committed(CONTEXT)), 9L)
        val call = CallContext("c-1", TENANT, Scope("alice", "s-1"), root, Operator("alice", TENANT, true), wait)
        CallHeaders.parse(CallHeaders.format(call)).assert().isEqualTo(call)
        val requested = CallContext(
            "c-4",
            TENANT,
            Scope("alice"),
            null,
            Operator("alice", TENANT),
            request = CallRequest(true, TargetScope.of("t2", Scope("bob")), frameworkRequestId = true),
        )
        CallHeaders.parse(CallHeaders.format(requested)).assert().isEqualTo(requested)
        val bare = CallContext("c-2", Caller.DEFAULT_TENANT, Scope.NONE, root)
        CallHeaders.parse(" ${CallHeaders.format(bare)} ").assert().isEqualTo(bare)
        val withFacts =
            CallContext("c-3", TENANT, Scope("alice"), root, facts = mapOf(RequestFacts.APP_ID to "console"))
        CallHeaders.parse(
            CallHeaders.format(withFacts)
        ).facts.assert().isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
        // Only the facts that propagate are taken from the header, whatever a caller puts in it.
        val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
        val stuffed = encoder.encodeToString(
            (
                """{"commandId":"c","tenantId":"t","causation":{"correlationId":"a","causationId":"b"},""" +
                    """"facts":{"app_id":"console","remote_ip":"10.0.0.1","user_agent":"x","X-Trace":"t"}}"""
                ).toByteArray()
        )
        CallHeaders.parse(stuffed).facts.assert().isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
        assertThrownBy<IllegalArgumentException> { CallHeaders.parse("%%%") }
        assertThrownBy<IllegalArgumentException> { CallHeaders.parse("bm90LWpzb24") }
        // A call of a blank command id does not parse.
        val blank = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(
                """{"commandId":" ","tenantId":"t","causation":{"correlationId":"a","causationId":"b"}}""".toByteArray()
            )
        assertThrownBy<IllegalArgumentException> { CallHeaders.parse(blank) }
    }

    @Test
    fun `a call header should carry the tenant its saga acts for, and an older writer's none`() {
        val call = CallContext("c-1", TENANT, Scope("alice"), root, actingTenant = TENANT)
        CallHeaders.parse(CallHeaders.format(call)).actingTenant.assert().isEqualTo(TENANT)
        CallHeaders.parse(CallHeaders.format(call)).assert().isEqualTo(call)
        val older = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"commandId":"c","tenantId":"t","causation":{"correlationId":"a","causationId":"b"}}""".toByteArray(),
        )
        CallHeaders.parse(older).actingTenant.assert().isNull()
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
