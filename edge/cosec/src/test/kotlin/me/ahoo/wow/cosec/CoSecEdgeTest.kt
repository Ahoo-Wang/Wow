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

import me.ahoo.cosec.runtime.http.CoSecParameters
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import tools.jackson.databind.JsonNode
import java.util.concurrent.CopyOnWriteArrayList

/** [CoSecCallerResolver] and [CoSecCommandAuthorizer] behind the public routes, after CoSec's pipeline filter. */
class CoSecEdgeTest {
    private val headers = CopyOnWriteArrayList<Map<String, String>>()
    private val cosec = CoSecPipeline()
    private val node = CoSecNode(
        callers = CoSecCallerResolver(CoSecCallerOptions(crossScopeRoles = setOf("admin"))),
        cosec = cosec,
        // The cross-scope role as a platform role, as the host contributes CoSec's (#7346).
        options = CoSecSpaceHeader.applyTo(
            CoSecRequestIds.addTo(
                WowHttpOptions(requestFacts = setOf("X-Trace"), platformRoles = PlatformRoles.of("admin")),
            ),
        ),
        transformers = listOf(
            object : CommandTransformer {
                override val input = CommandType("$CONTEXT.cart.OpenCart", OpenCart::class.java)

                override suspend fun transform(input: CommandInput): CommandTarget {
                    headers += input.headers
                    return CommandTarget(input.type, input.body, input.aggregateId, input.headers)
                }
            },
        ),
        authorizer = CoSecCommandAuthorizer(cosec.checker),
    )

    private fun token(value: String) = mapOf("Authorization" to "Bearer $value")

    private fun Pair<Int, JsonNode?>.assertProblem(status: Int, code: String) {
        first.assert().isEqualTo(status)
        second!!["code"].asString().assert().isEqualTo(code)
    }

    private fun Pair<Int, JsonNode?>.assertSucceeded(): JsonNode {
        first.assert().isEqualTo(200)
        return second!!
    }

    @Test
    fun `a principal whose id the framework reserves is refused at the edge, in any letter case (#7364)`() {
        listOf("service:billing", "SYSTEM:importer").forEach { id ->
            val (status, body) = node.post("/shop/cart/open-cart", headers = token("$id;acme"))
            status.assert().describedAs(id).isEqualTo(403)
            body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            body["detail"].asString().assert().startsWith("The caller's subject $id starts with ")
        }
        headers.assert().isEmpty()
    }

    @Test
    fun `a request CoSec did not authenticate is answered 401`() {
        node.post("/shop/cart/open-cart").assertProblem(401, FrameworkCodes.AUTH_UNAUTHENTICATED)
    }

    @Test
    fun `a credential that names a blank principal never reaches the edge`() {
        // CoSec 8.0.0-beta.8 makes no principal of a blank id (IDN-38): the authenticator that tries fails, and CoSec
        // answers 503 before any route of Wow's runs.
        node.post("/shop/cart/open-cart", headers = token(" ;acme")).first.assert().isEqualTo(503)
        headers.assert().isEmpty()
    }

    @Test
    fun `a command sent with a trailing slash is refused by CoSec, its route map being the Manifest's`() {
        // CoSec 8.0.0-beta.8 (PIP-35): a path that maps to a route only without its trailing / is 400, never decided
        // in the http namespace.
        val (status, body) = node.post("/shop/cart/open-cart/", headers = token("alice;acme"))
        status.assert().isEqualTo(400)
        body!!["type"].asString().assert().endsWith("invalid-request")
        headers.assert().isEmpty()
    }

    @Test
    fun `the principal's tenant and id are the command's tenant and owner`() {
        val result = node.post("/shop/cart/open-cart", headers = token("alice;acme")).assertSucceeded()
        result["ref"]["tenantId"].asString().assert().isEqualTo("acme")
        result["status"].asString().assert().isEqualTo("succeeded")
    }

