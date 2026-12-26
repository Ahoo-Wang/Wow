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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.RemoteOwner
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #11058 for the commands a saga derives to its own context: the owner of the target did not answer in time and is
 * deciding the command still, the handling is run again, and by now the validators refuse the command. It is no
 * rejected command: the saga's `@OnRejected` handler would undo what commits a moment later.
 */
class DerivedUnsettledRetryTest {
    private val root = Causation("root", "shop.order/$TENANT/o-1@2")
    private val log = InMemoryEventLog()
    private val held = HeldLog(log)
    private val added = CopyOnWriteArrayList<Command<*>>()
    private val owner = RemoteOwner(Executor(Kernel(held)))

    private fun derived(
        owner: RemoteOwner = this.owner,
        validator: CommandValidator = RefusingLater(AddItems::class.java),
    ) = DerivedCommands(
        listOf(cartModel(added = added)),
        RemoteOwner.coordinatorOf("node-1", Executor(Kernel(log)), owner),
        admission = admissionOf(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)), listOf(validator)),
    )

    private fun adding(ref: AggregateRef = CART.ref(TENANT, "alice"), item: String = "apple"): Command<*> =
        Command("c-1", "c-1", ref, AddItems(listOf(item)), causation = root)

    @Test
    fun `a derived command refused while its first attempt is in flight is committed for addressed and voided for id-less creation`():
        Unit = runBlocking {
        // Addressed command waits in the aggregate's lane behind attempt 1 and becomes its duplicate.
        val addressedHeld = HeldLog(log)
        val addressedOwner = RemoteOwner(Executor(Kernel(addressedHeld)))
        val addressedDerived = derived(addressedOwner)
        val addressed = adding(CART.ref(TENANT, "alice")).copyWith(id = "c-alice", requestId = "c-alice")
        runCatching {
            addressedDerived.execute(
                listOf(addressed),
                TENANT,
                null
            )
        }.exceptionOrNull().assert().isNotNull()
        addressedHeld.reached.await()

        val again = async(Dispatchers.Default) { addressedDerived.execute(listOf(addressed), TENANT, null) }
        eventually { again.isCompleted || addressedOwner.received.size == 2 }
        addressedHeld.gate.complete(Unit)

        val executed = again.await()
        executed.rejected.map { it.error.code }.assert().isEmpty()
        executed.committed.single().result.duplicate.assert().isTrue()
        executed.committed.single().result.ref.assert().isEqualTo(addressedOwner.received.first().ref)

        // Id-less creation voids the request atomically if it wins before attempt 1 appends.
        val creationHeld = HeldLog(log)
        val creationOwner = RemoteOwner(Executor(Kernel(creationHeld)))
        val creationDerived = derived(creationOwner)
        val creation = adding(CART.unassigned(TENANT)).copyWith(id = "c-new", requestId = "c-new")
        runCatching {
            creationDerived.execute(
                listOf(creation),
                TENANT,
                null
            )
        }.exceptionOrNull().assert().isNotNull()
        creationHeld.reached.await()

        val voided = creationDerived.execute(listOf(creation), TENANT, null)
        voided.rejected.single().error.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        creationHeld.gate.complete(Unit)
        // Attempt 1's append meets the void and writes nothing; only attempt 1 of addressed committed.
        eventually { added.size == 2 }
        log.read(creationOwner.received.first().ref).toList().assert().isEmpty()
    }

    /** The owner died with it, or its append failed: nothing is in flight, and nothing committed. */
    @Test
    fun `an attempt that ended without a commit is proven rejected, not re-run as first admitted`(): Unit =
        runBlocking {
            val derived = derived()
            runCatching { derived.execute(listOf(adding()), TENANT, null) }.exceptionOrNull().assert().isNotNull()
            held.reached.await()
            held.gate.completeExceptionally(IllegalStateException("The owner is gone."))

            val again = derived.execute(listOf(adding(item = "pear")), TENANT, null)

            again.committed.assert().isEmpty()
            again.rejected.single().error.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            log.read(CART.ref(TENANT, "alice")).toList().assert().isEmpty()
        }

    /** The control: what was never admitted is rejected each time, proven through its lane. */
    @Test
    fun `an invalid command is rejected each time, beside a sibling whose first answer was lost`(): Unit =
        runBlocking {
            val derived = derived(
                validator = CommandValidator {
                    if (it.ref.id == "bob") listOf(RefusingLater.VIOLATION) else emptyList()
                },
            )
            val invalid = adding(CART.ref(TENANT, "bob")).copyWith(id = "c-2", requestId = "c-2")
            val commands = listOf(adding(), invalid)
            runCatching { derived.execute(commands, TENANT, null) }.exceptionOrNull().assert().isNotNull()
            held.gate.complete(Unit)

            val again = derived.execute(commands, TENANT, null)

            again.committed.single().result.duplicate.assert().isTrue()
            again.rejected.single().error.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            owner.received.map { it.ref.id }.assert().contains("alice", "bob")
        }

    /**
     * Two nodes: the order is the first's, whose saga adds to a cart of the second's, which holds the cart's append
     * past the forward's timeout.
     */
    @Test
    fun `a saga whose command is in flight on another node, and refused by now, runs no @OnRejected handler`(): Unit =
        runBlocking {
            val rejections = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()
            val saga = cartSaga(rejections)
            val stores = InMemoryBackends(PARTITIONS).backends(SHOP)
            val held = HeldLog(stores.log) { it.ref.type == CART }
            val forwarded = AtomicInteger()
            val nodes = nodes(saga, stores, held, forwarded)
            try {
                nodes.forEach { it.start() }
                nodes.awaitOwnership()
                val cart = idOn("node-2") { CART.ref(TENANT, it) }
                val order = idOn("node-1") { ORDER.ref(TENANT, it) }

                val handled = async(Dispatchers.Default) {
                    nodes.first().gateway.send(placing(order, cart, saga.name)).last()
                }
                held.reached.await()
                // The handling run again: sent after the first, or refused.
                eventually { rejections.isNotEmpty() || forwarded.get() >= 2 }
                held.gate.complete(Unit)

                val result = handled.await()
                rejections.map { it.error.code }.assert().isEmpty()
                result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
                added.assert().hasSize(1)
                stores.log.read(CART.ref(TENANT, cart)).toList().assert().hasSize(1)
            } finally {
                held.gate.complete(Unit)
                nodes.forEach { it.stop() }
            }
        }

    /** Adds the items of an order placed to its owner's cart; each command rejected is one of [rejections]. */
    private fun cartSaga(rejections: MutableList<CommandReceipt.Rejected<*>>) = ProcessorBinding.saga(
        "CartSaga",
        "onOrderPlaced",
        OrderState::class.java,
        retry = HandlerRetry(maxAttempts = 50),
        rejections = listOf(
            RejectionBinding.of("CartSaga", "onAddRejected", AddItems::class.java) { rejected, _ ->
                emptyList<CommandRequest<*>>().also { rejections += rejected }
            },
        ),
        derives = listOf(AddItems::class.java),
    ) { event, _ ->
        val cart = CART.ref(event.ref.tenantId, checkNotNull(event.scope.ownerId))
        event.events.filterIsInstance<Placed>().map { CommandRequest.to(cart, AddItems(it.items)) }
    }

    /** [NODES] over [stores], their log read and written through [held]; [forwarded] counts what they send another. */
    private fun nodes(
        saga: ProcessorBinding<*>,
        stores: ContextBackends,
        held: HeldLog,
        forwarded: AtomicInteger,
    ): List<ServiceNode> {
        val backends = BackendFactory {
            with(stores) { ContextBackends(held, checkpoints, leases, ledger, snapshots, reservations) }
        }
        val channel = LoopbackClusterChannel()
        return NODES.map { name ->
            ServiceNode(
                SHOP_SERVICE,
                name,
                "$name.internal:9090",
                listOf(orderModel(), cartModel(added = added)),
                shopManifest(),
                backends,
                channel,
                options = ServiceNodeOptions(
                    cluster = fastOptions(forwardTimeout = 200.milliseconds),
                    subscription = testOptions(maxAttempts = 50),
                ),
                admission = AdmissionPlugins(validators = listOf(RefusingLater(AddItems::class.java))),
                subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
            ).also { node ->
                channel.bind(node.address) { request ->
                    forwarded.incrementAndGet()
                    node.forwardHandler.forward(request)
                }
            }
        }
    }

    /** Waits until each node holds its partitions, and knows who holds the others. */
    private suspend fun List<ServiceNode>.awaitOwnership() = eventually {
        zip(NODES).all { (node, name) ->
            val ownership = node.context(SHOP).ownership
            ownership.owned == Hrw.partitionsOf(name, NODES, PARTITIONS) &&
                ownership.routes.owners.mapValues { it.value.node } == OWNERS
        }
    }

    /** An id whose [ref] is in a partition of the node [name]. */
    private fun idOn(name: String, ref: (String) -> AggregateRef): String =
        generateSequence(0) { it + 1 }.map { "id-$it" }
            .first { OWNERS[Partitioner.partitionOf(ref(it), PARTITIONS)] == name }

    private fun placing(order: String, cart: String, saga: String) = ServerCommandRequest(
        context = SHOP,
        aggregate = "order",
        command = "Place",
        body = CommandBody.of("""{"items":["apple"]}"""),
        caller = Caller(TENANT, Scope(ownerId = cart)),
        aggregateId = order,
        wait = WaitPlan.of(Hop.committed(), Hop.handled(saga)).within(20.seconds),
    )

    private companion object {
        const val PARTITIONS = 4
        val NODES = listOf("node-1", "node-2")
        val OWNERS = Hrw.assignment(NODES, PARTITIONS)
    }
}
