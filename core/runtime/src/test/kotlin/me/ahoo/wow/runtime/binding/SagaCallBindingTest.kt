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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.CallRejectedHandlingException
import me.ahoo.wow.kernel.CommandCalls
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.SagaMemberBinding
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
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
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTarget
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.call.SagaCalls
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.call.SourceConflictCallException
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/** Delivers [items] to a mail box of the `mail` context, another service's. */
data class Deliver(val items: List<String>)
data class Delivered(val items: List<String>)

/**
 * A saga's synchronous calls in a node (decision D193): through the node's [CommandCaller], named by the peers'
 * Manifests, carrying the wait on; the saga's hop reports them first, a rejection parks at once, a failure is retried
 * then parked.
 */
class SagaCallBindingTest {
    private val backends = InMemoryBackends(partitions = 4)
    private val calls = CopyOnWriteArrayList<OutgoingCall>()

    /** How the mail context answers: committed by default. */
    @Volatile
    private var answer: suspend (OutgoingCall) -> CommandResult = { resultOf(it, CommandResult.Status.SUCCEEDED) }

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

    private val rejections = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()

    /** The `@OnRejected` handler of the mail saga's delivery: a refused delivery leaves a note in the cart. */
    private val noting = RejectionBinding.of(
        "MailSaga",
        "onDeliverRejected",
        Deliver::class.java,
        derives = listOf(AddItems::class.java),
    ) { rejected, _ ->
        rejections += rejected
        listOf(CommandRequest.to(CART.ref(rejected.ref.tenantId, rejected.ref.id), AddItems(listOf("undelivered"))))
    }

    /** The mail saga with an `@OnRejected` handler of its delivery ([noting]), handling the order by [handle]. */
    private fun compensatingBy(handle: suspend (StateEvent<OrderState>, SagaContext) -> List<CommandRequest<*>>) =
        ProcessorBinding.saga(
            "MailSaga",
            "onOrderPlaced",
            OrderState::class.java,
            retry = HandlerRetry(maxAttempts = 2),
            rejections = listOf(noting),
            derives = listOf(AddItems::class.java),
            calls = listOf(Deliver::class.java),
            handle = handle,
        )

    private val compensating = compensatingBy(::deliver)

    /** Calls the owner's mail box without declaring the call. */
    private val undeclared = ProcessorBinding.saga(
        "MailSaga",
        "onOrderPlaced",
        OrderState::class.java,
        retry = HandlerRetry(maxAttempts = 2),
        derives = listOf(AddItems::class.java),
        handle = ::deliver,
    )

    /** Calls the mail box of the owner of the cart [receipt] is of, letting a rejection through. */
    private suspend fun mailOwner(receipt: CommandReceipt<*>, context: SagaContext): List<CommandRequest<*>> {
        context.call(CommandRequest.to(BOX.ref(receipt.ref.tenantId, receipt.ref.id), Deliver(listOf("receipt"))))
        return emptyList()
    }

    /** Sends [body] of the order's items to the owner's cart; its receipt handlers mail the owner. */
    private fun receiptMailing(
        body: (List<String>) -> Any,
        rejections: List<RejectionBinding<*>> = emptyList(),
        commits: List<CommittedBinding<*>> = emptyList(),
    ) = ProcessorBinding.saga(
        "MailSaga",
        "onOrderPlaced",
        OrderState::class.java,
        retry = HandlerRetry(maxAttempts = 2),
        rejections = rejections,
        commits = commits,
        derives = listOf(AddItems::class.java, RemoveItems::class.java),
    ) { event, _ ->
        val owner = checkNotNull(event.scope.ownerId)
        event.events.filterIsInstance<Placed>().map {
            CommandRequest.to(
                CART.ref(event.ref.tenantId, owner),
                body(it.items)
            )
        }
    }

    /** Adds the items; once the cart commits them, mails the owner. */
    private val mailingOnCommitted = receiptMailing(
        ::AddItems,
        commits = listOf(
            CommittedBinding.of("MailSaga", "onItemsAdded", AddItems::class.java, calls = listOf(Deliver::class.java)) {
                    committed, context ->
                mailOwner(committed, context)
            },
        ),
    )

