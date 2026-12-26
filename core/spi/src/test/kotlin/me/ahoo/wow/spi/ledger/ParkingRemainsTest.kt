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

package me.ahoo.wow.spi.ledger

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/**
 * What an entry keeps besides its parking, or once it ended: the values [SkippedRange], [ReceiptMark] and
 * [AwaitedReceipts], and the pure transitions over them, a rejected command's apart ([RejectedAtTest]).
 */
class ParkingRemainsTest {
    private val pending = AwaitedReceipts.of(3, 2, true, setOf("c-1"))
    private val mark = ReceiptMark.of(4, 41)
    private val answered = AwaitedReceipts.of(3, 2, true, emptySet(), mark)
    private val range = SkippedRange.of(3, 9)

    private fun entry(fromVersion: Int = 3, parkingId: String = "park-1", failedAt: Long = 100) = ParkedAggregate.of(
        subscription = SubscriptionId("shop", "OrderSaga.onPlaced"),
        ref = AggregateType("shop", "order").ref("tenant", "o-1"),
        partition = 0,
        fromVersion = fromVersion,
        reason = "fail-$fromVersion",
        failedAt = failedAt,
        parkingId = parkingId,
    )

    private fun marker(skipped: SkippedRange = range) =
        entry().copyWith(parked = false, skipped = skipped, revision = 4)

    private fun waiting(awaited: AwaitedReceipts = pending) =
        entry().copyWith(parked = false, awaited = awaited, nextAttemptAt = 900, revision = 4)

    @Test
    fun `what was skipped, a receipt's mark and what is awaited are values`() {
        valueSemantics(range, SkippedRange(3, 9), SkippedRange.of(3, 10))
        valueSemantics(mark, ReceiptMark(4, 41, null), ReceiptMark.of(4, 41, "topic-1"))
        valueSemantics(pending, AwaitedReceipts(3, 2, true, setOf("c-1")), answered)
        pending.copyWith(commands = emptySet(), receipt = mark).assert().isEqualTo(answered)
        valueSemantics(
            AwaitedReceipts.of(1, 0, false, emptySet(), skippedVersions = setOf(1, 3)),
            AwaitedReceipts(1, 0, false, emptySet(), null, setOf(3, 1)),
            AwaitedReceipts.of(1, 0, false, emptySet(), skippedVersions = setOf(1)),
            sameText = false,
        )
        pending.skippedVersions.assert().isEmpty()
    }

    @Test
    fun `they refuse what no entry can hold`() {
        assertThrownBy<IllegalArgumentException> { SkippedRange.of(-1, 0) }
        assertThrownBy<IllegalArgumentException> { SkippedRange.of(0, -1) }
        assertThrownBy<IllegalArgumentException> { ReceiptMark.of(-1, 0) }
        assertThrownBy<IllegalArgumentException> { ReceiptMark.of(0, -1) }
        assertThrownBy<IllegalArgumentException> { ReceiptMark.of(0, 0, " ") }
        assertThrownBy<IllegalArgumentException> { AwaitedReceipts.of(0, 0, true, setOf("c-1")) }
        assertThrownBy<IllegalArgumentException> { AwaitedReceipts.of(1, -1, true, setOf("c-1")) }
        assertThrownBy<IllegalArgumentException> { AwaitedReceipts.of(1, 0, true, setOf(" ")) }
        assertThrownBy<IllegalArgumentException> { AwaitedReceipts.of(1, 0, true, emptySet()) }
        assertThrownBy<IllegalArgumentException> { AwaitedReceipts.of(1, 0, true, setOf("c-1"), mark, setOf(1, 0)) }
    }

    @Test
    fun `a range covers its aggregate's entries from its ordinal on, up to its sequence`() {
        val skipped = SkippedRange.of(from = 5, through = 40)
        skipped.covers(ordinal = 5, sequence = 10).assert().isTrue()
        skipped.covers(ordinal = 9, sequence = 40).assert().isTrue()
        skipped.covers(ordinal = 4, sequence = 10).assert().isFalse()
        skipped.covers(ordinal = 9, sequence = 41).assert().isFalse()
        // A topic that starts late in an aggregate's life: its version 500 is the partition's first entry.
        SkippedRange.of(from = 500, through = 1).covers(ordinal = 500, sequence = 1).assert().isTrue()
    }

