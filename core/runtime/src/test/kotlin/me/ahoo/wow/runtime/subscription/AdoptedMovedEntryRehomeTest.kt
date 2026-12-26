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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.source.ORDER
import me.ahoo.wow.runtime.source.order
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * On a topic whose partitions grew, an entry a shared ordered saga subscription adopts from a former member name is
 * re-homed to the partition its key maps to now — whether adopted at a later partition start after the run's first
 * listing, during a parked scan, or when the new partition starts first (#8962).
 */
class AdoptedMovedEntryRehomeTest {
    private val topics = InMemoryTopics(PARTITIONS).also { it.create(TOPIC, PARTITIONS) }
    private val source = MessageEntries.receipts(TOPIC, topics, PARTITIONS)
    private val ledger = InMemoryFailureLedger()
    private val checkpoints = InMemoryCheckpointStore()
    private val clock = TestClock()
    private val group = CheckpointGroup(LeaseGroup(ORDER.context, "receipts"))
    private val sharedId = SubscriptionId(ORDER.context, SHARED)
    private val memberId = SubscriptionId(ORDER.context, MEMBER)
    private val handled = CopyOnWriteArrayList<String>()
    private val runScope = CoroutineScope(SupervisorJob())
    private var activeRuntime: SubscriptionRuntime? = null

    @AfterEach
    fun stop() {
        runBlocking { activeRuntime?.stop() }
        runScope.cancel()
    }

    private fun sharedSubscription(): Subscription = Subscription.saga(
        name = SHARED,
        filter = SubscriptionFilter(ORDER.context, setOf(ORDER.name)),
        startFrom = StartFrom.BEGINNING,
        memberNames = listOf(MEMBER),
    ) { entry ->
        handled += "${entry.stream.ref.id}:${entry.stream.commandId}"
        HandledEntry.NOTHING
    }

    /** An order whose key maps to [partition] now. */
    private suspend fun orderIn(partition: Int, skip: Int = 0): AggregateRef {
        var seen = 0
        var index = 0
        while (true) {
            val candidate = order("o-${index++}")
            if (source.partitionOf(candidate) == partition && seen++ == skip) {
                return candidate
            }
        }
    }

    private suspend fun publishReceipt(ref: AggregateRef, commandId: String) {
        val execution = ExecutionId(ORDER.context, SHARED, ref, 1)
        val receipt = CommandReceipt.Rejected<Any>(
            commandId,
            "stock.item.Reserve",
            ref,
            ErrorInfo("e", "m"),
            Causation("root", "${ref.id}@1"),
            execution,
        )
        topics.send(TOPIC, listOf(CommandMessages.receipt(receipt)))
    }

    private fun runtime(scanInterval: Duration = 1.hours): SubscriptionRuntime =
        SubscriptionRuntime(
            group = group,
            source = source,
            checkpoints = checkpoints,
            ledger = ledger,
            subscriptions = listOf(sharedSubscription()),
            options = SubscriptionOptions(
                checkpointInterval = 1.hours,
                parked = ParkedRetryOptions(scanInterval = scanInterval),
            ),
            clock = clock,
        ).also { activeRuntime = it }

    @Test
    fun `an entry adopted at a later partition start after the run's first listing is re-homed and held in its new partition`():
        Unit = runBlocking {
        val moved = orderIn(1)
        val other = orderIn(1, skip = 1)
        val rt = runtime()
        // Partition 1 starts first: ParkedAtStart caches its one moved listing for this run (empty).
        rt.start(setOf(1))

        // A member entry sits in old partition 0, though its key now maps to partition 1.
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(
                subscription = memberId,
                ref = moved,
                partition = 0,
                fromVersion = 1,
                reason = "failed",
                failedAt = clock.millis(),
                fromPosition = 7L,
            ),
        )

        // Starting partition 0 adopts the member entry, re-homes it to partition 1, and tells partition 1's worker.
        rt.startPartition(0)

        ledger.parked(memberId, moved).assert().isNull()
        val rehomed = ledger.parked(sharedId, moved)!!
        rehomed.partition.assert().isEqualTo(1)
        rehomed.skipOnly.assert().isTrue()
        rehomed.fromPosition.assert().isNull()
        rehomed.reason.assert().contains("partition 0 from offset 7", "partition 1")

        // A later record for `moved` on partition 1 must be held back, while `other` is handled normally.
        publishReceipt(moved, "c-later")
        publishReceipt(other, "c-other")
        eventually(BOUND) { "${other.id}:c-other" in handled }
        handled.assert().containsExactly("${other.id}:c-other")
    }

    @Test
    fun `an entry adopted by a parked scan on a grown topic is re-homed and held in its new partition`(): Unit =
        runBlocking {
            val moved = orderIn(1)
            val other = orderIn(1, skip = 1)
            val rt = runtime(scanInterval = 20.milliseconds)
            rt.start(setOf(0, 1))

            // A previous-release node parks under the former member's name in old partition 0 while both run.
            ParkedAggregates(ledger).park(
                ParkedAggregate.of(
                    subscription = memberId,
                    ref = moved,
                    partition = 0,
                    fromVersion = 1,
                    reason = "failed",
                    failedAt = clock.millis(),
                    fromPosition = 11L,
                ),
            )

            // A scan re-homed it, then told partition 1's worker, then scheduled it: the ledger shows the entry in its
            // new partition before the worker holds the aggregate, and only the schedule says that it does (#10534).
            eventually(BOUND) { ledger.parked(sharedId, moved)?.nextAttemptAt != null }
            ledger.parked(memberId, moved).assert().isNull()
            val rehomed = ledger.parked(sharedId, moved)!!
            rehomed.partition.assert().isEqualTo(1)
            rehomed.skipOnly.assert().isTrue()
            rehomed.fromPosition.assert().isNull()
            rehomed.reason.assert().contains("partition 0 from offset 11", "partition 1")

            // Partition 1's worker holds back `moved`'s later records.
            publishReceipt(moved, "c-later")
            publishReceipt(other, "c-other")
            eventually(BOUND) { "${other.id}:c-other" in handled }
            handled.assert().containsExactly("${other.id}:c-other")
        }

    @Test
    fun `a retry of an entry parked in the partition its key left answers at once that it can only be skipped`(): Unit =
        runBlocking {
            val moved = orderIn(1)
            val rt = runtime()
            rt.start(setOf(0, 1))
            // A node that read the topic before it grew parks after this run's listing, in partition 0, at its first
            // offset; partition 1, where the key maps to now, holds nothing to read up to it.
            publishReceipt(orderIn(0), "c-0")
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(sharedId, moved, 0, 1, "failed", clock.millis(), fromPosition = 0L))

            rt.retry(SHARED, moved).assert().isEqualTo(RetryOutcome.PARKED)
            ledger.parked(sharedId, moved)!!.skipOnly.assert().isTrue()
        }

    @Test
    fun `ParkedAtStart re-homes a former member's moved entry when the new partition starts first`(): Unit = runBlocking {
        val moved = orderIn(1)
        val resolved = orderIn(1, skip = 1)
        val sub = sharedSubscription()
        val spec = ParkedRetrySpec(maxRetries = 5)
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(
                subscription = memberId,
                ref = moved,
                partition = 0,
                fromVersion = 3,
                reason = "failed",
                failedAt = 100L,
                fromPosition = 7L,
                retrySpec = spec,
                recoverable = Recoverable.UNRECOVERABLE,
                request = LedgerRequest.SKIP,
                nextAttemptAt = 500L,
            ),
        )
        val resolvedEntry = ParkedAggregate.of(memberId, resolved, 0, 2, "failed", 100L, 5L)
        ParkedAggregates(ledger).park(resolvedEntry)
        val start = ParkedAtStart(source, ledger, runScope, clock)

        // Starting partition 0 caches the listing; resolving `resolved` before partition 1 starts drops it cleanly.
        start.parkedIn(sub, listOf(0)).assert().isEmpty()
        ParkedAggregates(ledger).resolve(resolvedEntry.token)

        val parkedIn1 = start.parkedIn(sub, listOf(1))
        parkedIn1[1]?.keys.assert().isEqualTo(setOf(moved))
        ledger.parked(memberId, moved).assert().isNull()
        ledger.parked(sharedId, resolved).assert().isNull()
        val rehomed = ledger.parked(sharedId, moved)!!
        rehomed.partition.assert().isEqualTo(1)
        rehomed.skipOnly.assert().isTrue()
        rehomed.fromPosition.assert().isNull()
        rehomed.retrySpec.assert().isEqualTo(spec)
        rehomed.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        rehomed.request.assert().isEqualTo(LedgerRequest.SKIP)
        rehomed.nextAttemptAt.assert().isEqualTo(500L)
    }

    @Test
    fun `#11187 a moved entry adopted again once the shared one was resolved is another parking, made later`(): Unit =
        runBlocking {
            val moved = orderIn(1)
            val member = ParkedAggregate.of(memberId, moved, 0, 3, "failed", clock.millis(), 7L)
            ParkedAggregates(ledger).park(member)
            ParkedAtStart(source, ledger, runScope, clock).parkedIn(sharedSubscription(), listOf(1))
            val first = ledger.parked(sharedId, moved)!!
            first.parkingId.assert().isNotEqualTo(member.parkingId)
            first.failedAt.assert().isEqualTo(member.failedAt + 1)

            // The shared one is skipped; the member's, whose resolve was lost, is still there as the next run starts.
            ParkedAggregates(ledger).resolve(first.token).changed.assert().isTrue()
            ParkedAggregates(ledger).park(member).changed.assert().isTrue()
            clock.advance(1.seconds)
            ParkedAtStart(source, ledger, runScope, clock).parkedIn(sharedSubscription(), listOf(1))

            val again = ledger.parked(sharedId, moved)!!
            listOf(member.parkingId, first.parkingId).assert().doesNotContain(again.parkingId)
            again.failedAt.assert().isEqualTo(clock.millis()).isGreaterThan(first.failedAt)
            again.partition.assert().isEqualTo(1)
            ledger.parked(memberId, moved).assert().isNull()
        }

    @Test
    fun `unmoved and other-incarnation former member entries keep their partition when adopted`(): Unit = runBlocking {
        val stays = orderIn(0)
        val moved = orderIn(1)
        val incarnatedSource = MessageEntries.receipts(TOPIC, topics, PARTITIONS, incarnation = "inc-2")
        ParkedAggregates(
            ledger
        ).park(ParkedAggregate.of(memberId, stays, 0, 1, "failed", 10L, 2L, fromIncarnation = "inc-2"))
        ParkedAggregates(
            ledger
        ).park(ParkedAggregate.of(memberId, moved, 0, 1, "failed", 10L, 4L, fromIncarnation = "inc-1"))

        val former = FormerMemberEntries({ group }, incarnatedSource, ledger, clock)
        val adopted = former.adopt(sharedSubscription(), listOf(0))

        adopted.assert().isEqualTo(mapOf(MEMBER to 2))
        val adoptedStays = ledger.parked(sharedId, stays)!!
        adoptedStays.partition.assert().isEqualTo(0)
        adoptedStays.skipOnly.assert().isFalse()
        val adoptedEarlier = ledger.parked(sharedId, moved)!!
        adoptedEarlier.partition.assert().isEqualTo(0)
        adoptedEarlier.skipOnly.assert().isFalse()
    }

    private companion object {
        const val TOPIC = "wow.sales.receipts"
        const val SHARED = "OrderSaga.shared"
        const val MEMBER = "OrderSaga.onA"
        const val PARTITIONS = 2
        val BOUND = 10.seconds
    }
}
