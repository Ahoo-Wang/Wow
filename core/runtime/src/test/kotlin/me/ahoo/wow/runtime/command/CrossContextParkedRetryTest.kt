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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A saga's command to another context whose rejection no `@OnRejected` handler takes, or whose code the handler does
 * not accept, parks the source aggregate under the deriving handler's subscription at that execution's version, not
 * under `wow.receipts.<context>` (#7456). Automatic retries run the deriving handler again so the same command is
 * derived and decided anew by the target once its prerequisite is there, bounded by `maxRetries` with backoff. What
 * still parks under `wow.receipts.<context>` (a compensation's rejection, or a receipt whose deriving handler is gone)
 * is marked [Recoverable.UNRECOVERABLE] so no automatic retries run on it.
 */
class CrossContextParkedRetryTest : CommandIntakeFixtures() {
    private val handled = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()
    private val notices = CopyOnWriteArrayList<ParkedNotice>()
    private val ledger get() = salesBackends.backends(SALES).ledger

    /** A stock model whose availability can be raised dynamically to model a prerequisite committing later. */
    private fun dynamicStockModel(
        available: AtomicInteger,
        decided: MutableList<String> = CopyOnWriteArrayList(),
    ): AggregateModel<ItemState> = aggregate<ItemState>(STOCK, "item") {
        initial { ItemState() }
        decide<Reserve>(me.ahoo.wow.api.aggregate.Creation.ALLOWED) { _, body ->
            decided += command.id
            if (body.quantity > available.get()) {
                Decision.reject(INSUFFICIENT, "Only ${available.get()} left.")
            } else {
                Decision.events(Reserved(body.quantity))
            }
        }
        decide<Restock> { _, body ->
            decided += command.id
            Decision.events(Reserved(-body.quantity))
        }
        aggregateId<Restock> { it.item }
        evolve<Reserved> { reserved += it.quantity }
    }

    /** The order saga, optionally accepting only [acceptedCode] (or having no `@OnRejected` handler when null). */
    private fun orderSaga(
        acceptedCode: String? = FrameworkCodes.AGGREGATE_NOT_FOUND,
        onEvent: suspend (me.ahoo.wow.api.subscribe.StateEvent<OrderState>) -> List<CommandRequest<*>> = { event ->
            event.events.filterIsInstance<OrderPlaced>().map {
                CommandRequest.to(ITEM.ref(event.ref.tenantId, event.ref.id), Reserve(it.quantity))
            }
        },
    ): ProcessorBinding<*> = ProcessorBinding.saga(
        "OrderSaga",
        "onOrderPlaced",
        OrderState::class.java,
        rejections = listOfNotNull(
            acceptedCode?.let { code ->
                RejectionBinding.of("OrderSaga", "onReserveRejected", Reserve::class.java) { rejected, _ ->
                    handled += rejected
                    rejected.accept(code)
                    emptyList()
                }
            },
        ),
        derives = listOf(Reserve::class.java),
    ) { event, _ -> onEvent(event) }

    /** The sales node with fast parked retries and a [ParkedNotifier] collecting notices. */
    private fun retryingSalesNode(
        saga: ProcessorBinding<*> = orderSaga(),
        spec: ParkedRetrySpec = ParkedRetrySpec(
            maxRetries = 10,
            initialBackoff = 20.milliseconds,
            claimTtl = Duration.ZERO
        ),
        scanInterval: Duration = 10.milliseconds,
    ): ServiceNode {
        val parked = ParkedRetryOptions(spec, scanInterval = scanInterval)
        return ServiceNode(
            SALES_SERVICE,
            "sales-1",
            "sales-1.internal:9090",
            listOf(orderModel(cancelled)),
            salesManifest(),
            salesBackends,
            channel,
            options = fastNodeOptions().copyWith(subscription = testOptions().copyWith(parked = parked)),
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(topics, PREFIX, topics),
            parkedNotifier = ParkedNotifier { notices += it },
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
    }

    @Test
    fun `an unaccepted cross-context rejection should park the deriving subscription and commit once the prerequisite arrives`(): Unit =
        runBlocking {
            val available = AtomicInteger(AVAILABLE)
            val decided = CopyOnWriteArrayList<String>()
            stockNode(models = listOf(dynamicStockModel(available, decided))).start()
            val sales = retryingSalesNode(saga = orderSaga(FrameworkCodes.AGGREGATE_NOT_FOUND)).also { it.start() }

            sales.place("o-1", AVAILABLE + 1)
            val order = ORDER.ref(TENANT, "o-1")
            eventually { ledger.parked(SAGA_SUBSCRIPTION, order) != null }
            (ledger.parked(RECEIPTS_SUBSCRIPTION, order) != null).assert().isFalse()
            ledger.parked(SAGA_SUBSCRIPTION, order)!!.fromVersion.assert().isEqualTo(1)

            // Wait for at least one rejected retry, then make the prerequisite available: the next retry commits.
            eventually { decided.size >= 2 }
            available.set(AVAILABLE + 10)

            val item = ITEM.ref(TENANT, "o-1")
            eventually {
                stockBackends.backends(STOCK).log.read(item).toList().isNotEmpty()
            }
            eventually { ledger.parked(SAGA_SUBSCRIPTION, order) == null }
            (ledger.parked(RECEIPTS_SUBSCRIPTION, order) != null).assert().isFalse()
            // Every attempt derived the exact same command id, decided anew until it committed.
            decided.distinct().assert().hasSize(1)
            notices.filter { it.kind == ParkedNotice.Kind.PARKED }.map { it.entry.subscription }
                .assert().containsExactly(SAGA_SUBSCRIPTION)
            notices.filter { it.kind == ParkedNotice.Kind.EXHAUSTED }.assert().isEmpty()
        }

    @Test
    fun `an unhandled cross-context rejection should park the deriving subscription, bound automatic retries, and notify exhaustion`(): Unit =
        runBlocking {
            stockNode().start()
            val spec = ParkedRetrySpec(maxRetries = 2, initialBackoff = 20.milliseconds, claimTtl = Duration.ZERO)
            val sales = retryingSalesNode(saga = orderSaga(acceptedCode = null), spec = spec).also { it.start() }

            sales.place("o-perm", AVAILABLE + 1)
            val order = ORDER.ref(TENANT, "o-perm")

            // 1 initial attempt + 2 automatic retries = 3 decisions, then exhausted.
            eventually {
                notices.any { it.kind == ParkedNotice.Kind.EXHAUSTED && it.entry.ref == order }
            }
            val parked = ledger.parked(SAGA_SUBSCRIPTION, order)!!
            parked.retries.assert().isEqualTo(2)
            parked.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            sales.parked.get(SAGA_SUBSCRIPTION, order)!!.status.assert().isEqualTo(ParkedView.Status.EXHAUSTED)
            (ledger.parked(RECEIPTS_SUBSCRIPTION, order) != null).assert().isFalse()

            // Wait several scan intervals past backoff: no further automatic retries run once exhausted.
            val decidedAtExhaustion = stock.decided.size
            decidedAtExhaustion.assert().isEqualTo(3)
            delay(150.milliseconds)
            stock.decided.size.assert().isEqualTo(3)
            stock.decided.distinct().assert().hasSize(1)
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED, ParkedNotice.Kind.EXHAUSTED)

            // An operator can still retry manually: still rejected, it stays exhausted, the retry counted as none of the
            // automatic ones, with no second EXHAUSTED notice.
            sales.parked.retry(SAGA_SUBSCRIPTION, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            eventually { stock.decided.size == 4 && ledger.parked(SAGA_SUBSCRIPTION, order) != null }
            ledger.parked(SAGA_SUBSCRIPTION, order)!!.retries.assert().isEqualTo(2)
            notices.filter { it.kind == ParkedNotice.Kind.EXHAUSTED }.assert().hasSize(1)

            // An operator can skip the parked entry on the deriving subscription.
            val parkingId = ledger.parked(SAGA_SUBSCRIPTION, order)!!.parkingId
            sales.parked.skip(SAGA_SUBSCRIPTION, order, parkingId).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            (ledger.parked(SAGA_SUBSCRIPTION, order) != null).assert().isFalse()
        }

    @Test
    fun `a parked deriving subscription should hold back later commits and replay them in version order on retry`(): Unit =
        runBlocking {
            val available = AtomicInteger(AVAILABLE)
            val seenVersions = CopyOnWriteArrayList<Int>()
            val saga = orderSaga(acceptedCode = null) { event ->
                seenVersions += event.version
                event.events.mapNotNull { ev ->
                    when (ev) {
                        is OrderPlaced -> CommandRequest.to(
                            ITEM.ref(event.ref.tenantId, event.ref.id),
                            Reserve(ev.quantity)
                        )
                        is OrderConfirmed -> CommandRequest.to(
                            ITEM.ref(event.ref.tenantId, "${event.ref.id}-confirmed"),
                            Reserve(1)
                        )
                        else -> null
                    }
                }
            }
            stockNode(models = listOf(dynamicStockModel(available))).start()
            val spec = ParkedRetrySpec(maxRetries = 0, initialBackoff = 20.milliseconds, claimTtl = Duration.ZERO)
            val sales = retryingSalesNode(saga = saga, spec = spec).also { it.start() }

            val order = ORDER.ref(TENANT, "o-hold")
            sales.place("o-hold", AVAILABLE + 1)
            // Wait for the PARKED notice, which fires only after DerivingPark.holdBack has registered the parking on
            // the deriving worker so later commits are held back in memory rather than racing with the ledger write.
            eventually {
                ledger.parked(SAGA_SUBSCRIPTION, order) != null &&
                    notices.any { it.kind == ParkedNotice.Kind.PARKED && it.entry.ref == order }
            }
            seenVersions.assert().containsExactly(1)

            // Commit version 2 while version 1 is parked: held back by the deriving subscription's worker.
            sales.context(SALES).coordinator.execute(
                sales.context(SALES).models.first(),
                Command("confirm-o-hold", "confirm-o-hold", order, ConfirmOrder(), wait = WaitPlan.COMMITTED),
            )
            delay(100.milliseconds)
            seenVersions.assert().containsExactly(1)

            // Make prerequisite available and trigger manual retry via ParkedOps: replays versions 1 and 2 in order.
            available.set(AVAILABLE + 10)
            sales.parked.retry(SAGA_SUBSCRIPTION, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            eventually {
                stockBackends.backends(STOCK).log.read(ITEM.ref(TENANT, "o-hold")).toList().isNotEmpty() &&
                    stockBackends.backends(STOCK).log.read(ITEM.ref(TENANT, "o-hold-confirmed")).toList().isNotEmpty()
            }
            seenVersions.assert().containsExactly(1, 1, 2)
            (ledger.parked(SAGA_SUBSCRIPTION, order) != null).assert().isFalse()
        }

    @Test
    fun `a rejection arriving while a retry is still running later versions should not be erased by that retry's resolve`(): Unit =
        runBlocking {
            val v2Entered = CompletableDeferred<Unit>()
            val releaseV2 = CompletableDeferred<Unit>()
            val holdV2 = AtomicBoolean(false)
            val saga = orderSaga(acceptedCode = null) { event ->
                if (event.version == 2 && holdV2.compareAndSet(true, false)) {
                    v2Entered.complete(Unit)
                    releaseV2.await()
                }
                event.events.filterIsInstance<OrderPlaced>().map {
                    CommandRequest.to(ITEM.ref(event.ref.tenantId, event.ref.id), Reserve(it.quantity))
                }
            }
            stockNode().start()
            val spec = ParkedRetrySpec(maxRetries = 0, initialBackoff = 20.milliseconds, claimTtl = Duration.ZERO)
            val sales = retryingSalesNode(saga = saga, spec = spec).also { it.start() }

            val order = ORDER.ref(TENANT, "o-race")
            sales.place("o-race", AVAILABLE + 1)
            eventually {
                ledger.parked(SAGA_SUBSCRIPTION, order) != null &&
                    notices.any { it.kind == ParkedNotice.Kind.PARKED && it.entry.ref == order }
            }
            sales.context(SALES).coordinator.execute(
                sales.context(SALES).models.first(),
                Command("confirm-o-race", "confirm-o-race", order, ConfirmOrder(), wait = WaitPlan.COMMITTED),
            )

            // During manual retry: v1 re-sends Reserve (which stock immediately rejects while v2 is held open).
            holdV2.set(true)
            val retryCall = async { sales.parked.retry(SAGA_SUBSCRIPTION, order) }
            v2Entered.await()
            // Wait until stock has rejected the retried Reserve and written the second rejection receipt.
            eventually { topics.messages(RECEIPTS).size >= 2 }
            delay(50.milliseconds)
            // Release v2 so the retry finishes and calls resolve; DerivingPark waited for it and re-parks cleanly.
            releaseV2.complete(Unit)
            retryCall.await().assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            eventually { ledger.parked(SAGA_SUBSCRIPTION, order) != null }
            // An operator's retry is none of the automatic ones.
            ledger.parked(SAGA_SUBSCRIPTION, order)!!.retries.assert().isEqualTo(0)
        }

    /** A saga whose `@OnRejected` derives another cross-context reservation that is rejected in turn. */
    private fun compensatingSaga(attempts: AtomicInteger): ProcessorBinding<*> {
        val onRejected = RejectionBinding.of(
            "OrderSaga",
            "onReserveRejected",
            Reserve::class.java,
            derives = listOf(Reserve::class.java),
        ) { receipt, _ ->
            attempts.incrementAndGet()
            listOf(CommandRequest.to(ITEM.ref(TENANT, "short-${receipt.source.id}"), Reserve(AVAILABLE + 1)))
        }
        return ProcessorBinding.saga(
            "OrderSaga",
            "onOrderPlaced",
            OrderState::class.java,
            rejections = listOf(onRejected),
            derives = listOf(Reserve::class.java),
        ) { event, _ ->
            event.events.filterIsInstance<OrderPlaced>().map {
                CommandRequest.to(ITEM.ref(event.ref.tenantId, event.ref.id), Reserve(it.quantity))
            }
        }
    }

    @Test
    fun `what still parks under wow receipts should be unrecoverable with no automatic retries and skippable by an operator`(): Unit =
        runBlocking {
            val compensationAttempts = AtomicInteger()
            stockNode().start()
            val sales = retryingSalesNode(saga = compensatingSaga(compensationAttempts)).also { it.start() }

            // 1) A compensation's rejection parks under wow.receipts.sales as UNRECOVERABLE.
            sales.place("o-comp", AVAILABLE + 1)
            val compOrder = ORDER.ref(TENANT, "o-comp")
            eventually { ledger.parked(RECEIPTS_SUBSCRIPTION, compOrder) != null }
            val compView = sales.parked.get(RECEIPTS_SUBSCRIPTION, compOrder)!!
            compView.entry.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            compView.status.assert().isEqualTo(ParkedView.Status.UNRECOVERABLE)

            // 2) A receipt whose deriving handler is gone also parks under wow.receipts.sales as UNRECOVERABLE.
            val goneOrder = ORDER.ref(TENANT, "o-gone")
            topics.send(
                RECEIPTS,
                CommandMessages.receipt(
                    CommandReceipt.Rejected<Any>(
                        commandId = "cmd-gone",
                        commandType = "stock.item.Reserve",
                        ref = ITEM.ref(TENANT, "o-gone"),
                        error = ErrorInfo(INSUFFICIENT, "Only $AVAILABLE left."),
                        causation = Causation("root", "o-gone@1"),
                        executionId = ExecutionId(SALES, "RemovedSaga.onOrderPlaced", goneOrder, 1),
                    ),
                    Partitioner.partitionOf(goneOrder, PARTITIONS),
                ),
            )
            eventually { ledger.parked(RECEIPTS_SUBSCRIPTION, goneOrder) != null }
            val goneView = sales.parked.get(RECEIPTS_SUBSCRIPTION, goneOrder)!!
            goneView.entry.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            goneView.status.assert().isEqualTo(ParkedView.Status.UNRECOVERABLE)

            // Neither entry is retried automatically even after several scan & backoff intervals.
            delay(150.milliseconds)
            ledger.parked(RECEIPTS_SUBSCRIPTION, compOrder)!!.retries.assert().isEqualTo(0)
            ledger.parked(RECEIPTS_SUBSCRIPTION, goneOrder)!!.retries.assert().isEqualTo(0)
            compensationAttempts.get().assert().isEqualTo(1)
            notices.filter { it.kind == ParkedNotice.Kind.EXHAUSTED }.assert().isEmpty()

            // An operator can skip both entries via ParkedOps.
            sales.parked.skip(RECEIPTS_SUBSCRIPTION, compOrder, compView.entry.parkingId)
                .assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            sales.parked.skip(RECEIPTS_SUBSCRIPTION, goneOrder, goneView.entry.parkingId)
                .assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            (ledger.parked(RECEIPTS_SUBSCRIPTION, compOrder) != null).assert().isFalse()
            (ledger.parked(RECEIPTS_SUBSCRIPTION, goneOrder) != null).assert().isFalse()
        }

    private companion object {
        val SAGA_SUBSCRIPTION = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
        val RECEIPTS_SUBSCRIPTION = SubscriptionId(SALES, Receipts.nameOf(SALES))
    }
}
