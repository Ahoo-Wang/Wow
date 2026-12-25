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

package me.ahoo.wow.runtime.binding

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * A `@Blocking` handler of a running node whose thread blocks for good ends at its attempt's timeout (#8425): the
 * thread is interrupted, the attempt fails with a [HandlerTimeoutException], and the aggregate parks once its budget
 * is spent, an `@OnEvent` handler's or an `@OnRejected` one's, whose time is the deriving handling's.
 */
class BlockingTimeoutNodeTest {
    private val backends = InMemoryBackends(partitions = 4)

    /** What the blocked handlers wait on; nothing is ever put in it, but at the end to let a thread go. */
    private val blocked = LinkedBlockingQueue<Unit>()
    private val blocks = AtomicInteger()
    private val interrupts = AtomicInteger()
    private var node: ServiceNode? = null

    /** Two attempts, each with far more time than a handler takes to reach its block. */
    private val budget = HandlerRetry(maxAttempts = 2, timeout = 1.seconds)

    /** Blocks its virtual thread on [blocked], counting the interrupts that end it. */
    private fun block() {
        blocks.incrementAndGet()
        try {
            blocked.take()
        } catch (interrupted: InterruptedException) {
            interrupts.incrementAndGet()
            throw interrupted
        }
    }

    private fun start(saga: ProcessorBinding<*>): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
    ).also {
        node = it
        runBlocking { it.start() }
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        repeat(STRAYS) { blocked.put(Unit) }
        node?.stop() ?: Unit
    }

    private fun request(aggregate: String, command: String, items: List<String>, id: String) = ServerCommandRequest(
        context = SHOP,
        aggregate = aggregate,
        command = command,
        body = CommandBody.of("""{"items":[${items.joinToString { "\"$it\"" }}]}"""),
        caller = Caller(TENANT, Scope(ownerId = "bob")),
        aggregateId = id,
        wait = WaitPlan.COMMITTED,
    )

    private suspend fun ServiceNode.place(id: String, vararg items: String) {
        gateway.execute(request("cart", "AddItems", listOf("apple"), "bob"))
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        gateway.execute(request("order", "Place", items.toList(), id))
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    private suspend fun parkedOnTimeout(order: String) {
        val id = SubscriptionId(SHOP, SAGA)
        val ref = ORDER.ref(TENANT, order)
        eventually { backends.opened.getValue(SHOP).ledger.parked(id, ref) != null }
        backends.opened.getValue(SHOP).ledger.parked(id, ref)!!.reason.assert()
            .startsWith(HandlerTimeoutException::class.java.name)
        // Every attempt that reached its block was interrupted there (one whose timeout came first was cancelled
        // before). The attempts run one after the other in the aggregate's lane, and each counts before its failure
        // reaches the retry or the park, so the counts are settled once it is parked.
        blocks.get().assert().isGreaterThanOrEqualTo(1)
        interrupts.get().assert().isEqualTo(blocks.get())
    }

    @Test
    fun `a blocked @OnEvent handler should end at its timeout, and its aggregate park`(): Unit = runBlocking {
        val saga = ProcessorBinding.saga(
            "CartSaga",
            "onOrderPlaced",
            OrderState::class.java,
            blocking = true,
            retry = budget,
            derives = listOf(RemoveItems::class.java),
        ) { _, _ ->
            block()
            emptyList()
        }
        start(saga).place("o-1", "apple")
        parkedOnTimeout("o-1")
    }

    @Test
    fun `a blocked @OnRejected handler should end at the deriving handler's timeout, and its aggregate park`(): Unit =
        runBlocking {
            val onRejected = RejectionBinding.of(
                "CartSaga",
                "onRemoveRejected",
                RemoveItems::class.java,
                blocking = true,
            ) { _, _ ->
                block()
                emptyList()
            }
            val saga = ProcessorBinding.saga(
                "CartSaga",
                "onOrderPlaced",
                OrderState::class.java,
                rejections = listOf(onRejected),
                retry = budget,
                derives = listOf(RemoveItems::class.java),
            ) { event, _ ->
                val owner = event.scope.ownerId ?: return@saga emptyList()
                listOf(CommandRequest.to(CART.ref(event.ref.tenantId, owner), RemoveItems(listOf(FORBIDDEN_ITEM))))
            }
            start(saga).place("o-2", FORBIDDEN_ITEM)
            parkedOnTimeout("o-2")
        }

    private companion object {
        const val SAGA = "CartSaga.onOrderPlaced"

        /** More than the threads the tests block: each is let go at the end, where nothing interrupted it. */
        const val STRAYS = 8
    }
}
