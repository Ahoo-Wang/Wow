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
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A call's wait goes on only when its origin is a node of the calling service (review R2.3-1): a trusted caller must
 * not have the target send its signals, and the credential they carry, to an address of its choosing in the name of
 * the target's own service or of a third one. Nor at an address of its choosing in its own name (#7788): an origin's
 * address is a host and a port, and a call whose wait names anything else is refused.
 */
class CallWaitOriginTest {
    /** The signals the target sends to other nodes: what an attacker's address would receive. */
    private val sent = CopyOnWriteArrayList<Pair<Origin, WaitSignal>>()
    private val commands = CopyOnWriteArrayList<Command<*>>()
    private val gateway: CommandGateway = gatewayOf()

    /** The target's gateway, its cart in the tenant [tenants] gives it. */
    private fun gatewayOf(tenants: TenantPolicy = TenantPolicy.CALLERS): CommandGateway = run {
        val registry = WaitRegistry()
        val origin = Origin(TARGET_SERVICE, "shop-node-1")
        val coordinator = WaitCoordinator(
            Executor(Kernel(InMemoryEventLog(partitions = 2))),
            registry,
            NO_SUBSCRIPTIONS,
            LocalSignalSender(origin.node, registry) { to, signal, _ -> sent += to to signal },
            origin,
            WaitOptions(maxTimeout = 30.seconds),
        )
        CommandGateway(
            ModelRegistry(listOf(cartModel(commands))),
            mapOf(CONTEXT to coordinator),
            committed = CommittedRequests.NONE,
            tenants = tenants,
            policies = WritePolicies.NONE,
        )
    }
    private val tokens = DeclaredServices.resolver(TENANT)
    private val calls: WebTestClient =
        WebTestClient.bindToRouterFunction(callRoutes(cartManifest(), gateway, tokens)).build()

    private fun callWith(
        origin: Origin,
        request: CallRequest? = null,
        acting: String? = null,
        calls: WebTestClient = this.calls,
        id: String = "call-1",
        source: String? = null,
    ): Answer {
        val wait = WaitContext("w-1", origin, listOf(Hop.committed(CONTEXT)), System.currentTimeMillis() + 60_000)
        val root = Causation("root-1", "basket/acme/alice@2")
        val facts = mapOf(RequestFacts.APP_ID to "console")
        val alice = Operator("alice", TENANT)
        // A saga's call names its causation; a caller's request none (#7692).
        val causation = root.takeIf { request == null }
        val call = CallContext(id, TENANT, Scope("alice"), causation, alice, wait, facts, acting, request, source)
        return calls.post().uri("/shop/cart/open-cart")
            .header(WowHeaders.REQUEST_ID, id)
            .header(WowHeaders.SERVICE, CALLER_SERVICE)
            .header(WowHeaders.CALL, CallHeaders.format(call))
            .header("Content-Type", "application/json")
            .bodyValue("""{"note":"hi"}""")
            .answer()
    }

    @Test
    fun `a wait the calling service started should be signalled at its origin`() {
        val origin = Origin(CALLER_SERVICE, "basket-node-1")
        callWith(origin).status.assert().isEqualTo(200)
        sent.map { it.first }.assert().contains(origin)
        sent.map { it.second.waitId }.assert().contains("w-1")
    }

    @Test
    fun `a wait naming the target's own service should be dropped`() {
        // The exfiltration of R2.3-1: the target must not signal its own service on behalf of another caller.
        callWith(Origin(TARGET_SERVICE, "n")).status.assert().isEqualTo(200)
        commands.assert().hasSize(1)
        sent.assert().isEmpty()
        // The call goes on without its wait, still with the root request's facts (decision D236).
        commands.single().headers[RequestFacts.APP_ID].assert().isEqualTo("console")
    }

    @Test
    fun `a wait naming a third service should be dropped too`() {
        // The target would send this signal naming its own service.
        callWith(Origin("payment-service", "n")).status.assert().isEqualTo(200)
        commands.assert().hasSize(1)
        sent.assert().isEmpty()
    }

    @Test
    fun `a dropped wait should keep the rest of the call, so a caller's request is still admitted as that caller's`() {
        // Were the request dropped with the wait, the call would pass as the calling service's own derived command,
        // which names any scope (#7509).
        val elsewhere = CallRequest(crossScope = false, target = TargetScope.of("other"))
        val refused = callWith(Origin(TARGET_SERVICE, "n"), elsewhere)
        refused.status.assert().isEqualTo(403)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        commands.assert().isEmpty()
        sent.assert().isEmpty()
    }

    @Test
    fun `a dropped wait should keep the tenant the calling saga acts for, so a fixed tenant takes the call`() {
        // The cart fixed to another tenant: the root's tenant, the one the saga acts for, names none (#7509).
        val fixed = gatewayOf(TenantPolicy.fixed(mapOf(cartType to "warehouse")))
        val routes = WebTestClient.bindToRouterFunction(callRoutes(cartManifest(), fixed, tokens)).build()
        callWith(Origin(TARGET_SERVICE, "n"), acting = TENANT, calls = routes)
            .status.assert().isEqualTo(200)
        commands.single().ref.tenantId.assert().isEqualTo("warehouse")
        sent.assert().isEmpty()
    }

    /** Dropped with the wait, the command would record no source, and its repeat park the calling saga. */
    @Test
    fun `a dropped wait should keep the source commit of the call`() {
        callWith(Origin(TARGET_SERVICE, "n"), id = "wow:call-1", source = "append-1").status.assert().isEqualTo(200)
        commands.single().sourceAppendId.assert().isEqualTo("append-1")
        sent.assert().isEmpty()
    }

    private companion object {
        const val TARGET_SERVICE = "shop-service"
        const val CALLER_SERVICE = "basket-service"

        val NO_SUBSCRIPTIONS = object : SubscriptionDirectory {
            override fun kindOf(context: String, subscription: String): FunctionKind? = null

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
    }
}