    @Test
    fun `CoSec-Space-Id selects a space CoSec validated, reads in it, refuses Wow-Space, and is the OpenAPI document's space header`() {
        val auth = token("alice;acme;editor@s1,viewer@s2")
        val inS2 = auth + (CoSecParameters.SPACE_ID to "s2")
        val opened = node.post("/shop/cart/open-cart", headers = inS2).assertSucceeded()
        val id = opened["ref"]["id"].asString()
        // Reading with the documented header CoSec-Space-Id reads the aggregate in s2; s1 does not see it.
        val state = node.get("/shop/cart/$id/state", headers = inS2).assertSucceeded()
        state["spaceId"].asString().assert().isEqualTo("s2")
        node.get("/shop/cart/$id/state", headers = auth + (CoSecParameters.SPACE_ID to "s1"))
            .assertProblem(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
        // A space the principal does not hold is refused 403 by CoSec.
        node.post("/shop/cart/open-cart", headers = auth + (CoSecParameters.SPACE_ID to "s9")).first
            .assert().isEqualTo(403)
        // Wow-Space is not read on a CoSec host: refused 400 naming CoSec-Space-Id.
        val legacy = node.get("/shop/cart/$id/state", headers = auth + (WowHeaders.SPACE to "s2"))
        legacy.assertProblem(400, FrameworkCodes.REQUEST_MALFORMED)
        legacy.second!!["detail"].asString().assert().contains(WowHeaders.SPACE, CoSecParameters.SPACE_ID)
        // The host's OpenAPI document names CoSec-Space-Id and no other header for the space.
        val openApi = node.get("/wow/openapi", headers = auth).assertSucceeded()
        openApi["components"]["parameters"].has(CoSecParameters.SPACE_ID).assert().isTrue()
        openApi["components"]["parameters"].has(WowHeaders.SPACE).assert().isFalse()
        openApi["paths"].properties().flatMap { (_, item) -> item.properties().map { it.value } }.forEach { operation ->
            val refs = operation["parameters"].values().mapNotNull { it["\$ref"]?.asString()?.substringAfterLast('/') }
            refs.assert().contains(CoSecParameters.SPACE_ID).doesNotContain(WowHeaders.SPACE)
        }
    }

    @Test
    fun `Wow-Scope is forbidden without the cross-scope role, honoured with it in the platform tenant alone`() {
        val opened = node.post("/shop/cart/open-cart", headers = token("alice;acme")).assertSucceeded()
        val id = opened["ref"]["id"].asString()
        val scope = mapOf(WowHeaders.SCOPE to """tenant="acme", owner="alice"""")
        node.post("/shop/cart/$id/add-item", """{"sku":"apple"}""", scope + token("bob;acme"))
            .assertProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        node.post("/shop/cart/$id/add-item", """{"sku":"apple"}""", scope + token("root;(platform);admin"))
            .assertSucceeded()["version"].asInt().assert().isEqualTo(2)
        // Held in another tenant, the cross-scope role is a platform role the edge refuses, naming the rule (#7346).
        node.post("/shop/cart/$id/add-item", """{"sku":"apple"}""", scope + token("root;acme;admin")).let {
            it.assertProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
            it.second!!["detail"].asString().assert().contains("holds admin, a platform role")
        }
        // Without Wow-Scope, bob acts as himself: alice's cart is out of his reach, as if it did not exist.
        node.post("/shop/cart/$id/add-item", """{"sku":"pear"}""", token("bob;acme"))
            .assertProblem(404, FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `CoSec decides the route and the authorizer the command, by one action, in the request's scope`() {
        val opened = node.post("/shop/cart/open-cart", headers = token("alice;acme")).assertSucceeded()
        val id = opened["ref"]["id"].asString()
        cosec.asked.clear()
        node.post("/shop/cart/$id/add-item", """{"sku":"apple"}""", token("alice;acme")).assertSucceeded()
        cosec.asked.map { it.toString() }.assert().isEqualTo(listOf("shop:AddItem cart/$id", "shop:AddItem cart/$id"))
    }

    @Test
    fun `the authorizer decides a command answered as an event stream with the request's security too`() {
        val opened = node.post("/shop/cart/open-cart", headers = token("alice;acme")).assertSucceeded()
        val id = opened["ref"]["id"].asString()
        // The route is permitted, the command is not: the authorizer asks a second time, and is denied.
        cosec.asked.clear()
        cosec.permits = { it.action != "shop:AddItem" }
        val status = node.client.post().uri("/shop/cart/$id/add-item")
            .header("Authorization", "Bearer alice;acme")
            .header("Content-Type", "application/json")
            .accept(MediaType.TEXT_EVENT_STREAM)
            .bodyValue("""{"sku":"apple"}""")
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        status.status.value().assert().isEqualTo(403)
        status.responseBody!!.assert().contains(FrameworkCodes.AUTH_FORBIDDEN)
        cosec.asked.map { it.toString() }.assert().isEqualTo(listOf("shop:AddItem cart/$id", "shop:AddItem cart/$id"))
    }

    @Test
    fun `CoSec-Request-Id is a command's request id without Wow-Request-Id, which wins`() {
        val opened = node.post("/shop/cart/open-cart", headers = token("alice;acme")).assertSucceeded()
        val path = "/shop/cart/${opened["ref"]["id"].asString()}/add-item"
        val retried = token("alice;acme") + (CoSecRequestIds.HEADER to "gateway-1")
        node.post(path, """{"sku":"apple"}""", retried).assertSucceeded()["version"].asInt().assert().isEqualTo(2)
        // The gateway's retry carries the same header: the same request, not a second item.
        node.post(path, """{"sku":"apple"}""", retried).assertSucceeded()["version"].asInt().assert().isEqualTo(2)
        // Wow-Request-Id wins: a new one is a new request whatever CoSec-Request-Id says.
        node.post(path, """{"sku":"pear"}""", retried + (WowHeaders.REQUEST_ID to "client-1"))
            .assertSucceeded()["version"].asInt().assert().isEqualTo(3)
    }

    @Test
    fun `the app of CoSec's scope reaches the command beside the facts the host lists, and the device id unlisted does not`() {
        node.post(
            "/shop/cart/open-cart",
            headers = token("alice;acme;;shop-app") + mapOf(
                CoSecParameters.DEVICE_ID to "device-1",
                "X-Trace" to "t-1",
                "X-Other" to "ignored",
                "app_id" to "forged",
            ),
        ).assertSucceeded()
        headers.single().assert().isEqualTo(mapOf(RequestFacts.APP_ID to "shop-app", "X-Trace" to "t-1"))
    }

    @Test
    fun `a request in no app records none`() {
        node.post("/shop/cart/open-cart", headers = token("alice;acme") + ("app_id" to "forged")).assertSucceeded()
        headers.single().assert().isEmpty()
    }
}
