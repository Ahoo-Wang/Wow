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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A call's wait is bounded by the timeout its caller states (`Wow-Wait-Timeout`, [ServerCommandRequest.wait]), at most
 * the target's maximum, the target's default when it states none (#7787): the calling node waits that long and a
 * grace, so a target that waited its own default instead answered after its caller had given up.
 */
class CallWaitBoundTest {
    data class AddItem(val sku: String)
    data class ItemAdded(val sku: String)

    class Cart

    private val commands = CopyOnWriteArrayList<Command<*>>()
    private val model = aggregate<Cart>(CONTEXT, "cart") {
        initial { Cart() }
        decide<AddItem>(Creation.ALLOWED) { _, body ->
            commands += command
            Decision.events(ItemAdded(body.sku))
        }
        evolve<ItemAdded> { }
    }
    private val registry = WaitRegistry()
    private val log = InMemoryEventLog(partitions = 2)

    /** Holds every command back until it completes, when set: an execution that outlasts its caller. */
    @Volatile
    private var hold: CompletableDeferred<Unit>? = null

    private val coordinator = WaitCoordinator(
        Executor(Kernel(log), laneCapacity = 4),
        registry,
        SubscriptionDirectory.NONE,
        LocalSignalSender(ORIGIN.node, registry),
        ORIGIN,
        WaitOptions(maxTimeout = MAX, defaultTimeout = DEFAULT),
        router = CommandRouter { _, _, _, local ->
            hold?.await()
            local()
        },
    )

    private val gateway = CommandGateway(
        ModelRegistry(listOf(model)),
        mapOf(CONTEXT to coordinator),
        committed = CommittedRequests.of(log),
        policies = WritePolicies.NONE,
    )

    private val service = Caller(subject = "service:basket", service = true)
    private val buyer = Caller(TENANT, Scope("alice"), subject = "alice")

    private fun call(id: String = "1") = CallContext(
        commandId = "call-$id",
        tenantId = TENANT,
        scope = Scope("alice"),
        causation = Causation("root-1", "basket/t/alice@2"),
        operator = Operator("alice", TENANT),
    )

    private fun request(caller: Caller, call: CallContext?, wait: WaitPlan?, id: String = "1") = ServerCommandRequest(
        context = CONTEXT,
        aggregate = "cart",
        command = "AddItem",
        body = CommandBody.of("""{"sku":"mug"}"""),
        caller = caller,
        aggregateId = "cart-$id",
        requestId = "request-$id",
        wait = wait,
        call = call,
    )

    /** One row: what the request states, and the plan its admitted command waits by. */
    private data class Row(val name: String, val call: Boolean, val stated: WaitPlan?, val plan: WaitPlan)

    @Test
    fun `a call should wait the timeout it states, at most the maximum, the default when it states none`(): Unit =
        runBlocking {
            val handled = Hop.handled("CartSaga.onItemAdded", CONTEXT)
            val rows = listOf(
                Row("a call stating less than the default", true, stated(3.seconds), committed(3.seconds)),
                Row("a call stating more than the maximum", true, stated(60.seconds), committed(MAX)),
                Row("a call stating more than the default", true, stated(20.seconds), committed(20.seconds)),
                Row("a call stating no wait", true, null, committed(DEFAULT)),
                // The plan the edge builds from a Wow-Wait with no Wow-Wait-Timeout: the gateway's own default.
                Row("a call stating a plan and no timeout", true, edgeFilled(handled), committed(DEFAULT)),
                Row(
                    "a call stating a plan of its own",
                    true,
                    WaitPlan.of(handled).within(3.seconds),
                    committed(3.seconds),
                ),
                Row("a request stating its wait", false, stated(3.seconds), stated(3.seconds)),
            )
            val waited = rows.mapIndexed { index, row ->
                commands.clear()
                val caller = if (row.call) service else buyer
                val result = gateway.execute(request(caller, call("$index").takeIf { row.call }, row.stated, "$index"))
                result.status.assert().describedAs("${row.name}: $result").isEqualTo(CommandResult.Status.SUCCEEDED)
                row.name to commands.single().wait
            }
            waited.assert().isEqualTo(rows.map { it.name to it.plan })
        }

    @Test
    fun `a call whose outcome is not known within the timeout its caller states should answer a timeout then`(): Unit =
        runBlocking {
            val held = CompletableDeferred<Unit>().also { hold = it }
            // The default is 10 seconds: a call that waited it would outlast this bound.
            val result = withTimeout(5.seconds) {
                gateway.execute(request(service, call(), WaitPlan.DEFAULT.within(100.milliseconds)))
            }
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.FAILED)
            result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
            result.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            held.complete(Unit)
            coordinator.join()
            commands.single().id.assert().isEqualTo("call-1")
        }

    private fun committed(timeout: Duration): WaitPlan = WaitPlan.COMMITTED.within(timeout)

    private fun stated(timeout: Duration): WaitPlan = WaitPlan.DEFAULT.within(timeout)

    private fun edgeFilled(hop: Hop): WaitPlan = WaitPlan.of(hop).within(gateway.defaultWaitTimeout(CONTEXT))

    private companion object {
        const val CONTEXT = "shop"
        const val TENANT = "t1"
        val ORIGIN = Origin("shop", "node-1", "127.0.0.1:9090")
        val DEFAULT = 10.seconds
        val MAX = 30.seconds
    }
}
