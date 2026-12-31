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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/** What a rejected command makes of whichever entry its source aggregate has ([rejectedAt], #10763). */
class RejectedAtTest {
    private val receipt = ReceiptMark.of(2, 10, "topic-1")
    private val spec = ParkedRetrySpec.of(maxRetries = 5)

    private fun entry(fromVersion: Int = 3, parkingId: String = "park-1", failedAt: Long = 100) = ParkedAggregate.of(
        subscription = SubscriptionId("shop", "OrderSaga.onPlaced"),
        ref = AggregateType("shop", "order").ref("tenant", "o-1"),
        partition = 0,
        fromVersion = fromVersion,
        reason = "fail-$parkingId",
        failedAt = failedAt,
        parkingId = parkingId,
    )

    /** The parking a rejection of version 3's command makes. */
    private val rejection = entry(parkingId = "rejected", failedAt = 200)

    /** What a retry of [version], its second automatic one, left as it handled everything. */
    private fun handedOver(version: Int = 3) = entry().copyWith(
        parked = false,
        retrySpec = spec,
        recoverable = Recoverable.RECOVERABLE,
        nextAttemptAt = 900,
        revision = 4,
        skipped = SkippedRange.of(7, 30),
        awaited = AwaitedReceipts.of(version, 2, true, setOf("c-1", "c-2")),
    )

    @Test
    fun `the rejection of a retried execution goes on with its retries and an operator's settings`() {
        handedOver().rejectedAt(rejection, receipt).assert().isEqualTo(
            rejection.copyWith(
                retries = 2,
                lastRetryAt = 200,
                retrySpec = spec,
                recoverable = Recoverable.RECOVERABLE,
                revision = 5,
                skipped = SkippedRange.of(7, 30),
                // Its other command is sent again by the next retry: only the receipt answered is remembered.
                awaited = AwaitedReceipts.of(3, 2, true, emptySet(), receipt),
            ),
        )
    }

    @Test
    fun `a copy of a receipt answered changes nothing, and neither does the entry's own parking`() {
        val parked = handedOver().rejectedAt(rejection, receipt)!!
        val again = entry(parkingId = "again", failedAt = 300)
        parked.rejectedAt(again, receipt).assert().isNull()
        parked.rejectedAt(again, ReceiptMark.of(2, 9, "topic-1")).assert().isNull()
        parked.rejectedAt(rejection, null).assert().isNull()
        parked.rejectedAt(rejection, ReceiptMark.of(2, 11, "topic-1")).assert().isNull()

        // Nor does a copy that comes while the next retry's commands are awaited, whether or not it is parked still.
        val retried = parked.awaiting(3, 3, true, setOf("c-3"))!!
        retried.rejectedAt(again, receipt).assert().isNull()
        retried.handedOver(expiresAt = 900)!!.rejectedAt(again, receipt).assert().isNull()
    }

    @Test
    fun `another rejection of the version parked, or of a later one, parks it anew`() {
        val parked = handedOver().rejectedAt(rejection, receipt)!!.copyWith(nextAttemptAt = 700, retries = 3)
        val next = ReceiptMark.of(2, 11, "topic-1")
        val again = entry(parkingId = "again", failedAt = 300)
        parked.rejectedAt(again, next).assert().isEqualTo(
            parked.copyWith(
                parkingId = "again",
                reason = "fail-again",
                failedAt = 300,
                nextAttemptAt = null,
                revision = 6,
                awaited = AwaitedReceipts.of(3, 3, true, emptySet(), next),
            ),
        )

        // The aggregate stays parked from its earlier version, for that version's reason.
        val earlier = entry(fromVersion = 1).copyWith(request = LedgerRequest.RETRY, retries = 1)
        earlier.rejectedAt(rejection, receipt).assert().isEqualTo(
            earlier.copyWith(
                parkingId = "rejected",
                failedAt = 200,
                request = null,
                revision = 1,
                awaited = AwaitedReceipts.of(3, 0, false, emptySet(), receipt, coveredVersions = setOf(3)),
            ),
        )
    }

    @Test
    fun `a rejection of an earlier version takes over the parking of a later one`() {
        val later = entry(fromVersion = 5).copyWith(retries = 1, lastRetryAt = 150, retrySpec = spec, revision = 2)
        later.rejectedAt(rejection, receipt).assert().isEqualTo(
            rejection.copyWith(
                retries = 1,
                lastRetryAt = 150,
                retrySpec = spec,
                revision = 3,
                awaited = AwaitedReceipts.of(3, 1, false, emptySet(), receipt, coveredVersions = setOf(5)),
            ),
        )
    }

