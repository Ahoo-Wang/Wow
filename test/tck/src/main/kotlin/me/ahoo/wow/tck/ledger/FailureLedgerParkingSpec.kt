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
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * The parking rules [ParkedAggregates] enforces over every [FailureLedger] backend: failure-time fencing, request
 * ownership across reparks and re-homes, claimed requests, holds racing resolves, adoption merging (including
 * unrecognized future requests and recoverability marks), and concurrent races. A backend's test extends it and
 * supplies a ledger from [createLedger].
 */
@WowSpi
abstract class FailureLedgerParkingSpec {
    /** A ledger. Ledgers may share storage: each test uses subscriptions of its own. */
    protected abstract fun createLedger(): FailureLedger

    private val subscription = SubscriptionId(CONTEXT, "sub-" + UUID.randomUUID())
    private val ref: AggregateRef = AggregateType(CONTEXT, "order").ref("tenant", "a")
    private val ledger: FailureLedger by lazy { createLedger() }
    private val entries: ParkedAggregates by lazy { ParkedAggregates(ledger) }

    private fun entry(fromVersion: Int, failedAt: Long, partition: Int = 0, reason: String = "failed") =
        ParkedAggregate(subscription, ref, partition, fromVersion, reason, failedAt)

    private suspend fun parked(): ParkedAggregate = checkNotNull(ledger.parked(subscription, ref))

    @Test
    fun `an operator's mark, retry spec or request should apply only to the parking it names`(): Unit = runBlocking {
        entries.park(entry(5, FAILED_AT))
        val other = FAILED_AT + 1
        val actions: List<suspend (Long?) -> ParkedAggregate?> = listOf(
            { entries.markRecoverable(subscription, ref, Recoverable.UNRECOVERABLE, it).afterOrNull },
            { entries.applyRetrySpec(subscription, ref, SPEC, it).afterOrNull },
            { entries.request(subscription, ref, LedgerRequest.SKIP, it).afterOrNull },
        )
        actions.forEach { action ->
            val before = parked()
            action(other).assert().isNull()
            parked().assert().isEqualTo(before)
            action(FAILED_AT)!!.revision.assert().isEqualTo(before.revision + 1)
            action(null)!!.revision.assert().isEqualTo(before.revision + 2)
        }
        parked().recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        parked().retrySpec.assert().isEqualTo(SPEC)
        parked().request.assert().isEqualTo(LedgerRequest.SKIP)
    }

    @Test
    fun `an entry should keep the incarnation of the topic it was parked in, and one parked without it reads none`():
        Unit = runBlocking {
        val parked = entry(5, FAILED_AT).copyWith(fromPosition = 40, fromIncarnation = INCARNATION)
        entries.park(parked).changed.assert().isTrue()
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        ledger.list(subscription).single().fromIncarnation.assert().isEqualTo(INCARNATION)
        entries.applyRetrySpec(subscription, ref, SPEC, FAILED_AT)
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        entries.repark(entry(3, FAILED_AT + 1).copyWith(fromPosition = 30)).changed.assert().isTrue()
        parked().fromIncarnation.assert().isNull()
        entries.repark(
            entry(3, FAILED_AT + 2).copyWith(fromPosition = 31, fromIncarnation = INCARNATION),
        ).changed.assert().isTrue()
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        entries.resolveAnywhere(subscription, ref).removedOrNull!!.fromIncarnation.assert().isEqualTo(INCARNATION)
        entries.park(entry(4, FAILED_AT + 3)).changed.assert().isTrue()
        parked().fromIncarnation.assert().isNull()
    }

    @Test
    fun `a skip racing a repark should never be left on the parking the repark made`(): Unit = runBlocking {
        repeat(RACES) { race ->
            val first = FAILED_AT + race * 100
            entries.park(entry(5, first))
            coroutineScope {
                listOf(
                    async(Dispatchers.Default) { entries.repark(entry(6, first + 1, reason = "failed again")) },
                    async(Dispatchers.Default) { entries.request(subscription, ref, LedgerRequest.SKIP, first) },
                ).awaitAll()
            }
            parked().failedAt.assert().isEqualTo(first + 1)
            parked().request.assert().isNull()
            entries.resolveAnywhere(subscription, ref)
        }
    }

