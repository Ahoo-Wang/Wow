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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ParkedRetryTest {
    private val spec = ParkedRetrySpec(maxRetries = 3, initialBackoff = 10.seconds, claimTtl = 30.seconds)
    private val entry =
        ParkedAggregate.of(
            SubscriptionId("shop", "sub"),
            AggregateType("shop", "cart").ref("t", "x"),
            0,
            1,
            "boom",
            FAILED_AT,
        )

    @Test
    fun `the backoff doubles per retry from the minimum, saturating`() {
        spec.backoff(0).assert().isEqualTo(10.seconds)
        spec.backoff(1).assert().isEqualTo(20.seconds)
        spec.backoff(3).assert().isEqualTo(80.seconds)
        spec.backoff(-1).assert().isEqualTo(10.seconds)
        spec.backoff(Int.MAX_VALUE).assert().isEqualTo(Long.MAX_VALUE.milliseconds)
        ParkedRetrySpec(initialBackoff = Duration.ZERO).backoff(5).assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `the defaults are 9_x's`() {
        val defaults = ParkedRetrySpec()
        defaults.maxRetries.assert().isEqualTo(10)
        defaults.initialBackoff.assert().isEqualTo(3.minutes)
        defaults.claimTtl.assert().isEqualTo(2.minutes)
    }

    @Test
    fun `a spec is never negative nor infinite`() {
        assertThrownBy<IllegalArgumentException> { ParkedRetrySpec(maxRetries = -1) }
        assertThrownBy<IllegalArgumentException> { ParkedRetrySpec(initialBackoff = (-1).seconds) }
        assertThrownBy<IllegalArgumentException> { ParkedRetrySpec(claimTtl = Duration.INFINITE) }
        assertThrownBy<IllegalArgumentException> { entry.copyWith(retries = -1) }
        assertThrownBy<IllegalArgumentException> { entry.copyWith(revision = -1) }
        assertThrownBy<IllegalArgumentException> {
            entry.restated("r", 0, -1, null, null, Recoverable.UNKNOWN)
        }
    }

    @Test
    fun `the first retry is due the minimum backoff after the failure`() {
        entry.nextRetryAt(spec).assert().isEqualTo(FAILED_AT + 10_000)
        entry.retryable(spec).assert().isTrue()
        entry.exhausted(spec).assert().isFalse()
    }

    @Test
    fun `a later retry is due its backoff after the last one started, not before its claim expires`() {
        val retried = entry.copyWith(retries = 1, lastRetryAt = FAILED_AT + 10_000)
        retried.nextRetryAt(spec).assert().isEqualTo(FAILED_AT + 10_000 + 30_000)
        val later = entry.copyWith(retries = 2, lastRetryAt = FAILED_AT + 40_000)
        later.nextRetryAt(spec).assert().isEqualTo(FAILED_AT + 40_000 + 40_000)
        entry.copyWith(lastRetryAt = Long.MAX_VALUE - 1).nextRetryAt(spec).assert().isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun `an entry spent, marked unrecoverable or gone from its source is not retried automatically`() {
        val spent = entry.copyWith(retries = 3, lastRetryAt = FAILED_AT)
        spent.exhausted(spec).assert().isTrue()
        spent.nextRetryAt(spec).assert().isNull()
        entry.copyWith(recoverable = Recoverable.UNRECOVERABLE).nextRetryAt(spec).assert().isNull()
        entry.copyWith(recoverable = Recoverable.RECOVERABLE).nextRetryAt(spec).assert().isNotNull()
        entry.copyWith(skipOnly = true).retryable(spec).assert().isFalse()
        // An operator's mark does not make an entry its source no longer holds retryable.
        entry.copyWith(skipOnly = true, recoverable = Recoverable.RECOVERABLE).nextRetryAt(spec).assert().isNull()
        entry.nextRetryAt(spec.copyWith(maxRetries = 0)).assert().isNull()
    }

    @Test
    fun `pure transitions advance revision and update only the intended fields`() {
        val leased = entry.claimedRetry(5)
        leased.assert().isEqualTo(entry.copyWith(nextAttemptAt = 5, revision = 1))
        leased.countedRetry(5, 3).assert().isEqualTo(entry.copyWith(retries = 1, lastRetryAt = 3, revision = 2))
        leased.countedRetry(6, 3).assert().isNull()
        entry.countedRetry(5, 3).assert().isNull()
        entry.withRetrySpec(spec).retrySpec.assert().isEqualTo(spec)
        entry.markedRecoverable(Recoverable.RECOVERABLE).recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
        val scheduled = entry.scheduled(ParkedAggregate.NEVER)
        scheduled.assert().isEqualTo(entry.copyWith(nextAttemptAt = ParkedAggregate.NEVER, revision = 1))
        val requested = scheduled.requested(LedgerRequest.RETRY)
        requested.assert().isEqualTo(entry.copyWith(request = LedgerRequest.RETRY, revision = 2))
        requested.takenRequest().assert().isEqualTo(entry.copyWith(revision = 3))
        requested.claimedRequest(7)
            .assert().isEqualTo(entry.copyWith(request = LedgerRequest.RETRY, nextAttemptAt = 7, revision = 3))
    }

    @Test
    fun `a restate replaces why and the retry state, keeping a request, unscheduled`() {
        val requested = entry.copyWith(request = LedgerRequest.RETRY, nextAttemptAt = 9, revision = 4)
        requested.restated("again", FAILED_AT + 1, 2, FAILED_AT + 2, spec, Recoverable.UNRECOVERABLE).assert()
            .isEqualTo(
                requested.copyWith(
                    reason = "again",
                    failedAt = FAILED_AT + 1,
                    retries = 2,
                    lastRetryAt = FAILED_AT + 2,
                    retrySpec = spec,
                    recoverable = Recoverable.UNRECOVERABLE,
                    nextAttemptAt = null,
                    revision = 5,
                ),
            )
    }

    @Test
    fun `an entry placed as another keeps its retry state, at the next revision and unscheduled`() {
        val state = entry.copyWith(retries = 2, nextAttemptAt = ParkedAggregate.NEVER, revision = 4)
        val moved = ParkedAggregate.of(entry.subscription, entry.ref, 3, 6, "moved", FAILED_AT + 1, 60, retries = 9)
        state.placedAs(moved).assert().isEqualTo(
            moved.copyWith(retries = 2, nextAttemptAt = null, revision = 5),
        )
    }

    @Test
    fun `an unknown request stays distinct from absent, survives non-request changes, and clears on request changes`() {
        val withUnknown = entry.copyWith(unknownRequest = "later-request")
        withUnknown.request.assert().isNull()
        withUnknown.unknownRequest.assert().isEqualTo("later-request")
        withUnknown.assert().isNotEqualTo(entry)
        withUnknown.toString().assert().contains("unknownRequest=later-request")
        assertThrownBy<IllegalArgumentException> {
            entry.copyWith(request = LedgerRequest.RETRY, unknownRequest = "later-request")
        }
        fun of(request: LedgerRequest?, unknownRequest: String? = "later-request") = ParkedAggregate.of(
            entry.subscription,
            entry.ref,
            entry.partition,
            entry.fromVersion,
            entry.reason,
            entry.failedAt,
            request = request,
            unknownRequest = unknownRequest,
            parkingId = entry.parkingId,
        )
        of(request = null).assert().isEqualTo(withUnknown)
        assertThrownBy<IllegalArgumentException> { of(LedgerRequest.RETRY) }
        listOf("", "  ", "retry", "skip").forEach { invalid ->
            assertThrownBy<IllegalArgumentException> { of(request = null, unknownRequest = invalid) }
        }

        withUnknown.withRetrySpec(spec).unknownRequest.assert().isEqualTo("later-request")
        withUnknown.markedRecoverable(Recoverable.UNRECOVERABLE).unknownRequest.assert().isEqualTo("later-request")
        withUnknown.scheduled(123L).unknownRequest.assert().isEqualTo("later-request")
        withUnknown.requested(LedgerRequest.SKIP).let {
            it.request.assert().isEqualTo(LedgerRequest.SKIP)
            it.unknownRequest.assert().isNull()
        }
        withUnknown.takenRequest().let {
            it.request.assert().isNull()
            it.unknownRequest.assert().isNull()
        }

        // Same parkingId keeps the unknown request; a new parkingId clears it even at equal failedAt.
        withUnknown.placedAs(entry.copyWith(partition = 1, failedAt = FAILED_AT))
            .unknownRequest.assert().isEqualTo("later-request")
        withUnknown.placedAs(entry.copyWith(parkingId = "park-new", partition = 1, failedAt = FAILED_AT))
            .unknownRequest.assert().isNull()
    }

    @Test
    fun `an unknown recoverable stays distinct from unset, survives adoption and non-mark changes, and clears on explicit mark`() {
        val withUnknown = entry.copyWith(unknownRecoverable = "later-mark")
        withUnknown.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        withUnknown.unknownRecoverable.assert().isEqualTo("later-mark")
        withUnknown.assert().isNotEqualTo(entry)
        withUnknown.toString().assert().contains("unknownRecoverable=later-mark")
        assertThrownBy<IllegalArgumentException> {
            entry.copyWith(recoverable = Recoverable.RECOVERABLE, unknownRecoverable = "later-mark")
        }
        listOf("", "  ", "unknown", "recoverable", "unrecoverable").forEach { invalid ->
            assertThrownBy<IllegalArgumentException> {
                ParkedAggregate.of(
                    entry.subscription,
                    entry.ref,
                    entry.partition,
                    entry.fromVersion,
                    entry.reason,
                    entry.failedAt,
                    unknownRecoverable = invalid,
                )
            }
        }

        withUnknown.withRetrySpec(spec).unknownRecoverable.assert().isEqualTo("later-mark")
        withUnknown.requested(LedgerRequest.RETRY).unknownRecoverable.assert().isEqualTo("later-mark")
        withUnknown.scheduled(123L).unknownRecoverable.assert().isEqualTo("later-mark")
        withUnknown.markedRecoverable(Recoverable.RECOVERABLE).let {
            it.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
            it.unknownRecoverable.assert().isNull()
        }
        withUnknown.restated("restated", FAILED_AT + 1, 1, null, null, Recoverable.UNRECOVERABLE).let {
            it.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            it.unknownRecoverable.assert().isNull()
        }

        // Adopting an equal/later entry with a known mark does not overwrite a standing unknown mark.
        val incomingKnown = entry.copyWith(fromVersion = 2, recoverable = Recoverable.RECOVERABLE)
        withUnknown.adoptedWith(incomingKnown).assert().isNull()

        // Adopting an equal/later entry carrying an unknown mark onto an unset standing entry adopts it.
        val adopted = checkNotNull(
            entry.adoptedWith(entry.copyWith(fromVersion = 2, unknownRecoverable = "later-mark"))
        )
        adopted.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        adopted.unknownRecoverable.assert().isEqualTo("later-mark")

        // Adopting an earlier unset entry preserves a standing unknown mark.
        val standingLater = withUnknown.copyWith(fromVersion = 5)
        val earlierUnset = entry.copyWith(fromVersion = 2)
        val mergedEarlier = checkNotNull(standingLater.adoptedWith(earlierUnset))
        mergedEarlier.unknownRecoverable.assert().isEqualTo("later-mark")
        mergedEarlier.fromVersion.assert().isEqualTo(2)

        // Adopting an earlier entry carrying an unknown mark replaces a standing known mark.
        val standingKnown = entry.copyWith(fromVersion = 5, recoverable = Recoverable.RECOVERABLE)
        val earlierUnknown = entry.copyWith(fromVersion = 2, unknownRecoverable = "later-mark")
        val replaced = checkNotNull(standingKnown.adoptedWith(earlierUnknown))
        replaced.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        replaced.unknownRecoverable.assert().isEqualTo("later-mark")
    }

    private companion object {
        const val FAILED_AT = 1_700_000_000_000L
    }
}
