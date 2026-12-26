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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * The snapshot rebuild route of a context (decision D172), sent through the gateway like any command, and the
 * `Wow-Freshness` header of the snapshot queries and descriptors while their snapshots are being rebuilt. The rebuild
 * is a system command of a built-in aggregate: the public port refuses it on a node without an authorizer (UI-50).
 */
class SnapshotRebuildRoutesTest {
    @Test
    fun `a rebuild request of an aggregate type's snapshots is a command of the rebuild aggregate`() {
        val node = HttpNode(rebuilds = true, authorizer = operatorsOnly)
        val requested = node.post(
            "/shop/cart/wow.snapshot.rebuild-snapshot",
            """{"ids":["c-1","c-2"]}""",
            user = OPERATOR
        )
        requested.status.assert().withFailMessage { requested.body.toString() }.isEqualTo(200)
        requested.body!!["ref"]["id"].asString().assert().isEqualTo("cart")
        val unknown = node.post("/shop/order/wow.snapshot.rebuild-snapshot", """{"ids":["o-1"]}""", user = OPERATOR)
        unknown.status.assert().isEqualTo(404)
        node.post(
            "/shop/cart/wow.snapshot.rebuild-snapshot",
            """{"ids":[]}""",
            user = OPERATOR
        ).status.assert().isEqualTo(400)
        val buyer = node.post("/shop/cart/wow.snapshot.rebuild-snapshot", """{"ids":["c-1"]}""", user = "alice")
        buyer.status.assert().isEqualTo(403)
        buyer.body!!["detail"].asString().assert().contains("Only an operator sends wow.snapshot.RebuildSnapshot")
    }

    @Test
    fun `a rebuild request takes no If-Match, on either port, the rebuild aggregate's version being no caller's`() {
        val node = HttpNode(rebuilds = true, authorizer = operatorsOnly)
        // Each row: an If-Match a caller might mean as its aggregates' version (#8636), refused before the command runs.
        listOf("\"1\"", "\"1-0123456789abcdef\"", "*").forEach { ifMatch ->
            val refused = node.post(
                "/shop/cart/wow.snapshot.rebuild-snapshot",
                """{"ids":["c-1"]}""",
                user = OPERATOR,
                headers = mapOf(WowHeaders.IF_MATCH to ifMatch),
            )
            refused.status.assert().withFailMessage { refused.body.toString() }.isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            refused.body["detail"].asString().assert().contains("wow.snapshot.RebuildSnapshot takes no If-Match")
            rebuildCall(node, ifMatch = ifMatch).body!!["code"].asString().assert()
                .isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }
        node.commands.assert().isEmpty()
    }

    @Test
    fun `without an authorizer the public port refuses a rebuild request to every caller`() {
        val bare = HttpNode(rebuilds = true)
        listOf(
            HttpNode(rebuilds = true, callers = CallerResolver.ANONYMOUS)
                .post("/shop/cart/wow.snapshot.rebuild-snapshot", """{"ids":["c-1"]}""", user = null),
            bare.post("/shop/cart/wow.snapshot.rebuild-snapshot", """{"ids":["c-1"]}""", user = "alice"),
            bare.post("/shop/cart/wow.snapshot.rebuild-snapshot", """{"ids":["c-1"]}""", user = OPERATOR),
        ).forEach { refused ->
            refused.status.assert().withFailMessage { refused.body.toString() }.isEqualTo(403)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.body!!["detail"].asString().assert()
                .isEqualTo(
                    "wow.snapshot.RebuildSnapshot is refused on the public port: no CommandAuthorizer of the service " +
                        "decides Wow's operational commands (CommandAuthorizer.operational, or CoSec's with " +
                        "wow.cosec.authorizer.enabled).",
                )
        }
        // The cart's own commands are no system commands of a built-in aggregate: a node without an authorizer
        // allows them.
        bare.post("/shop/cart/c-1/add-item", """{"sku":"s-1","quantity":1}""").status.assert().isEqualTo(200)
    }

    /** A rebuild of the cart's snapshots, called by `ops-service` on [node]'s internal port with [permits] as [root]. */
    private fun rebuildCall(
        node: HttpNode,
        permits: CallPermits = LISTED,
        root: CallContext = CallContext("call-1", TENANT, Scope.NONE, Causation("root-1", "ops/acme/r@1")),
        ifMatch: String? = null,
    ): Answer = WebTestClient
        .bindToRouterFunction(
            callRoutes(cartManifest(), node.gateway, DeclaredServices.resolver(TENANT), permits = permits),
        )
        .build()
        .post().uri("/shop/cart/wow.snapshot.rebuild-snapshot")
        .header(WowHeaders.SERVICE, "ops-service")
        .header(WowHeaders.CALL, CallHeaders.format(root))
        .headers { headers -> ifMatch?.let { headers.set(WowHeaders.IF_MATCH, it) } }
        .header("Content-Type", "application/json")
        .bodyValue("""{"ids":["c-1"]}""")
        .answer()