    @Test
    fun `a request should be cleared by a park or repark of another failure time, and kept by a re-home`(): Unit =
        runBlocking {
            entries.park(entry(5, FAILED_AT, partition = 1))
            entries.request(subscription, ref, LedgerRequest.RETRY, FAILED_AT)

            entries.repark(entry(5, FAILED_AT, partition = 3), from = 1).changed.assert().isTrue()
            parked().partition.assert().isEqualTo(3)
            parked().request.assert().isEqualTo(LedgerRequest.RETRY)

            entries.park(entry(2, FAILED_AT + 20, partition = 3)).changed.assert().isTrue()
            parked().request.assert().isNull()

            entries.request(subscription, ref, LedgerRequest.SKIP, FAILED_AT + 20)
            entries.repark(entry(4, FAILED_AT + 30, partition = 3), from = 3).changed.assert().isTrue()
            parked().request.assert().isNull()
            parked().failedAt.assert().isEqualTo(FAILED_AT + 30)
        }

    @Test
    fun `a claimed request stays on its entry until claim lapses, and only one of two owners claims it`(): Unit =
        runBlocking {
            entries.park(entry(5, FAILED_AT))
            val requested = entries.request(subscription, ref, LedgerRequest.SKIP, FAILED_AT).afterOrNull!!
            val until = FAILED_AT + CLAIM
            val claimed = entries.claimRequest(subscription, ref, requested.revision, until).afterOrNull!!
            claimed.assert().isEqualTo(requested.copyWith(nextAttemptAt = until, revision = requested.revision + 1))
            ledger.due(subscription, listOf(0), until - 1).assert().isEmpty()
            ledger.due(subscription, listOf(0), until).assert().containsExactly(claimed)
            entries.claimRequest(subscription, ref, requested.revision, until + 1).afterOrNull.assert().isNull()
            entries.resolve(subscription, ref, 0).removedOrNull.assert().isNotNull()

            repeat(RACES) { race ->
                val failedAt = FAILED_AT + race * 100
                entries.park(entry(5, failedAt))
                val req = entries.request(subscription, ref, LedgerRequest.RETRY, failedAt).afterOrNull!!
                val claims = coroutineScope {
                    (1..2).map { owner ->
                        async(Dispatchers.Default) {
                            entries.claimRequest(subscription, ref, req.revision, failedAt + owner).afterOrNull
                        }
                    }.awaitAll()
                }.filterNotNull()
                claims.size.assert().isEqualTo(1)
                parked().assert().isEqualTo(claims.single())
                entries.resolveAnywhere(subscription, ref)
            }
        }

    @Test
    fun `a retry's resolve or repark naming its parking acts only while the entry is that parking`(): Unit =
        runBlocking {
            entries.park(entry(1, FAILED_AT))
            entries.repark(entry(1, FAILED_AT + 1, reason = "rejected again"), parking = FAILED_AT).changed.assert()
                .isTrue()
            val anew = parked()

            entries.resolve(subscription, ref, 0, parking = FAILED_AT).removedOrNull.assert().isNull()
            entries.repark(entry(2, FAILED_AT + 2, reason = "failed again"), parking = FAILED_AT).changed.assert()
                .isFalse()
            parked().assert().isEqualTo(anew)

            entries.markRecoverable(subscription, ref, Recoverable.UNRECOVERABLE)
            entries.repark(entry(1, FAILED_AT + 1), parking = FAILED_AT + 1).changed.assert().isTrue()
            entries.resolve(subscription, ref, 0, parking = FAILED_AT + 1).removedOrNull!!.failedAt
                .assert().isEqualTo(FAILED_AT + 1)
            ledger.parked(subscription, ref).assert().isNull()
        }

