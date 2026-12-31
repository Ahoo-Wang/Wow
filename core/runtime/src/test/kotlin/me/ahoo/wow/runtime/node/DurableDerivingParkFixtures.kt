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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.AVAILABLE
import me.ahoo.wow.runtime.command.CommandIntakeFixtures
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.INSUFFICIENT
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.ORDER
import me.ahoo.wow.runtime.command.OrderConfirmed
import me.ahoo.wow.runtime.command.OrderPlaced
import me.ahoo.wow.runtime.command.OrderState
import me.ahoo.wow.runtime.command.PREFIX
import me.ahoo.wow.runtime.command.Receipts
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.command.SALES
import me.ahoo.wow.runtime.command.SALES_SERVICE
import me.ahoo.wow.runtime.command.STOCK
import me.ahoo.wow.runtime.command.TENANT
import me.ahoo.wow.runtime.command.UnhandledReceiptRejectionException
import me.ahoo.wow.runtime.command.orderModel
import me.ahoo.wow.runtime.command.peer
import me.ahoo.wow.runtime.command.receiptsRead
import me.ahoo.wow.runtime.command.salesManifest
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.AfterEach
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a parked retry of a cross-context command waits for is in the failure ledger, not in a node: its retries, the
 * commands without a receipt and the last rejection answered survive a restart, a hand-off and an answer the ledger
 * lost ([DerivingPark], [me.ahoo.wow.runtime.subscription.ParkedRetryRun], [Receipts]).
 *
 * Stock rejects the order's reservation, which parks the order under the saga that derived it. Its retries are due by
 * a clock only the test moves, and stock decides the reservation sent again once the test opens its gate.
 */
internal abstract class DurableDerivingParkFixtures : CommandIntakeFixtures() {
    protected val clock = TestClock(System.currentTimeMillis())
    protected val ledger = WatchedLedger(salesBackends.backends(SALES).ledger)
    protected val notices = CopyOnWriteArrayList<ParkedNotice>()
    protected val order: AggregateRef = ORDER.ref(TENANT, "o-1")

    /** The versions of the order the saga handled, each as often as its handler ran. */
    protected val handled = CopyOnWriteArrayList<Int>()

    /** The versions of the order whose handling fails. */
    protected val failingVersions: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** The items the saga reserves besides the order's as it is placed, each by a command of its own. */
    @Volatile
    protected var alsoReserved: List<String> = emptyList()

    /** The items the saga reserves besides [CONFIRMED_ITEM] as the order is confirmed, each by a command of its own. */
    @Volatile
    protected var alsoConfirmed: List<String> = emptyList()

    /** The primary item the saga reserves for an [OrderConfirmed] at a given stream version. */
    @Volatile
    protected var confirmedItemOf: (Int) -> String = { CONFIRMED_ITEM }

    /** Optional hook invoked before [reservingSaga] handles an event (e.g. to hold up another aggregate's lane). */
    @Volatile
    protected var beforeHandle: suspend (AggregateRef, Int) -> Unit = { _, _ -> }

    /** The rejection the saga's `@OnRejected` handler accepts, when it has one. */
    @Volatile
    protected var accepted = FrameworkCodes.AGGREGATE_NOT_FOUND

    @AfterEach
    fun openGates() {
        stock.gates.values.forEach { it.complete(Unit) }
    }

    /** The order saga: it reserves the order's item as it is placed, and another one as it is confirmed. */
    protected fun reservingSaga(takesRejections: Boolean = false): ProcessorBinding<*> {
        val onRejected = RejectionBinding.of("OrderSaga", "onReserveRejected", Reserve::class.java) { rejected, _ ->
            rejected.accept(accepted)
            emptyList()
        }
        return ProcessorBinding.saga(
            "OrderSaga",
            "onOrderPlaced",
            OrderState::class.java,
            rejections = if (takesRejections) listOf(onRejected) else emptyList(),
            derives = listOf(Reserve::class.java),
        ) { event, _ ->
            beforeHandle(event.ref, event.version)
            if (event.ref == order) handled += event.version
            check(event.version !in failingVersions) { "The saga cannot handle version ${event.version}." }
            event.events.flatMap { body ->
                when (body) {
                    is OrderPlaced -> (listOf(event.ref.id) + alsoReserved).map { item ->
                        CommandRequest.to(ITEM.ref(TENANT, item), Reserve(body.quantity))
                    }
                    is OrderConfirmed -> (listOf(confirmedItemOf(event.version)) + alsoConfirmed).map { item ->
                        CommandRequest.to(ITEM.ref(TENANT, item), Reserve(1))
                    }
                    else -> emptyList()
                }
            }
        }
    }

    protected fun optionsOf(maxRetries: Int, scanInterval: Duration): ParkedRetryOptions = ParkedRetryOptions(
        ParkedRetrySpec(maxRetries = maxRetries, initialBackoff = 1.seconds, claimTtl = 1.seconds),
        scanInterval = scanInterval,
    )

