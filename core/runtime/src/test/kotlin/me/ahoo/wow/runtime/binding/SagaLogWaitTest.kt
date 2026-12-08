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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.OriginAddresses
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A wait read back from the node's own log whose origin names no host and port, as a node of the release before wrote
 * one (#7788): the log's reader leaves it out, so the saga that handles the entry inherits none, and its call to
 * another service is made without it and runs. Were the wait handed on, the peer would refuse the call (400) and the
 * saga's every retry with it, parking the order.
 */
class SagaLogWaitTest {
    private val inMemory = InMemoryBackends(partitions = 4)
    private val calls = CopyOnWriteArrayList<OutgoingCall>()
    private val logged = LoggedEvents.of<OriginAddresses>()

    /**
     * The order's first commit as a node of the release before appended it, in the context's shared log: its wait's
     * origin, that node, at an address with a path after its port, the next hop this saga's.
     */
    private suspend fun appendedByOlderNode(ref: AggregateRef) {
        val scratch = InMemoryEventLog(partitions = 4)
        val coordinator = WaitCoordinator(
            Executor(Kernel(scratch)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender.NONE,
            Origin(SHOP_SERVICE, OLDER_NODE, "node-0.internal:9090"),
            WaitOptions(),
        )
        val place = Command("c-1", "r-1", ref, Place(listOf("apple")), scope = Scope(ownerId = "alice"))
        coordinator.execute(orderModel(), place).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        coordinator.close()
        val stream = scratch.read(ref).toList().single()
        val wait = WaitContext(
            "w-0",
            Origin(SHOP_SERVICE, OLDER_NODE, OLDER_ADDRESS),
            listOf(Hop.handled(saga.name, SHOP), Hop.committed("mail")),
            System.currentTimeMillis() + 60_000,
        )
        inMemory.backends(SHOP).log.append(stream, TransportCodec.encode(Transport(wait = wait)))
    }

    /** Calls the owner's mail box with the ordered items, then adds them to the owner's cart. */
    private suspend fun deliver(event: StateEvent<OrderState>, context: SagaContext): List<CommandRequest<*>> {
        val owner = checkNotNull(event.scope.ownerId)
        return event.events.filterIsInstance<Placed>().flatMap {
            context.call(CommandRequest.to(BOX.ref(event.ref.tenantId, owner), Deliver(it.items)))
            listOf(CommandRequest.to(CART.ref(event.ref.tenantId, owner), AddItems(it.items)))
        }
    }

    private val saga = ProcessorBinding.saga(
        "MailSaga",
        "onOrderPlaced",
        OrderState::class.java,
        retry = HandlerRetry(maxAttempts = 2),
        derives = listOf(AddItems::class.java),
        calls = listOf(Deliver::class.java),
        handle = ::deliver,
    )

    private val node = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        inMemory,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
        contracts = ContractDirectory(shopManifest(), listOf(ManifestFragment("mail-service", mailManifest()))),
        caller = CommandCaller { call ->
            calls += call
            resultOf(call)
        },
    )

    @AfterEach
    fun stop(): Unit = runBlocking {
        node.stop()
        logged.close()
    }

    @Test
    fun `a saga handling a log entry whose wait names no address should call the peer without it, and run`(): Unit =
        runBlocking {
            node.start()
            appendedByOlderNode(ORDER.ref(TENANT, "o-1"))

            eventually { calls.isNotEmpty() }
            val call = calls.single()
            call.type.assert().isEqualTo("mail.box.Deliver")
            call.wait.assert().isNull()
            // The saga is not parked: its derived command to the cart committed too.
            eventually { inMemory.backends(SHOP).log.read(CART.ref(TENANT, "alice")).toList().isNotEmpty() }
            val warnings = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.assert().hasSize(1)
            warnings.single().assert().contains("node $OLDER_NODE", "service $SHOP_SERVICE", "of the log of shop.order")
                .doesNotContain(OLDER_ADDRESS)
        }

    private companion object {
        const val OLDER_NODE = "node-0"
        const val OLDER_ADDRESS = "10.0.0.5:9191/"
        val BOX = AggregateType("mail", "box")

        fun resultOf(call: OutgoingCall) = CommandResult(
            commandId = call.command.id,
            requestId = call.command.requestId,
            correlationId = call.command.causation!!.correlationId,
            ref = call.command.ref,
            hop = Hop.committed("mail"),
            function = FunctionInfo(FunctionKind.COMMAND, "mail", "box", call.name),
            status = CommandResult.Status.SUCCEEDED,
            version = 1,
            signalTime = 1L,
        )

        /** The mail service's Manifest, a peer of the shop's: its box takes [Deliver]. */
        fun mailManifest(): Manifest = Manifest(
            service = ServiceInfo("mail-service"),
            contexts = listOf(
                ContextManifest(
                    "mail",
                    aggregates = listOf(
                        AggregateManifest(
                            "box",
                            state = StateManifest(Manifest.schemaRef("mail.box")),
                            commands = listOf(
                                CommandManifest("Deliver", schema = Manifest.schemaRef("mail.box.Deliver")),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "mail.box" to mapOf("type" to "object", CLASS_KEYWORD to "BoxState"),
                "mail.box.Deliver" to mapOf("type" to "object", CLASS_KEYWORD to Deliver::class.java.name),
            ),
        )
    }
}