    @Test
    fun `a hold voids a resolve at a prior revision and races cleanly with resolve (#10760)`(): Unit = runBlocking {
        ledger.hold(subscription, ref).assert().isFalse()
        entries.park(entry(1, FAILED_AT))
        entries.request(subscription, ref, LedgerRequest.RETRY, FAILED_AT)
        entries.claimRequest(subscription, ref, 1, FAILED_AT + CLAIM, FAILED_AT)
        val read = parked()

        ledger.hold(subscription, ref).assert().isTrue()
        val held = parked()
        held.assert().isEqualTo(read.at(read.revision + 1))

        entries.resolve(subscription, ref, 0, FAILED_AT, read.revision).removedOrNull.assert().isNull()
        entries.resolve(subscription, ref, 1, FAILED_AT, read.revision + 1).removedOrNull.assert().isNull()
        entries.resolve(subscription, ref, 0, FAILED_AT + 1, read.revision + 1).removedOrNull.assert().isNull()
        entries.resolve(subscription, ref, 0, FAILED_AT, read.revision + 1).removedOrNull.assert().isEqualTo(held)

        repeat(RACES) {
            entries.park(entry(1, FAILED_AT))
            val (resolved, didHold) = coroutineScope {
                val resolve = async(Dispatchers.Default) {
                    entries.resolve(subscription, ref, 0, FAILED_AT, 0).removedOrNull
                }
                val hold = async(Dispatchers.Default) { ledger.hold(subscription, ref) }
                resolve.await() to hold.await()
            }
            (resolved == null).assert().isEqualTo(didHold)
            if (didHold) {
                parked().revision.assert().isEqualTo(1L)
                entries.resolveAnywhere(subscription, ref)
            } else {
                ledger.parked(subscription, ref).assert().isNull()
            }
        }
    }

    @Test
    fun `a retry's resolve racing a park anew never removes the new parking, and equal failedAt advances (#8988)`():
        Unit = runBlocking {
        repeat(RACES) { race ->
            val first = FAILED_AT + race * 100
            entries.park(entry(1, first))
            val (resolved, anew) = coroutineScope {
                val resolve = async(Dispatchers.Default) {
                    entries.resolve(subscription, ref, 0, parking = first).removedOrNull
                }
                val repark = async(Dispatchers.Default) {
                    entries.repark(entry(1, first + 1, reason = "rejected again"), parking = first).changed
                }
                resolve.await() to repark.await()
            }
            if (resolved != null) {
                anew.assert().isFalse()
                ledger.parked(subscription, ref).assert().isNull()
            } else {
                anew.assert().isTrue()
                parked().failedAt.assert().isEqualTo(first + 1)
                entries.resolveAnywhere(subscription, ref)
            }
        }

        // #8988: merging an earlier version at equal failedAt advances failedAt by 1 ms and clears any request.
        entries.park(entry(5, FAILED_AT, reason = "later"))
        entries.request(subscription, ref, LedgerRequest.SKIP, FAILED_AT)
        entries.park(entry(2, FAILED_AT, reason = "earlier")).changed.assert().isTrue()
        val merged = parked()
        merged.fromVersion.assert().isEqualTo(2)
        merged.failedAt.assert().isEqualTo(FAILED_AT + 1)
        merged.request.assert().isNull()
        entries.resolve(subscription, ref, 0, parking = FAILED_AT).removedOrNull.assert().isNull()
        entries.resolveAnywhere(subscription, ref, parking = FAILED_AT).removedOrNull.assert().isNull()
        entries.repark(entry(6, FAILED_AT + 10), parking = FAILED_AT).changed.assert().isFalse()
        entries.request(subscription, ref, LedgerRequest.SKIP, FAILED_AT).afterOrNull.assert().isNull()
    }