    /** A sales node over the shared stores, which a second one named otherwise takes over from once it is stopped. */
    protected suspend fun startedSales(
        name: String = "sales-1",
        saga: ProcessorBinding<*> = reservingSaga(),
        maxRetries: Int = 3,
    ): ServiceNode {
        val subscription = testOptions(stopTimeout = 100.milliseconds)
            .copyWith(parked = optionsOf(maxRetries, scanInterval = 10.milliseconds))
        val node = ServiceNode(
            SALES_SERVICE,
            name,
            "$name.internal:9090",
            listOf(orderModel(cancelled)),
            salesManifest(),
            BackendFactory { context -> salesBackends.backends(context).copyWith(ledger = ledger) },
            channel,
            options = fastNodeOptions().copyWith(subscription = subscription),
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(topics, PREFIX, topics),
            clock = clock,
            parkedNotifier = ParkedNotifier { notices += it },
        )
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        return node
    }

    /**
     * How another sales node parks a rejection it reads while the first one runs: it has the ledger in common with it,
     * and nothing else. Started before anything is parked, it reads none of the entries itself.
     */
    protected suspend fun parkElsewhere(): DerivingPark {
        val own = InMemoryBackends(PARTITIONS)
        val options = optionsOf(maxRetries = 3, scanInterval = 1.hours)
        val node = ServiceNode(
            SALES_SERVICE,
            "sales-elsewhere",
            "sales-elsewhere.internal:9090",
            listOf(orderModel()),
            salesManifest(),
            BackendFactory { context -> own.backends(context).copyWith(ledger = ledger) },
            LoopbackClusterChannel(),
            options = fastNodeOptions().copyWith(subscription = testOptions().copyWith(parked = options)),
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(reservingSaga()))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(InMemoryTopics(PARTITIONS), PREFIX, InMemoryTopics(PARTITIONS)),
            clock = clock,
        )
        nodes += node
        node.start()
        return node.derivingPark(options)
    }

    /** How this node parks a rejection its receipts subscription reads, or reads again. */
    protected fun ServiceNode.derivingPark(
        options: ParkedRetryOptions = optionsOf(maxRetries = 3, scanInterval = 10.milliseconds),
    ): DerivingPark = DerivingPark(
        context(SALES),
        options,
        RuntimeFailures.DEFAULT,
        clock,
        ParkedNotifier { notices += it },
    )

    protected suspend fun DerivingPark.parkRejectionOf(commandId: String, mark: ReceiptMark): Boolean {
        val rejected = CommandReceipt.Rejected<Any>(
            commandId = commandId,
            commandType = "stock.item.Reserve",
            ref = ITEM.ref(TENANT, order.id),
            error = ErrorInfo(INSUFFICIENT, "Only $AVAILABLE left."),
            causation = Causation("root", "${order.id}@1"),
            executionId = ExecutionId(SALES, SAGA.name, order, 1),
        )
        return park(rejected, UnhandledReceiptRejectionException(SALES, rejected), mark)
    }

    protected fun ServiceNode.sagas(): SubscriptionRuntime =
        context(SALES).logGroups.first { order.type in it.types }.subscriptions

    /** What the ledger holds of the order, parked or not. */
    protected suspend fun row(): ParkedAggregate? = ledger.inner.row(SAGA, order)

    protected fun kinds(): List<ParkedNotice.Kind> = notices.map { it.kind }

    /** Places the order, which stock rejects; returns its parking, once the node's scan has seen it. */
    protected suspend fun ServiceNode.parkedOrder(): ParkedAggregate {
        place(order.id, AVAILABLE + 1)
        eventually { row()?.nextAttemptAt != null }
        return checkNotNull(row())
    }

    /** Has stock decide no reservation of [item], the order's by default, any more until the gate opens. */
    protected fun closeGate(item: String = order.id): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { stock.gates[item] = it }

    /** Runs the retry due next to its end, while stock's gate is closed; returns what remains of the parking. */
    protected suspend fun handedOver(): ParkedAggregate {
        clock.advance(1.minutes)
        eventually { row()?.parked == false }
        return checkNotNull(row())
    }

    /** Commits the order's next version by [body], in a command named [id]. */
    protected suspend fun <C : Any> ServiceNode.commit(id: String, body: C) {
        context(SALES).coordinator.execute(
            context(SALES).models.first(),
            Command(id, id, order, body, wait = WaitPlan.COMMITTED),
        )
    }

    /** Skips what parks the order, as an operator does; returns what remains of the parking. */
    protected suspend fun ServiceNode.skipOrder(): ParkedAggregate {
        val parking = checkNotNull(ledger.parked(SAGA, order))
        parked.skip(SAGA, order, parking.parkingId).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        return checkNotNull(row()).also { it.parked.assert().isFalse() }
    }

    /** Where the order's [version] lies in its partition of the log. */
    protected suspend fun sequenceOf(version: Int): Long =
        checkNotNull(salesBackends.backends(SALES).log.positionOf(order, version)).sequence

    /** Waits until the saga's stored checkpoint is past the order's [version], and scans have seen it. */
    protected suspend fun ServiceNode.storedPast(version: Int) {
        val through = sequenceOf(version)
        val partition = Partitioner.partitionOf(order, PARTITIONS)
        val checkpoints = salesBackends.backends(SALES).checkpoints
        eventually {
            val stored = checkpoints.loadCheckpoint(sagas().group, SAGA.name, partition)
            stored != null && stored.position >= through
        }
        scanned()
    }

    /** Waits until the retry due next, once a minute has gone by, ended and nothing it sent is awaited. */
    protected suspend fun retriedAndSettled() {
        clock.advance(1.minutes)
        eventually { row()?.let { !it.parked && it.awaited?.commands.isNullOrEmpty() } == true }
    }

    protected fun inSevenDays(): Long = clock.millis() + 7.days.inWholeMilliseconds

    /** The commands sent for [item], in order. */
    protected fun sent(item: String = order.id): List<CommandWire> = topics.messages(COMMANDS)
        .map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)) }
        .filter { it.ref.id == item }

    /** Whether each command sent for [item] asked for the receipt of its commit. */
    protected fun askedForCommit(item: String = order.id): List<Boolean> = sent(item).map { it.replyTo!!.committed }

    protected suspend fun committedOf(item: String): Int =
        stockBackends.backends(STOCK).log.read(ITEM.ref(TENANT, item)).toList().size

    /** Waits until every receipt sent by now is handled. */
    protected suspend fun receiptsHandled() =
        receiptsRead(topics, RECEIPTS, salesBackends.backends(SALES).checkpoints, SALES_SERVICE, SALES)

    /** Waits until [write] has landed [times] times: a row read before says less than what the ledger was told. */
    protected suspend fun landed(write: LedgerWrite, times: Int = 1) =
        eventually { ledger.landed.count { it == write } == times }

    /** Waits until whole scans, begun from now on, have acted on what is due. */
    protected suspend fun scanned() {
        val before = ledger.scans.get()
        eventually { ledger.scans.get() >= before + 3 }
    }
}

