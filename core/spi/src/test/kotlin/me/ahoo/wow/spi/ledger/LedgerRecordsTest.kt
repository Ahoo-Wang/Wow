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
import me.ahoo.wow.api.ledger.LedgerAggregate
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.LedgerRetrySpec
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.snapshot.RebuildSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuildRequested
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

/**
 * The records a service publishes of its failure ledger, and the snapshot rebuild's system command and event: Wow's
 * own wire records (decision D304), plain classes with a data class's equality, hash and string.
 */
class LedgerRecordsTest {
    private val ref = AggregateType("sales", "order").ref("tenant", "o-1")
    private val aggregate = LedgerAggregate.of(ref)

    private fun entry(retries: Int = 0) = LedgerEntry(
        service = "sales-service",
        context = "sales",
        subscription = "OrderSaga.onPlaced",
        aggregate = aggregate,
        fromVersion = 1,
        reason = "down",
        failedAt = 1,
        retries = retries,
        retrySpec = LedgerRetrySpec(3, "PT1M", "PT2M"),
        status = "scheduled",
        recordedAt = 2,
        parkingId = "park-1",
    )

    private fun resolution(outcome: String = LedgerResolution.RETRIED) =
        LedgerResolution.of("sales-service", "sales", "OrderSaga.onPlaced", aggregate, "park-1", outcome, 3)

    @Test
    fun `an entry is a value, copied by Wow's own copy`() {
        valueSemantics(entry(), entry(), entry(1))
        entry().copyWith(retries = 1).assert().isEqualTo(entry(1))
        entry().recoverable.assert().isEqualTo(LedgerEntry.UNKNOWN)
        entry().retrySpec.applied.assert().isFalse()
        entry().request.assert().isNull()
    }

    @Test
    fun `a ledger aggregate is the ref it names`() {
        aggregate.assert().isEqualTo(LedgerAggregate("sales", "order", "tenant", "o-1"))
        aggregate.toRef().assert().isEqualTo(ref)
        val other = LedgerAggregate.of("sales", "order", "tenant", "o-2")
        valueSemantics(aggregate, LedgerAggregate.of("sales", "order", "tenant", "o-1"), other)
        other.toRef().id.assert().isEqualTo("o-2")
    }

    @Test
    fun `a retry spec and a resolution are values built from their factories`() {
        valueSemantics(
            LedgerRetrySpec.of(3, "PT1M", "PT2M"),
            LedgerRetrySpec(3, "PT1M", "PT2M", false),
            LedgerRetrySpec.of(3, "PT1M", "PT2M", true),
        )
        LedgerRetrySpec.of(3, "PT1M", "PT2M").toString().assert()
            .isEqualTo("LedgerRetrySpec(maxRetries=3, initialBackoff=PT1M, claimTtl=PT2M, applied=false)")
        valueSemantics(resolution(), resolution(), resolution(LedgerResolution.SKIPPED))
        resolution().toString().assert().isEqualTo(
            "LedgerResolution(service=sales-service, context=sales, subscription=OrderSaga.onPlaced, " +
                "aggregate=$aggregate, parkingId=park-1, outcome=retried, resolvedAt=3)",
        )
        LedgerResolution.of("s", "c", "p", aggregate, "park-1", LedgerResolution.NOT_PARKED, 2)
            .parkingId.assert().isEqualTo("park-1")
        LedgerResolution("s", "c", "p", aggregate, "park-1", outcome = "skipped", resolvedAt = 2)
            .assert().isEqualTo(LedgerResolution.of("s", "c", "p", aggregate, "park-1", "skipped", 2))
        listOf(LedgerResolution.SKIPPED, LedgerResolution.RESOLVED, LedgerResolution.NOT_PARKED).assert()
            .containsExactly("skipped", "resolved", "not-parked")
    }

    @Test
    fun `the snapshot rebuild's command and event are values`() {
        valueSemantics(
            RebuildSnapshot.of(listOf("o-1")),
            RebuildSnapshot.of(listOf("o-1")),
            RebuildSnapshot.of(listOf("o-2"))
        )
        valueSemantics(
            SnapshotRebuildRequested.of(listOf("o-1")),
            SnapshotRebuildRequested.of(listOf("o-1")),
            SnapshotRebuildRequested.of(emptyList()),
        )
    }

    @Test
    fun `a due cursor carries partition, next attempt, and ref as a value`() {
        val parked = ParkedAggregate.of(
            subscription = SubscriptionId.of("sales", "OrderSaga.onPlaced"),
            ref = ref,
            partition = 2,
            fromVersion = 1,
            reason = "down",
            failedAt = 10L,
            nextAttemptAt = 50L,
        )
        val fromEntry = DueCursor.of(parked)
        val explicit = DueCursor.of(2, 50L, ref)
        val unscheduled = DueCursor.of(2, null, ref)
        valueSemantics(fromEntry, explicit, unscheduled)
        fromEntry.partition.assert().isEqualTo(2)
        fromEntry.nextAttemptAt.assert().isEqualTo(50L)
        fromEntry.ref.assert().isEqualTo(ref)
        unscheduled.nextAttemptAt.assert().isNull()
        assertThrownBy<IllegalArgumentException> { DueCursor.of(-1, null, ref) }
    }

    private fun parked(fromVersion: Int, failedAt: Long = 100L, parkingId: String = "park-$fromVersion") =
        ParkedAggregate(
            subscription = SubscriptionId.of("sales", "OrderSaga.shared"),
            ref = ref,
            parkingId = parkingId,
            partition = 0,
            fromVersion = fromVersion,
            reason = "fail-$fromVersion",
            failedAt = failedAt,
        )

