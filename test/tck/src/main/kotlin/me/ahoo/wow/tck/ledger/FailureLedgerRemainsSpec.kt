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

package me.ahoo.wow.tck.ledger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.spi.ledger.AwaitedReceipts
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenAsRead
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * What an entry of a [FailureLedger] keeps besides its parking, and once that ended ([ParkedAggregate.parked] is
 * false): what an operator skipped, the range and the versions, and what is awaited of the commands a retry sent. It is
 * stored and read back whole, whoever looks after a partition finds it, whoever asks what is parked does not, and the
 * aggregate's next failure takes it over. [FailureLedgerParkingSpec] runs it: a backend's test extends that one.
 */
@WowSpi
abstract class FailureLedgerRemainsSpec {
    /** A ledger. Ledgers may share storage: each test uses subscriptions of its own. */
    protected abstract fun createLedger(): FailureLedger

    private val subscription = SubscriptionId(CONTEXT, "sub-" + UUID.randomUUID())
    private val ref: AggregateRef = ref("a")
    private val ledger: FailureLedger by lazy { createLedger() }
    private val entries: ParkedAggregates by lazy { ParkedAggregates(ledger) }

    private fun ref(id: String): AggregateRef = AggregateType(CONTEXT, "order").ref("tenant", id)

    private fun entry(
        fromVersion: Int = 3,
        ref: AggregateRef = this.ref,
        partition: Int = 0,
        failedAt: Long = FAILED_AT,
        reason: String = "failed",
    ) = ParkedAggregate.of(
        subscription = subscription,
        ref = ref,
        partition = partition,
        fromVersion = fromVersion,
        reason = reason,
        failedAt = failedAt,
        parkingId = "park-${UUID.randomUUID()}",
    )

    private fun marker(ref: AggregateRef = this.ref) = entry(ref = ref).copyWith(parked = false, skipped = RANGE)

    private fun waiting(ref: AggregateRef = this.ref, until: Long = EXPIRES) =
        entry(ref = ref).copyWith(parked = false, awaited = PENDING, nextAttemptAt = until)

    private suspend fun row(): ParkedAggregate? = ledger.row(subscription, ref)

    private suspend fun due(now: Long, after: DueCursor? = null, limit: Int = 100): List<ParkedAggregate> =
        ledger.due(subscription, listOf(0), now, after, limit)

    @Test
    fun `what was skipped and what is awaited are stored and read back whole, parked or not`(): Unit = runBlocking {
        val extremes = AwaitedReceipts.of(
            version = Int.MAX_VALUE,
            retries = 0,
            automatic = false,
            commands = setOf("ü \" é", "c-2", "c-1"),
            receipt = ReceiptMark.of(7, Long.MAX_VALUE),
        )
        val answered = AwaitedReceipts.of(3, 2, true, emptySet(), ReceiptMark.of(0, 0, INCARNATION))
        // Versions skipped, and neither a command nor a receipt.
        val versions = AwaitedReceipts.of(1, 0, false, emptySet(), receipt = null, skippedVersions = setOf(1, 3))
        val covered = AwaitedReceipts.of(1, 0, false, emptySet(), receipt = null, coveredVersions = setOf(2, 4))
        listOf(
            marker(),
            waiting(),
            waiting().copyWith(skipped = SkippedRange.of(Long.MAX_VALUE, 0), awaited = extremes),
            entry().copyWith(skipped = RANGE),
            entry().copyWith(awaited = answered),
            entry().copyWith(skipped = RANGE, awaited = extremes, nextAttemptAt = EXPIRES),
            entry().copyWith(heldThrough = 0L),
            entry().copyWith(skipped = RANGE, awaited = answered, heldThrough = Long.MAX_VALUE),
            marker().copyWith(awaited = versions, nextAttemptAt = EXPIRES),
            entry().copyWith(awaited = covered),
            entry().copyWith(
                skipped = RANGE,
                awaited = extremes.copyWith(skippedVersions = setOf(Int.MAX_VALUE, 1), coveredVersions = setOf(2, 5)),
            ),
        ).forEach { stored ->
            ledger.replace(null, stored).assert().isTrue()
            row().assert().isEqualTo(stored)
            ledger.parked(subscription, ref).assert().isEqualTo(stored.takeIf { it.parked })
            due(ParkedAggregate.NEVER).assert().containsExactly(stored)
            ledger.replace(stored, null).assert().isTrue()
            row().assert().isNull()
        }
    }

