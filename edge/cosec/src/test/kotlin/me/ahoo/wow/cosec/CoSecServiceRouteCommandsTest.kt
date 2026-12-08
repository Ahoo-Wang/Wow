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

package me.ahoo.wow.cosec

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.client.send
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import org.junit.jupiter.api.Test

/**
 * A command a service route's handler sends, behind CoSec's authorizer (`wow.cosec.authorizer.enabled`), for a platform
 * operator acting in another tenant through `Wow-Scope` (#7526): its caller is the principal CoSec authenticated for
 * the request, so CoSec decides it, as it decides the same command on the command route. Through #7526 the handler
 * sent it as the caller rewritten into the target's tenant, which CoSec cannot evaluate, and every such command was
 * denied.
 */
@OptIn(ExperimentalWowApi::class)
class CoSecServiceRouteCommandsTest {
    private val cosec = CoSecPipeline()

    /** `POST /shop/relay/{id}`: adds an apple to the cart [id] through the call's commands. */
    private val relay = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "relay"

        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? {
            call.commands.wait(AddItem("apple"), request.path("id", String::class))
            return Unit
        }
    }

    /** `POST /shop/send/{id}`: sends AddItem via `call.commands.send` for cross-tenant CoSec authorization checks. */
    private val sender = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "send"

        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? {
            val result = call.commands.send(AddItem("pear"), request.path("id", String::class))
            return mapOf("status" to result.status.name, "tenant" to result.ref.tenantId)
        }
    }

    private val node = CoSecNode(
        callers = CoSecCallerResolver(CoSecCallerOptions(crossScopeRoles = setOf(ADMIN))),
        cosec = cosec,
        // The cross-scope role as a platform role, as the host contributes CoSec's (#7346).
        options = WowHttpOptions(platformRoles = PlatformRoles.of(ADMIN)),
        authorizer = CoSecCommandAuthorizer(cosec.checker),
        routes = listOf(
            ServiceRouteManifest(name = "relay", route = RouteManifest("POST", "/$CONTEXT/relay/{id}")),
            ServiceRouteManifest(name = "send", route = RouteManifest("POST", "/$CONTEXT/send/{id}")),
        ),
        handlers = listOf(relay, sender),
        routeAuthorizers = listOf(CoSecServiceRouteAuthorizer(cosec.checker)),
    )

    private fun token(value: String) = mapOf("Authorization" to "Bearer $value")

    @Test
    fun `a platform operator's command sent by a handler under Wow-Scope is CoSec's to decide, as on the command route`() {
        val id = node.post("/$CONTEXT/cart/open-cart", headers = token("alice;acme")).second!!["ref"]["id"].asString()
        val operator = token("root;(platform);$ADMIN") + (WowHeaders.SCOPE to """tenant="acme", owner="alice"""")
        cosec.asked.clear()
        val (status, body) = node.post("/$CONTEXT/relay/$id", headers = operator)
        status.assert().describedAs(body.toString()).isEqualTo(204)
        cosec.asked.filter { it.action == "$CONTEXT:AddItem" }.map { "$it ${it.principal}" }
            .assert().containsExactly("$CONTEXT:AddItem cart/$id root")
        // CoSec's verdict is the answer, a refusal included.
        cosec.permits = { it.action != "$CONTEXT:AddItem" }
        val (refused, problem) = node.post("/$CONTEXT/relay/$id", headers = operator)
        refused.assert().isEqualTo(403)
        problem!!["detail"].asString().assert().isEqualTo("CoSec does not permit $CONTEXT:AddItem on cart/$id.")
    }

    @Test
    fun `cross-tenant call commands send behind CoSec authorizes both the route and the command as the operator`() {
        val id = node.post("/$CONTEXT/cart/open-cart", headers = token("alice;acme")).second!!["ref"]["id"].asString()
        val operator = token("root;(platform);$ADMIN") + (WowHeaders.SCOPE to """tenant="acme", owner="alice"""")
        cosec.asked.clear()
        val (status, body) = node.post("/$CONTEXT/send/$id", headers = operator)
        status.assert().describedAs(body.toString()).isEqualTo(200)
        body!!["status"].asString().assert().isEqualTo("SUCCEEDED")
        body["tenant"].asString().assert().isEqualTo("acme")
        cosec.asked.map { "${it.action} ${it.resource} ${it.principal}" }.assert().contains(
            "$CONTEXT:send route/send root",
            "$CONTEXT:AddItem cart/$id root",
        )

        // Route permitted by CoSec, command denied by CoSec: send throws CommandRejectedException -> 403 problem+json.
        cosec.asked.clear()
        cosec.permits = { it.action != "$CONTEXT:AddItem" }
        val (deniedStatus, deniedBody) = node.post("/$CONTEXT/send/$id", headers = operator)
        deniedStatus.assert().isEqualTo(403)
        deniedBody!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        deniedBody["detail"].asString().assert().isEqualTo("CoSec does not permit $CONTEXT:AddItem on cart/$id.")
        cosec.asked.map { it.action }.assert().contains("$CONTEXT:send", "$CONTEXT:AddItem")

        // A caller without cross-scope roles targeting another tenant is refused before the handler runs.
        cosec.permits = { true }
        cosec.asked.clear()
        val outsider = token("bob;other") + (WowHeaders.SCOPE to """tenant="acme", owner="alice"""")
        val (forbiddenStatus, forbiddenBody) = node.post("/$CONTEXT/send/$id", headers = outsider)
        forbiddenStatus.assert().isEqualTo(403)
        forbiddenBody!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        cosec.asked.filter { it.action == "$CONTEXT:AddItem" }.assert().isEmpty()
    }

    private companion object {
        const val ADMIN = "admin"
    }
}
