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
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #7729: a read authorizer is told whether the reader is one a calling service vouches for ([ReadAction.vouched]). A
 * peer's read on the internal port for a caller's request is, on every read route: a query, a model's descriptor, a
 * state read. The calling service's own read, as itself, is not, nor is any read on the public port.
 */
class PeerReadVouchedTest {
    /** What the application's read authorizer was asked: each caller with its read. */
    private val asked = CopyOnWriteArrayList<Pair<Caller, ReadAction>>()

    private fun node(refuseVouched: Boolean = false, policies: List<QueryPolicy> = emptyList()): QueryNode {
        val node = QueryNode(
            policies = policies,
            readAuthorizer = ReadAuthorizer { caller, read ->
                asked += caller to read
                if (refuseVouched && read.vouched) {
                    Authorization.Denied.of("${caller.subject} is vouched for by a calling service.")
                } else {
                    Authorization.Allowed
                }
            },
        )
        node.save("c-1")
        node.http.post("/shop/cart/c-1/add-item", """{"sku":"apple"}""").status.assert().isEqualTo(200)
        asked.clear()
        return node
    }

    private fun routes(node: QueryNode): WebTestClient = WebTestClient.bindToRouterFunction(
        peerReadRoutes(
            node.http.manifest,
            node.http.gateway,
            DeclaredServices.resolver(TENANT),
            node.http.httpQueries,
            node.http.reads,
        ),
    ).build()

    /** The root of a read for alice's request through a call of `basket-service`. */
    private val callersRoot: String = CallHeaders.format(
        CallContext(
            commandId = "c",
            tenantId = TENANT,
            scope = Scope("alice"),
            causation = null,
            operator = Operator.of("alice", TENANT),
            request = CallRequest(),
        ),
    )

    /** The root of the read `basket-service` makes as itself: its own call, naming its causation and no request. */
    private val servicesOwnRoot: String = CallHeaders.format(
        CallContext.of(
            "c",
            TENANT,
            Scope.NONE,
            Causation("c", "c"),
            Operator.of(Caller.SERVICE_SUBJECT_PREFIX + SERVICE, TENANT),
        ),
    )

    /** A list of each model, the snapshots' descriptor and cart c-1's state, read with [root] on the internal port. */
    private fun WebTestClient.readAll(root: String): List<Answer> {
        fun WebTestClient.RequestHeadersSpec<*>.rooted() = headers {
            it.set(WowHeaders.SERVICE, SERVICE)
            it.set(WowHeaders.CALL, root)
        }
        return listOf("snapshot", "events").map { model ->
            post().uri("/shop/cart/$model/query").header("Content-Type", "application/json")
                .bodyValue("""{"kind":"list","filter":{"op":"match-all"}}""").rooted().answer()
        } + listOf("/shop/cart/snapshot/query", "/shop/cart/c-1/state").map { get().uri(it).rooted().answer() }
    }

    @Test
    fun `a peer's read for a caller's request should be vouched for, on a query, a descriptor and a state read`() {
        val node = node()
        routes(node).readAll(callersRoot).forEach { it.status.assert().isEqualTo(200) }

        asked.map { it.second.operation }.assert().contains(QueryType.LIST, QueryType.DESCRIBE, QueryType.STATE)
        asked.forEach { (caller, read) ->
            read.vouched.assert().describedAs("$read").isTrue()
            read.entry.assert().isEqualTo(QueryEntry.HTTP)
            caller.subject.assert().isEqualTo("alice")
            caller.service.assert().isFalse()
        }
    }

    @Test
    fun `the calling service's own read, as itself, should not be vouched for`() {
        val node = node()
        routes(node).readAll(servicesOwnRoot).forEach { it.status.assert().isEqualTo(200) }

        asked.map { it.second.operation }.assert().contains(QueryType.LIST, QueryType.DESCRIBE, QueryType.STATE)
        asked.forEach { (caller, read) ->
            read.vouched.assert().describedAs("$read").isFalse()
            caller.service.assert().isTrue()
        }
    }