    @Test
    fun `a parking that can only be skipped is left as it is, unless the rejection is of an earlier version`() {
        entry().copyWith(skipOnly = true).rejectedAt(rejection, receipt).assert().isNull()
        entry(fromVersion = 1).copyWith(skipOnly = true).rejectedAt(rejection, receipt).assert().isNull()
        val later = entry(fromVersion = 5).copyWith(skipOnly = true).rejectedAt(rejection, receipt)!!
        later.fromVersion.assert().isEqualTo(3)
        later.skipOnly.assert().isFalse()
    }

    @Test
    fun `a rejection of another execution leaves the retries of the one awaited as they were`() {
        val held = handedOver(version = 2)
        held.rejectedAt(rejection, receipt).assert().isEqualTo(
            rejection.copyWith(
                revision = 5,
                skipped = SkippedRange.of(7, 30),
                awaited = held.awaited!!.copyWith(receipt = receipt),
            ),
        )
    }

    /** The parking a rejection of [version]'s command makes. */
    private fun rejectionOf(version: Int) = entry(fromVersion = version, parkingId = "rejected", failedAt = 200)

    /** Versions 1 and 3 skipped apart, as one range up to the sequence 30, and nothing awaited. */
    private val twoSkips = entry(fromVersion = 1)
        .skippedTo(SkippedRange.of(1, 10), expiresAt = 900)
        .takenOverWith(entry(fromVersion = 3, parkingId = "park-3"))
        .skippedTo(SkippedRange.of(3, 30), expiresAt = 1_000)

    @Test
    fun `a rejection of an execution an operator skipped changes nothing, and any other in the range parks`() {
        twoSkips.skipped.assert().isEqualTo(SkippedRange.of(1, 30))
        listOf(1, 3).forEach { version ->
            twoSkips.rejectedAt(rejectionOf(version), receipt).assert().isNull()
            twoSkips.rejectedAt(rejectionOf(version), null).assert().isNull()
            // Beside a parking of what came later, too.
            twoSkips.takenOverWith(entry(fromVersion = 40, parkingId = "park-40"))
                .rejectedAt(rejectionOf(version), receipt).assert().isNull()
        }

        // Handled between the two skips, before the second one's parking was made, or after both.
        listOf(2, 9, 40).forEach { version ->
            twoSkips.rejectedAt(rejectionOf(version), receipt).assert().isEqualTo(
                rejectionOf(version).copyWith(
                    revision = twoSkips.revision + 1,
                    skipped = SkippedRange.of(1, 30),
                    // Nothing is awaited of version 1 any more, so it does not stand for the execution rejected.
                    awaited = AwaitedReceipts.of(version, 0, false, emptySet(), receipt, setOf(1, 3)),
                ),
            )
        }
    }

    @Test
    fun `a version handled between two skips goes on with the retries it spent once it is rejected again`() {
        // Version 1 is skipped; version 2 is rejected, retried once with an operator's settings, and handed over.
        val retried = entry(fromVersion = 1).skippedTo(SkippedRange.of(1, 10), expiresAt = 900)
            .rejectedAt(rejectionOf(2), receipt)!!
            .copyWith(retrySpec = spec, recoverable = Recoverable.RECOVERABLE)
            .awaiting(2, 1, true, setOf("c-2"))!!
            .handedOver(expiresAt = 950)!!
        val pending = AwaitedReceipts.of(2, 1, true, setOf("c-2"), receipt, setOf(1))
        retried.awaited.assert().isEqualTo(pending)

        // Version 3 fails and is skipped: version 2 is still awaited, with the retry it spent.
        val skipped = retried.takenOverWith(entry(fromVersion = 3, parkingId = "park-3"))
            .skippedTo(SkippedRange.of(3, 30), expiresAt = 1_000)
        skipped.awaited.assert().isEqualTo(pending.copyWith(skippedVersions = setOf(1, 3)))

        val next = ReceiptMark.of(2, 11, "topic-1")
        val parked = skipped.rejectedAt(rejectionOf(2).copyWith(parkingId = "again"), next)!!
        parked.let {
            it.parked.assert().isTrue()
            it.fromVersion.assert().isEqualTo(2)
            it.retries.assert().isEqualTo(1)
            it.skipped.assert().isEqualTo(SkippedRange.of(1, 30))
            it.awaited.assert().isEqualTo(AwaitedReceipts.of(2, 1, true, emptySet(), next, setOf(1, 3)))
        }
        // What was skipped stays so beside that parking, and when it is skipped in its turn.
        listOf(1, 3).forEach { parked.rejectedAt(rejectionOf(it), null).assert().isNull() }
        val third = parked.skippedTo(SkippedRange.of(2, 20), expiresAt = 1_100)
        third.awaited.assert().isEqualTo(AwaitedReceipts.of(2, 1, true, emptySet(), next, setOf(1, 2, 3)))
        third.rejectedAt(rejectionOf(2), ReceiptMark.of(2, 12, "topic-1")).assert().isNull()
    }

