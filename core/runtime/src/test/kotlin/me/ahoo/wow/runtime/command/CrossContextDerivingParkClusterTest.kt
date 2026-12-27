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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * #7456's rule in a cluster of two nodes (#8834): an unhandled cross-context rejection parks its source aggregate under
 * the deriving saga subscription on whichever node reads the receipt, and no retry's resolve or repark, on that node or
 * another, erases that park. The receipts topic has a lease group of its own, so where it has more partitions than the
 * log, the node that reads a receipt need not be the one that retries the source aggregate: `sales-1` holds the order's
 * log partition and retries it; the receipts partition is `sales-1`'s too (the control) or the [other] node's.
 *
 * Each row holds the retry's walk open on version 2 while the reservation version 1 derived again is rejected, and
 * lets it go on only once that rejection is in the ledger, then waits for the retry's own resolve to return.
 */
class CrossContextDerivingParkClusterTest : CommandIntakeFixtures() {
    private val inner get() = salesBackends.backends(SALES).ledger

    /**
     * The node beside `sales-1`: the first name with which one of the log partitions `sales-1` holds is that node's
     * among the [RECEIPTS_PARTITIONS], and one is not. A receipt lies in its order's log partition, so over as many
     * partitions as the log's one node would hold both.
     */
    private val other = generateSequence(2) { it + 1 }.map { "sales-$it" }.first { name ->
        val pair = listOf("sales-1", name)
        val elsewhere = Hrw.partitionsOf("sales-1", pair, PARTITIONS)
            .map { Hrw.owner(it, pair, RECEIPTS_PARTITIONS) == name }
        true in elsewhere && false in elsewhere
    }
    private val names = listOf("sales-1", other)

    /** Completed once the retry's resolve check runs after [releaseV2], holding the removed entry or null. */
    @Volatile
    private var resolved: CompletableDeferred<ParkedAggregate?>? = null

    /** The sales ledger, telling the test when a resolve of the saga's entries has returned. */
    private val ledger: FailureLedger = object : FailureLedger by inner {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            inner.row(subscription, ref).also { found ->
                if (subscription == SAGA_SUBSCRIPTION && releaseV2.isCompleted && found != null) {
                    resolved?.complete(null)
                }
            }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
            inner.replace(before, after).also { ok ->
                if (before != null && after == null && before.subscription == SAGA_SUBSCRIPTION) {
                    resolved?.complete(if (ok) before else null)
                }
                val reparkedSaga = ok && before != null && after != null && after.subscription == SAGA_SUBSCRIPTION
                if (reparkedSaga && after.failedAt > before.failedAt) {
                    parkedAnew.incrementAndGet()
                }
            }
    }

    /** How many times an order was parked anew in place of the parking there, as a rejection read elsewhere does. */
    private val parkedAnew = AtomicInteger()
    private val backends = BackendFactory { context -> salesBackends.backends(context).copyWith(ledger = ledger) }

    /** Every `(order, version)` handled by the order saga across both sales nodes, in handling order. */
    private val handled = CopyOnWriteArrayList<Pair<AggregateRef, Int>>()

    /** Version 2 of the order is held in the saga while armed ([hold]), and fails once let go while [failV2]. */
    private val holdV2 = AtomicBoolean(false)
    private val failV2 = AtomicBoolean(false)
    private val v2Entered = CompletableDeferred<Unit>()
    private val releaseV2 = CompletableDeferred<Unit>()

    /** The order saga, with no `@OnRejected` handler: every rejection of its reservation goes unhandled. */
    private val saga: ProcessorBinding<*> = ProcessorBinding.saga(
        "OrderSaga",
        "onOrderPlaced",
        OrderState::class.java,
        derives = listOf(Reserve::class.java),
    ) { event, _ ->
        handled += event.ref to event.version
        if (event.version == 2 && holdV2.compareAndSet(true, false)) {
            v2Entered.complete(Unit)
            releaseV2.await()
        }
        check(!(event.version == 2 && failV2.get())) { "version 2 fails" }
        reserve(event)
    }

