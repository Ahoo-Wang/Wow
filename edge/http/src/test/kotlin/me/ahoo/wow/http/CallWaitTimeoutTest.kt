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
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A call's wait at the target's edge (#7787): the timeout its caller states in `Wow-Wait-Timeout` bounds it, at most
 * the target's maximum; a call that states none, or a plan without a timeout, waits the target's default, which the
 * edge fills in from the same coordinator as the gateway falls back to.
 */
class CallWaitTimeoutTest {
    private val commands = CopyOnWriteArrayList<Command<*>>()
    private val gateway: CommandGateway = run {
        val registry = WaitRegistry()
        val origin = Origin("shop-service", "shop-node-1", "127.0.0.1:9090")
        CommandGateway(
            ModelRegistry(listOf(cartModel(commands))),
            mapOf(
                CONTEXT to WaitCoordinator(
                    Executor(Kernel(InMemoryEventLog(partitions = 2))),
                    registry,
                    NO_SUBSCRIPTIONS,
                    LocalSignalSender(origin.node, registry),
                    origin,
                    WaitOptions(maxTimeout = 30.seconds, defaultTimeout = 10.seconds),
                ),
            ),
            committed = CommittedRequests.NONE,
            policies = WritePolicies.NONE,
        )
    }
    private val calls: WebTestClient = WebTestClient
        .bindToRouterFunction(callRoutes(cartManifest(), gateway, DeclaredServices.resolver(TENANT)))
        .build()

    /** The plan of the command a call with [headers] admitted, as the call's id [id] names it. */
    private fun planOf(id: String, headers: Map<String, String>): WaitPlan? {
        val call = CallContext(
            commandId = "call-$id",
            tenantId = TENANT,
            scope = Scope("alice"),
            causation = Causation("root-$id", "basket/acme/alice@2"),
            operator = Operator("alice", TENANT),
        )
        val request = calls.post().uri("/shop/cart/open-cart")
            .header(WowHeaders.SERVICE, "basket-service")
            .header(WowHeaders.CALL, CallHeaders.format(call))
            .header("Content-Type", "application/json")
        headers.forEach { (name, value) -> request.header(name, value) }
        request.bodyValue("""{"note":"hi"}""").answer().status.assert().describedAs(id).isEqualTo(200)
        return commands.lastOrNull { it.id == "call-$id" }?.wait
    }

    @Test
    fun `a call should wait the timeout its Wow-Wait-Timeout states, the target's default without one`() {
        val rows = listOf(
            Triple("3s", mapOf(WowHeaders.WAIT_TIMEOUT to "3s"), 3.seconds),
            Triple("20s", mapOf(WowHeaders.WAIT_TIMEOUT to "20s"), 20.seconds),
            Triple("60s", mapOf(WowHeaders.WAIT_TIMEOUT to "60s"), 30.seconds),
            Triple("none", emptyMap(), 10.seconds),
            Triple("plan", mapOf(WowHeaders.WAIT to "committed"), 10.seconds),
            Triple("plan-3s", mapOf(WowHeaders.WAIT to "committed", WowHeaders.WAIT_TIMEOUT to "3s"), 3.seconds),
        )
        rows.map { (id, headers, _) -> id to planOf(id, headers) }
            .assert().isEqualTo(rows.map { (id, _, timeout) -> id to WaitPlan.COMMITTED.within(timeout) })
    }

    private companion object {
        val NO_SUBSCRIPTIONS = object : SubscriptionDirectory {
            override fun kindOf(context: String, subscription: String): FunctionKind? = null

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
    }
}