    @Test
    fun `an execution awaited no more leaves no settings to a rejection of it, and one awaited does`() {
        // An operator's retry sent the command, so the execution spent none of its retries.
        val awaited = AwaitedReceipts.of(3, 0, false, setOf("c-1"))
        val held = handedOver().copyWith(awaited = awaited)
        held.rejectedAt(rejection, receipt)!!.retrySpec.assert().isEqualTo(spec)

        val settled = held.copyWith(awaited = awaited.copyWith(skippedVersions = setOf(7))).settled("c-1")!!
        settled.awaited.assert().isEqualTo(AwaitedReceipts.of(3, 0, false, emptySet(), skippedVersions = setOf(7)))
        settled.rejectedAt(rejection, receipt)!!.let {
            it.retrySpec.assert().isNull()
            it.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            it.awaited.assert().isEqualTo(AwaitedReceipts.of(3, 0, false, emptySet(), receipt, setOf(7)))
        }
    }

    @Test
    fun `a receipt whose place is not known is remembered by nothing`() {
        val marker = entry().copyWith(parked = false, skipped = SkippedRange.of(7, 30), revision = 4)
        marker.rejectedAt(rejection, null).assert()
            .isEqualTo(rejection.copyWith(skipped = SkippedRange.of(7, 30), revision = 5))
        rejection.asRejected(null).assert().isEqualTo(rejection)
        rejection.copyWith(revision = 9).asRejected(receipt).assert()
            .isEqualTo(rejection.copyWith(awaited = AwaitedReceipts.of(3, 0, false, emptySet(), receipt)))
    }

    @Test
    fun `skipping a parking moved back by an earlier rejection absorbs a late rejection of the displaced version`() {
        val parked2 = entry(fromVersion = 2, parkingId = "park-2").copyWith(heldThrough = 20)
        val movedTo1 = parked2.rejectedAt(rejectionOf(1), receipt)!!
        movedTo1.let {
            it.fromVersion.assert().isEqualTo(1)
            it.heldThrough.assert().isEqualTo(20)
            it.awaited.assert().isEqualTo(
                AwaitedReceipts.of(1, 0, false, emptySet(), receipt, coveredVersions = setOf(2)),
            )
        }
        val skipped = movedTo1.skippedTo(SkippedRange.of(1, 20), expiresAt = 1_000)
        skipped.awaited.assert().isEqualTo(
            AwaitedReceipts.of(1, 0, false, emptySet(), receipt, skippedVersions = setOf(1, 2)),
        )
        // A late rejection of a command version 2 had sent before it was displaced parks nothing.
        val late = ReceiptMark.of(2, 11, "topic-1")
        skipped.rejectedAt(rejectionOf(2), late).assert().isNull()
        skipped.rejectedAt(rejectionOf(1), late).assert().isNull()
        // A version that was neither parked nor displaced still parks.
        skipped.rejectedAt(rejectionOf(3), late)!!.fromVersion.assert().isEqualTo(3)
    }

    @Test
    fun `handing over or moving past a displaced version clears it so a later rejection still parks`() {
        val movedTo1 = entry(fromVersion = 2, parkingId = "park-2")
            .rejectedAt(rejectionOf(1), receipt)!!
        // Counterpart: retry from 1 awaits c-1 and hands over -> coveredVersions cleared -> reject 2 still parks.
        val handed = movedTo1.awaiting(1, 1, true, setOf("c-1"))!!.handedOver(expiresAt = 950)!!
        handed.awaited!!.coveredVersions.assert().isEmpty()
        val late = ReceiptMark.of(2, 11, "topic-1")
        handed.rejectedAt(rejectionOf(2), late)!!.fromVersion.assert().isEqualTo(2)

        // Moving the parking forward past 2 (repark to 3) drops 2 from coveredVersions.
        val reparkedTo3 = movedTo1.placedAs(entry(fromVersion = 3, parkingId = "park-3"))
        reparkedTo3.awaited!!.coveredVersions.assert().isEmpty()
        val skipped3 = reparkedTo3.skippedTo(SkippedRange.of(3, 30), expiresAt = 1_000)
        skipped3.awaited!!.skippedVersions.assert().isEqualTo(setOf(3))
        skipped3.rejectedAt(rejectionOf(2), late)!!.fromVersion.assert().isEqualTo(2)
    }

