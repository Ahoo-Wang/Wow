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
        ParkedAggregate(
            SubscriptionId("shop", "sub"),
            AggregateType("shop", "cart").ref("t", "x"),
            0,
            1,
            "boom",
            FAILED_AT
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
        assertThrownBy<IllegalArgumentException> { ParkedAmendment.ClaimRetry(-1, 0) }
        assertThrownBy<IllegalArgumentException> { ParkedAmendment.Schedule(-1, 0) }
        assertThrownBy<IllegalArgumentException> { ParkedAmendment.TakeRequest(-1) }
        assertThrownBy<IllegalArgumentException> { ParkedAmendment.ClaimRequest(-1, 0) }
        assertThrownBy<IllegalArgumentException> {
            ParkedAmendment.Restate(-1, "r", 0, 0, null, null, Recoverable.UNKNOWN)
        }
        assertThrownBy<IllegalArgumentException> {
            ParkedAmendment.Restate(0, "r", 0, -1, null, null, Recoverable.UNKNOWN)
        }
        assertThrownBy<IllegalArgumentException> { entry.copyWith(revision = -1) }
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
    fun `amendments apply as the ledger applies them, each at the next revision`() {
        entry.amended(ParkedAmendment.ClaimRetry(0, 5)).assert()
            .isEqualTo(entry.copyWith(retries = 1, lastRetryAt = 5, revision = 1))
        entry.amended(ParkedAmendment.ClaimRetry(1, 5)).assert().isNull()
        entry.amended(ParkedAmendment.ApplyRetrySpec(spec))!!.retrySpec.assert().isEqualTo(spec)
        entry.amended(ParkedAmendment.MarkRecoverable(Recoverable.RECOVERABLE))!!
            .recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
        val scheduled = entry.amended(ParkedAmendment.Schedule(0, ParkedAggregate.NEVER))!!
        scheduled.assert().isEqualTo(entry.copyWith(nextAttemptAt = ParkedAggregate.NEVER, revision = 1))
        val requested = scheduled.amended(ParkedAmendment.Request(LedgerRequest.RETRY))!!
        requested.assert().isEqualTo(entry.copyWith(request = LedgerRequest.RETRY, revision = 2))
        // A schedule computed before the request covers nothing: the request stays due.
        requested.amended(ParkedAmendment.Schedule(1, ParkedAggregate.NEVER)).assert().isNull()
        requested.amended(ParkedAmendment.TakeRequest(1)).assert().isNull()
        requested.amended(ParkedAmendment.TakeRequest(2)).assert().isEqualTo(entry.copyWith(revision = 3))
        // Claimed: the request stays, and the entry is scheduled for when the claim ends.
        requested.amended(ParkedAmendment.ClaimRequest(1, 7)).assert().isNull()
        requested.amended(ParkedAmendment.ClaimRequest(2, 7))
            .assert().isEqualTo(entry.copyWith(request = LedgerRequest.RETRY, nextAttemptAt = 7, revision = 3))
        // Held back behind: the revision alone, so the schedule stays.
        scheduled.amended(ParkedAmendment.Hold).assert().isEqualTo(scheduled.copyWith(revision = 2))
    }

    @Test
    fun `a restate replaces why and the retry state at the revision read, keeping a request, unscheduled`() {
        val requested = entry.copyWith(request = LedgerRequest.RETRY, nextAttemptAt = 9, revision = 4)
        val restate = ParkedAmendment.Restate.of(
            4,
            "again",
            FAILED_AT + 1,
            2,
            FAILED_AT + 2,
            spec,
            Recoverable.UNRECOVERABLE
        )
        requested.amended(restate).assert().isEqualTo(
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
        entry.amended(restate).assert().isNull()
    }

    @Test
    fun `revision amendments naming a parking apply only while the entry is that parking (#9385)`() {
        val otherParking = FAILED_AT + 50
        val requested = entry.copyWith(request = LedgerRequest.RETRY)

        entry.amended(ParkedAmendment.ClaimRetry(0, 5, otherParking)).assert().isNull()
        entry.amended(ParkedAmendment.ClaimRetry(0, 5, FAILED_AT))!!.retries.assert().isEqualTo(1)

        entry.amended(ParkedAmendment.Schedule(0, ParkedAggregate.NEVER, otherParking)).assert().isNull()
        entry.amended(ParkedAmendment.Schedule(0, ParkedAggregate.NEVER, FAILED_AT))!!
            .nextAttemptAt.assert().isEqualTo(ParkedAggregate.NEVER)

        requested.amended(ParkedAmendment.TakeRequest(0, otherParking)).assert().isNull()
        requested.amended(ParkedAmendment.TakeRequest(0, FAILED_AT))!!.request.assert().isNull()

        requested.amended(ParkedAmendment.ClaimRequest(0, 7, otherParking)).assert().isNull()
        requested.amended(ParkedAmendment.ClaimRequest(0, 7, FAILED_AT))!!.nextAttemptAt.assert().isEqualTo(7)

        val staleRestate = ParkedAmendment.Restate.of(
            0,
            "restated",
            FAILED_AT + 1,
            2,
            FAILED_AT + 2,
            spec,
            Recoverable.UNRECOVERABLE,
            otherParking,
        )
        entry.amended(staleRestate).assert().isNull()
        val matchingRestate = ParkedAmendment.Restate.of(
            0,
            "restated",
            FAILED_AT + 1,
            2,
            FAILED_AT + 2,
            spec,
            Recoverable.UNRECOVERABLE,
            FAILED_AT,
        )
        entry.amended(matchingRestate)!!.let {
            it.failedAt.assert().isEqualTo(FAILED_AT + 1)
            it.retries.assert().isEqualTo(2)
            it.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        }
    }

    @Test
    fun `an entry placed as another keeps its retry state, at the next revision and unscheduled`() {
        val state = entry.copyWith(retries = 2, nextAttemptAt = ParkedAggregate.NEVER, revision = 4)
        val moved = ParkedAggregate(entry.subscription, entry.ref, 3, 6, "moved", FAILED_AT + 1, 60, retries = 9)
        state.placedAs(moved).assert().isEqualTo(
            moved.copyWith(retries = 2, nextAttemptAt = null, revision = 5),
        )
    }

    @Test
    fun `an unknown request stays distinct from absent, survives non-request amendments, and clears on request changes`() {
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
        )
        of(request = null).assert().isEqualTo(withUnknown)
        assertThrownBy<IllegalArgumentException> { of(LedgerRequest.RETRY) }
        listOf("", "  ", "retry", "skip").forEach { invalid ->
            assertThrownBy<IllegalArgumentException> { of(request = null, unknownRequest = invalid) }
        }

        withUnknown.amended(ParkedAmendment.ApplyRetrySpec(spec))!!.unknownRequest.assert().isEqualTo("later-request")
        withUnknown.amended(ParkedAmendment.MarkRecoverable(Recoverable.UNRECOVERABLE))!!
            .unknownRequest.assert().isEqualTo("later-request")
        withUnknown.amended(ParkedAmendment.Schedule(0, 123L))!!.unknownRequest.assert().isEqualTo("later-request")
        withUnknown.amended(ParkedAmendment.Request(LedgerRequest.SKIP))!!.let {
            it.request.assert().isEqualTo(LedgerRequest.SKIP)
            it.unknownRequest.assert().isNull()
        }
        withUnknown.amended(ParkedAmendment.TakeRequest(0))!!.let {
            it.request.assert().isNull()
            it.unknownRequest.assert().isNull()
        }

        // Same parking failure time keeps the unknown request; a new failure time clears it.
        withUnknown.placedAs(entry.copyWith(partition = 1, failedAt = FAILED_AT))
            .unknownRequest.assert().isEqualTo("later-request")
        withUnknown.placedAs(entry.copyWith(partition = 1, failedAt = FAILED_AT + 1))
            .unknownRequest.assert().isNull()
    }

    private companion object {
        const val FAILED_AT = 1_700_000_000_000L
    }
}
