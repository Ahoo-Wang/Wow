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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * A service route's state read through `call.queries` keeps a type's fixed tenant as the state route does (#7641): a
 * `Wow-Scope` naming another tenant is refused, malformed, never read in the fixed one.
 */
class ServiceRouteQueriesTest {
    private val manifest = queryManifest().let { manifest ->
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(
                context.copyWith(
                    routes = listOf(ServiceRouteManifest("cart", route = RouteManifest("GET", "/$CONTEXT/cart"))),
                ),
            ),
        )
    }

    /** The cart `c-1`, its one state, in the tenant the type is fixed to. */
    private fun latest(ref: AggregateRef): Snapshot<JsonNode>? = Snapshot.of<JsonNode>(
        ref = ref,
        version = 1,
        scope = Scope.NONE,
        deleted = false,
        access = emptyMap(),
        operator = null,
        firstEventTime = 1,
        lastEventTime = 1,
        state = WowJson.mapper.createObjectNode().put("items", 1),
    ).takeIf { ref == cartType.ref(WAREHOUSE, "c-1") }

    private val tenants = TenantPolicy.fixed(mapOf(cartType to WAREHOUSE))
    private val engine = QueryEngine.Builder(manifest).snapshots(InMemoryQueryStorage()).tenants(tenants).build()

    /** The service route `cart`: the version of the cart `c-1`, read through `call.queries`. */
    private val handler = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "cart"

        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? =
            call.queries.snapshots(cartType).state("c-1")?.version
    }

    private val node = HttpNode(
        manifest = manifest,
        tenants = tenants,
        serviceRoutes = ServiceRoutes(
            listOf(handler),
            queries = InProcessQueryApi(engine, ReadModels.NONE, latest = { latest(it) }),
        ),
    ) { HttpQueries.of(engine, displayShared = true) }

    /** A tenant-level caller that may act across scopes: it reads the whole cart. */
    private val operator = mapOf("X-Admin" to "true", "X-Tenant-Level" to "true")

    private fun read(scope: String?) =
        node.get("/$CONTEXT/cart", headers = operator + scope?.let { mapOf(WowHeaders.SCOPE to it) }.orEmpty())

    @Test
    fun `a state read in a target naming another tenant than the fixed one is refused, as on the state route`() {
        val refused = read("tenant=\"other\"")
        refused.status.assert().describedAs(refused.body.toString()).isEqualTo(400)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_MALFORMED)
        refused.body["detail"].asString().assert()
            .isEqualTo("The tenant of shop.cart is fixed to warehouse; the request names other.")
        // The state route answers the same request alike.
        node.get("/$CONTEXT/cart/c-1/state", headers = operator + (WowHeaders.SCOPE to "tenant=\"other\""))
            .body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_MALFORMED)
    }

    @Test
    fun `a state read naming the fixed tenant, or no target, reads in it`() {
        listOf("tenant=\"$WAREHOUSE\"", null).forEach { scope ->
            val answer = read(scope)
            answer.status.assert().describedAs("$scope ${answer.body}").isEqualTo(200)
            answer.body!!.asInt().assert().isEqualTo(1)
        }
    }

    private companion object {
        const val WAREHOUSE = "warehouse"
    }
}
