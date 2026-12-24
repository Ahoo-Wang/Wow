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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.Alias
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.SagaMemberBinding
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.eachEvent
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextCommandTypes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end proof for #10334: a commit handled in release 1 and redelivered in release 2 — after the derived command
 * class was renamed with `@Alias` and/or an earlier event of the same commit was retired — derives the exact same
 * request id, so the target aggregate answers `duplicate = true` and commits nothing a second time.
 */
class RedeliveredAfterEvolutionTest {
    data class OrderState(val id: String, var note: String = "")
    data class CartState(val id: String, var count: Int = 0)

    data class Place(val note: String)
    data class OldEvent(val note: String)
    data class KeptEvent(val note: String)
    data class OtherEvent(val note: String)

    data class OldCommand(val note: String)

    @Alias("OldCommand")
    data class NewCommand(val note: String)

    data class CartUpdated(val note: String)

    private var activeNode: ServiceNode? = null

    @AfterEach
    fun stop(): Unit = runBlocking {
        activeNode?.stop()
        activeNode = null
    }

    private fun orderModel(retireOld: Boolean): AggregateModel<OrderState> = aggregate(SHOP, "order") {
        initial { OrderState(it.id) }
        lifecycle()
        decide<Place>(Creation.ALLOWED) { _, cmd ->
            Decision.events(OldEvent(cmd.note), KeptEvent(cmd.note))
        }
        if (retireOld) {
            retired("$SHOP.order.OldEvent")
        } else {
            evolve<OldEvent> { }
        }
        evolve<KeptEvent> { note = it.note }
        evolve<OtherEvent> { }
    }

    private fun cartModel(renamed: Boolean, decided: CopyOnWriteArrayList<String>): AggregateModel<CartState> =
        aggregate(SHOP, "cart") {
            initial { CartState(it.id) }
            lifecycle()
            if (renamed) {
                decide<NewCommand>(Creation.ALLOWED) { _, cmd ->
                    decided += cmd.note
                    Decision.events(CartUpdated(cmd.note))
                }
                alias<NewCommand>("$SHOP.cart.OldCommand")
            } else {
                decide<OldCommand>(Creation.ALLOWED) { _, cmd ->
                    decided += cmd.note
                    Decision.events(CartUpdated(cmd.note))
                }
            }
            evolve<CartUpdated> { count++ }
        }