    @Test
    fun `two ranges join into the one that holds both`() {
        SkippedRange.of(5, 40).mergedWith(SkippedRange.of(3, 20)).assert().isEqualTo(SkippedRange.of(3, 40))
        SkippedRange.of(3, 20).mergedWith(SkippedRange.of(5, 40)).assert().isEqualTo(SkippedRange.of(3, 40))
        range.mergedWith(null).assert().isEqualTo(range)
    }

    @Test
    fun `a receipt at the mark or before it is a copy, and one of another partition or incarnation never is`() {
        val last = ReceiptMark.of(4, 41, "topic-1")
        last.covers(last).assert().isTrue()
        last.covers(ReceiptMark.of(4, 40, "topic-1")).assert().isTrue()
        last.covers(ReceiptMark.of(4, 42, "topic-1")).assert().isFalse()
        last.covers(ReceiptMark.of(5, 40, "topic-1")).assert().isFalse()
        last.covers(ReceiptMark.of(4, 40, "topic-2")).assert().isFalse()
        last.covers(ReceiptMark.of(4, 40)).assert().isFalse()
        mark.covers(ReceiptMark.of(4, 41)).assert().isTrue()
    }

    @Test
    fun `an entry parks its aggregate by default, and one that does not keeps something`() {
        entry().parked.assert().isTrue()
        entry().skipped.assert().isNull()
        entry().awaited.assert().isNull()
        entry().toString().assert().doesNotContain(", parked=", ", skipped=", ", awaited=", ", heldThrough=")
        assertThrownBy<IllegalArgumentException> { entry().copyWith(parked = false) }

        val both = marker().copyWith(awaited = pending, nextAttemptAt = 900)
        both.toString().assert().contains(", parked=false, skipped=$range, awaited=$pending)")
        (both == both.copyWith()).assert().isTrue()
        (both == both.copyWith(parked = true)).assert().isFalse()
        (both == both.copyWith(skipped = null)).assert().isFalse()
        (both == both.copyWith(awaited = null)).assert().isFalse()
    }

    @Test
    fun `only a parking says how far it holds back, by a sequence`() {
        val held = entry().copyWith(heldThrough = 12L)
        held.toString().assert().contains(", heldThrough=12)")
        (held == held.copyWith()).assert().isTrue()
        (held == held.copyWith(heldThrough = 13L)).assert().isFalse()
        assertThrownBy<IllegalArgumentException> { entry().copyWith(heldThrough = -1L) }
        assertThrownBy<IllegalArgumentException> { marker().copyWith(heldThrough = 12L) }
    }

    @Test
    fun `how far entries are held back goes with a parking of the same place, and with no other`() {
        val held = entry(fromVersion = 8).copyWith(heldThrough = 12L)
        val earlier = entry(parkingId = "park-2")
        held.placedAs(earlier).heldThrough.assert().isEqualTo(12L)
        held.placedAs(earlier.copyWith(heldThrough = 9L)).heldThrough.assert().isEqualTo(12L)
        held.placedAs(earlier.copyWith(heldThrough = 15L)).heldThrough.assert().isEqualTo(15L)
        listOf(earlier.copyWith(partition = 1), earlier.copyWith(fromIncarnation = "topic-2")).forEach { elsewhere ->
            held.placedAs(elsewhere).heldThrough.assert().isNull()
            held.adoptedWith(elsewhere)!!.heldThrough.assert().isNull()
            entry(fromVersion = 1).adoptedWith(elsewhere.copyWith(heldThrough = 9L)).assert().isNull()
        }
        held.adoptedWith(earlier.copyWith(heldThrough = 15L))!!.heldThrough.assert().isEqualTo(15L)
        entry(fromVersion = 1).adoptedWith(held).assert()
            .isEqualTo(entry(fromVersion = 1).copyWith(heldThrough = 12L, revision = 1))
        held.adoptedWith(held.copyWith(heldThrough = 9L)).assert().isNull()

        held.skippedTo(range).heldThrough.assert().isNull()
        held.copyWith(awaited = pending).handedOver(expiresAt = 900)!!.heldThrough.assert().isNull()
        marker().takenOverWith(earlier).heldThrough.assert().isNull()
    }

