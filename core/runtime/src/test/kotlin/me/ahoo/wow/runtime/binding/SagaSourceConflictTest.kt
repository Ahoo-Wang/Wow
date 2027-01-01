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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ExecutionReceiptContext
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.UnacceptedRejectionHandlingException
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A saga's command names the commit the saga handles. After its log lost a commit, another may take its version, and the
 * saga derives the same request id from it: the target that still holds the lost commit's command answers a conflict,
 * never a repeat, which would lose the new command unseen. The saga's aggregate parks at the first attempt, once the
 * commands beside it and their receipts are settled.
 */
class SagaSourceConflictTest {
    private val backends = InMemoryBackends(partitions = 4)
    private val log get() = backends.backends(SHOP).log

    /** The orders the saga's handler was called for, one for each attempt. */
    private val handled = CopyOnWriteArrayList<String>()
    private val commits = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
    private val rejections = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()

    private val onAdded = CommittedBinding.of<Any>("CartSaga", "onAdded", null) { committed, _ ->
        commits += committed
        emptyList()
    }
    private val onRefused = RejectionBinding.of<Any>("CartSaga", "onRefused", null) { rejected, _ ->
        rejections += rejected
        emptyList()
    }

    /** Adds an apple to each cart the order's items name, or removes one from a [GONE] cart, which does not exist. */
    private fun saga(
        vararg rejections: RejectionBinding<*>,
        commits: List<CommittedBinding<*>> = listOf(onAdded),
    ): ProcessorBinding<*> = ProcessorBinding.saga(
        "CartSaga",
        "onOrderPlaced",
        OrderState::class.java,
        rejections = rejections.toList(),
        commits = commits,
        derives = listOf(AddItems::class.java, RemoveItems::class.java),
    ) { event, _ ->
        handled += event.ref.id
        event.events.filterIsInstance<Placed>().flatMap { it.items }.map { cart ->
            val body: Any = if (cart == GONE) RemoveItems(listOf("apple")) else AddItems(listOf("apple"))
            CommandRequest.to(CART.ref(event.ref.tenantId, cart), body)
        }
    }

    private var node: ServiceNode? = null

    private suspend fun start(saga: ProcessorBinding<*>): ServiceNode = ServiceNode(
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
        it.start()
    }

    @AfterEach
    fun stop(): Unit = runBlocking { node?.stop() ?: Unit }

    /** Places the order [id] of the [carts], and returns its commit, which the saga handles. */
    private suspend fun ServiceNode.place(id: String, vararg carts: String): EventStreamRecord {
        val request = ServerCommandRequest(
            context = SHOP,
            aggregate = "order",
            command = "Place",
            body = CommandBody.of("""{"items":[${carts.joinToString { "\"$it\"" }}]}"""),
            caller = Caller(TENANT, Scope(ownerId = "bob")),
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        )
        gateway.execute(request).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        return log.read(ORDER.ref(TENANT, id)).first()
    }

    /** The request id of the addition to [cart] that the saga derives from the order [order]. */
    private fun requestOf(order: String, cart: String): String = ExecutionSagaContext.derivedId(
        ExecutionId(SHOP, SAGA, ORDER.ref(TENANT, order), 1),
        CART.ref(TENANT, cart),
        AddItems::class.java,
    )