    @Test
    fun `a replace changes what remains under the same guard, and an insert is refused by it`(): Unit = runBlocking {
        val parked = entry().copyWith(retries = 2, awaited = PENDING, request = LedgerRequest.SKIP)
        ledger.replace(null, parked).assert().isTrue()
        val skipped = parked.copyWith(parked = false, skipped = RANGE, awaited = null, request = null, revision = 1)
        ledger.replace(parked, skipped).assert().isTrue()
        row().assert().isEqualTo(skipped)

        ledger.replace(null, entry()).assert().isFalse()
        ledger.replace(null, waiting()).assert().isFalse()
        ledger.replace(parked, parked.at(2)).assert().isFalse()
        row().assert().isEqualTo(skipped)

        // One is taken off as the other comes, and the entry may park its aggregate again.
        val awaiting = skipped.copyWith(skipped = null, awaited = PENDING, nextAttemptAt = EXPIRES, revision = 2)
        ledger.replace(skipped, awaiting).assert().isTrue()
        row().assert().isEqualTo(awaiting)
        val again = awaiting.copyWith(parked = true, awaited = null, nextAttemptAt = null, revision = 3)
        ledger.replace(awaiting, again).assert().isTrue()
        ledger.parked(subscription, ref).assert().isEqualTo(again)
        ledger.replace(awaiting, null).assert().isFalse()
        ledger.replace(again, null).assert().isTrue()
    }

    @Test
    fun `an entry that parks nothing is neither parked, listed, counted nor held`(): Unit = runBlocking {
        val first = entry(ref = ref("a"))
        val second = entry(ref = ref("c"))
        val remains = listOf(marker(ref("b")), waiting(ref("d")))
        (remains + first + second).forEach { ledger.replace(null, it).assert().isTrue() }

        remains.forEach {
            ledger.parked(subscription, it.ref).assert().isNull()
            ledger.hold(subscription, it.ref, through = 9L).assert().isFalse()
            ledger.row(subscription, it.ref).assert().isEqualTo(it)
        }
        ledger.list(subscription).assert().containsExactly(first, second)
        // It takes no place in a page either: a short page ends the listing.
        ledger.list(subscription, limit = 2).assert().containsExactly(first, second)
        ledger.list(subscription, after = first.ref, limit = 1).assert().containsExactly(second)
        ledger.list(subscription, limit = 2, tenantId = "tenant").assert().containsExactly(first, second)
        ledger.list(subscription, after = first.ref, limit = 1, tenantId = "tenant").assert().containsExactly(second)
        ledger.count(subscription, 10).assert().isEqualTo(2)
        ledger.count(subscription, 1).assert().isEqualTo(1)
    }

    @Test
    fun `a subscription whose entries park nothing is still one that holds entries`(): Unit = runBlocking {
        ledger.parkedSubscriptions(listOf(subscription)).assert().isEmpty()
        listOf(marker(), waiting()).forEach { remains ->
            ledger.replace(null, remains).assert().isTrue()
            ledger.parkedSubscriptions(listOf(subscription)).assert().containsExactly(subscription)
            ledger.count(subscription, 1).assert().isZero()
            ledger.replace(remains, null).assert().isTrue()
        }
        ledger.parkedSubscriptions(listOf(subscription)).assert().isEmpty()
    }

    @Test
    fun `every scan finds what was skipped, and what is awaited once its time is over`(): Unit = runBlocking {
        val parked = entry(ref = ref("b"))
        val skipped = marker(ref("c"))
        val both = waiting(ref("a"), until = EXPIRES + 1).copyWith(skipped = RANGE)
        val awaiting = waiting(ref("d"))
        val elsewhere = marker(ref("e")).copyWith(partition = 1)
        listOf(parked, skipped, both, awaiting, elsewhere).forEach { ledger.replace(null, it).assert().isTrue() }

        due(Long.MIN_VALUE).assert().containsExactly(parked, skipped)
        due(EXPIRES - 1).assert().containsExactly(parked, skipped)
        due(EXPIRES).assert().containsExactly(parked, skipped, awaiting)
        due(EXPIRES + 1).assert().containsExactly(parked, skipped, awaiting, both)
        due(ParkedAggregate.NEVER).assert().containsExactly(parked, skipped, awaiting, both)

        // Pages go on over them as over any other.
        due(EXPIRES, after = DueCursor.of(parked), limit = 1).assert().containsExactly(skipped)
        due(EXPIRES, after = DueCursor.of(skipped), limit = 1).assert().containsExactly(awaiting)
        due(EXPIRES, after = DueCursor.of(awaiting)).assert().isEmpty()
    }