    /** A call `ops-service` makes for [subject]'s request (#7692). */
    private fun requestOf(subject: String) = CallContext(
        "call-2",
        TENANT,
        Scope.NONE,
        causation = null,
        operator = Operator(subject, TENANT),
        request = CallRequest(),
    )

    @Test
    fun `a service calls the rebuild route on the internal port when its permits list it (R2_3-5)`() {
        val node = HttpNode(rebuilds = true)
        val unlisted = rebuildCall(node, CallPermits(emptyMap()))
        unlisted.status.assert().isEqualTo(403)
        unlisted.body!!["code"].asString().assert().isEqualTo(CallPermits.COMMAND_FORBIDDEN)
        val listed = rebuildCall(node)
        listed.status.assert().withFailMessage { listed.body.toString() }.isEqualTo(200)
        listed.body!!["ref"]["id"].asString().assert().isEqualTo("cart")
    }

    /**
     * #7692: a call made for a caller's request meets the public port's refusal of an operational command, with its
     * answer, on a node none of whose authorizers decides them; on a node with one, the authorizer decides it for that
     * caller. Only the service's own call is exempt.
     */
    @Test
    fun `a caller's request through a call is refused a rebuild unless an authorizer allows that caller`() {
        val bare = rebuildCall(HttpNode(rebuilds = true), root = requestOf(OPERATOR))
        bare.status.assert().withFailMessage { bare.body.toString() }.isEqualTo(403)
        bare.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        bare.body["detail"].asString().assert().isEqualTo(
            "wow.snapshot.RebuildSnapshot is refused to a caller's request: no CommandAuthorizer of the service " +
                "decides Wow's operational commands (CommandAuthorizer.operational, or CoSec's with " +
                "wow.cosec.authorizer.enabled).",
        )
        val guarded = HttpNode(rebuilds = true, authorizer = operatorsOnly)
        val buyer = rebuildCall(guarded, root = requestOf("alice"))
        buyer.status.assert().isEqualTo(403)
        buyer.body!!["detail"].asString().assert().contains("Only an operator sends wow.snapshot.RebuildSnapshot")
        val operator = rebuildCall(guarded, root = requestOf(OPERATOR))
        operator.status.assert().withFailMessage { operator.body.toString() }.isEqualTo(200)
    }

    @Test
    fun `a context that keeps no snapshots has no rebuild route`() {
        val manifest = cartManifest().let { manifest ->
            manifest.copyWith(
                contexts = manifest.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { aggregate ->
                            aggregate.copyWith(
                                snapshot = SnapshotManifest(false),
                                commands = aggregate.commands.filterNot { it.name == SnapshotRebuilds.REBUILD_SNAPSHOT },
                            )
                        },
                    )
                },
            )
        }
        HttpNode(manifest = manifest).post("/shop/cart/wow.snapshot.rebuild-snapshot", """{"ids":["c-1"]}""")
            .status.assert().isEqualTo(404)
    }

    @Test
    fun `a snapshot query answers Wow-Freshness rebuilding while its snapshots are being rebuilt`() {
        var rebuilding = true
        val node = QueryNode(
            snapshotFreshness = { if (rebuilding) FreshnessSignal.REBUILDING else FreshnessSignal.CURRENT },
            eventsFreshness = { FreshnessSignal.CURRENT },
        )
        val list = """{"kind":"list","filter":{"op":"match-all"}}"""
        val path = "/shop/cart/snapshot/query"
        node.http.post(path, list).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
        node.http.post(path, """{"kind":"count","filter":{"op":"match-all"}}""")
            .headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
        node.http.get(path).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
        node.http.post("/shop/cart/events/query", list).headers.getFirst(WowHeaders.FRESHNESS).assert()
            .isEqualTo("current")
        rebuilding = false
        node.http.post(path, list).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
        node.http.get(path).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
    }

    private companion object {
        val LISTED = CallPermits(mapOf("ops-service" to listOf(SnapshotRebuilds.REBUILD_SNAPSHOT)))
    }
}