    private fun reserve(event: StateEvent<OrderState>): List<CommandRequest<*>> =
        event.events.filterIsInstance<OrderPlaced>().map {
            CommandRequest.to(ITEM.ref(event.ref.tenantId, event.ref.id), Reserve(it.quantity))
        }

    /** A sales node of the cluster: the order saga, parked entries scanned every [scanInterval], retried as [spec] says. */
    private fun salesNode(
        name: String,
        spec: ParkedRetrySpec,
        scanInterval: Duration = 10.milliseconds,
    ): ServiceNode = ServiceNode(
        SALES_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(cancelled)),
        salesManifest(),
        backends,
        channel,
        options = fastNodeOptions().copyWith(
            subscription = testOptions().copyWith(parked = ParkedRetryOptions(spec, scanInterval = scanInterval)),
        ),
        subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))),
        contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    /** Waits until both nodes hold their share of the sales log and of the receipts topic, as their routes say. */
    private suspend fun awaitStable() {
        val receiptsPartitions = topics.partitions(RECEIPTS).size
        eventually {
            nodes.filter { it.service == SALES_SERVICE }.all { node ->
                val ownership = node.context(SALES).ownership
                ownership.owned == Hrw.partitionsOf(node.node, names, PARTITIONS) &&
                    ownership.routes.owners.mapValues { it.value.node } == Hrw.assignment(names, PARTITIONS) &&
                    node.topicSubscriptions[RECEIPTS]?.ownership?.owned ==
                    Hrw.partitionsOf(node.node, names, receiptsPartitions)
            }
        }
    }

    /** An order whose log partition `sales-1` holds, and whose receipts partition the other node holds, or `sales-1`. */
    private fun orderOf(receiptsElsewhere: Boolean): AggregateRef =
        generateSequence(0) { it + 1 }.map { ORDER.ref(TENANT, "o-$it") }.first { ref ->
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            Hrw.owner(partition, names, PARTITIONS) == "sales-1" &&
                (Hrw.owner(partition, names, RECEIPTS_PARTITIONS) == other) == receiptsElsewhere
        }

    private suspend fun parked(order: AggregateRef): ParkedAggregate? = inner.parked(SAGA_SUBSCRIPTION, order)

    /**
     * Starts stock and two sales nodes, places an order stock rejects so it parks at version 1, waits until the holder
     * holds it back (its scan scheduled the entry), and commits version 2. Returns the order and the holder.
     */
    private suspend fun parkedOrder(
        receiptsElsewhere: Boolean,
        spec: ParkedRetrySpec,
    ): Pair<AggregateRef, ServiceNode> {
        topics.create(RECEIPTS, RECEIPTS_PARTITIONS)
        stockNode().start()
        names.forEach { salesNode(it, spec).start() }
        awaitStable()
        val order = orderOf(receiptsElsewhere)
        val holder = nodes.first { it.node == "sales-1" }
        holder.place(order.id, AVAILABLE + 1)
        eventually { parked(order)?.nextAttemptAt != null }
        parked(order)!!.fromVersion.assert().isEqualTo(1)
        holder.context(SALES).coordinator.execute(
            holder.context(SALES).models.first(),
            Command("confirm-${order.id}", "confirm-${order.id}", order, ConfirmOrder(), wait = WaitPlan.COMMITTED),
        )
        return order to holder
    }

    /**
     * Retries [order] on [holder] as an operator asks, version 2 held until the rejection of version 1's reservation,
     * derived again, is read: by the other node, which parks the order anew while the walk runs ([receiptsElsewhere]),
     * or by the holder, whose park waits for the retry. Returns the retry's outcome.
     */
    private suspend fun retryWhileRejected(
        receiptsElsewhere: Boolean,
        spec: ParkedRetrySpec = OPERATOR_ONLY,
    ): Pair<AggregateRef, ParkedOps.Outcome> = coroutineScope {
        val (order, holder) = parkedOrder(receiptsElsewhere, spec)
        val first = parked(order)!!
        holdV2.set(true)
        val retry = async { holder.parked.retry(SAGA_SUBSCRIPTION, order) }
        v2Entered.await()
        if (receiptsElsewhere) {
            // The other node read the rejection and parked the order anew, at a later failure time.
            eventually { parked(order)?.failedAt?.let { it > first.failedAt } == true }
        } else {
            eventually { topics.messages(RECEIPTS).size >= 2 }
        }
        releaseV2.complete(Unit)
        order to retry.await()
    }

    /** Control: the holder reads the rejection, so its park waits for the retry and parks the order again (#8824). */
    @Test
    fun `a rejection read by the node that retries parks the order again once the retry resolves`(): Unit =
        runBlocking {
            val (order, outcome) = retryWhileRejected(receiptsElsewhere = false)
            outcome.assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            eventually { parked(order) != null }
            parked(order)!!.fromVersion.assert().isEqualTo(1)
            // An operator's retry is none of the automatic ones.
            parked(order)!!.retries.assert().isEqualTo(0)
        }

    /** #8834: the other node reads the rejection while the retry walks; the retry's resolve leaves its park. */
    @Test
    fun `a rejection read by a node that is not retrying keeps the order parked once the retry ends`(): Unit =
        runBlocking {
            val (order, outcome) = retryWhileRejected(receiptsElsewhere = true)
            outcome.assert().isEqualTo(ParkedOps.Outcome.PARKED)
            parked(order)!!.fromVersion.assert().isEqualTo(1)
            parked(order)!!.request.assert().isNull()
        }

    /** The mirror through the repark: the retry fails again at version 2, after version 1's rejection was read. */
    @Test
    fun `a retry that fails again later keeps the order parked from the version the other node parked it at`(): Unit =
        runBlocking {
            failV2.set(true)
            val (order, outcome) = retryWhileRejected(receiptsElsewhere = true)
            outcome.assert().isEqualTo(ParkedOps.Outcome.PARKED)
            parked(order)!!.fromVersion.assert().isEqualTo(1)
            parked(order)!!.reason.assert().contains("stock.insufficient")
        }

    /** An automatic retry, claimed by the holder's scan once an operator gave the entry a retry spec. */
    @Test
    fun `an automatic retry keeps the order parked by a rejection the other node read while it ran`(): Unit =
        runBlocking {
            coroutineScope {
                val (order, _) = parkedOrder(receiptsElsewhere = true, OPERATOR_ONLY)
                val first = parked(order)!!
                holdV2.set(true)
                resolved = CompletableDeferred()
                val retried = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.milliseconds, claimTtl = Duration.ZERO)
                ParkedAggregates(inner).applyRetrySpec(first.token, retried)
                v2Entered.await()
                eventually { parked(order)?.parkingId?.let { it != first.parkingId } == true }
                releaseV2.complete(Unit)

                resolved!!.await().assert().isNull()
                parked(order)!!.fromVersion.assert().isEqualTo(1)
                parked(order)!!.retries.assert().isEqualTo(1)
            }
        }

    /** A replay of a parking resolved behind the holder: the other node parks the order anew while it walks. */
    @Test
    fun `a replay keeps the order parked by a rejection the other node read while it ran`(): Unit = runBlocking {
        val (order, _) = parkedOrder(receiptsElsewhere = true, OPERATOR_ONLY)
        val first = parked(order)!!
        holdV2.set(true)
        resolved = CompletableDeferred()
        val anew = parkedAnew.get()
        // Resolved by hand: the holder still holds version 2 back, and replays the parking, put back, from version 1.
        ParkedAggregates(inner).resolve(first.token).removedOrNull!!.parkingId
            .assert().isEqualTo(first.parkingId)
        v2Entered.await()
        eventually { parkedAnew.get() > anew }
        releaseV2.complete(Unit)

        resolved!!.await().assert().isNull()
        parked(order)!!.fromVersion.assert().isEqualTo(1)
    }

    /**
     * #8940: the receipts node notifies the log partition's holder over the cluster channel as soon as it parks, so
     * later commits are held back without waiting for the holder's parked scan — reproducing `[1, 1, 2]` rather than
     * `[1, 2, 1, 2]`.
     */
    @Test
    fun `a park written by another node holds later commits back immediately without waiting for the parked scan`():
        Unit = runBlocking {
        topics.create(RECEIPTS, RECEIPTS_PARTITIONS)
        stockNode().start()
        // A one-hour scan interval guarantees ParkedRetries.scan never fires during this test.
        names.forEach { salesNode(it, OPERATOR_ONLY, scanInterval = 1.hours).start() }
        awaitStable()
        val order = orderOf(receiptsElsewhere = true)
        val holder = nodes.first { it.node == "sales-1" }
        val receiver = nodes.first { it.node == other }
        val logPartition = Partitioner.partitionOf(order, PARTITIONS)
        val receiptPartition = Partitioner.partitionOf(order, PARTITIONS)

        holder.place(order.id, AVAILABLE + 1)
        // Wait until the receipts subscription on the other node finishes handling the rejection (including notifying sales-1).
        eventually {
            parked(order) != null &&
                receiver.topicSubscriptions[RECEIPTS]?.runtime?.positions()
                    ?.any { it.partition == receiptPartition && it.watermark >= 1L } == true
        }
        // Scan has not run on sales-1: nextAttemptAt is still null.
        parked(order)!!.nextAttemptAt.assert().isNull()

        // Commit version 2 of the parked order, then a sentinel order on the SAME log partition to prove the tail ran past it.
        holder.context(SALES).coordinator.execute(
            holder.context(SALES).models.first(),
            Command("confirm-${order.id}", "confirm-${order.id}", order, ConfirmOrder(), wait = WaitPlan.COMMITTED),
        )
        val sentinel = generateSequence(1000) { it + 1 }.map { ORDER.ref(TENANT, "s-$it") }
            .first { Partitioner.partitionOf(it, PARTITIONS) == logPartition }
        holder.place(sentinel.id, AVAILABLE)
        eventually { handled.any { it.first == sentinel && it.second == 1 } }

        // Version 2 was held back immediately by the cluster-channel push: only version 1 ran so far.
        handled.filter { it.first == order }.map { it.second }.assert().containsExactly(1)

        // Satisfy the stock prerequisite before retrying so the replayed reservation commits instead of triggering a
        // fresh cross-node rejection on the other node that races sales-1's resolve (#9540).
        stock.available = AVAILABLE + 1
        // Retrying on the holder runs version 1 and version 2 in order: [1, 1, 2].
        holder.parked.retry(SAGA_SUBSCRIPTION, order).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        handled.filter { it.first == order }.map { it.second }.assert().containsExactly(1, 1, 2)
        eventually { stockBackends.backends(STOCK).log.read(ITEM.ref(TENANT, order.id)).toList().isNotEmpty() }
        parked(order).assert().isNull()
    }

    /** #8940 graceful degradation: when the log holder is unreachable on the channel, the ledger write still succeeds. */
    @Test
    fun `an unreachable log holder degrades gracefully to the ledger write without failing the receipt`(): Unit =
        runBlocking {
            topics.create(RECEIPTS, RECEIPTS_PARTITIONS)
            stockNode().start()
            names.forEach { salesNode(it, OPERATOR_ONLY, scanInterval = 1.hours).start() }
            awaitStable()
            val order = orderOf(receiptsElsewhere = true)
            val holder = nodes.first { it.node == "sales-1" }
            val receiver = nodes.first { it.node == other }
            val receiptPartition = Partitioner.partitionOf(order, PARTITIONS)

            // Make sales-1 unreachable over the cluster channel before the rejection arrives on the other node.
            channel.unbind(holder.address)
            holder.place(order.id, AVAILABLE + 1)

            eventually {
                parked(order) != null &&
                    receiver.topicSubscriptions[RECEIPTS]?.runtime?.positions()
                        ?.any { it.partition == receiptPartition && it.watermark >= 1L } == true
            }
            parked(order)!!.fromVersion.assert().isEqualTo(1)
        }

    private companion object {
        val SAGA_SUBSCRIPTION = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")

        /** More than the log's, so that the two are shared out among the nodes differently. */
        const val RECEIPTS_PARTITIONS = 2 * PARTITIONS

        /** No automatic retry: an operator's alone. */
        val OPERATOR_ONLY = ParkedRetrySpec(maxRetries = 0, initialBackoff = 20.milliseconds, claimTtl = Duration.ZERO)
    }
}