    @Test
    fun `a skip ends the parking and joins what was skipped before`() {
        val held = entry().copyWith(
            retries = 2,
            lastRetryAt = 150,
            request = LedgerRequest.SKIP,
            nextAttemptAt = 500,
            revision = 4,
            skipped = range,
            awaited = pending,
        )
        held.skippedTo(SkippedRange.of(7, 30)).assert().isEqualTo(
            held.copyWith(
                parked = false,
                skipped = SkippedRange.of(3, 30),
                awaited = null,
                request = null,
                nextAttemptAt = null,
                revision = 5,
            ),
        )
        entry().copyWith(unknownRequest = "later").skippedTo(range).unknownRequest.assert().isNull()
    }

    @Test
    fun `a skip takes off what was set for the retries of its parking alone`() {
        val held = entry().copyWith(
            retrySpec = ParkedRetrySpec.of(maxRetries = 5),
            recoverable = Recoverable.UNRECOVERABLE,
        )
        // An earlier execution, parked in its place by a rejection, is retried by its own.
        held.skippedTo(range).assert().isEqualTo(marker().copyWith(revision = 1))
        entry().copyWith(unknownRecoverable = "later").skippedTo(range).unknownRecoverable.assert().isNull()
    }

    @Test
    fun `a skip keeps the last receipt answered, and what another execution awaits while one may still come`() {
        fun skipped(awaited: AwaitedReceipts?) = entry().copyWith(awaited = awaited).skippedTo(range, expiresAt = 900)
        fun left(awaited: AwaitedReceipts) =
            marker().copyWith(awaited = awaited, nextAttemptAt = 900, revision = 1)
        val versions = setOf(3)

        // Its own commands are awaited no more: it is not retried. One may still be rejected.
        skipped(null).assert()
            .isEqualTo(left(AwaitedReceipts.of(3, 0, false, emptySet(), skippedVersions = versions)))
        skipped(pending).assert()
            .isEqualTo(left(pending.copyWith(commands = emptySet(), skippedVersions = versions)))
        skipped(pending.copyWith(receipt = mark)).assert()
            .isEqualTo(left(answered.copyWith(skippedVersions = versions)))

        val earlier = AwaitedReceipts.of(1, 2, true, setOf("a-1"), mark)
        val later = AwaitedReceipts.of(8, 1, true, setOf("h-1"))
        listOf(earlier, later).forEach { other ->
            skipped(other).assert().isEqualTo(left(other.copyWith(skippedVersions = versions)))
        }
        // With no time to wait until, nothing is awaited: the entry goes with what was skipped.
        listOf(null, earlier, later).forEach { other ->
            entry().copyWith(awaited = other).skippedTo(range).awaited.assert().isNull()
        }
    }