    @Test
    fun `a caller's request whose operator is the calling service should be vouched for, as a command's is`() {
        // The rule is the call's, not the caller's: a root that carries a request is not the service's own call, so
        // its caller, the service identity here, is the calling service's word, as CommandAction.vouched has it.
        val node = node()
        val root = CallHeaders.format(
            CallContext(
                commandId = "c",
                tenantId = TENANT,
                scope = Scope.NONE,
                causation = null,
                operator = Operator.of(Caller.SERVICE_SUBJECT_PREFIX + SERVICE, TENANT),
                request = CallRequest(),
            ),
        )
        routes(node).readAll(root).forEach { it.status.assert().isEqualTo(200) }

        asked.assert().isNotEmpty()
        asked.forEach { (caller, read) ->
            read.vouched.assert().describedAs("$read").isTrue()
            caller.service.assert().isTrue()
        }
    }

    @Test
    fun `a read on the public port should not be vouched for`() {
        val node = node()
        node.query("""{"kind":"list","filter":{"op":"match-all"}}""").status.assert().isEqualTo(200)
        node.query("""{"kind":"list","filter":{"op":"match-all"}}""", model = "events").status.assert().isEqualTo(200)
        node.describe().status.assert().isEqualTo(200)
        node.http.get("/shop/cart/c-1/state", "alice").status.assert().isEqualTo(200)

        asked.map { it.second.operation }.assert().contains(QueryType.LIST, QueryType.DESCRIBE, QueryType.STATE)
        asked.forEach { (_, read) -> read.vouched.assert().describedAs("$read").isFalse() }
    }

    @Test
    fun `an authorizer that refuses a vouched reader should refuse the peer's read for a caller, and no other`() {
        val node = node(refuseVouched = true)
        val routes = routes(node)
        routes.readAll(callersRoot).forEach { answer ->
            answer.status.assert().isEqualTo(403)
            answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            answer.body!!["detail"].asString().assert().contains("vouched for")
        }
        routes.readAll(servicesOwnRoot).forEach { it.status.assert().isEqualTo(200) }
        node.query("""{"kind":"list","filter":{"op":"match-all"}}""").status.assert().isEqualTo(200)
    }

    /**
     * A vouched caller's roles are not known, so a policy that keeps a role out grants it nothing, by a rule and by a
     * closure alike, in a query and in a state read. The service's own read asks no policy, and the public port knows
     * the roles of the caller it authenticated.
     */
    @Test
    fun `a policy that keeps a role out should hide the rows from a vouched caller, and from no other`() {
        mapOf(
            "rule" to accessPolicy<Cart> { readWrite(allOf(ownerAndSpace(), not(callerHasRole("suspended")))) },
            "closure-not-allowIf" to accessPolicy<Cart> {
                readWrite { caller -> allOf(ownerAndSpace(caller), not(allowIf(caller.hasRole("suspended")))) }
            },
            "closure-safe-not" to accessPolicy<Cart> {
                readWrite { caller -> allOf(ownerAndSpace(caller), allowIf(caller.hasRole("suspended")?.not())) }
            },
        ).forEach { (kind, policy) ->
            val access = AccessPolicies.of(queryManifest(), setOf(CONTEXT), listOf(policy), { listOf(cartType) })
            val node = node(policies = listOf(AccessQueryPolicy(access)))
            val routes = routes(node)

            val vouched = routes.readAll(callersRoot)
            vouched.first().status.assert().describedAs(kind).isEqualTo(200)
            vouched.first().body!!["list"].size().assert().describedAs(kind).isEqualTo(0)
            vouched.last().status.assert().describedAs(kind).isEqualTo(404)

            val own = routes.readAll(servicesOwnRoot)
            own.first().body!!["list"].size().assert().describedAs(kind).isEqualTo(1)
            own.last().status.assert().describedAs(kind).isEqualTo(200)

            node.query("""{"kind":"list","filter":{"op":"match-all"}}""").body!!["list"].size().assert()
                .describedAs(kind).isEqualTo(1)
            node.http.get("/shop/cart/c-1/state", "alice").status.assert().describedAs(kind).isEqualTo(200)
        }
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