    @Test
    fun `a skip leaves a marker that the aggregate's next failure carries on`(): Unit = runBlocking {
        val first = entry()
        entries.park(first)
        entries.request(first.token, LedgerRequest.SKIP)
        val skipped = entries.skipTo(first.token) { RANGE }.afterOrNull!!
        skipped.assert().isEqualTo(first.copyWith(parked = false, skipped = RANGE, revision = 2))
        row().assert().isEqualTo(skipped)
        entries.skipTo(first.token) { RANGE }.assert().isEqualTo(Parking.Absent)
        entries.resolve(first.token).assert().isEqualTo(Parking.Absent)

        // The failure says when it came after the parking that ended, whatever its node's clock said.
        val next = entry(fromVersion = 12)
        entries.park(next).changed.assert().isTrue()
        val taken = next.copyWith(failedAt = FAILED_AT + 1, skipped = RANGE, revision = 3)
        ledger.parked(subscription, ref).assert().isEqualTo(taken)

        // The range below a parking skipped again joins the new one; in another partition it counts for nothing.
        val further = entries.skipTo(next.token) { SkippedRange.of(12, 90) }.afterOrNull!!
        further.skipped.assert().isEqualTo(SkippedRange.of(RANGE.from, 90))
        entries.park(entry(fromVersion = 20, partition = 1)).afterOrNull!!.skipped.assert().isNull()
        row()!!.partition.assert().isEqualTo(1)
    }

    @Test
    fun `how far a parking holds back is what a skip discards, and ends with the parking`(): Unit = runBlocking {
        entries.park(entry())
        ledger.hold(subscription, ref, through = 12L).assert().isTrue()
        // An earlier failure in the same partition takes the parking's place, and holds back what it did.
        val earlier = entry(fromVersion = 1)
        entries.park(earlier).afterOrNull!!.heldThrough.assert().isEqualTo(12L)
        ledger.parked(subscription, ref)!!.heldThrough.assert().isEqualTo(12L)

        val skipped = entries.skipTo(earlier.token) { read ->
            SkippedRange.of(1, checkNotNull(read.heldThrough))
        }.afterOrNull!!
        skipped.skipped.assert().isEqualTo(SkippedRange.of(1, 12))
        skipped.heldThrough.assert().isNull()
        row().assert().isEqualTo(skipped)

        entries.park(entry(fromVersion = 13)).afterOrNull!!.heldThrough.assert().isNull()
        row()!!.heldThrough.assert().isNull()
    }

    @Test
    fun `what was skipped is kept for its time, though the receipt awaited beside it came`(): Unit =
        runBlocking {
            val parked = entry()
            entries.park(parked)
            entries.awaitCommands(parked.token, 2, 1, true, setOf("c-1")).changed.assert().isTrue()
            // What another execution awaits is kept with it.
            val both = entries.skipTo(parked.token, expiresAt = EXPIRES) { RANGE }.afterOrNull!!
            both.awaited.assert().isEqualTo(AwaitedReceipts.of(2, 1, true, setOf("c-1"), skippedVersions = setOf(3)))
            val skipped = entries.settleCommand(subscription, ref, "c-1").afterOrNull!!
            // Which version was skipped is kept as long as the range is.
            val left = AwaitedReceipts.of(2, 1, true, emptySet(), skippedVersions = setOf(3))
            skipped.assert().isEqualTo(both.copyWith(awaited = left, revision = 3))
            row().assert().isEqualTo(skipped)

            due(EXPIRES - 1).assert().isEmpty()
            due(EXPIRES).assert().containsExactly(skipped)
            entries.collect(skipped.tokenAsRead).removedOrNull.assert().isEqualTo(skipped)
            row().assert().isNull()
        }