/** The item the order saga reserves as the order is confirmed. */
internal const val CONFIRMED_ITEM = "o-1-confirmed"

/** Another item the order saga reserves as the order is placed, where a test asks for it. */
internal const val SECOND_ITEM = "o-1-second"
internal val SAGA = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")

/** What a write of the failure ledger does, as far as the tests above tell them apart. */
internal enum class LedgerWrite {
    /** Parks an aggregate the ledger holds nothing of. */
    PARK,

    /** Has a parking await the commands its retry is about to send. */
    AWAIT,

    /** Ends a parking, leaving what it awaits, or nothing. */
    HAND_OVER,

    /** Awaits a command no more, taking the entry off when nothing else remains. */
    SETTLE,

    /** Parks the aggregate anew, in place of the entry there. */
    TAKE_OVER,

    /** Leases, counts or schedules a retry. */
    OTHER,
    ;

    companion object {
        fun of(before: ParkedAggregate?, after: ParkedAggregate?): LedgerWrite {
            val awaited = before?.awaited?.commands.orEmpty().size
            val awaits = after?.awaited?.commands.orEmpty().size
            return when {
                before == null -> PARK
                after != null && after.parked && after.parkingId != before.parkingId -> TAKE_OVER
                before.parked && after?.parked != true -> HAND_OVER
                awaits > awaited -> AWAIT
                awaits < awaited -> SETTLE
                else -> OTHER
            }
        }
    }
}

/** A write of the ledger held up before it is made: [awaitReached] once it is about to be, until [release]. */
internal class HeldWrite {
    private val reached = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Unit>()

    suspend fun awaitReached() = withTimeout(10.seconds) { reached.await() }

    fun release() {
        released.complete(Unit)
    }

    suspend fun holdUp() {
        reached.complete(Unit)
        released.await()
    }
}

/** [inner], whose writes a test sees land, holds up before they are made, or loses the answers of. */
internal class WatchedLedger(val inner: FailureLedger) : FailureLedger by inner {
    /** The writes that landed, in order, but for [LedgerWrite.OTHER]. */
    val landed = CopyOnWriteArrayList<LedgerWrite>()

    /** How often the saga's due entries were read, once a scan or more. */
    val scans = AtomicInteger()

    /** The writes whose next one to land throws, its answer lost. */
    val answersToLose: MutableSet<LedgerWrite> = ConcurrentHashMap.newKeySet()
    private val held = ConcurrentHashMap<LedgerWrite, HeldWrite>()

    fun loseAnswersOf(vararg writes: LedgerWrite) {
        answersToLose.addAll(writes)
    }

    /** Holds up the next [write]. */
    fun holdUp(write: LedgerWrite): HeldWrite = HeldWrite().also { held[write] = it }

    override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
        val write = LedgerWrite.of(before, after)
        held.remove(write)?.holdUp()
        val done = inner.replace(before, after)
        if (done && write != LedgerWrite.OTHER) {
            val lost = answersToLose.remove(write)
            landed += write
            if (lost) error("The connection broke before the answer.")
        }
        return done
    }

    override suspend fun due(
        subscription: SubscriptionId,
        partitions: Collection<Int>,
        now: Long,
        after: DueCursor?,
        limit: Int,
    ): List<ParkedAggregate> = inner.due(subscription, partitions, now, after, limit).also {
        if (subscription == SAGA) scans.incrementAndGet()
    }
}