    /** Removes the items from a cart that does not exist; once the cart rejects it, mails the owner. */
    private val mailingOnRejected = receiptMailing(
        ::RemoveItems,
        rejections = listOf(
            RejectionBinding.of(
                "MailSaga",
                "onRemoveRejected",
                RemoveItems::class.java,
                calls = listOf(Deliver::class.java)
            ) {
                    rejected, context ->
                mailOwner(rejected, context)
            },
        ),
    )

    private var other: ServiceNode? = null

    private val node = nodeOf(saga)

    private fun nodeOf(saga: ProcessorBinding<*>): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
        contracts = ContractDirectory(shopManifest(), listOf(ManifestFragment("mail-service", mailManifest()))),
        caller = CommandCaller { call ->
            calls += call
            answer(call)
        },
    )

    @AfterEach
    fun stop(): Unit = runBlocking {
        node.stop()
        other?.stop()
    }

    private fun place(
        id: String,
        owner: String,
        wait: WaitPlan,
        headers: Map<String, String> = emptyMap(),
        on: ServiceNode = node,
        app: String? = null,
    ) = on.gateway.send(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "order",
            command = "Place",
            body = CommandBody.of("""{"items":["apple"]}"""),
            caller = Caller(
                TENANT,
                Scope(ownerId = owner),
                attributes = app?.let { mapOf(Caller.APP to listOf(it)) }.orEmpty(),
            ),
            aggregateId = id,
            headers = headers,
            wait = wait,
        ),
    )

    private val toSaga = WaitPlan.of(Hop.committed(), Hop.handled(saga.name))

    @Test
    fun `a saga's call should go first among what its hop reports, and carry the wait on`(): Unit = runBlocking {
        node.start()
        val chain = WaitPlan(listOf(Hop.committed(), Hop.handled(saga.name), Hop.committed("mail")), 2.seconds)
        val all = place("o-1", "alice", chain).toList()
        val handled = all.first { it.hop.stage == Stage.HANDLED }
        handled.status.assert().describedAs(all.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        val execution = ExecutionId(ORDER.context, saga.name, ORDER.ref(TENANT, "o-1"), 1)
        handled.derived.assert().containsExactly(
            ExecutionSagaContext.derivedId(execution, BOX.ref(TENANT, "alice"), Deliver::class.java),
            ExecutionSagaContext.derivedId(execution, CART.ref(TENANT, "alice"), AddItems::class.java),
        )
        val call = calls.single()
        call.type.assert().isEqualTo("mail.box.Deliver")
        call.name.assert().isEqualTo("Deliver")
        call.command.scope.assert().isEqualTo(Scope(ownerId = "alice"))
        // Made for the order's tenant, which the mail context decides the tenant of its type from (#6556).
        call.actingTenant.assert().isEqualTo(TENANT)
        // The rest of the chain, after the saga's hop, goes with the call to the mail context.
        call.wait!!.remaining.assert().containsExactly(Hop.committed("mail"))
    }

    @Test
    fun `a saga's call should carry the root request's application to the command it runs (D236)`(): Unit =
        runBlocking {
            val delivered = CopyOnWriteArrayList<Command<*>>()
            val mail = mailGateway(delivered)
            answer = { call -> mail.take(call) }
            node.start()
            // The root request's application is its caller's: admission records it, as the edge's request facts do not.
            val root = mapOf(RequestFacts.REMOTE_IP to "203.0.113.9")
            val handled = place("o-9", "dave", toSaga, root, app = "console").toList().last()
            handled.status.assert().describedAs(handled.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            calls.single().command.headers.assert().isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
            delivered.single().headers.assert().isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
        }

    /**
     * Has the mail context's gateway take [call] as its internal port does (HttpCommandCaller, RequestHeaders): the
     * facts the edge recorded are the calling service's own, its Wow-Call the command's inherited ones.
     */
    private suspend fun CommandGateway.take(call: OutgoingCall): CommandResult {
        val command = call.command
        val items = (command.body as Deliver).items.joinToString(",") { "\"$it\"" }
        return execute(
            ServerCommandRequest(
                context = "mail",
                aggregate = "box",
                command = call.name,
                body = CommandBody.of("""{"items":[$items]}"""),
                caller = Caller(subject = "service:shop-service", service = true),
                aggregateId = command.ref.id,
                requestId = command.requestId,
                headers = mapOf(RequestFacts.APP_ID to "shop-service-app"),
                call = CallContext.of(
                    command.id,
                    command.ref.tenantId,
                    command.scope,
                    checkNotNull(command.causation),
                    command.operator,
                    facts = command.headers,
                ),
            ),
        )
    }

    /**
     * #10852: the call committed, its answer was lost, and the mail context's validators refuse it as the saga calls
     * again. It is answered as committed: a rejection would have the saga's `@OnRejected` handler undo a delivery made.
     */
    @Test
    fun `a call that committed, its answer lost, and that is refused by now should run no @OnRejected handler`(): Unit =
        runBlocking {
            val delivered = CopyOnWriteArrayList<Command<*>>()
            val mail = mailGateway(delivered, RefusingLater(Deliver::class.java))
            answer = { call ->
                mail.take(call).also { if (calls.size == 1) throw CommandCalls.failure("The answer was lost.") }
            }
            val node = nodeOf(compensating).also { other = it }
            node.start()

            val last = place("o-l", "lena", toSaga, on = node).toList().last()

            last.status.assert().describedAs(last.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            rejections.assert().isEmpty()
            calls.assert().hasSize(2)
            delivered.assert().hasSize(1)
            // The handling went on past the call: the order's items, and no note of a delivery undone.
            backends.opened.getValue(SHOP).log.read(CART.ref(TENANT, "lena")).toList().flatMap { it.events }
                .map { it.body }.assert().containsExactly("""{"items":["apple"]}""")
        }

    /** #10876: as above, with the mail context's transformer refusing the call its first attempt made it reject. */
    @Test
    fun `a call that committed and that a transformer rejects by now should run no @OnRejected handler`(): Unit =
        runBlocking {
            val delivered = CopyOnWriteArrayList<Command<*>>()
            val forwarding = object : CommandTransformer {
                override val input = CommandType("mail.box.Deliver", Deliver::class.java)

                override suspend fun transform(input: CommandInput): CommandTarget {
                    if (delivered.isNotEmpty()) reject("moved-out", "Nobody lives here any more.")
                    return CommandTarget(input.type, input.body, "forwarded", input.headers)
                }
            }
            val mail = mailGateway(delivered, transformers = listOf(forwarding))
            answer = { call ->
                mail.take(call).also { if (calls.size == 1) throw CommandCalls.failure("The answer was lost.") }
            }
            val node = nodeOf(compensating).also { other = it }
            node.start()

            val last = place("o-t", "tess", toSaga, on = node).toList().last()

            last.status.assert().describedAs(last.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            rejections.assert().isEmpty()
            calls.assert().hasSize(2)
            delivered.assert().hasSize(1)
            backends.opened.getValue(SHOP).log.read(CART.ref(TENANT, "tess")).toList().flatMap { it.events }
                .map { it.body }.assert().containsExactly("""{"items":["apple"]}""")
        }

    @Test
    fun `a call the target rejects should park the order at once and end the wait at the saga's hop`(): Unit =
        runBlocking {
            answer = { resultOf(it, CommandResult.Status.REJECTED) }
            node.start()
            val last = place("o-2", "bob", toSaga).toList().last()
            last.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            last.error!!.code.assert().isEqualTo("mail.box.full")
            val ledger = backends.opened.getValue(SHOP).ledger
            eventually { ledger.parked(SubscriptionId(SHOP, saga.name), ORDER.ref(TENANT, "o-2")) != null }
            // A rejection is not retried.
            calls.assert().hasSize(1)
        }

    @Test
    fun `a call's rejection the saga lets through should go to its @OnRejected handler, the handling deriving nothing`():
        Unit = runBlocking {
        // D372 S10: as a derived command's rejection does, instead of parking the order.
        answer = { resultOf(it, CommandResult.Status.REJECTED) }
        val node = nodeOf(compensating).also { other = it }
        node.start()
        val last = place("o-6", "erin", toSaga, on = node).toList().last()
        last.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        last.error!!.code.assert().isEqualTo("mail.box.full")
        val rejected = rejections.single()
        rejected.commandType.assert().isEqualTo("mail.box.Deliver")
        rejected.ref.assert().isEqualTo(BOX.ref(TENANT, "erin"))
        rejected.source.assert().isEqualTo(ORDER.ref(TENANT, "o-6"))
        rejected.error.code.assert().isEqualTo("mail.box.full")
        // The aborted handling added nothing to the cart: only the compensation did.
        val log = backends.opened.getValue(SHOP).log
        eventually { log.read(CART.ref(TENANT, "erin")).toList().isNotEmpty() }
        log.read(CART.ref(TENANT, "erin")).toList().flatMap { it.events }.map { it.body }
            .assert().containsExactly("""{"items":["undelivered"]}""")
        // The call, its receipt and the compensation are all sent from the order's commit.
        val source = log.read(ORDER.ref(TENANT, "o-6")).first().appendId
        listOf(calls.single().command.sourceAppendId, rejected.sourceAppendId).assert().containsOnly(source)
        log.read(CART.ref(TENANT, "erin")).toList().single().sourceAppendId.assert().isEqualTo(source)
        (
            backends.opened.getValue(
                SHOP
            ).ledger.parked(SubscriptionId(SHOP, compensating.name), ORDER.ref(TENANT, "o-6")) != null
            ).assert().isFalse()
        calls.assert().hasSize(1)
    }

    /** Runs [call], letting its rejection through with a fatal error suppressed in it, as one met in handling it is. */
    private suspend fun fatallyRejected(call: suspend () -> Unit): List<CommandRequest<*>> {
        try {
            call()
        } catch (rejected: CommandRejectedException) {
            throw rejected.apply { addSuppressed(OutOfMemoryError("heap")) }
        }
        return emptyList()
    }

    /** Places an order [saga]'s delivery of which is [fatallyRejected]: the node's, neither compensated nor parked. */
    private suspend fun assertFatalOfNode(saga: ProcessorBinding<*>) {
        answer = { resultOf(it, CommandResult.Status.REJECTED) }
        val node = nodeOf(saga).also { other = it }
        node.start()
        place("o-f", "erin", WaitPlan.COMMITTED, on = node).toList()
        eventually { node.fatals.isFatal }
        node.fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
        rejections.assert().isEmpty()
        val ledger = backends.opened.getValue(SHOP).ledger
        ledger.parked(SubscriptionId(SHOP, saga.name), ORDER.ref(TENANT, "o-f")).assert().isNull()
    }

    @Test
    fun `a call's rejection with a fatal error suppressed in it should be the node's, no @OnRejected handler's`():
        Unit = runBlocking {
        assertFatalOfNode(compensatingBy { event, context -> fatallyRejected { deliver(event, context) } })
    }

    @Test
    fun `a member's call rejected with a fatal error suppressed in it should be the node's too`(): Unit = runBlocking {
        val members = listOf("onDelivering", "onDeliveringAgain").map { function ->
            SagaMemberBinding.of<OrderState, Placed>(
                "MailSaga",
                function,
                Placed::class.java,
                calls = listOf(Deliver::class.java),
            ) { _, context ->
                fatallyRejected {
                    context.call(CommandRequest.to(BOX.ref(TENANT, "erin"), Deliver(listOf("apple"))))
                }
            }
        }
        assertFatalOfNode(
            ProcessorBinding.sharedSaga(
                "MailSaga",
                "delivering",
                OrderState::class.java,
                members,
                rejections = listOf(noting),
            ),
        )
    }

    @Test
    fun `a call's rejection an @OnCommitted handler lets through should park the order at once, not be retried`():
        Unit = runBlocking {
        answer = { resultOf(it, CommandResult.Status.REJECTED) }
        val node = nodeOf(mailingOnCommitted).also { other = it }
        node.start()
        val last = place("o-c", "gina", toSaga, on = node).toList().last()
        last.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        last.error!!.code.assert().isEqualTo("mail.box.full")
        val ledger = backends.opened.getValue(SHOP).ledger
        eventually { ledger.parked(SubscriptionId(SHOP, mailingOnCommitted.name), ORDER.ref(TENANT, "o-c")) != null }
        // As a rejection of a command the handler derives: a business outcome, which no retry changes.
        calls.assert().hasSize(1)
    }

    @Test
    fun `a call's rejection an @OnRejected handler lets through should park the order at once, not be retried`():
        Unit = runBlocking {
        answer = { resultOf(it, CommandResult.Status.REJECTED) }
        val node = nodeOf(mailingOnRejected).also { other = it }
        node.start()
        val last = place("o-r", "hank", toSaga, on = node).toList().last()
        last.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        last.error!!.code.assert().isEqualTo("mail.box.full")
        val ledger = backends.opened.getValue(SHOP).ledger
        eventually { ledger.parked(SubscriptionId(SHOP, mailingOnRejected.name), ORDER.ref(TENANT, "o-r")) != null }
        // A compensation's rejection goes to no @OnRejected handler again.
        calls.assert().hasSize(1)
    }

    @Test
    fun `an @OnCommitted handler's hop should end REJECTED with the call's rejection it lets through`(): Unit =
        runBlocking {
            answer = { resultOf(it, CommandResult.Status.REJECTED) }
            node.start()
            val signals = CopyOnWriteArrayList<CommandResult>()
            val shop = node.context(SHOP)
            val receipts = SagaReceipts(
                listOf(mailingOnCommitted),
                DerivedCommands(
                    shop.models,
                    shop.coordinator,
                    admission = admissionOf(),
                ),
                partitions = 1,
                context = SHOP,
                signal = { _, result -> signals += result },
                commandTypes = shop.commandTypes,
                caller = shop.caller,
                codec = shop.codec,
            )
            val cart = CART.ref(TENANT, "ivy")
            val execution = ExecutionId(ORDER.context, mailingOnCommitted.name, ORDER.ref(TENANT, "o-w"), 1)
            val committed = CommandReceipt.Committed<Any>(
                "c-1",
                "shop.cart.AddItems",
                cart,
                1,
                CommandResult(
                    commandId = "c-1",
                    requestId = "c-1",
                    correlationId = "root",
                    ref = cart,
                    hop = Hop.committed(SHOP),
                    function = FunctionInfo(FunctionKind.COMMAND, SHOP, "cart", "AddItems"),
                    status = CommandResult.Status.SUCCEEDED,
                    version = 1,
                    signalTime = 1L,
                ),
                Causation("root", "shop.order/t/o-w@1"),
                execution,
            )
            val onItemsAdded = Hop.handled("MailSaga.onItemsAdded", SHOP)
            val wait = WaitContext("w", Origin("s", "n"), listOf(onItemsAdded), Long.MAX_VALUE)
            runCatching { receipts.committed(committed, AddItems::class.java, wait) }.exceptionOrNull()
                .assert().isInstanceOf(CallRejectedHandlingException::class.java)
            val signalled = signals.single()
            signalled.hop.assert().isEqualTo(onItemsAdded)
            signalled.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            signalled.error!!.code.assert().isEqualTo("mail.box.full")
            signalled.derived.assert().containsExactly(calls.single().command.id)
        }

    @Test
    fun `a call the saga does not declare should park the order at once, never reaching its target`(): Unit =
        runBlocking {
            // D372 S12: a bug in the saga, which no retry fixes.
            val node = nodeOf(undeclared).also { other = it }
            node.start()
            val last = place("o-7", "frank", toSaga, on = node).toList().last()
            last.status.assert().isEqualTo(CommandResult.Status.FAILED)
            val ledger = backends.opened.getValue(SHOP).ledger
            eventually { ledger.parked(SubscriptionId(SHOP, undeclared.name), ORDER.ref(TENANT, "o-7")) != null }
            ledger.parked(SubscriptionId(SHOP, undeclared.name), ORDER.ref(TENANT, "o-7"))!!.reason
                .assert().isEqualTo("me.ahoo.wow.kernel.UndeclaredSendException")
            calls.assert().isEmpty()
        }

    @Test
    fun `a call that fails should be retried within the saga's budget, then park the order`(): Unit = runBlocking {
        answer = { throw CommandCalls.failure("The mail service is down.") }
        node.start()
        val last = place("o-3", "carol", toSaga).toList().last()
        last.status.assert().isEqualTo(CommandResult.Status.FAILED)
        val ledger = backends.opened.getValue(SHOP).ledger
        eventually { ledger.parked(SubscriptionId(SHOP, saga.name), ORDER.ref(TENANT, "o-3")) != null }
        ledger.parked(
            SubscriptionId(SHOP, saga.name),
            ORDER.ref(TENANT, "o-3")
        )!!.reason.assert().contains("The mail service is down.")
        // The budget's two attempts, each the same request.
        calls.assert().hasSize(2)
        calls.map { it.command.requestId }.distinct().assert().hasSize(1)
    }

    @Test
    fun `a call whose target holds its request from another source should park the order at once`(): Unit = runBlocking {
        answer = { throw SourceConflictCallException("append-0") }
        node.start()
        place("o-s", "sara", toSaga).toList().last().status.assert().isEqualTo(CommandResult.Status.FAILED)
        val shop = backends.opened.getValue(SHOP)
        val subscription = SubscriptionId(SHOP, saga.name)
        eventually { shop.ledger.parked(subscription, ORDER.ref(TENANT, "o-s")) != null }
        val source = shop.log.read(ORDER.ref(TENANT, "o-s")).first().appendId
        shop.ledger.parked(subscription, ORDER.ref(TENANT, "o-s"))!!.reason.assert()
            .contains(SourceCommitConflictException::class.java.name, "'$source'", "'append-0'")
        calls.assert().hasSize(1)
    }

    @Test
    fun `a call should name its execution's commit, and a conflict the request it sent, unless it names none`(): Unit =
        runBlocking {
            val sent = CopyOnWriteArrayList<String?>()
            val names = CommandTypes { target, command -> "$target.${command.simpleName}" }
            fun callsOf(source: String?) = SagaCalls(
                { call ->
                    sent += call.command.sourceAppendId
                    throw SourceConflictCallException(null)
                },
                setOf(SHOP),
                names,
                null,
                TENANT,
                source,
            )
            val root = Causation("root", "shop.order/$TENANT/o-1@1")
            val command = Command("c-1", "r-1", BOX.ref(TENANT, "sara"), Deliver(emptyList()), causation = root)

            assertThrows<SourceCommitConflictException> { callsOf("append-1").call(command) }
                .run { listOf(ref, requestId, this.sent, stored) }
                .assert().isEqualTo(listOf(command.ref, "r-1", "append-1", null))
            // A manual run's: no target answers it so, and nothing is made of one that does.
            assertThrows<SourceConflictCallException> { callsOf(null).call(command) }
            sent.assert().containsExactly("append-1", null)
        }

    @Test
    fun `the calls of an execution should go only to other contexts, named by their Manifests`(): Unit = runBlocking {
        val recorded = CopyOnWriteArrayList<OutgoingCall>()
        val names = CommandTypes { target, command -> "$target.${command.simpleName}".takeIf { target == BOX } }
        val calls = SagaCalls(
            { call ->
                recorded += call
                resultOf(call, CommandResult.Status.FAILED)
            },
            setOf(SHOP),
            names,
            null,
            TENANT,
        )
        // A command of the node's own context is derived, not called.
        assertThrownBy<IllegalArgumentException> {
            runBlocking { calls.call(Command("c", "r", CART.ref(TENANT, "alice"), RemoveItems(emptyList()))) }
        }
        // A command no Manifest names cannot be called.
        assertThrownBy<IllegalArgumentException> {
            runBlocking { calls.call(Command("c", "r", AggregateType("mail", "other").ref(TENANT, "a"), "x")) }
        }
        // A call carries its chain; a failed one is not reported.
        val root = Causation("root", "shop.order/$TENANT/o-1@1")
        val failed = calls.call(Command("c-1", "r-1", BOX.ref(TENANT, "alice"), Deliver(emptyList()), causation = root))
        failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        recorded.single().command.causation.assert().isEqualTo(root)
        calls.called.assert().isEmpty()
        // Without a client, a call fails.
        val none = SagaCalls(null, setOf(SHOP), names, null, TENANT)
        assertThrownBy<WowProblemException> {
            runBlocking { none.call(Command("c", "r", BOX.ref(TENANT, "alice"), Deliver(emptyList()))) }
        }
    }

    @Test
    fun `an outgoing call should be a derived command of its type`() {
        val command = Command("c", "r", BOX.ref(TENANT, "alice"), Deliver(emptyList()), causation = Causation("a", "b"))
        val wait = WaitContext("w", Origin("s", "n"), listOf(Hop.committed("mail")), 1L)
        OutgoingCall("mail.box.Deliver", command, wait).name.assert().isEqualTo("Deliver")
        // The tenant its saga acts for is part of the call (#6556).
        val acting = OutgoingCall.of("mail.box.Deliver", command, wait, TENANT)
        acting.assert().isEqualTo(OutgoingCall("mail.box.Deliver", command, wait, TENANT))
            .isNotEqualTo(OutgoingCall.of("mail.box.Deliver", command, wait))
        acting.hashCode().assert().isEqualTo(OutgoingCall("mail.box.Deliver", command, wait, TENANT).hashCode())
        acting.toString().assert().endsWith(", actingTenant=$TENANT)")
        assertThrownBy<IllegalArgumentException> { OutgoingCall("mail.other.Deliver", command) }
        assertThrownBy<IllegalArgumentException> {
            OutgoingCall(
                "mail.box.Deliver",
                command.copyWith(causation = null)
            )
        }
    }

    private companion object {
        val BOX = AggregateType("mail", "box")

        class Box

        /** The mail context's gateway on a node of its own: its box takes [Deliver], recorded in [delivered]. */
        fun mailGateway(
            delivered: MutableList<Command<*>>,
            vararg validators: CommandValidator,
            transformers: List<CommandTransformer> = emptyList(),
        ): CommandGateway {
            val log = InMemoryEventLog(partitions = 2)
            val model = aggregate<Box>("mail", "box") {
                initial { Box() }
                decide<Deliver>(Creation.ALLOWED) { _, body ->
                    delivered += command
                    Decision.events(Delivered(body.items))
                }
                evolve<Delivered> { }
            }
            val registry = WaitRegistry()
            val coordinator = WaitCoordinator(
                Executor(Kernel(log)),
                registry,
                SubscriptionDirectory.NONE,
                LocalSignalSender("mail-node-1", registry),
                Origin("mail-service", "mail-node-1"),
                WaitOptions(maxTimeout = 5.seconds, defaultTimeout = 5.seconds),
            )
            return CommandGateway(
                ModelRegistry(listOf(model)),
                mapOf("mail" to coordinator),
                transformers = transformers,
                validators = validators.toList(),
                committed = CommittedRequests.of(log),
                policies = WritePolicies.NONE,
            )
        }

        fun resultOf(call: OutgoingCall, status: CommandResult.Status) = CommandResult(
            commandId = call.command.id,
            requestId = call.command.requestId,
            correlationId = call.command.causation!!.correlationId,
            ref = call.command.ref,
            hop = Hop.committed("mail"),
            function = FunctionInfo(FunctionKind.COMMAND, "mail", "box", call.name),
            status = status,
            version = 1,
            error = if (status == CommandResult.Status.SUCCEEDED) null else ErrorInfo("mail.box.full", "Full."),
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