    @Test
    fun `a retry hands over what it awaits, and the last receipt takes the entry off`(): Unit = runBlocking {
        val parked = entry()
        entries.park(parked)
        entries.awaitCommands(parked.token, 3, 2, true, setOf("c-1")).changed.assert().isTrue()
        val awaiting = entries.awaitCommands(parked.token, 3, 2, true, setOf("c-2")).afterOrNull!!
        awaiting.awaited.assert().isEqualTo(PENDING)
        ledger.parked(subscription, ref).assert().isEqualTo(awaiting)

        ledger.hold(subscription, ref, through = 9L).assert().isTrue()
        entries.handOver(awaiting.tokenAsRead, EXPIRES).changed.assert().isFalse()
        val handedOver = entries.handOver(parked.token, EXPIRES).afterOrNull!!
        handedOver.assert().isEqualTo(awaiting.copyWith(parked = false, nextAttemptAt = EXPIRES, revision = 4))
        row().assert().isEqualTo(handedOver)

        entries.settleCommand(subscription, ref, "c-0").assert().isEqualTo(Parking.Refused(handedOver))
        entries.settleCommand(subscription, ref, "c-1").afterOrNull!!.awaited!!.commands.assert()
            .containsExactly("c-2")
        entries.settleCommand(subscription, ref, "c-2").removedOrNull.assert().isNotNull()
        row().assert().isNull()

        // A retry that awaits nothing takes the entry off itself.
        entries.park(parked)
        entries.handOver(parked.token, EXPIRES).removedOrNull.assert().isEqualTo(parked)
        row().assert().isNull()
    }

    @Test
    fun `what remains is taken off one by one, or at once, only as it was read`(): Unit = runBlocking {
        val both = waiting().copyWith(skipped = RANGE)
        ledger.replace(null, both).assert().isTrue()
        entries.collect(both.token.atRevision(1)).assert().isEqualTo(Parking.Refused(both))
        val unawaited = entries.clearAwaited(both.tokenAsRead).afterOrNull!!
        unawaited.assert().isEqualTo(both.copyWith(awaited = null, nextAttemptAt = null, revision = 1))
        due(FAILED_AT).assert().containsExactly(unawaited)
        entries.clearSkipped(unawaited.tokenAsRead).removedOrNull.assert().isEqualTo(unawaited)
        row().assert().isNull()

        ledger.replace(null, both).assert().isTrue()
        entries.collect(both.tokenAsRead).removedOrNull.assert().isEqualTo(both)
        row().assert().isNull()

        val parked = entry().copyWith(skipped = RANGE)
        ledger.replace(null, parked).assert().isTrue()
        entries.collect(parked.tokenAsRead).assert().isEqualTo(Parking.Refused(parked))
        entries.clearSkipped(parked.tokenAsRead).changed.assert().isTrue()
        ledger.parked(subscription, ref).assert().isEqualTo(parked.copyWith(skipped = null, revision = 1))
    }

    @Test
    fun `a rejection goes on with the retries its execution spent, and its copy changes nothing`(): Unit =
        runBlocking {
            ledger.replace(null, waiting().copyWith(skipped = RANGE)).assert().isTrue()
            val rejection = entry(failedAt = FAILED_AT + 5, reason = "rejected")
            val receipt = ReceiptMark.of(2, 10, INCARNATION)
            val parked = entries.takeOverRejection(rejection, receipt).afterOrNull!!
            parked.assert().isEqualTo(
                rejection.copyWith(
                    retries = PENDING.retries,
                    lastRetryAt = FAILED_AT + 5,
                    skipped = RANGE,
                    awaited = PENDING.copyWith(commands = emptySet(), receipt = receipt),
                    revision = 1,
                ),
            )
            ledger.parked(subscription, ref).assert().isEqualTo(parked)
            entries.takeOverRejection(entry(), receipt).assert().isEqualTo(Parking.Refused(parked))
            entries.takeOverRejection(entry(), ReceiptMark.of(2, 11, INCARNATION)).changed.assert().isTrue()
            row()!!.parkingId.assert().isNotEqualTo(rejection.parkingId)
        }