    private fun manifest(renamed: Boolean, retired: Boolean): Manifest {
        val cmdName = if (renamed) "NewCommand" else "OldCommand"
        val aliases = if (renamed) listOf("OldCommand") else emptyList()
        val orderEvents = buildList {
            if (!retired) add(EventManifest("OldEvent", schema = "#/\$defs/OldEvent"))
            add(EventManifest("KeptEvent", schema = "#/\$defs/KeptEvent"))
            add(EventManifest("OtherEvent", schema = "#/\$defs/OtherEvent"))
        }
        return Manifest(
            service = ServiceInfo(SERVICE),
            contexts = listOf(
                ContextManifest(
                    name = SHOP,
                    aggregates = listOf(
                        AggregateManifest(
                            name = "order",
                            state = StateManifest("#/\$defs/OrderState"),
                            commands = listOf(
                                CommandManifest(
                                    name = "Place",
                                    schema = "#/\$defs/Place",
                                    creation = Creation.ALLOWED,
                                    routes = listOf(RouteManifest("POST", "/orders/{id}")),
                                ),
                            ),
                            events = orderEvents,
                            retired = if (retired) listOf("OldEvent") else emptyList(),
                        ),
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest("#/\$defs/CartState"),
                            commands = listOf(
                                CommandManifest(
                                    name = cmdName,
                                    aliases = aliases,
                                    schema = "#/\$defs/$cmdName",
                                    creation = Creation.ALLOWED,
                                    routes = listOf(RouteManifest("POST", "/carts/{id}")),
                                ),
                            ),
                            events = listOf(EventManifest("CartUpdated", schema = "#/\$defs/CartUpdated")),
                        ),
                    ),
                ),
            ),
            defs = defsOf(cmdName, if (renamed) NewCommand::class.java else OldCommand::class.java),
        )
    }

    private fun defsOf(cmdName: String, cmdClass: Class<*>): Map<String, Map<String, Any>> = mapOf(
        "OrderState" to mapOf("type" to "object", "x-wow-class" to OrderState::class.java.name),
        "CartState" to mapOf("type" to "object", "x-wow-class" to CartState::class.java.name),
        "Place" to mapOf("type" to "object", "x-wow-class" to Place::class.java.name),
        "OldEvent" to mapOf("type" to "object", "x-wow-class" to OldEvent::class.java.name),
        "KeptEvent" to mapOf("type" to "object", "x-wow-class" to KeptEvent::class.java.name),
        "OtherEvent" to mapOf("type" to "object", "x-wow-class" to OtherEvent::class.java.name),
        cmdName to mapOf("type" to "object", "x-wow-class" to cmdClass.name),
        "CartUpdated" to mapOf("type" to "object", "x-wow-class" to CartUpdated::class.java.name),
    )

    private fun perEventSaga(
        renamed: Boolean,
        commits: CopyOnWriteArrayList<CommandReceipt.Committed<*>>,
        invocationKeys: CopyOnWriteArrayList<String>,
    ): ProcessorBinding<*> {
        val cmdClass = if (renamed) NewCommand::class.java else OldCommand::class.java
        val onCommitted = CommittedBinding.of<Any>("OrderSaga", "onUpdated", null) { receipt, _ ->
            commits += receipt
            emptyList()
        }
        return ProcessorBinding.saga(
            "OrderSaga",
            "onKept",
            OrderState::class.java,
            startFrom = StartFrom.BEGINNING,
            commits = listOf(onCommitted),
            derives = listOf(cmdClass),
            eventType = KeptEvent::class.java,
        ) { event, context ->
            eachEvent(event, KeptEvent::class.java, context) { typed, ctx ->
                invocationKeys += ctx.invocationKey
                val body: Any = if (renamed) NewCommand(typed.event.note) else OldCommand(typed.event.note)
                CommandRequest.to(CART.ref(event.ref.tenantId, "c-1"), body)
            }
        }
    }

    private fun sharedSaga(
        renamed: Boolean,
        commits: CopyOnWriteArrayList<CommandReceipt.Committed<*>>,
        invocationKeys: CopyOnWriteArrayList<String>,
    ): ProcessorBinding<*> {
        val cmdClass = if (renamed) NewCommand::class.java else OldCommand::class.java
        val onCommitted = CommittedBinding.of<Any>("OrderSaga", "onUpdated", null) { receipt, _ ->
            commits += receipt
            emptyList()
        }
        val member = SagaMemberBinding.of<OrderState, KeptEvent>(
            "OrderSaga",
            "onKept",
            KeptEvent::class.java,
            derives = listOf(cmdClass),
        ) { typed, ctx ->
            invocationKeys += ctx.invocationKey
            val body: Any = if (renamed) NewCommand(typed.event.note) else OldCommand(typed.event.note)
            listOf(CommandRequest.to(CART.ref(typed.ref.tenantId, "c-1"), body))
        }
        val otherMember = SagaMemberBinding.of<OrderState, OtherEvent>(
            "OrderSaga",
            "onOther",
            OtherEvent::class.java,
        ) { _, _ -> emptyList() }
        return ProcessorBinding.sharedSaga(
            "OrderSaga",
            SHARED_SUB,
            OrderState::class.java,
            members = listOf(member, otherMember),
            startFrom = StartFrom.BEGINNING,
            commits = listOf(onCommitted),
        )
    }

    private suspend fun startNode(
        nodeId: String,
        renamed: Boolean,
        retired: Boolean,
        decided: CopyOnWriteArrayList<String>,
        backends: BackendFactory,
        saga: ProcessorBinding<*>,
    ): ServiceNode = ServiceNode(
        SERVICE,
        nodeId,
        "$nodeId.internal:9090",
        listOf(orderModel(retireOld = retired), cartModel(renamed = renamed, decided = decided)),
        manifest(renamed = renamed, retired = retired),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
    ).also {
        activeNode = it
        it.start()
    }

    private fun redeliveryBackends(store: ContextBackends): BackendFactory {
        val fresh = ContextBackends(
            log = store.log,
            checkpoints = InMemoryCheckpointStore(),
            leases = InMemoryLeaseStore(),
            ledger = InMemoryFailureLedger(),
            snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
            reservations = InMemoryReservationStore(),
        )
        return BackendFactory { context ->
            require(context == SHOP) { "Unexpected context $context" }
            fresh
        }
    }

    private suspend fun verifyRedelivery(
        renameCommand: Boolean,
        retireOldEvent: Boolean,
        shared: Boolean = false,
    ) {
        val backends = InMemoryBackends(partitions = 1)
        val decided = CopyOnWriteArrayList<String>()
        val commitsV1 = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
        val keysV1 = CopyOnWriteArrayList<String>()
        val subName = if (shared) "OrderSaga.$SHARED_SUB" else SAGA
        val sagaV1 = if (shared) sharedSaga(false, commitsV1, keysV1) else perEventSaga(false, commitsV1, keysV1)

        val node1 = startNode("node-1", renamed = false, retired = false, decided, backends, sagaV1)
        val plan = WaitPlan(listOf(Hop.committed(SHOP), Hop.handled(subName, SHOP), Hop.committed(SHOP)))
        val results = node1.gateway.send(
            ServerCommandRequest(
                context = SHOP,
                aggregate = "order",
                command = "Place",
                body = CommandBody.of("""{"note":"v1"}"""),
                caller = Caller(TENANT, Scope(ownerId = "bob")),
                aggregateId = "o-1",
                wait = plan,
            ),
        ).toList()
        results.last().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        eventually { commitsV1.size == 1 }
        val firstReceipt = commitsV1.single()
        firstReceipt.result.duplicate.assert().isFalse()
        decided.assert().containsExactly("v1")
        node1.stop()
        activeNode = null

        val store = backends.opened.getValue(SHOP)
        store.log.read(CART.ref(TENANT, "c-1"), 1).toList().assert().hasSize(1)
        val commitsV2 = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
        val keysV2 = CopyOnWriteArrayList<String>()
        val sagaV2 = if (shared) {
            sharedSaga(renameCommand, commitsV2, keysV2)
        } else {
            perEventSaga(renameCommand, commitsV2, keysV2)
        }
        val node2 = startNode("node-2", renameCommand, retireOldEvent, decided, redeliveryBackends(store), sagaV2)
        eventually { commitsV2.size == 1 }
        val secondReceipt = commitsV2.single()
        secondReceipt.commandId.assert().isEqualTo(firstReceipt.commandId)
        secondReceipt.result.duplicate.assert().isTrue()
        keysV2.assert().isEqualTo(keysV1)
        store.log.read(CART.ref(TENANT, "c-1"), 1).toList().assert().hasSize(1)
        decided.assert().containsExactly("v1")
        node2.stop()
        activeNode = null
    }

    @Test
    fun `renaming command with @Alias and retiring an earlier event derives the same request id and answers duplicate`():
        Unit = runBlocking {
        verifyRedelivery(renameCommand = true, retireOldEvent = true)
    }

    @Test
    fun `renaming command with @Alias alone derives the same request id and answers duplicate`(): Unit = runBlocking {
        verifyRedelivery(renameCommand = true, retireOldEvent = false)
    }

    @Test
    fun `retiring an earlier event alone derives the same request id and answers duplicate`(): Unit = runBlocking {
        verifyRedelivery(renameCommand = false, retireOldEvent = true)
    }

    @Test
    fun `shared saga redelivering after command rename and event retirement derives the same request id and answers duplicate`():
        Unit = runBlocking {
        verifyRedelivery(renameCommand = true, retireOldEvent = true, shared = true)
    }

    @Test
    fun `ContextCommandTypes resolves local model first alias and falls back to peer contracts with aliases`() {
        val peerType = AggregateType("inventory", "stock")
        val peerManifest = Manifest(
            service = ServiceInfo("inventory-service"),
            contexts = listOf(
                ContextManifest(
                    name = "inventory",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "stock",
                            state = StateManifest("#/\$defs/CartState"),
                            commands = listOf(
                                CommandManifest(
                                    name = "NewCommand",
                                    aliases = listOf("OldReserve", "MidReserve"),
                                    schema = "#/\$defs/NewCommand",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "CartState" to mapOf("type" to "object", "x-wow-class" to CartState::class.java.name),
                "NewCommand" to mapOf("type" to "object", "x-wow-class" to NewCommand::class.java.name),
            ),
        )
        val types = ContextCommandTypes(
            listOf(cartModel(renamed = true, decided = CopyOnWriteArrayList())),
            ContractDirectory.of(peerManifest),
        )
        types.derivedNameOf(CART, NewCommand::class.java).assert().isEqualTo("$SHOP.cart.OldCommand")
        types.derivedNameOf(CART, Place::class.java).assert().isNull()
        types.nameOf(peerType, NewCommand::class.java).assert().isEqualTo("inventory.stock.NewCommand")
        types.derivedNameOf(peerType, NewCommand::class.java).assert().isEqualTo("inventory.stock.OldReserve")
    }

    private companion object {
        const val SERVICE = "shop-service"
        const val SHOP = "shop"
        const val TENANT = "t"
        const val SAGA = "OrderSaga.onKept"
        const val SHARED_SUB = "order-flow"
        val ORDER = AggregateType(SHOP, "order")
        val CART = AggregateType(SHOP, "cart")
    }
}