    @Test
    fun `applyRetrySpec and revision ops naming a parking never land on a resolved and reparked entry at rev 0 (#8969, #9385)`():
        Unit = runBlocking {
        repeat(RACES) { race ->
            val first = FAILED_AT + race * 100
            val second = first + 1
            entries.park(entry(1, first, reason = "first"))
            coroutineScope {
                val replace = async(Dispatchers.Default) {
                    entries.resolveAnywhere(subscription, ref, parking = first)
                    entries.park(entry(2, second, reason = "second"))
                }
                val amend = async(Dispatchers.Default) {
                    entries.applyRetrySpec(subscription, ref, SPEC, failedAt = first)
                }
                replace.await()
                amend.await()
            }
            val final = parked()
            final.fromVersion.assert().isEqualTo(2)
            final.failedAt.assert().isEqualTo(second)
            final.retrySpec.assert().isNull()
            entries.resolveAnywhere(subscription, ref)
        }

        val first = FAILED_AT
        val second = FAILED_AT + 50
        entries.park(entry(1, first, reason = "first")).changed.assert().isTrue()
        entries.resolveAnywhere(subscription, ref, parking = first).removedOrNull.assert().isNotNull()
        entries.park(
            entry(2, second, reason = "second")
                .copyWith(request = LedgerRequest.RETRY, recoverable = Recoverable.UNRECOVERABLE),
        ).changed.assert().isTrue()
        val standing = parked()
        entries.schedule(subscription, ref, 0, ParkedAggregate.NEVER, failedAt = first).changed.assert().isFalse()
        entries.claimRetry(subscription, ref, 0, first + 10, failedAt = first).changed.assert().isFalse()
        entries.takeRequest(subscription, ref, 0, failedAt = first).changed.assert().isFalse()
        entries.claimRequest(subscription, ref, 0, first + CLAIM, failedAt = first).changed.assert().isFalse()
        entries.restate(subscription, ref, 0, "stale", first, 5, first + 5, SPEC, Recoverable.RECOVERABLE, first)
            .changed.assert().isFalse()
        parked().assert().isEqualTo(standing)
    }

    @Test
    fun `adopting merges operator state, preserves claim TTL, handles earlier versions, and converges concurrently (#8961)`():
        Unit = runBlocking {
        val until = FAILED_AT + CLAIM
        val claimed = entry(5, FAILED_AT).copyWith(
            retries = 2,
            lastRetryAt = FAILED_AT + 10,
            retrySpec = SPEC,
            recoverable = Recoverable.UNRECOVERABLE,
            request = LedgerRequest.RETRY,
            nextAttemptAt = until,
            revision = 4,
            fromIncarnation = INCARNATION,
        )
        entries.adopt(claimed).changed.assert().isTrue()
        parked().assert().isEqualTo(claimed.at(0))
        entries.resolveAnywhere(subscription, ref)

        // Without a request, automatic schedule clears on adopt.
        val scheduled = entry(3, FAILED_AT + 5).copyWith(nextAttemptAt = FAILED_AT + CLAIM, revision = 2)
        entries.adopt(scheduled).changed.assert().isTrue()
        parked().assert().isEqualTo(scheduled.copyWith(nextAttemptAt = null, revision = 0))
        entries.resolveAnywhere(subscription, ref)

        // Equal/later merge + redundant no-op + earlier takeover with equal failedAt bump.
        entries.park(entry(2, FAILED_AT))
        entries.schedule(subscription, ref, 0, ParkedAggregate.NEVER)
        entries.adopt(entry(3, FAILED_AT + 10).copyWith(request = LedgerRequest.RETRY, nextAttemptAt = until))
            .changed.assert().isTrue()
        val withRequest = parked()
        withRequest.request.assert().isEqualTo(LedgerRequest.RETRY)
        withRequest.nextAttemptAt.assert().isEqualTo(until)

        entries.adopt(
            entry(2, FAILED_AT + 20)
                .copyWith(request = LedgerRequest.SKIP, recoverable = Recoverable.UNRECOVERABLE, retrySpec = SPEC),
        ).changed.assert().isTrue()
        val withMeta = parked()
        withMeta.request.assert().isEqualTo(LedgerRequest.RETRY)
        withMeta.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        withMeta.retrySpec.assert().isEqualTo(SPEC)

        entries.adopt(entry(4, FAILED_AT + 30).copyWith(recoverable = Recoverable.RECOVERABLE, retrySpec = SPEC))
            .changed.assert().isFalse()
        parked().assert().isEqualTo(withMeta)

        entries.adopt(entry(1, FAILED_AT, reason = "earliest").copyWith(retries = 4, lastRetryAt = FAILED_AT - 50))
            .changed.assert().isTrue()
        val earliest = parked()
        earliest.fromVersion.assert().isEqualTo(1)
        earliest.failedAt.assert().isEqualTo(FAILED_AT + 1)
        earliest.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        earliest.retrySpec.assert().isEqualTo(SPEC)
        earliest.request.assert().isNull()
        entries.resolveAnywhere(subscription, ref)
    }