    @Test
    fun `a rejection of a version skipped changes nothing, and that of one handled between two skips parks`(): Unit =
        runBlocking {
            val first = entry(fromVersion = 1)
            entries.park(first)
            entries.skipTo(first.token, expiresAt = EXPIRES) { SkippedRange.of(1, 4) }.changed.assert().isTrue()
            val second = entry(fromVersion = 3)
            entries.park(second)
            val skipped = entries.skipTo(second.token, expiresAt = EXPIRES) { SkippedRange.of(3, 9) }.afterOrNull!!
            skipped.skipped.assert().isEqualTo(SkippedRange.of(1, 9))
            row()!!.awaited!!.skippedVersions.assert().isEqualTo(setOf(1, 3))

            listOf(1, 3).forEachIndexed { index, version ->
                entries.takeOverRejection(entry(fromVersion = version), ReceiptMark.of(2, index.toLong(), INCARNATION))
                    .assert().isEqualTo(Parking.Refused(skipped))
            }
            val parked = entries.takeOverRejection(entry(fromVersion = 2), ReceiptMark.of(2, 10, INCARNATION))
                .afterOrNull!!
            ledger.parked(subscription, ref).assert().isEqualTo(parked)
            parked.fromVersion.assert().isEqualTo(2)
            parked.skipped.assert().isEqualTo(SkippedRange.of(1, 9))
            parked.awaited!!.skippedVersions.assert().isEqualTo(setOf(1, 3))
        }

    @Test
    fun `a hold and a skip of one parking never both succeed`(): Unit = runBlocking {
        repeat(RACES) {
            val parked = entry()
            entries.park(parked)
            val (skipped, held) = coroutineScope {
                val skip = async(Dispatchers.Default) { entries.skipTo(parked.tokenAsRead) { RANGE }.changed }
                val hold = async(Dispatchers.Default) { ledger.hold(subscription, ref, through = 9L) }
                skip.await() to hold.await()
            }
            skipped.assert().isNotEqualTo(held)
            val left = row()!!
            left.parked.assert().isEqualTo(held)
            left.revision.assert().isEqualTo(1L)
            ledger.replace(left, null).assert().isTrue()
        }
    }

    @Test
    fun `a rejection that races the end of its retry parks with the retries spent, whichever comes first`(): Unit =
        runBlocking {
            repeat(RACES) { race ->
                val parked = entry().copyWith(retries = PENDING.retries, awaited = PENDING)
                ledger.replace(null, parked).assert().isTrue()
                val rejection = entry(failedAt = FAILED_AT + 5, reason = "rejected")
                coroutineScope {
                    listOf(
                        async(Dispatchers.Default) { entries.handOver(parked.token, EXPIRES) },
                        async(Dispatchers.Default) {
                            entries.takeOverRejection(rejection, ReceiptMark.of(0, race.toLong()))
                        },
                    ).awaitAll()
                }
                val standing = checkNotNull(ledger.parked(subscription, ref))
                standing.parkingId.assert().isEqualTo(rejection.parkingId)
                standing.retries.assert().isEqualTo(PENDING.retries)
                ledger.replace(standing, null).assert().isTrue()
            }
        }

    @Test
    fun `receipts that come at once each take their own command off`(): Unit = runBlocking {
        val commands = (1..RACES).mapTo(LinkedHashSet()) { "c-$it" }
        val waiting = waiting().copyWith(awaited = PENDING.copyWith(commands = commands))
        ledger.replace(null, waiting).assert().isTrue()
        val settled = coroutineScope {
            commands.map { command ->
                async(Dispatchers.Default) { entries.settleCommand(subscription, ref, command) }
            }.awaitAll()
        }
        settled.forEach { it.changed.assert().isTrue() }
        settled.count { it.removedOrNull != null }.assert().isEqualTo(1)
        row().assert().isNull()
    }

    private companion object {
        const val CONTEXT = "ledger-remains"
        const val INCARNATION = "5b6f1e0c-7a2e-4c1a-9d8e-2f4b6c8a0e1d"
        const val FAILED_AT = 1_700_000_000_000L
        const val EXPIRES = FAILED_AT + 120_000L
        const val RACES = 12
        val RANGE = SkippedRange.of(3, 9)
        val PENDING = AwaitedReceipts.of(3, 2, true, setOf("c-1", "c-2"))
    }
}
