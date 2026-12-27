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

import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.UnacceptedRejectionException
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.UnacceptedRejectionHandlingException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.runtime.cluster.UnknownFormatException
import me.ahoo.wow.runtime.command.AVAILABLE
import me.ahoo.wow.runtime.command.INSUFFICIENT
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.ORDER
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
import me.ahoo.wow.runtime.command.receiptHandler
import me.ahoo.wow.runtime.command.salesManifest
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Unit coverage of [DerivingPark], [Receipts] redirection, and external parking synchronization (#7456). */
class DerivingParkTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val runtimes = CopyOnWriteArrayList<SubscriptionRuntime>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
        runtimes.forEach { it.stop() }
    }

    private fun rejected(
        subscription: String = "OrderSaga.onOrderPlaced",
        context: String = SALES,
        source: me.ahoo.wow.api.aggregate.AggregateRef = ORDER.ref(TENANT, "o-1"),
        version: Int = 1,
        commandId: String = "c-1",
    ): CommandReceipt.Rejected<Any> = CommandReceipt.Rejected(
        commandId = commandId,
        commandType = "stock.item.Reserve",
        ref = ITEM.ref(TENANT, "i-1"),
        error = ErrorInfo(INSUFFICIENT, "Only $AVAILABLE left."),
        causation = Causation("root", "${source.id}@$version"),
        executionId = ExecutionId(context, subscription, source, version),
    )

    private suspend fun startedSalesNode(backends: BackendFactory): ServiceNode {
        val projection = ProcessorBinding.project("OrderView", "onOrder", OrderState::class.java) { _, _ -> }
        val saga = ProcessorBinding.saga(
            "OrderSaga",
            "onOrderPlaced",
            OrderState::class.java,
            derives = listOf(Reserve::class.java),
        ) { _, _ -> emptyList() }
        return ServiceNode(
            SALES_SERVICE,
            "sales-1",
            "sales-1.internal:9090",
            listOf(orderModel()),
            salesManifest(),
            backends,
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(projection, saga))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(InMemoryTopics(4), PREFIX, InMemoryTopics(4)),
        ).also {
            nodes += it
            it.start()
        }
    }

    @Test
    fun `DerivingPark should return false for foreign context, unknown type, or missing and non-saga subscriptions`(): Unit =
        runBlocking {
            val node = startedSalesNode(InMemoryBackends(partitions = 4))
            val spec = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.seconds, claimTtl = 1.seconds)
            val parker = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(spec),
                RuntimeFailures.DEFAULT,
                TestClock(),
                ParkedNotifier.NONE,
            )

            // 1) Wrong context -> false.
            val foreign = rejected(context = STOCK)
            parker.park(foreign, UnhandledReceiptRejectionException(SALES, foreign)).assert().isFalse()

            // 2) Unknown aggregate type (not in context's logGroups, e.g., a sourced topic aggregate) -> false.
            val sourced = rejected(source = AggregateType("billing", "invoice").ref(TENANT, "inv-1"))
            parker.park(sourced, UnhandledReceiptRejectionException(SALES, sourced)).assert().isFalse()

            // 3) Gone / unknown subscription -> false.
            val gone = rejected(subscription = "RemovedSaga.onOrderPlaced")
            parker.park(gone, UnhandledReceiptRejectionException(SALES, gone)).assert().isFalse()

            // 4) Non-saga subscription (projection) -> false.
            val proj = rejected(subscription = "OrderView.onOrder")
            parker.park(proj, UnhandledReceiptRejectionException(SALES, proj)).assert().isFalse()
        }

    @Test
    fun `DerivingPark should track retries, deduplicate while parked, and notify exhaustion`(): Unit =
        runBlocking {
            val backends = InMemoryBackends(partitions = 4)
            val node = startedSalesNode(backends)
            val clock = TestClock()
            val notices = CopyOnWriteArrayList<ParkedNotice>()
            val spec = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.seconds, claimTtl = 1.seconds)
            val parker = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(spec),
                RuntimeFailures.DEFAULT,
                clock,
                ParkedNotifier { notices += it },
            )
            val ledger = backends.backends(SALES).ledger
            val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")

            // 1) Valid deriving saga -> parks at version 1, emits PARKED once.
            val first = rejected()
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()
            ledger.parked(subId, first.executionId.ref)!!.let { parked ->
                parked.fromVersion.assert().isEqualTo(1)
                parked.retries.assert().isEqualTo(0)
                parked.lastRetryAt.assert().isNull()
                parked.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            }
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)

            // 2) Duplicate receipt, read again at its position, while still parked at version 1 -> returns true, no
            // bump, no write, no duplicate notice.
            val before = ledger.parked(subId, first.executionId.ref)
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()
            ledger.parked(subId, first.executionId.ref).assert().isEqualTo(before)
            notices.assert().hasSize(1)

            // 3) Retried once, its command sent again and awaited, then rejected again -> re-parks with that retry
            // counted (exhausted for maxRetries = 1).
            val ref = first.executionId.ref
            ledger.retriedOn(subId, ref, retries = 1)
            clock.advance(1.seconds)
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 2)).assert().isTrue()
            ledger.parked(subId, ref)!!.let { parked ->
                parked.retries.assert().isEqualTo(1)
                parked.lastRetryAt.assert().isEqualTo(clock.millis())
            }
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED, ParkedNotice.Kind.EXHAUSTED)

            // 4) ParkedNotifier.NONE path does not fail.
            val quiet = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(spec),
                RuntimeFailures.DEFAULT,
                clock,
                ParkedNotifier.NONE,
            )
            val secondOrder = rejected(source = ORDER.ref(TENANT, "o-quiet"), commandId = "c-quiet")
            quiet.park(secondOrder, UnhandledReceiptRejectionException(SALES, secondOrder)).assert().isTrue()
            (ledger.parked(subId, secondOrder.executionId.ref) != null).assert().isTrue()
        }

    @Test
    fun `DerivingPark should park a standing entry anew at a later failure time, unless a copy or skip-only`(): Unit =
        runBlocking {
            val backends = InMemoryBackends(partitions = 4)
            val node = startedSalesNode(backends)
            // A fixed clock: the rejections come in the failure time of the standing entry.
            val clock = TestClock()
            val notices = CopyOnWriteArrayList<ParkedNotice>()
            val parker = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.seconds, claimTtl = 1.seconds)),
                RuntimeFailures.DEFAULT,
                clock,
                ParkedNotifier { notices += it },
            )
            val ledger = backends.backends(SALES).ledger
            val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
            val first = rejected()
            val ref = first.executionId.ref
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()
            val parked = ledger.parked(subId, ref)!!
            ParkedAggregates(ledger).request(parked.token, LedgerRequest.RETRY)

            // The command derived again, rejected again, read at another position: the parking is made anew.
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 2)).assert().isTrue()
            val anew = ledger.parked(subId, ref)!!
            anew.parkingId.assert().isNotEqualTo(parked.parkingId)
            anew.failedAt.assert().isEqualTo(parked.failedAt + 1)
            anew.fromVersion.assert().isEqualTo(1)
            anew.retries.assert().isEqualTo(0)
            // The operator's request was made for the parking it replaces.
            anew.request.assert().isNull()

            // A later version's rejection finds it parked from an earlier one: parked anew from there.
            val later = rejected(version = 2, commandId = "c-2")
            parker.park(later, UnhandledReceiptRejectionException(SALES, later), ReceiptMark(0, 3)).assert().isTrue()
            ledger.parked(subId, ref)!!.let {
                it.fromVersion.assert().isEqualTo(1)
                it.parkingId.assert().isNotEqualTo(anew.parkingId)
                it.failedAt.assert().isEqualTo(parked.failedAt + 2)
                // Still parked for version 1's rejection: its reason stays.
                it.reason.assert().isEqualTo(anew.reason)
            }

            // A copy, read again where it was answered, changes nothing; nor does any rejection of a skip-only entry.
            val before = ledger.parked(subId, ref)!!
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 2)).assert().isTrue()
            ledger.parked(subId, ref).assert().isEqualTo(before)
            ParkedAggregates(ledger).repark(before.token, before.copyWith(skipOnly = true)).changed.assert().isTrue()
            val skipOnly = ledger.parked(subId, ref)!!
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 4)).assert().isTrue()
            ledger.parked(subId, ref).assert().isEqualTo(skipOnly)
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
        }

    /** The sales ledger, with hooks run once: before the next read, before the next repark and after the next park. */
    private class RacingLedger(val inner: FailureLedger) : FailureLedger by inner {
        var beforeRead: (suspend () -> Unit)? = null
        var beforeRepark: (suspend () -> Unit)? = null
        var afterPark: (suspend () -> Unit)? = null

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            beforeRead?.also { beforeRead = null }?.invoke()
            return inner.row(subscription, ref)
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before != null && after != null) {
                beforeRepark?.also { beforeRepark = null }?.invoke()
            }
            return inner.replace(before, after).also {
                if (before == null && after != null) {
                    afterPark?.also { afterPark = null }?.invoke()
                }
            }
        }
    }

    @Test
    fun `DerivingPark should read the ledger again when another writer changes the entry before it parks anew`(): Unit =
        runBlocking {
            val memory = InMemoryBackends(partitions = 4)
            val ledger = RacingLedger(memory.backends(SALES).ledger)
            val node = startedSalesNode { context -> memory.backends(context).copyWith(ledger = ledger) }
            val clock = TestClock()
            val parker = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.seconds, claimTtl = 1.seconds)),
                RuntimeFailures.DEFAULT,
                clock,
                ParkedNotifier.NONE,
            )
            val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
            val first = rejected()
            val ref = first.executionId.ref
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()

            // Resolved after the park found it parked: parked by this rejection, as a new entry.
            ledger.beforeRead = { ledger.inner.parked(subId, ref)?.let { ParkedAggregates(ledger.inner).resolve(it.token) } }
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 2)).assert().isTrue()
            ledger.inner.parked(subId, ref)!!.revision.assert().isEqualTo(0)

            // Reparked from a later version after the park found it parked: parked from this rejection's version.
            ledger.beforeRead = {
                val stored = ledger.inner.parked(subId, ref)!!
                ParkedAggregates(ledger.inner).repark(stored.token, stored.copyWith(fromVersion = 3))
            }
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 3)).assert().isTrue()
            ledger.inner.parked(subId, ref)!!.fromVersion.assert().isEqualTo(1)

            // Parked anew by another writer just before this park's own: parked anew with a new parkingId.
            val before = ledger.inner.parked(subId, ref)!!
            ledger.beforeRepark = {
                ParkedAggregates(ledger.inner).repark(
                    before.token,
                    before.copyWith(parkingId = "other-writer", failedAt = before.failedAt + 5),
                )
            }
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 4)).assert().isTrue()
            ledger.inner.parked(subId, ref)!!.parkingId.assert().isNotEqualTo("other-writer")
        }

    @Test
    fun `#10879 DerivingPark should tell of its parking, and count it, though an outage hid the answer of the park`(): Unit =
        runBlocking {
            val memory = InMemoryBackends(partitions = 4)
            val ledger = RacingLedger(memory.backends(SALES).ledger)
            val node = startedSalesNode { context -> memory.backends(context).copyWith(ledger = ledger) }
            val notices = CopyOnWriteArrayList<ParkedNotice>()
            val clock = TestClock()
            val parker = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.hours)),
                RuntimeFailures.DEFAULT,
                clock,
                ParkedNotifier { notices += it },
            )
            val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
            val first = rejected()
            val ref = first.executionId.ref
            val at = clock.millis()
            ledger.afterPark = { error("The connection broke before the answer.") }
            // Down for the read that tells whose entry stands, and for the one after its park, once each.
            var reads = 0
            fun readsFail() {
                ledger.beforeRead = {
                    readsFail()
                    if (reads++ in setOf(0, 2)) error("The ledger is down.")
                }
            }
            readsFail()
            // The ledger is asked again until it answers, by the one handling of the receipt.
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()
            ledger.beforeRead = null
            reads.assert().isGreaterThan(3)
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
            ledger.parked(subId, ref)!!.failedAt.assert().isEqualTo(at)

            // Handed over by its retry, whose command is rejected again: the one retry the spec allows is spent.
            ledger.retriedOn(subId, ref, retries = 1)
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), ReceiptMark(0, 2)).assert().isTrue()
            ledger.parked(subId, ref)!!.retries.assert().isEqualTo(1)

            // A park that was not applied is made as it is asked again.
            val other = rejected(source = ORDER.ref(TENANT, "o-2"), commandId = "c-2")
            ledger.afterPark = {
                ParkedAggregates(ledger.inner).resolve(ledger.inner.parked(subId, other.executionId.ref)!!.token)
                error("The ledger refused the connection.")
            }
            notices.clear()
            parker.park(other, UnhandledReceiptRejectionException(SALES, other), ReceiptMark(0, 3)).assert().isTrue()
            (ledger.parked(subId, other.executionId.ref) != null).assert().isTrue()
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
        }

    @Test
    fun `#9781 DerivingPark parks nothing in the worker when its parking is resolved before its read`(): Unit =
        runBlocking {
            val memory = InMemoryBackends(partitions = 4)
            val ledger = RacingLedger(memory.backends(SALES).ledger)
            val node = startedSalesNode { context -> memory.backends(context).copyWith(ledger = ledger) }
            val parker = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.hours)),
                RuntimeFailures.DEFAULT,
                TestClock(),
                ParkedNotifier.NONE,
            )
            val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
            val rejected = rejected()
            val ref = rejected.executionId.ref
            val runtime = node.context(SALES).logGroups.first { ref.type in it.types }.subscriptions
            eventually { runtime.runsPartitionOf(subId.name, ref) }

            // An operator resolves the parking the park placed before the park reads it back.
            ledger.beforeRead = { ledger.inner.parked(subId, ref)?.let { ParkedAggregates(ledger.inner).resolve(it.token) } }
            parker.park(rejected, UnhandledReceiptRejectionException(SALES, rejected), AT).assert().isTrue()
            ledger.inner.parked(subId, ref).assert().isNull()

            // On main the worker parked the aggregate in memory by the entry the park wrote, holding its later entries
            // back by nothing the ledger held; here nothing holds it.
            withTimeout(10.seconds) { runtime.retry(subId.name, ref) }.assert().isEqualTo(RetryOutcome.NOT_PARKED)
        }

    @Test
    fun `DerivingPark should tell a copy by the last receipt the ledger says it answered, after a restart too`(): Unit =
        runBlocking {
            val backends = InMemoryBackends(partitions = 4)
            val node = startedSalesNode(backends)
            fun restarted() = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.seconds, claimTtl = 1.seconds)),
                RuntimeFailures.DEFAULT,
                TestClock(),
                ParkedNotifier.NONE,
            )
            val ledger = backends.backends(SALES).ledger
            val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
            val first = rejected()
            val ref = first.executionId.ref
            val failure = UnhandledReceiptRejectionException(SALES, first)
            val parker = restarted()
            (1L..5L).forEach { parker.park(first, failure, ReceiptMark(0, it, "topic-1")).assert().isTrue() }
            val before = ledger.parked(subId, ref)!!

            // Every one answered, read again here and by a node that has only the ledger.
            listOf(parker, restarted()).forEach { reader ->
                (1L..5L).forEach { reader.park(first, failure, ReceiptMark(0, it, "topic-1")).assert().isTrue() }
            }
            ledger.parked(subId, ref).assert().isEqualTo(before)

            // A later one is new, and so is one of the topic recreated, whose positions start anew.
            restarted().park(first, failure, ReceiptMark(0, 6, "topic-1")).assert().isTrue()
            val after = ledger.parked(subId, ref)!!
            after.parkingId.assert().isNotEqualTo(before.parkingId)
            after.failedAt.assert().isEqualTo(before.failedAt + 1)
            restarted().park(first, failure, ReceiptMark(0, 1, "topic-2")).assert().isTrue()
            ledger.parked(subId, ref)!!.parkingId.assert().isNotEqualTo(after.parkingId)
        }

    @Test
    fun `Receipts should redirect unhandled and unaccepted rejections without remembering commandId`(): Unit = runBlocking {
        val redirected = CopyOnWriteArrayList<String>()
        val marks = CopyOnWriteArrayList<ReceiptMark?>()
        var redirect = true
        var throwUnaccepted = false
        val receipts = Receipts(
            SALES,
            ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            receiptHandler(rejected = { r, _ ->
                if (throwUnaccepted) {
                    throw UnacceptedRejectionHandlingException(
                        "OrderSaga.onReserveRejected",
                        UnacceptedRejectionException(r, listOf("other.code")),
                    )
                }
                null
            }),
            parkDeriving = { r, _, mark ->
                if (redirect) {
                    marks += mark
                    redirected += r.commandId
                    true
                } else {
                    false
                }
            },
        )
        receipts.subscription.rejectionsUnrecoverable.assert().isTrue()

        // Redirected unhandled rejection is NOT remembered: a second delivery after retry redirects again.
        val r1 = rejected(commandId = "c-unhandled")
        receipts.handle(r1)
        receipts.handle(r1)
        redirected.assert().containsExactly("c-unhandled", "c-unhandled")

        // Redirected unaccepted rejection is NOT remembered either.
        throwUnaccepted = true
        val r2 = rejected(commandId = "c-unaccepted")
        receipts.handle(r2)
        receipts.handle(r2)
        redirected.assert().containsExactly("c-unhandled", "c-unhandled", "c-unaccepted", "c-unaccepted")

        // Read from the receipts topic, a rejection reaches the park with where it was read: a copy is told by it.
        throwUnaccepted = false
        marks.clear()
        receipts.subscription.handle(
            SubscribedEntry(
                mockk<EventStreamRecord>(),
                LogPosition(1, 7),
                emptyList(),
                message = r1,
                incarnation = "topic-1",
            ),
        )
        marks.assert().containsExactly(ReceiptMark(1, 7, "topic-1"))
        throwUnaccepted = true

        // When parkDeriving returns false, the exception propagates to park on wow.receipts.<context>.
        redirect = false
        assertThrows<UnacceptedRejectionHandlingException> { runBlocking { receipts.handle(r2) } }
        throwUnaccepted = false
        assertThrows<UnhandledReceiptRejectionException> { runBlocking { receipts.handle(r1) } }
    }

    @Test
    fun `ParkedRetries scan should notify worker of unscheduled externally parked entries`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 2)
        val ledger = InMemoryFailureLedger()
        val handledVersions = CopyOnWriteArrayList<Int>()
        val subscription = Subscription("OrderSaga.onOrderPlaced", SubscriptionFilter(SALES)) { entry ->
            handledVersions += entry.version
        }
        val clock = TestClock()
        val spec = ParkedRetrySpec(maxRetries = 3, initialBackoff = 60.seconds, claimTtl = 1.seconds)
        val runtime = SubscriptionRuntime(
            testGroup("sales-group"),
            log,
            me.ahoo.wow.kernel.memory.InMemoryCheckpointStore(),
            ledger,
            listOf(subscription),
            testOptions().copyWith(parked = ParkedRetryOptions(spec, scanInterval = 10.milliseconds)),
            clock,
        ).also { runtimes += it }
        runtime.start(setOf(0, 1))

        // Simulate another node parking o-ext in the shared ledger while this node owns its partition.
        val ref = ORDER.ref(TENANT, "o-ext")
        val partition = Partitioner.partitionOf(ref, 2)
        val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
        ParkedAggregates(ledger).park(ParkedAggregate.of(subId, ref, partition, 1, "external park", clock.millis()))

        // Wait for ParkedRetries.scan to schedule it and inform this node's worker via parkedExternally.
        eventually { ledger.parked(subId, ref)?.nextAttemptAt != null }

        // A live commit appended now is held back by this worker because ParkedRetries synced ParkStates.
        val stream = me.ahoo.wow.spi.log.EventStreamRecord(
            ref = ref,
            version = 2,
            commandId = "cmd-2",
            requestId = "req-2",
            commandType = "sales.order.ConfirmOrder",
            commitTime = clock.millis(),
            events = listOf(me.ahoo.wow.spi.log.EventRecord("sales.order.OrderConfirmed", 1, "{}")),
            scope = me.ahoo.wow.api.aggregate.Scope.NONE,
        )
        log.append(stream)
        // Also append another aggregate on the same partition so we know the worker moved past the sequence.
        val other = ORDER.ref(TENANT, "o-other")
        log.append(
            me.ahoo.wow.spi.log.EventStreamRecord(
                ref = other,
                version = 1,
                commandId = "cmd-other",
                requestId = "req-other",
                commandType = "sales.order.ConfirmOrder",
                commitTime = clock.millis(),
                events = listOf(me.ahoo.wow.spi.log.EventRecord("sales.order.OrderConfirmed", 1, "{}")),
                scope = me.ahoo.wow.api.aggregate.Scope.NONE,
            ),
        )
        eventually { handledVersions.contains(1) }
        handledVersions.assert().containsExactly(1)
    }

    @Test
    fun `ParkedNotification validates partition and round-trips through ClusterCodec`(): Unit = runBlocking {
        val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
        val ref = ORDER.ref(TENANT, "o-1")
        assertThrows<IllegalArgumentException> { ParkedNotification(subscription = subId, ref = ref, partition = -1) }
        val notification = ParkedNotification(subscription = subId, ref = ref, partition = 2)
        ClusterCodec.decodeParked(ClusterCodec.encode(notification)).assert().isEqualTo(notification)
        assertThrows<UnknownFormatException> {
            ClusterCodec.decodeParked(ClusterCodec.encode(notification.copy(format = 2)))
        }
    }

    @Test
    fun `forwardHandler parked ignores unknown context, unknown type, unheld partition, and missing ledger entry`():
        Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 2)
        val node = startedSalesNode(backends)
        val ref = ORDER.ref(TENANT, "o-unknown")
        val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
        // Unknown context -> no-op.
        node.forwardHandler.parked(
            ParkedNotification(
                subscription = SubscriptionId("other", "s"),
                ref = ref,
                partition = 0,
            ),
        )
        // Unknown aggregate type -> no-op.
        node.forwardHandler.parked(
            ParkedNotification(
                subscription = subId,
                ref = AggregateType("billing", "invoice").ref(TENANT, "i-1"),
                partition = 0,
            ),
        )
        // Missing ledger entry on held partition -> no-op.
        node.forwardHandler.parked(ParkedNotification(subscription = subId, ref = ref, partition = 0))
        // Unheld partition -> no-op.
        node.forwardHandler.parked(ParkedNotification(subscription = subId, ref = ref, partition = 99))
    }

    @Test
    fun `DerivingPark notifyOwner degrades cleanly on peer timeout and channel failure`(): Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 2)
        val node = startedSalesNode(backends)
        val clock = TestClock()
        val spec = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.seconds, claimTtl = 1.seconds)
        // Simulate another peer holding the partition by registering it in leases and refreshing routes.
        val ref = ORDER.ref(TENANT, "o-remote")
        val partition = Partitioner.partitionOf(ref, 2)
        // Stop local partition so runtime.parkedStanding finds no worker here and DerivingPark pushes to owner.
        node.context(SALES).subscriptions.stopPartition(partition)
        val hanging = object : ClusterChannel {
            override suspend fun forward(address: String, request: ForwardCommand): ForwardReply =
                error("unused")

            override suspend fun notifyParked(address: String, notification: ParkedNotification) {
                kotlinx.coroutines.delay(5.seconds)
            }
        }
        val failing = object : ClusterChannel {
            override suspend fun forward(address: String, request: ForwardCommand): ForwardReply =
                error("unused")

            override suspend fun notifyParked(address: String, notification: ParkedNotification) {
                throw ClusterChannelException("unreachable", unsent = true)
            }
        }
        val leases = backends.backends(SALES).leases
        leases.heartbeat(
            SALES_SERVICE,
            "sales-peer",
            "127.0.0.1:19999",
            60.seconds,
            setOf(node.context(SALES).group.name),
        )
        leases.acquire(node.context(SALES).group, partition, "sales-peer", 60.seconds)
        node.context(SALES).ownership.refreshRoutes()

        val slowParker = DerivingPark(
            node.context(SALES),
            ParkedRetryOptions(spec),
            RuntimeFailures.DEFAULT,
            clock,
            ParkedNotifier.NONE,
            channel = hanging,
            notifyTimeout = 50.milliseconds,
        )
        val r1 = rejected(source = ref, commandId = "c-timeout")
        slowParker.park(r1, UnhandledReceiptRejectionException(SALES, r1)).assert().isTrue()

        val failParker = DerivingPark(
            node.context(SALES),
            ParkedRetryOptions(spec),
            RuntimeFailures.DEFAULT,
            clock,
            ParkedNotifier.NONE,
            channel = failing,
        )
        val ref2 = ORDER.ref(TENANT, "o-remote-2")
        val p2 = Partitioner.partitionOf(ref2, 2)
        node.context(SALES).subscriptions.stopPartition(p2)
        leases.acquire(node.context(SALES).group, p2, "sales-peer", 60.seconds)
        node.context(SALES).ownership.refreshRoutes()
        val r2 = rejected(source = ref2, commandId = "c-fail")
        failParker.park(r2, UnhandledReceiptRejectionException(SALES, r2)).assert().isTrue()
    }

    @Test
    fun `DerivingPark returns true when its notifier launches a failing child on currentCoroutineContext (#11061)`():
        Unit = runBlocking {
        val backends = InMemoryBackends(partitions = 4)
        val node = startedSalesNode(backends)
        val heard = CopyOnWriteArrayList<String>()
        val parker = DerivingPark(
            node.context(SALES),
            ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.seconds, claimTtl = 1.seconds)),
            RuntimeFailures.DEFAULT,
            TestClock(),
            ParkedNotifier.of(
                listOf(
                    ParkedNotifier {
                        CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                            yield()
                            throw IllegalStateException("notifier child boom")
                        }
                    },
                    ParkedNotifier {
                        yield()
                        heard += "second"
                    },
                ),
            ),
        )
        val first = rejected()
        parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()
        heard.assert().containsExactly("second")
    }
}

/** Where a test reads its rejection in the receipts topic: read again there, it is a copy. */
private val AT = ReceiptMark(0, 1)