    @Test
    fun `concurrent disjoint adoptions merge all operator fields atomically (#8961)`(): Unit = runBlocking {
        repeat(RACES) { race ->
            val failedAt = FAILED_AT + race * 100
            val base = entry(2, failedAt)
            val candidates = listOf(
                base.copyWith(request = LedgerRequest.RETRY, nextAttemptAt = failedAt + CLAIM),
                base.copyWith(recoverable = Recoverable.UNRECOVERABLE),
                base.copyWith(retrySpec = SPEC),
            )
            coroutineScope {
                candidates.map { candidate -> async(Dispatchers.Default) { entries.adopt(candidate) } }.awaitAll()
            }
            val merged = parked()
            merged.request.assert().isEqualTo(LedgerRequest.RETRY)
            merged.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            merged.retrySpec.assert().isEqualTo(SPEC)
            entries.resolveAnywhere(subscription, ref)
        }
    }

    @Test
    fun `adopting preserves unknownRequest and unknownRecoverable across equal and earlier versions`(): Unit =
        runBlocking {
            val until = FAILED_AT + CLAIM
            // Standing entry carries both an unrecognized request and an unrecognized recoverability mark.
            val future = entry(5, FAILED_AT + 10, reason = "future").copyWith(
                unknownRequest = LATER_REQUEST,
                unknownRecoverable = LATER_MARK,
                nextAttemptAt = until,
            )
            entries.adopt(future).changed.assert().isTrue()
            parked().assert().isEqualTo(future)

            // Equal/later adoption with known request and known recoverable must NOT overwrite either unknown value.
            val knownIncoming = entry(5, FAILED_AT + 20).copyWith(
                request = LedgerRequest.SKIP,
                recoverable = Recoverable.RECOVERABLE,
                retrySpec = SPEC,
                nextAttemptAt = until + 1,
            )
            entries.adopt(knownIncoming).changed.assert().isTrue()
            val afterKnown = parked()
            afterKnown.request.assert().isNull()
            afterKnown.unknownRequest.assert().isEqualTo(LATER_REQUEST)
            afterKnown.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            afterKnown.unknownRecoverable.assert().isEqualTo(LATER_MARK)
            afterKnown.retrySpec.assert().isEqualTo(SPEC)
            afterKnown.nextAttemptAt.assert().isEqualTo(until)

            // Earlier unset adoption keeps the standing unknownRecoverable while clearing the standing request.
            entries.adopt(entry(3, FAILED_AT + 30, reason = "earlier-unset")).changed.assert().isTrue()
            val afterEarlierUnset = parked()
            afterEarlierUnset.fromVersion.assert().isEqualTo(3)
            afterEarlierUnset.unknownRequest.assert().isNull()
            afterEarlierUnset.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            afterEarlierUnset.unknownRecoverable.assert().isEqualTo(LATER_MARK)
            entries.resolveAnywhere(subscription, ref)

            // Adopting an unknownRecoverable onto an unset standing entry takes the unknown mark.
            entries.park(entry(4, FAILED_AT))
            entries.adopt(entry(4, FAILED_AT + 1).copyWith(unknownRecoverable = LATER_MARK)).changed.assert().isTrue()
            parked().let {
                it.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
                it.unknownRecoverable.assert().isEqualTo(LATER_MARK)
            }

            // Explicit MarkRecoverable replaces unknownRecoverable; TakeRequest settles unknownRequest.
            entries.markRecoverable(subscription, ref, Recoverable.RECOVERABLE).afterOrNull!!.let {
                it.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
                it.unknownRecoverable.assert().isNull()
            }
            entries.adopt(entry(2, FAILED_AT + 5).copyWith(unknownRequest = LATER_REQUEST, nextAttemptAt = until))
                .changed.assert().isTrue()
            entries.takeRequest(subscription, ref, parked().revision).afterOrNull!!.unknownRequest.assert().isNull()
        }

    private companion object {
        const val INCARNATION = "5b6f1e0c-7a2e-4c1a-9d8e-2f4b6c8a0e1d"
        const val CONTEXT = "ledger-parking"
        const val FAILED_AT = 1_700_000_000_000L
        const val RACES = 20
        const val CLAIM = 120_000L
        const val LATER_REQUEST = "later-request"
        const val LATER_MARK = "later-mark"
        val SPEC = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.minutes, claimTtl = 2.minutes)
    }
}