    @Test
    fun `a version skipped stays so while the entry changes, and goes with the range skipped`() {
        val first = entry(fromVersion = 1).skippedTo(SkippedRange.of(1, 4), expiresAt = 900)
        val versions = setOf(1, 3)
        val second = first.takenOverWith(entry(parkingId = "park-2")).skippedTo(range, expiresAt = 1_000)
        second.awaited.assert().isEqualTo(AwaitedReceipts.of(1, 0, false, emptySet(), skippedVersions = versions))
        second.skipped.assert().isEqualTo(SkippedRange.of(1, 9))

        val parked = second.takenOverWith(entry(fromVersion = 10, parkingId = "park-3"))
        val awaiting = parked.awaiting(10, 1, true, setOf("c-1", "c-2"))!!
        val awaited = AwaitedReceipts.of(10, 1, true, setOf("c-1", "c-2"), skippedVersions = versions)
        awaiting.awaited.assert().isEqualTo(awaited)
        val settledAll = awaited.copyWith(commands = emptySet())
        // Whichever of the receipts and the hand-over comes first.
        awaiting.settled("c-1")!!.settled("c-2")!!.let {
            it.awaited.assert().isEqualTo(settledAll)
            it.handedOver(expiresAt = 1_100, skippedUntil = 1_050)!!.let { left ->
                left.awaited.assert().isEqualTo(settledAll)
                left.nextAttemptAt.assert().isEqualTo(1_050L)
            }
        }
        awaiting.handedOver(expiresAt = 1_100, skippedUntil = 1_050)!!.let {
            it.awaited.assert().isEqualTo(awaited)
            it.nextAttemptAt.assert().isEqualTo(1_100L)
            it.settled("c-1")!!.settled("c-2")!!.let { left ->
                left.awaited.assert().isEqualTo(settledAll)
                left.nextAttemptAt.assert().isEqualTo(1_100L)
                left.withoutSkipped().assert().isNull()
                left.withoutAwaited()!!.awaited.assert().isNull()
            }
            it.withoutSkipped()!!.awaited.assert().isEqualTo(awaited.copyWith(skippedVersions = emptySet()))
        }
        parked.withoutSkipped()!!.awaited.assert().isNull()
        parked.copyWith(awaited = settledAll.copyWith(receipt = mark)).withoutSkipped()!!.awaited.assert()
            .isEqualTo(AwaitedReceipts.of(10, 1, true, emptySet(), mark))
        second.withoutSkipped().assert().isNull()
    }

    @Test
    fun `commands of one execution are awaited together, and those of another in their place`() {
        val first = entry().awaiting(3, 1, true, setOf("c-1"))!!
        first.assert().isEqualTo(
            entry().copyWith(awaited = AwaitedReceipts.of(3, 1, true, setOf("c-1")), revision = 1),
        )
        first.awaiting(3, 1, true, setOf("c-1")).assert().isNull()
        first.awaiting(3, 2, true, setOf("c-2"))!!.awaited.assert()
            .isEqualTo(AwaitedReceipts.of(3, 2, true, setOf("c-1", "c-2")))
        first.awaiting(3, 1, false, setOf("c-1"))!!.awaited.assert()
            .isEqualTo(AwaitedReceipts.of(3, 1, false, setOf("c-1")))
        // The last receipt answered is still told from its copies.
        entry().copyWith(awaited = pending.copyWith(receipt = mark)).awaiting(4, 0, false, setOf("d-1"))!!
            .awaited.assert().isEqualTo(AwaitedReceipts.of(4, 0, false, setOf("d-1"), mark))
        assertThrownBy<IllegalArgumentException> { entry().awaiting(3, 1, true, emptySet()) }
    }

    @Test
    fun `a retry that handled all leaves what was skipped and what it still awaits, or nothing`() {
        entry().handedOver(expiresAt = 900).assert().isNull()
        entry().copyWith(awaited = answered).handedOver(expiresAt = 900).assert().isNull()

        val requested = entry().copyWith(request = LedgerRequest.RETRY, nextAttemptAt = 500, revision = 3)
        requested.copyWith(awaited = pending).handedOver(expiresAt = 900).assert()
            .isEqualTo(waiting().copyWith(revision = 4))
        requested.copyWith(skipped = range).handedOver(expiresAt = 900).assert().isEqualTo(marker())
        // A mark alone is not awaited: the entry keeps it beside what was skipped, with no time to wait until.
        requested.copyWith(skipped = range, awaited = answered).handedOver(expiresAt = 900).assert()
            .isEqualTo(marker().copyWith(awaited = answered))
        requested.copyWith(skipped = range, awaited = pending).handedOver(expiresAt = 900).assert()
            .isEqualTo(marker().copyWith(awaited = pending, nextAttemptAt = 900))

        // Where a receipt may park the aggregate again, what was skipped is kept for its own time.
        requested.copyWith(skipped = range).handedOver(expiresAt = 900, skippedUntil = 800).assert()
            .isEqualTo(marker().copyWith(nextAttemptAt = 800))
        entry().handedOver(expiresAt = 900, skippedUntil = 800).assert().isNull()
    }