    /** Has [cart] hold the command a commit the log lost, [source], had the saga send for [order]: null, none stored. */
    private suspend fun hold(order: String, cart: String, source: String?) {
        val id = requestOf(order, cart)
        val causation = Causation("root", "${ORDER.ref(TENANT, order)}@1")
        val lost = Command(
            id,
            id,
            CART.ref(TENANT, cart),
            AddItems(listOf("lost")),
            causation = causation,
            sourceAppendId = source,
        )
        Kernel(log).execute(cartModel(), lost).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    private suspend fun parked(order: String): ParkedAggregate? =
        backends.backends(SHOP).ledger.parked(SubscriptionId(SHOP, SAGA), ORDER.ref(TENANT, order))

    private suspend fun assertParkedAtOnce(order: EventStreamRecord, stored: String) {
        val id = order.ref.id
        eventually { parked(id) != null }
        val parked = parked(id)!!
        parked.reason.assert()
            .contains(SourceCommitConflictException::class.java.name, "'${order.appendId}'", stored)
        parked.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        parked.retries.assert().isEqualTo(0)
        handled.filter { it == id }.assert().describedAs(id).hasSize(1)
    }

    private fun subscriptionOf(saga: ProcessorBinding<*>): Subscription =
        SubscriptionBindings(mapOf(SHOP to listOf(saga))).subscriptions(node!!.context(SHOP)).single()

    private suspend fun Subscription.handle(commit: EventStreamRecord): HandledEntry =
        handle(decoder.decode(commit, null, null))

    @Test
    fun `a commit handled again is a repeat, and one that took its place is a conflict`(): Unit = runBlocking {
        val saga = saga()
        val node = start(saga)
        val order = node.place("o-1", "free")
        eventually { commits.size == 1 }
        val cart = log.read(CART.ref(TENANT, "free")).toList().single()
        cart.sourceAppendId.assert().isEqualTo(order.appendId)
        commits.single().sourceAppendId.assert().isEqualTo(order.appendId)

        val subscription = subscriptionOf(saga)
        subscription.handle(order)
        commits.last().result.duplicate.assert().isTrue()

        // The same version of the order, of another history: its own append, and so its own command.
        val conflict = assertThrows<SourceCommitConflictException> {
            subscription.handle(order.copyWith(appendId = STORED))
        }
        conflict.run { listOf(ref, requestId, sent, stored) }.assert()
            .isEqualTo(listOf(cart.ref, cart.requestId, STORED, order.appendId))
        commits.assert().hasSize(2)
        log.read(cart.ref).toList().assert().hasSize(1)
    }

    @Test
    fun `a command whose target holds its request from another commit, or from none stored, parks the order at once`():
        Unit = runBlocking {
        hold("o-held", "held", STORED)
        hold("o-unnamed", "unnamed", null)
        val node = start(saga())

        assertParkedAtOnce(node.place("o-held", "held"), "'$STORED'")
        assertParkedAtOnce(node.place("o-unnamed", "unnamed"), "with no source commit id stored")

        commits.assert().isEmpty()
        listOf("held", "unnamed").forEach { log.read(CART.ref(TENANT, it)).toList().assert().hasSize(1) }
        // The aggregates beside them go on.
        node.place("o-free", "free")
        eventually { commits.size == 1 }
        parked("o-free").assert().isNull()
    }

    @Test
    fun `the commands beside a conflict are settled and their receipts handled, each once, before the order parks`():
        Unit = runBlocking {
        hold("o-2", "held", STORED)
        val node = start(saga(onRefused))

        val order = node.place("o-2", "first", "held", GONE, "last")
        assertParkedAtOnce(order, "'$STORED'")

        commits.map { it.ref.id }.assert().containsExactly("first", "last")
        rejections.map { it.ref.id }.assert().containsExactly(GONE)
        (commits.map { it.sourceAppendId } + rejections.map { it.sourceAppendId }).assert().containsOnly(order.appendId)
        listOf("first", "last").forEach {
            log.read(CART.ref(TENANT, it)).toList().single().sourceAppendId.assert().isEqualTo(order.appendId)
        }
    }

    @Test
    fun `a conflict beside a rejection no handler takes parks the order as the conflict, the others suppressed in it`():
        Unit = runBlocking {
        hold("o-3", "held", STORED)
        hold("o-3", "held-too", null)
        val saga = saga()
        val order = start(saga).place("o-3", "held", GONE, "held-too", "free")
        assertParkedAtOnce(order, "'$STORED'")

        val conflict = assertThrows<SourceCommitConflictException> { subscriptionOf(saga).handle(order) }

        conflict.requestId.assert().isEqualTo(requestOf("o-3", "held"))
        val (other, rejected) = conflict.suppressed.toList()
        (other as SourceCommitConflictException).requestId.assert().isEqualTo(requestOf("o-3", "held-too"))
        (rejected as DerivedCommandRejectedException).command.ref.id.assert().isEqualTo(GONE)
        commits.map { it.ref.id }.assert().containsOnly("free")
    }

    @Test
    fun `a conflict in an @OnCommitted handler still lets sibling @OnRejected compensation run before parking`():
        Unit = runBlocking {
        val followUpTarget = CART.ref(TENANT, "follow-up")
        val compensationTarget = CART.ref(TENANT, "compensated")
        val firstCommandId = requestOf("o-4", "first")
        val followUpId = ExecutionReceiptContext.compensationId(
            ExecutionId(SHOP, "CartSaga.onAddedFollowUp", ORDER.ref(TENANT, "o-4"), 1),
            firstCommandId,
            followUpTarget,
            AddItems::class.java,
        )
        val lost = Command(
            followUpId,
            followUpId,
            followUpTarget,
            AddItems(listOf("lost")),
            causation = Causation("root", firstCommandId),
            sourceAppendId = STORED,
        )
        Kernel(log).execute(cartModel(), lost).assert().isInstanceOf(CommandOutcome.Committed::class.java)

        val onAddedFollowUp = CommittedBinding.of<Any>(
            "CartSaga",
            "onAddedFollowUp",
            null,
            derives = listOf(AddItems::class.java),
        ) { committed, _ ->
            commits += committed
            listOf(CommandRequest.to(followUpTarget, AddItems(listOf("next"))))
        }
        val onRefusedCompensate = RejectionBinding.of<Any>(
            "CartSaga",
            "onRefusedCompensate",
            null,
            derives = listOf(AddItems::class.java),
        ) { rejected, _ ->
            rejections += rejected
            listOf(CommandRequest.to(compensationTarget, AddItems(listOf("comp"))))
        }
        val saga = saga(onRefusedCompensate, commits = listOf(onAddedFollowUp))
        val order = start(saga).place("o-4", "first", GONE)
        assertParkedAtOnce(order, "'$STORED'")

        rejections.map { it.ref.id }.assert().containsExactly(GONE)
        log.read(compensationTarget).toList().single().sourceAppendId.assert().isEqualTo(order.appendId)
        log.read(followUpTarget).toList().assert().hasSize(1)
    }

    @Test
    fun `a conflict beside an unaccepted rejection still parks the order as an unrecoverable conflict`():
        Unit = runBlocking {
        hold("o-5", "held", STORED)
        val strictRefusal = RejectionBinding.of<Any>("CartSaga", "onStrictRefused", null) { rejected, _ ->
            rejections += rejected
            rejected.accept("shop.other")
            emptyList()
        }
        val saga = saga(strictRefusal)
        val order = start(saga).place("o-5", "held", GONE)
        assertParkedAtOnce(order, "'$STORED'")

        val conflict = assertThrows<SourceCommitConflictException> { subscriptionOf(saga).handle(order) }
        conflict.requestId.assert().isEqualTo(requestOf("o-5", "held"))
        conflict.suppressed.single().assert().isInstanceOf(UnacceptedRejectionHandlingException::class.java)
    }

    @Test
    fun `a fatal error suppressed inside a receipt handler's rejection propagates immediately without running siblings`():
        Unit = runBlocking {
        val fatal = OutOfMemoryError("receipt heap")
        val onFatal = CommittedBinding.of<Any>("CartSaga", "onFatal", null) { committed, _ ->
            commits += committed
            val rejected = CommandResult(
                commandId = committed.commandId,
                requestId = committed.commandId,
                correlationId = committed.causation.correlationId,
                ref = committed.ref,
                hop = Hop.committed(SHOP),
                function = FunctionInfo(FunctionKind.COMMAND, SHOP, "cart", "AddItems"),
                status = CommandResult.Status.REJECTED,
                error = ErrorInfo("shop.refused", "Refused."),
                signalTime = 1L,
            )
            throw CommandRejectedException(rejected).apply { addSuppressed(fatal) }
        }
        val fatalSaga = saga(onRefused, commits = listOf(onFatal))
        // Start without registering fatalSaga so only the direct subscription.handle invocation runs it.
        val order = start(saga(onRefused)).place("o-6", "first", GONE)
        eventually { rejections.size == 1 }
        commits.clear()
        rejections.clear()
        val thrown = assertThrows<OutOfMemoryError> { subscriptionOf(fatalSaga).handle(order) }
        thrown.assert().isSameAs(fatal)
        commits.assert().hasSize(1)
        rejections.assert().isEmpty()
    }

    private companion object {
        const val SAGA = "CartSaga.onOrderPlaced"
        const val GONE = "gone"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
