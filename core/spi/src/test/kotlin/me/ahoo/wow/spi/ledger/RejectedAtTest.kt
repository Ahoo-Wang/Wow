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
                awaited = AwaitedReceipts.of(3, 0, false, emptySet(), receipt),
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
                awaited = AwaitedReceipts.of(3, 1, false, emptySet(), receipt),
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

    @Test
    fun `a rejection of an execution an operator skipped changes nothing, and one before or after it parks`() {
        // What was skipped is from version 7 on, up to the sequence 30.
        val remains = handedOver(version = 2)
        fun at(version: Int) = entry(fromVersion = version, parkingId = "rejected", failedAt = 200)
        remains.rejectedAt(at(7), receipt, entrySequence = 8).assert().isNull()
        remains.rejectedAt(at(9), receipt, entrySequence = 30).assert().isNull()
        // Beside a parking of what came later, too.
        remains.takenOverWith(entry(fromVersion = 40, parkingId = "park-40"))
            .rejectedAt(at(9), receipt, entrySequence = 30).assert().isNull()

        listOf(12 to 31L, 6 to 7L, 9 to null).forEach { (version, sequence) ->
            val parked = remains.rejectedAt(at(version), receipt, sequence)!!
            parked.fromVersion.assert().isEqualTo(version)
            parked.skipped.assert().isEqualTo(remains.skipped)
        }
        // In another partition the range names other entries.
        remains.rejectedAt(at(9).copyWith(partition = 1), receipt, entrySequence = 30)!!.skipped.assert().isNull()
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
}