    @Test
    fun `a receipt that asks nothing takes its command off, and the entry once nothing remains`() {
        val two = pending.copyWith(commands = setOf("c-1", "c-2"))
        waiting(two).settled("c-2").assert().isEqualTo(waiting().copyWith(revision = 5))
        waiting().settled("c-1").assert().isNull()
        waiting(pending.copyWith(receipt = mark)).settled("c-1").assert().isNull()
        // What was skipped stays as long as before, and so does the last receipt answered.
        waiting().copyWith(skipped = range).settled("c-1").assert()
            .isEqualTo(marker().copyWith(nextAttemptAt = 900, revision = 5))
        waiting(pending.copyWith(receipt = mark)).copyWith(skipped = range).settled("c-1").assert()
            .isEqualTo(marker().copyWith(awaited = answered, nextAttemptAt = 900, revision = 5))

        val parked = entry().copyWith(nextAttemptAt = 500)
        parked.copyWith(awaited = pending).settled("c-1").assert().isEqualTo(parked.copyWith(revision = 1))
        parked.copyWith(awaited = pending.copyWith(receipt = mark)).settled("c-1").assert()
            .isEqualTo(parked.copyWith(awaited = answered, revision = 1))
    }

    @Test
    fun `what was skipped and what is awaited are taken off apart, and the entry with the last of them`() {
        marker().withoutSkipped().assert().isNull()
        waiting().withoutAwaited().assert().isNull()

        val both = waiting().copyWith(skipped = range)
        both.withoutSkipped().assert().isEqualTo(waiting().copyWith(revision = 5))
        both.withoutAwaited().assert().isEqualTo(marker().copyWith(revision = 5))
        // A receipt answered is kept beside something, not for its own sake.
        both.copyWith(awaited = answered).withoutSkipped().assert().isNull()

        val parked = entry().copyWith(skipped = range, awaited = pending, nextAttemptAt = 500)
        parked.withoutSkipped().assert().isEqualTo(parked.copyWith(skipped = null, revision = 1))
        parked.withoutAwaited().assert().isEqualTo(parked.copyWith(awaited = null, revision = 1))
    }

    @Test
    fun `a new parking takes the place of an entry that parks nothing, passing over what was skipped`() {
        val remains = waiting().copyWith(skipped = range, retries = 2, lastRetryAt = 150)
        val failed = entry(fromVersion = 8, parkingId = "park-2")
        // Its own retry state, a failure later than the parking that ended, and the next revision.
        remains.takenOverWith(failed).assert()
            .isEqualTo(failed.copyWith(failedAt = 101, skipped = range, awaited = pending, revision = 5))
        remains.takenOverWith(failed.copyWith(skipped = SkippedRange.of(1, 2))).skipped.assert()
            .isEqualTo(SkippedRange.of(1, 9))
        assertThrownBy<IllegalArgumentException> { entry().takenOverWith(failed) }
    }

    @Test
    fun `what was skipped counts for its partition and its topic's incarnation alone`() {
        val failed = entry(fromVersion = 8, parkingId = "park-2")
        listOf(failed.copyWith(partition = 1), failed.copyWith(fromIncarnation = "topic-2")).forEach { elsewhere ->
            marker().takenOverWith(elsewhere).skipped.assert().isNull()
            entry().copyWith(skipped = range).placedAs(elsewhere).skipped.assert().isNull()
            entry().withRemainsOf(elsewhere.copyWith(skipped = range)).assert().isNull()
        }
        val reparked = entry().copyWith(skipped = range, awaited = pending).placedAs(failed)
        reparked.skipped.assert().isEqualTo(range)
        reparked.awaited.assert().isEqualTo(pending)
    }

    @Test
    fun `an entry adopted brings what it skipped and awaits`() {
        // How long an entry awaits its receipts is no schedule of the subscription it is adopted from.
        waiting().asAdopted().assert().isEqualTo(waiting().copyWith(revision = 0))
        marker().asAdopted().assert().isEqualTo(marker().copyWith(revision = 0))

        val both = waiting().copyWith(skipped = range)
        val standing = entry(fromVersion = 1, parkingId = "standing").copyWith(nextAttemptAt = 500, revision = 7)
        standing.adoptedWith(both).assert()
            .isEqualTo(standing.copyWith(skipped = range, awaited = pending, revision = 8))
        marker(SkippedRange.of(8, 20)).adoptedWith(both).assert().isEqualTo(
            marker(SkippedRange.of(3, 20)).copyWith(awaited = pending, nextAttemptAt = 900, revision = 5),
        )
        // What is awaited here comes first, and what adds nothing writes nothing.
        val other = AwaitedReceipts.of(5, 0, false, setOf("d-1"))
        waiting(other).adoptedWith(waiting()).assert().isNull()
        both.adoptedWith(marker()).assert().isNull()
    }