    @Test
    fun `rejecting a later version while parked at an earlier one covers it symmetrically on skip and clears on handover`() {
        val parked1 = entry(fromVersion = 1, parkingId = "park-1").copyWith(heldThrough = 20)
        val absorbed2 = parked1.rejectedAt(rejectionOf(2), receipt)!!
        absorbed2.let {
            it.fromVersion.assert().isEqualTo(1)
            it.awaited.assert().isEqualTo(
                AwaitedReceipts.of(2, 0, false, emptySet(), receipt, coveredVersions = setOf(2)),
            )
        }
        val late = ReceiptMark.of(2, 11, "topic-1")
        // Skip folds covered version 2 into skippedVersions so a second command from v2 is absorbed.
        val skipped = absorbed2.skippedTo(SkippedRange.of(1, 20), expiresAt = 1_000)
        skipped.awaited.assert().isEqualTo(
            AwaitedReceipts.of(2, 0, false, emptySet(), receipt, skippedVersions = setOf(1, 2)),
        )
        skipped.rejectedAt(rejectionOf(2), late).assert().isNull()
        skipped.rejectedAt(rejectionOf(1), late).assert().isNull()
        skipped.rejectedAt(rejectionOf(3), late)!!.fromVersion.assert().isEqualTo(3)

        // Counterpart: handing over clears coveredVersions so a rejection of v2 after retry still parks.
        val handed = absorbed2.awaiting(1, 1, true, setOf("c-1"))!!.handedOver(expiresAt = 950)!!
        handed.awaited!!.coveredVersions.assert().isEmpty()
        handed.rejectedAt(rejectionOf(2), late)!!.fromVersion.assert().isEqualTo(2)
    }

    /** A parking from version 5 that absorbed a rejection of version 9, and the earlier rejection that displaces it. */
    private val covering9 = entry(fromVersion = 5, parkingId = "park-5").rejectedAt(rejectionOf(9), receipt)!!
    private val earlier2 = entry(fromVersion = 2, parkingId = "earlier", failedAt = 300)
    private val nextReceipt = ReceiptMark.of(2, 11, "topic-1")

    @Test
    fun `a displaced version is covered only while it is owed, and what was covered before stays so either way`() {
        covering9.fromVersion.assert().isEqualTo(5)
        covering9.awaited!!.coveredVersions.assert().isEqualTo(setOf(9))

        val owed = covering9.rejectedAt(earlier2, nextReceipt, displacedOwed = true)!!
        val awaited = owed.awaited!!
        owed.fromVersion.assert().isEqualTo(2)
        awaited.coveredVersions.assert().isEqualTo(setOf(5, 9))
        covering9.rejectedAt(earlier2, nextReceipt).assert().isEqualTo(owed)

        // Nothing else of the parking differs.
        covering9.rejectedAt(earlier2, nextReceipt, displacedOwed = false).assert()
            .isEqualTo(owed.copyWith(awaited = awaited.copyWith(coveredVersions = setOf(9))))

        // A later version absorbed is not displaced: its rejection is covered whatever is said of a displaced one.
        entry(fromVersion = 1).rejectedAt(rejectionOf(9), receipt, displacedOwed = false)!!
            .awaited!!.coveredVersions.assert().isEqualTo(setOf(9))
    }

    @Test
    fun `whether a displaced version is owed is asked of the very entry a rejection replaces`(): Unit = runBlocking {
        fun ledger() = ScriptedLedger(stored = covering9)
        listOf(false to setOf(9), true to setOf(5, 9)).forEach { (owed, covered) ->
            ParkedAggregates(ledger()).takeOverRejection(earlier2, nextReceipt, displacedOwed = { owed })
                .afterOrNull!!.awaited!!.coveredVersions.assert().isEqualTo(covered)
        }
        ParkedAggregates(ledger()).takeOverRejection(earlier2, nextReceipt)
            .afterOrNull!!.awaited!!.coveredVersions.assert().isEqualTo(setOf(5, 9))

        // Another writer parks it for a failure of its own between the read and the write, which owes its version.
        val failedSince = covering9.copyWith(reason = "failed since", revision = covering9.revision + 1)
        val raced = ledger()
        raced.onRead = { count -> if (count == 1) raced.stored = failedSince }
        val asked = mutableListOf<ParkedAggregate>()
        val taken = ParkedAggregates(raced).takeOverRejection(earlier2, nextReceipt) { read ->
            asked += read
            read.reason == failedSince.reason
        }
        asked.assert().isEqualTo(listOf(covering9, failedSince))
        taken.afterOrNull!!.awaited!!.coveredVersions.assert().isEqualTo(setOf(5, 9))
    }

    @Test
    fun `handing over clears an unrecoverable mark so a subsequent rejection is still retried automatically`() {
        val unrecoverable = entry(fromVersion = 3, parkingId = "park-1").copyWith(
            retrySpec = spec,
            recoverable = Recoverable.UNRECOVERABLE,
            revision = 2,
        )
        val handed = unrecoverable.awaiting(3, 0, false, setOf("c-1"))!!.handedOver(expiresAt = 950)!!
        handed.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        handed.retrySpec.assert().isEqualTo(spec)

        val reparked = handed.rejectedAt(rejection, receipt)!!
        reparked.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        reparked.retryable(spec).assert().isTrue()
        reparked.retrySpec.assert().isEqualTo(spec)
    }
}