    @Test
    fun `asAdopted clears automatic schedules and keeps claim TTLs for known and unknown requests (#8961)`() {
        val scheduled = parked(1).copyWith(nextAttemptAt = 500L, revision = 4)
        scheduled.asAdopted().assert().isEqualTo(parked(1).copyWith(nextAttemptAt = null, revision = 0))
        val claimedKnown = parked(1).copyWith(request = LedgerRequest.RETRY, nextAttemptAt = 600L, revision = 3)
        claimedKnown.asAdopted().assert().isEqualTo(claimedKnown.copyWith(revision = 0))
        val claimedUnknown = parked(1).copyWith(unknownRequest = "later-op", nextAttemptAt = 700L, revision = 2)
        claimedUnknown.asAdopted().assert().isEqualTo(claimedUnknown.copyWith(revision = 0))
    }

    @Test
    fun `adoptedWith replaces later standing entries and falls back to unset operator state (#8961)`() {
        val specA = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.minutes, claimTtl = 2.minutes)
        val specB = ParkedRetrySpec(maxRetries = 5, initialBackoff = 2.minutes, claimTtl = 4.minutes)
        val standingLater = parked(5, failedAt = 100L).copyWith(
            retries = 1,
            retrySpec = specA,
            recoverable = Recoverable.UNRECOVERABLE,
            request = LedgerRequest.SKIP,
            nextAttemptAt = 800L,
            revision = 2,
        )
        val earlierUnmarked = parked(2, failedAt = 100L).copyWith(retries = 3, lastRetryAt = 90L, nextAttemptAt = 999L)
        standingLater.adoptedWith(earlierUnmarked).assert().isEqualTo(
            earlierUnmarked.copyWith(
                failedAt = 101L,
                retrySpec = specA,
                recoverable = Recoverable.UNRECOVERABLE,
                request = null,
                nextAttemptAt = null,
                revision = 3,
            ),
        )
        val earlierWithClaim = parked(2, failedAt = 120L).copyWith(
            retries = 4,
            lastRetryAt = 110L,
            retrySpec = specB,
            recoverable = Recoverable.RECOVERABLE,
            unknownRequest = "future",
            nextAttemptAt = 900L,
        )
        standingLater.adoptedWith(earlierWithClaim).assert().isEqualTo(earlierWithClaim.copyWith(revision = 3))
    }

    @Test
    fun `adoptedWith merges missing operator state and preserves standing request claim TTLs (#8961)`() {
        val specA = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.minutes, claimTtl = 2.minutes)
        val specB = ParkedRetrySpec(maxRetries = 5, initialBackoff = 2.minutes, claimTtl = 4.minutes)
        val standingEarlier = parked(1, failedAt = 100L).copyWith(nextAttemptAt = ParkedAggregate.NEVER, revision = 1)
        val mergedReq = standingEarlier.adoptedWith(
            parked(2).copyWith(request = LedgerRequest.RETRY, nextAttemptAt = 650L),
        )!!
        mergedReq.request.assert().isEqualTo(LedgerRequest.RETRY)
        mergedReq.nextAttemptAt.assert().isEqualTo(650L)
        mergedReq.revision.assert().isEqualTo(2)

        val mergedMeta = mergedReq.adoptedWith(
            parked(2).copyWith(
                request = LedgerRequest.SKIP,
                nextAttemptAt = 999L,
                recoverable = Recoverable.UNRECOVERABLE,
                retrySpec = specB,
            ),
        )!!
        mergedMeta.request.assert().isEqualTo(LedgerRequest.RETRY)
        mergedMeta.nextAttemptAt.assert().isEqualTo(650L)
        mergedMeta.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        mergedMeta.retrySpec.assert().isEqualTo(specB)
        mergedMeta.revision.assert().isEqualTo(3)

        mergedMeta.adoptedWith(
            parked(3).copyWith(request = LedgerRequest.SKIP, recoverable = Recoverable.RECOVERABLE, retrySpec = specA),
        ).assert().isNull()

        val mergedMarkOnly = standingEarlier.adoptedWith(parked(2).copyWith(recoverable = Recoverable.UNRECOVERABLE))!!
        mergedMarkOnly.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        mergedMarkOnly.nextAttemptAt.assert().isNull()
        val mergedSpecOnly = standingEarlier.adoptedWith(parked(2).copyWith(retrySpec = specA))!!
        mergedSpecOnly.retrySpec.assert().isEqualTo(specA)
        mergedSpecOnly.nextAttemptAt.assert().isNull()

        val standingUnknown = parked(1).copyWith(unknownRequest = "future", nextAttemptAt = 750L, revision = 1)
        val mergedOverUnknown = standingUnknown.adoptedWith(
            parked(2).copyWith(request = LedgerRequest.SKIP, recoverable = Recoverable.RECOVERABLE),
        )!!
        mergedOverUnknown.request.assert().isNull()
        mergedOverUnknown.unknownRequest.assert().isEqualTo("future")
        mergedOverUnknown.nextAttemptAt.assert().isEqualTo(750L)
        mergedOverUnknown.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)

        val adoptedUnknown = standingEarlier.adoptedWith(
            parked(2).copyWith(unknownRequest = "future", nextAttemptAt = 777L),
        )!!
        adoptedUnknown.request.assert().isNull()
        adoptedUnknown.unknownRequest.assert().isEqualTo("future")
        adoptedUnknown.nextAttemptAt.assert().isEqualTo(777L)
    }

    private fun valueSemantics(value: Any, same: Any, other: Any) {
        (value == value).assert().isTrue()
        (value == same).assert().isTrue()
        value.hashCode().assert().isEqualTo(same.hashCode())
        (value == other).assert().isFalse()
        (value == value.javaClass.simpleName).assert().isFalse()
        value.toString().assert().startsWith("${value.javaClass.simpleName}(").isEqualTo(same.toString())
    }
}
