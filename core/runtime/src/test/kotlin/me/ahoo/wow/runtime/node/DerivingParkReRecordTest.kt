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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.AVAILABLE
import me.ahoo.wow.runtime.command.INSUFFICIENT
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.ORDER
import me.ahoo.wow.runtime.command.OrderState
import me.ahoo.wow.runtime.command.PREFIX
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.command.SALES
import me.ahoo.wow.runtime.command.SALES_SERVICE
import me.ahoo.wow.runtime.command.TENANT
import me.ahoo.wow.runtime.command.UnhandledReceiptRejectionException
import me.ahoo.wow.runtime.command.orderModel
import me.ahoo.wow.runtime.command.peer
import me.ahoo.wow.runtime.command.salesManifest
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

/**
 * [DerivingPark] records a later failure time when a receipt's earlier parking was resolved after a lost ledger answer
 * or between a refusal and repark, while still recognising its own standing entry across lost answers (#10958).
 */
class DerivingParkReRecordTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun tearDown(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private class RacingLedger(val inner: FailureLedger) : FailureLedger by inner {
        var beforePark: (suspend () -> Unit)? = null
        var beforeRepark: (suspend () -> Unit)? = null
        var afterPark: (suspend () -> Unit)? = null
        var afterRepark: (suspend () -> Unit)? = null

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before == null && after != null) {
                beforePark?.also { beforePark = null }?.invoke()
            } else if (before != null && after != null) {
                beforeRepark?.also { beforeRepark = null }?.invoke()
            }
            return inner.replace(before, after).also {
                if (before == null && after != null) {
                    afterPark?.also { afterPark = null }?.invoke()
                } else if (before != null && after != null) {
                    afterRepark?.also { afterRepark = null }?.invoke()
                }
            }
        }
    }

    private fun rejected(): CommandReceipt.Rejected<Any> {
        val source = ORDER.ref(TENANT, "o-1")
        return CommandReceipt.Rejected(
            commandId = "c-1",
            commandType = "stock.item.Reserve",
            ref = ITEM.ref(TENANT, "i-1"),
            error = ErrorInfo(INSUFFICIENT, "Only $AVAILABLE left."),
            causation = Causation("root", "${source.id}@1"),
            executionId = ExecutionId(SALES, "OrderSaga.onOrderPlaced", source, 1),
        )
    }

    private suspend fun startedSalesNode(backends: BackendFactory): ServiceNode {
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
            subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))),
            contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            topics = SourceTopics(InMemoryTopics(2), PREFIX, InMemoryTopics(2)),
        ).also {
            nodes += it
            it.start()
        }
    }

    @Test
    fun `#10958 DerivingPark records a later failure time when its parking was resolved after a lost answer`(): Unit =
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
            val resolvedIds = CopyOnWriteArrayList<String>()

            // Tries 1 and 2 apply, are resolved before the next try, and lose their answers; try 3 applies and loses
            // its answer while staying standing; try 4 throws before reaching the ledger; try 5 recognises try 3.
            repeat(2) {
                ledger.afterPark = {
                    val standing = checkNotNull(ledger.inner.parked(subId, ref))
                    val gone = checkNotNull(ParkedAggregates(ledger.inner).resolve(standing.token).removedOrNull)
                    resolvedIds += gone.parkingId
                    error("The connection broke before the answer.")
                }
                assertThrows<IllegalStateException> {
                    parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT)
                }
            }
            ledger.afterPark = { error("The connection broke before the answer.") }
            assertThrows<IllegalStateException> {
                parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT)
            }
            ledger.beforePark = { error("The ledger refused the connection.") }
            assertThrows<IllegalStateException> {
                parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT)
            }
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()

            val standing = checkNotNull(ledger.inner.parked(subId, ref))
            (resolvedIds + standing.parkingId).distinct().assert().hasSize(3)
            standing.failedAt.assert().isEqualTo(at + 2)
            notices.assert().hasSize(1)
            notices.single().kind.assert().isEqualTo(ParkedNotice.Kind.PARKED)
            notices.single().at.assert().isEqualTo(at + 2)
        }

    @Test
    fun `#10958 DerivingPark sets lastRetryAt and reparks with fresh parkingId after lost exhaustion or resolved standing entry`(): Unit =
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
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), AT).assert().isTrue()
            val firstEntry = checkNotNull(ledger.inner.parked(subId, ref))
            ParkedAggregates(ledger.inner).resolve(firstEntry.token)
            notices.clear()

            // Retry exhaustion path: resolved after a lost answer carries lastRetryAt == failedAt and EXHAUSTED at it.
            ledger.afterPark = {
                val parked = checkNotNull(ledger.inner.parked(subId, ref))
                ParkedAggregates(ledger.inner).resolve(parked.token)
                error("The connection broke before the answer.")
            }
            val secondPos = LogPosition(0, 2)
            assertThrows<IllegalStateException> {
                parker.park(first, UnhandledReceiptRejectionException(SALES, first), secondPos)
            }
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), secondPos).assert().isTrue()
            val exhausted = checkNotNull(ledger.inner.parked(subId, ref))
            exhausted.retries.assert().isEqualTo(1)
            exhausted.parkingId.assert().isNotEqualTo(firstEntry.parkingId)
            exhausted.failedAt.assert().isEqualTo(at + 1)
            exhausted.lastRetryAt.assert().isEqualTo(exhausted.failedAt)
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.EXHAUSTED)
            notices.single().at.assert().isEqualTo(exhausted.failedAt)

            // Resolved between Refused and repark: re-parked with a fresh parkingId and strictly later failedAt.
            val standing = checkNotNull(ledger.inner.parked(subId, ref))
            ledger.beforeRepark = { ParkedAggregates(ledger.inner).resolve(standing.token) }
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), LogPosition(0, 3)).assert().isTrue()
            ledger.inner.parked(subId, ref)!!.let {
                it.parkingId.assert().isNotEqualTo(standing.parkingId)
                it.failedAt.assert().isGreaterThan(standing.failedAt)
            }
        }

    @Test
    fun `#10958 DerivingPark advances failedAt after a lost repark answer behind an ahead-of-clock standing entry`(): Unit =
        runBlocking {
            val memory = InMemoryBackends(partitions = 4)
            val ledger = RacingLedger(memory.backends(SALES).ledger)
            val node = startedSalesNode { context -> memory.backends(context).copyWith(ledger = ledger) }
            val clock = TestClock()
            val parker = DerivingPark(
                node.context(SALES),
                ParkedRetryOptions(ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.hours)),
                RuntimeFailures.DEFAULT,
                clock,
                ParkedNotifier.NONE,
            )
            val subId = SubscriptionId(SALES, "OrderSaga.onOrderPlaced")
            val first = rejected()
            val ref = first.executionId.ref
            val ahead = clock.millis() + 500
            ParkedAggregates(ledger.inner).park(
                ParkedAggregate.of(subId, ref, 0, 1, "ahead", ahead),
            ).changed.assert().isTrue()

            var lostReparkFailedAt = 0L
            ledger.afterRepark = {
                val reparked = checkNotNull(ledger.inner.parked(subId, ref))
                lostReparkFailedAt = reparked.failedAt
                ParkedAggregates(ledger.inner).resolve(reparked.token)
                error("The connection broke before the repark answer.")
            }
            val reparkPos = LogPosition(0, 4)
            assertThrows<IllegalStateException> {
                parker.park(first, UnhandledReceiptRejectionException(SALES, first), reparkPos)
            }
            lostReparkFailedAt.assert().isEqualTo(ahead + 1)
            parker.park(first, UnhandledReceiptRejectionException(SALES, first), reparkPos).assert().isTrue()
            ledger.inner.parked(subId, ref)!!.failedAt.assert().isEqualTo(ahead + 2)
        }

    private companion object {
        val AT = LogPosition(0, 1)
    }
}