    @Test
    fun `a parking adopted keeps what either skipped and awaits`() {
        val later = entry(fromVersion = 5, parkingId = "standing").copyWith(awaited = pending, revision = 7)
        val earlier = entry().copyWith(skipped = range)
        later.adoptedWith(earlier).assert()
            .isEqualTo(earlier.copyWith(failedAt = 101, awaited = pending, revision = 8))
        waiting().adoptedWith(earlier.copyWith(parkingId = "park-2")).assert().isEqualTo(
            earlier.copyWith(parkingId = "park-2", failedAt = 101, awaited = pending, revision = 5),
        )

        val standing = entry(fromVersion = 1, parkingId = "standing").copyWith(revision = 7)
        standing.adoptedWith(earlier).assert().isEqualTo(standing.copyWith(skipped = range, revision = 8))
        // An operator's mark and what was skipped are one change.
        standing.adoptedWith(earlier.copyWith(recoverable = Recoverable.RECOVERABLE)).assert().isEqualTo(
            standing.copyWith(skipped = range, recoverable = Recoverable.RECOVERABLE, revision = 8),
        )
    }

    @Test
    fun `an entry adopted brings the versions it skipped with their range, and hides no command awaited`() {
        fun skipping(version: Int) =
            AwaitedReceipts.of(version, 0, false, emptySet(), skippedVersions = setOf(version))
        val here = marker(SkippedRange.of(1, 2)).copyWith(awaited = skipping(1), nextAttemptAt = 800)
        val there = marker(SkippedRange.of(5, 9)).copyWith(awaited = skipping(5), nextAttemptAt = 900)
        here.adoptedWith(there).assert().isEqualTo(
            here.copyWith(
                skipped = SkippedRange.of(1, 9),
                awaited = skipping(1).copyWith(skippedVersions = setOf(1, 5)),
                nextAttemptAt = 900,
                revision = 5,
            ),
        )
        here.adoptedWith(here.copyWith(revision = 0)).assert().isNull()

        // What one skipped does not stand in the way of what the other awaits, whichever is adopted.
        val awaiting = pending.copyWith(receipt = mark)
        val both = awaiting.copyWith(skippedVersions = setOf(1))
        here.adoptedWith(waiting(awaiting)).assert()
            .isEqualTo(here.copyWith(awaited = both, nextAttemptAt = 900, revision = 5))
        waiting(awaiting).adoptedWith(here)!!.awaited.assert().isEqualTo(both)
        here.adoptedWith(entry().copyWith(awaited = awaiting))!!.awaited.assert().isEqualTo(both)
        entry(fromVersion = 8).copyWith(awaited = skipping(1), skipped = SkippedRange.of(1, 2))
            .adoptedWith(entry(parkingId = "park-2").copyWith(awaited = awaiting))!!.awaited.assert().isEqualTo(both)

        // Of another partition or incarnation, neither the range nor a version counts.
        listOf(there.copyWith(partition = 1), there.copyWith(fromIncarnation = "topic-2")).forEach { elsewhere ->
            entry().withRemainsOf(elsewhere).assert().isNull()
            here.withRemainsOf(elsewhere).assert().isNull()
        }
    }

    /** [sameText] is false for a set in another order: equal, though it reads otherwise. */
    private fun valueSemantics(value: Any, same: Any, other: Any, sameText: Boolean = true) {
        (value == same).assert().isTrue()
        value.hashCode().assert().isEqualTo(same.hashCode())
        (value == other).assert().isFalse()
        value.toString().assert().startsWith("${value.javaClass.simpleName}(")
        if (sameText) value.toString().assert().isEqualTo(same.toString())
    }
}
