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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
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
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.client.InProcessCommandClient
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A service route's handler is given the caller the edge authenticated, and the tenant and scope its call acts in
 * beside it (#7526). A command it sends acts there as that caller, as the command route sends one under the same
 * `Wow-Scope`: admission records the same operator and refuses what it refuses there. Its reads act in that tenant
 * and scope as the caller, as they did. Through #7526 the handler was given the caller rewritten into the target, so
 * its commands recorded an operator of the target's tenant acting in its own scope, and passed the platform tenant's
 * backstop (#7346).
 */
class ServiceRouteCommandsTest {
    /** The callers a reading handler runs its queries as. */
    private val readers = CopyOnWriteArrayList<Caller>()
    private val queryApi = object : QueryApi {
        override fun of(caller: Caller): Queries = mockk<Queries>(relaxed = true).also { readers += caller }
    }

    /** The node's own command client, over the gateway of [node], as the host gives its service routes one. */
    private val commands = object : CommandClient {
        private val client get() = InProcessCommandClient(node.gateway)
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
                    ),
                ),
            ),
        )
    }

    /** What a handler sees of its call: the caller's own tenant, and the tenant and owner the call acts in. */
    private fun RouteCall.seen() = mapOf("caller" to caller.tenantId, "tenant" to tenantId, "owner" to scope.ownerId)

    private val handlers = listOf(
        handler("relay") { call, request ->
            val id = request.path("id", String::class)
            when (request.path("how", String::class)) {
                // A client of the handler's own caller, as a relay builds one.
                "as-caller" -> call.commands.of(call.caller).wait(AddItem("pear"), id)
                // A request that names a tenant of its own, and no scope.
                "elsewhere" -> call.commands.wait(AddItem("fig"), id) { targetTenant("third") }
                else -> call.commands.wait(AddItem("apple"), id)
            }
            call.seen()
        },
        handler("read") { call, _ -> call.queries.let { call.seen() } },
    )

    private fun handler(name: String, handle: suspend (RouteCall, RouteRequest) -> Any?) = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = name
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? = handle(call, request)
    }

    private val node: HttpNode = HttpNode(
        manifest = manifest,
        serviceRoutes = ServiceRoutes(handlers, commands = commands, queries = queryApi),
    )

    /** `alice` of [TENANT], who may act across scopes, naming another tenant's owner `bob` in `Wow-Scope`. */
    private val elsewhere = mapOf("X-Admin" to "true", WowHeaders.SCOPE to "tenant=\"other\", owner=\"bob\"")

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
    fun `every way a handler sends takes the call's target, and a request's own scope replaces the call's`() {
        val sent = CopyOnWriteArrayList<Pair<Caller?, CommandRequest<*>>>()
        val recording = HttpNode(
            manifest = manifest,
            serviceRoutes = ServiceRoutes(
                handlers.filter { it.name != "relay" } + sender,
                commands = RecordingClient(sent),
                queries = queryApi,
            ),
        )
        listOf("send", "wait", "stream", "scoped").forEach { how ->
            recording.post("/$CONTEXT/relay/$how/c-1", null, headers = elsewhere).status.assert().describedAs(how)
                .isEqualTo(200)
        }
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

    /** A client that answers nothing and keeps each request it is given, with the caller it sends as, in [sent]. */
    private class RecordingClient(
        private val sent: MutableList<Pair<Caller?, CommandRequest<*>>>,
        private val caller: Caller? = null,
    ) : CommandClient {
        override fun of(caller: Caller): CommandClient = RecordingClient(sent, caller)
        override suspend fun send(request: CommandRequest<*>): CommandResult = record(request)
        override suspend fun wait(request: CommandRequest<*>): CommandResult = record(request)
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = flow { emit(record(request)) }

        private fun record(request: CommandRequest<*>): CommandResult {
            sent += caller to request
            return mockk(relaxed = true)
        }
    }

    @Test
    fun `a handler reads as its caller in the tenant and scope the call acts in, as it did`() {
        node.get("/$CONTEXT/read", headers = elsewhere).status.assert().isEqualTo(200)
        val reader = readers.single()
        reader.subject.assert().isEqualTo("alice")
        reader.tenantId.assert().isEqualTo("other")
        reader.scope.ownerId.assert().isEqualTo("bob")
        readers.clear()
        // Without Wow-Scope, in the caller's own.
        node.get("/$CONTEXT/read").body!!["tenant"].asString().assert().isEqualTo(TENANT)
        readers.single().tenantId.assert().isEqualTo(TENANT)
        readers.single().scope.ownerId.assert().isEqualTo("alice")
    }
}
