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
import me.ahoo.wow.spi.ledger.ParkingToken
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenAsRead
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.ledger.tokenInPartitionAsRead
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * The parking rules [ParkedAggregates] enforces over every [FailureLedger] backend: `parkingId` token fencing,
 * request ownership across reparks and re-homes (including when the clock stands still or steps back), claimed
 * requests, holds racing resolves, adoption merging (including unrecognized future requests and recoverability marks),
 * and concurrent races; and, as [FailureLedgerRemainsSpec], what an entry keeps besides its parking or once it ended.
 * A backend's test extends it and supplies a ledger from [createLedger].
 */
@WowSpi
abstract class FailureLedgerParkingSpec : FailureLedgerRemainsSpec() {
    /** A ledger. Ledgers may share storage: each test uses subscriptions of its own. */
    abstract override fun createLedger(): FailureLedger

    private val subscription = SubscriptionId(CONTEXT, "sub-" + UUID.randomUUID())
    private val ref: AggregateRef = AggregateType(CONTEXT, "order").ref("tenant", "a")
    private val ledger: FailureLedger by lazy { createLedger() }
    private val entries: ParkedAggregates by lazy { ParkedAggregates(ledger) }

    private fun entry(
        fromVersion: Int,
        failedAt: Long,
        partition: Int = 0,
        reason: String = "failed",
        parkingId: String = "park-${UUID.randomUUID()}",
    ) = ParkedAggregate.of(subscription, ref, partition, fromVersion, reason, failedAt, parkingId = parkingId)

    private suspend fun parked(): ParkedAggregate = checkNotNull(ledger.parked(subscription, ref))

    @Test
    fun `an operator's mark, retry spec or request should apply only to the parking token it names`(): Unit =
        runBlocking {
            val first = entry(5, FAILED_AT)
            entries.park(first)
            val other = first.copyWith(parkingId = "other-parking-id").token
            val actions: List<suspend (ParkingToken) -> ParkedAggregate?> = listOf(
                { entries.markRecoverable(it, Recoverable.UNRECOVERABLE).afterOrNull },
                { entries.applyRetrySpec(it, SPEC).afterOrNull },
                { entries.request(it, LedgerRequest.SKIP).afterOrNull },
            )
            actions.forEach { action ->
                val before = parked()
                action(other).assert().isNull()
                parked().assert().isEqualTo(before)
                action(first.token)!!.revision.assert().isEqualTo(before.revision + 1)
            }
            parked().recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            parked().retrySpec.assert().isEqualTo(SPEC)
            parked().request.assert().isEqualTo(LedgerRequest.SKIP)
        }

    @Test
    fun `an entry should keep the incarnation of the topic it was parked in, and one parked without it reads none`():
        Unit = runBlocking {
        val first = entry(5, FAILED_AT).copyWith(fromPosition = 40, fromIncarnation = INCARNATION)
        entries.park(first).changed.assert().isTrue()
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        ledger.list(subscription).single().fromIncarnation.assert().isEqualTo(INCARNATION)
        entries.applyRetrySpec(first.token, SPEC)
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)

        val second = entry(3, FAILED_AT + 1).copyWith(fromPosition = 30)
        entries.repark(first.token, second).changed.assert().isTrue()
        parked().fromIncarnation.assert().isNull()

        val third = entry(3, FAILED_AT + 2).copyWith(fromPosition = 31, fromIncarnation = INCARNATION)
        entries.repark(second.token, third).changed.assert().isTrue()
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        entries.resolve(third.token).removedOrNull!!.fromIncarnation.assert().isEqualTo(INCARNATION)

        entries.park(entry(4, FAILED_AT + 3)).changed.assert().isTrue()
        parked().fromIncarnation.assert().isNull()
    }

    @Test
    fun `a skip racing a repark should never be left on the parking the repark made`(): Unit = runBlocking {
        repeat(RACES) { race ->
            val firstTime = FAILED_AT + race * 100
            val first = entry(5, firstTime)
            val reparked = entry(6, firstTime, reason = "failed again")
            entries.park(first)
            coroutineScope {
                listOf(
                    async(Dispatchers.Default) { entries.repark(first.token, reparked) },
                    async(Dispatchers.Default) { entries.request(first.token, LedgerRequest.SKIP) },
                ).awaitAll()
            }
            parked().parkingId.assert().isEqualTo(reparked.parkingId)
            parked().failedAt.assert().isEqualTo(firstTime + 1)
            parked().request.assert().isNull()
            entries.resolve(parked().token)
        }
    }

    @Test
    fun `a request should be cleared by a park or repark with a new parkingId, and kept by a re-home`(): Unit =
        runBlocking {
            val first = entry(5, FAILED_AT, partition = 1)
            entries.park(first)
            entries.request(first.token, LedgerRequest.RETRY)

            // Re-home preserves parkingId, failedAt, and operator request.
            entries.repark(first.tokenInPartition, first.copyWith(partition = 3)).changed.assert().isTrue()
            parked().partition.assert().isEqualTo(3)
            parked().parkingId.assert().isEqualTo(first.parkingId)
            parked().failedAt.assert().isEqualTo(FAILED_AT)
            parked().request.assert().isEqualTo(LedgerRequest.RETRY)

            // Earlier version with a new parkingId clears request and advances failedAt monotonically.
            val earlier = entry(2, FAILED_AT - 10, partition = 3)
            entries.park(earlier).changed.assert().isTrue()
            parked().parkingId.assert().isEqualTo(earlier.parkingId)
            parked().failedAt.assert().isEqualTo(FAILED_AT + 1)
            parked().request.assert().isNull()

            entries.request(earlier.token, LedgerRequest.SKIP)
            val again = entry(4, FAILED_AT - 10, partition = 3)
            entries.repark(earlier.tokenInPartition, again).changed.assert().isTrue()
            parked().parkingId.assert().isEqualTo(again.parkingId)
            parked().request.assert().isNull()
            parked().failedAt.assert().isEqualTo(FAILED_AT + 2)
        }

    @Test
    fun `a claimed request stays on its entry until claim lapses, and only one of two owners claims it`(): Unit =
        runBlocking {
            val first = entry(5, FAILED_AT)
            entries.park(first)
            val requested = entries.request(first.token, LedgerRequest.SKIP).afterOrNull!!
            val until = FAILED_AT + CLAIM
            val claimed = entries.claimRequest(requested.tokenAsRead, until).afterOrNull!!
            claimed.assert().isEqualTo(requested.copyWith(nextAttemptAt = until, revision = requested.revision + 1))
            ledger.due(subscription, listOf(0), until - 1).assert().isEmpty()
            ledger.due(subscription, listOf(0), until).assert().containsExactly(claimed)
            entries.claimRequest(requested.tokenAsRead, until + 1).afterOrNull.assert().isNull()
            entries.resolve(claimed.tokenInPartition).removedOrNull.assert().isNotNull()

            repeat(RACES) { race ->
                val failedAt = FAILED_AT + race * 100
                val current = entry(5, failedAt)
                entries.park(current)
                val req = entries.request(current.token, LedgerRequest.RETRY).afterOrNull!!
                val claims = coroutineScope {
                    (1..2).map { owner ->
                        async(Dispatchers.Default) {
                            entries.claimRequest(req.tokenAsRead, failedAt + owner).afterOrNull
                        }
                    }.awaitAll()
                }.filterNotNull()
                claims.size.assert().isEqualTo(1)
                parked().assert().isEqualTo(claims.single())
                entries.resolve(current.token)
            }
        }

    @Test
    fun `a retry's resolve or repark naming its parking token acts only while the entry is that parking`(): Unit =
        runBlocking {
            val first = entry(1, FAILED_AT)
            entries.park(first)
            val second = entry(1, FAILED_AT, reason = "rejected again")
            entries.repark(first.token, second).changed.assert().isTrue()
            val anew = parked()

            entries.resolve(first.tokenInPartition).removedOrNull.assert().isNull()
            entries.repark(first.token, entry(2, FAILED_AT + 2, reason = "failed again")).changed.assert().isFalse()
            parked().assert().isEqualTo(anew)

            entries.markRecoverable(second.token, Recoverable.UNRECOVERABLE)
            entries.repark(second.token, second.copyWith(reason = "same parking advanced")).changed.assert().isTrue()
            entries.resolve(second.tokenInPartition).removedOrNull!!.parkingId
                .assert().isEqualTo(second.parkingId)
            ledger.parked(subscription, ref).assert().isNull()
        }

    @Test
    fun `a hold voids a resolve at a prior revision and races cleanly with resolve (#10760)`(): Unit = runBlocking {
        ledger.hold(subscription, ref, through = 7L).assert().isFalse()
        val first = entry(1, FAILED_AT)
        entries.park(first)
        val requested = entries.request(first.token, LedgerRequest.RETRY).afterOrNull!!
        entries.claimRequest(requested.tokenAsRead, FAILED_AT + CLAIM)
        val read = parked()

        ledger.hold(subscription, ref, through = 7L).assert().isTrue()
        val held = parked()
        held.assert().isEqualTo(read.at(read.revision + 1).copyWith(heldThrough = 7L))

        entries.resolve(read.tokenInPartitionAsRead).removedOrNull.assert().isNull()
        entries.resolve(held.token.inPartition(1).atRevision(held.revision)).removedOrNull.assert().isNull()
        entries.resolve(held.copyWith(parkingId = "other").tokenInPartitionAsRead).removedOrNull.assert().isNull()
        entries.resolve(held.tokenInPartitionAsRead).removedOrNull.assert().isEqualTo(held)

        repeat(RACES) {
            val current = entry(1, FAILED_AT)
            entries.park(current)
            val (resolved, didHold) = coroutineScope {
                val resolve = async(Dispatchers.Default) {
                    entries.resolve(current.tokenInPartitionAsRead).removedOrNull
                }
                val hold = async(Dispatchers.Default) { ledger.hold(subscription, ref, through = 7L) }
                resolve.await() to hold.await()
            }
            (resolved == null).assert().isEqualTo(didHold)
            if (didHold) {
                parked().revision.assert().isEqualTo(1L)
                entries.resolve(current.token)
            } else {
                ledger.parked(subscription, ref).assert().isNull()
            }
        }
    }

    @Test
    fun `a retry's resolve racing a park anew never removes the new parking, even at equal failedAt (#8988)`():
        Unit = runBlocking {
        repeat(RACES) { race ->
            val ts = FAILED_AT + race * 100
            val first = entry(1, ts)
            val second = entry(1, ts, reason = "rejected again")
            entries.park(first)
            val (resolved, anew) = coroutineScope {
                val resolve = async(Dispatchers.Default) {
                    entries.resolve(first.tokenInPartition).removedOrNull
                }
                val repark = async(Dispatchers.Default) {
                    entries.repark(first.token, second).changed
                }
                resolve.await() to repark.await()
            }
            if (resolved != null) {
                anew.assert().isFalse()
                ledger.parked(subscription, ref).assert().isNull()
            } else {
                anew.assert().isTrue()
                parked().parkingId.assert().isEqualTo(second.parkingId)
                entries.resolve(second.token)
            }
        }

        // Merging an earlier version at equal failedAt replaces parkingId, advances failedAt, and clears request.
        val later = entry(5, FAILED_AT, reason = "later")
        val earlier = entry(2, FAILED_AT, reason = "earlier")
        entries.park(later)
        entries.request(later.token, LedgerRequest.SKIP)
        entries.park(earlier).changed.assert().isTrue()
        val merged = parked()
        merged.fromVersion.assert().isEqualTo(2)
        merged.failedAt.assert().isEqualTo(FAILED_AT + 1)
        merged.parkingId.assert().isEqualTo(earlier.parkingId)
        merged.request.assert().isNull()
        entries.resolve(later.tokenInPartition).removedOrNull.assert().isNull()
        entries.resolve(later.token).removedOrNull.assert().isNull()
        entries.repark(later.token, entry(6, FAILED_AT + 10)).changed.assert().isFalse()
        entries.request(later.token, LedgerRequest.SKIP).afterOrNull.assert().isNull()
    }

    @Test
    fun `applyRetrySpec and revision ops naming a parking never land on a resolved and reparked entry at rev 0 (#8969, #9385)`():
        Unit = runBlocking {
        repeat(RACES) { race ->
            val ts = FAILED_AT + race * 100
            val first = entry(1, ts, reason = "first")
            val second = entry(2, ts, reason = "second")
            entries.park(first)
            coroutineScope {
                val replace = async(Dispatchers.Default) {
                    entries.resolve(first.token)
                    entries.park(second)
                }
                val amend = async(Dispatchers.Default) {
                    entries.applyRetrySpec(first.token, SPEC)
                }
                replace.await()
                amend.await()
            }
            val final = parked()
            final.fromVersion.assert().isEqualTo(2)
            final.parkingId.assert().isEqualTo(second.parkingId)
            final.retrySpec.assert().isNull()
            entries.resolve(second.token)
        }

        val first = entry(1, FAILED_AT, reason = "first")
        val second = entry(2, FAILED_AT, reason = "second")
            .copyWith(request = LedgerRequest.RETRY, recoverable = Recoverable.UNRECOVERABLE)
        entries.park(first).changed.assert().isTrue()
        entries.resolve(first.token).removedOrNull.assert().isNotNull()
        entries.park(second).changed.assert().isTrue()
        val standing = parked()
        entries.schedule(first.tokenAsRead, ParkedAggregate.NEVER).changed.assert().isFalse()
        entries.claimRetry(first.tokenAsRead, FAILED_AT + 10).changed.assert().isFalse()
        entries.countRetry(first.token, FAILED_AT + 10, FAILED_AT + 11).changed.assert().isFalse()
        entries.takeRequest(first.tokenAsRead).changed.assert().isFalse()
        entries.claimRequest(first.tokenAsRead, FAILED_AT + CLAIM).changed.assert().isFalse()
        entries.restate(first.tokenAsRead, "stale", FAILED_AT, 5, FAILED_AT + 5, SPEC, Recoverable.RECOVERABLE)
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
        entries.resolve(claimed.token)

        // Without a request, automatic schedule clears on adopt.
        val scheduled = entry(3, FAILED_AT + 5).copyWith(nextAttemptAt = FAILED_AT + CLAIM, revision = 2)
        entries.adopt(scheduled).changed.assert().isTrue()
        parked().assert().isEqualTo(scheduled.copyWith(nextAttemptAt = null, revision = 0))
        entries.resolve(scheduled.token)

        // Equal/later merge + redundant no-op + earlier takeover advancing failedAt monotonically.
        val standing = entry(2, FAILED_AT)
        entries.park(standing)
        entries.schedule(standing.tokenAsRead, ParkedAggregate.NEVER)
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

        val incomingEarliest = entry(1, FAILED_AT, reason = "earliest")
            .copyWith(retries = 4, lastRetryAt = FAILED_AT - 50)
        entries.adopt(incomingEarliest).changed.assert().isTrue()
        val earliest = parked()
        earliest.fromVersion.assert().isEqualTo(1)
        earliest.failedAt.assert().isEqualTo(FAILED_AT + 1)
        earliest.parkingId.assert().isEqualTo(incomingEarliest.parkingId)
        earliest.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        earliest.retrySpec.assert().isEqualTo(SPEC)
        earliest.request.assert().isNull()
        entries.resolve(earliest.token)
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
            entries.resolve(merged.token)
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
            entries.resolve(afterEarlierUnset.token)

            // Adopting an unknownRecoverable onto an unset standing entry takes the unknown mark.
            val base = entry(4, FAILED_AT)
            entries.park(base)
            entries.adopt(entry(4, FAILED_AT + 1).copyWith(unknownRecoverable = LATER_MARK)).changed.assert().isTrue()
            parked().let {
                it.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
                it.unknownRecoverable.assert().isEqualTo(LATER_MARK)
            }

            // Explicit MarkRecoverable replaces unknownRecoverable; TakeRequest settles unknownRequest.
            entries.markRecoverable(base.token, Recoverable.RECOVERABLE).afterOrNull!!.let {
                it.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
                it.unknownRecoverable.assert().isNull()
            }
            val earlierUnknown = entry(2, FAILED_AT + 5).copyWith(unknownRequest = LATER_REQUEST, nextAttemptAt = until)
            entries.adopt(earlierUnknown).changed.assert().isTrue()
            entries.takeRequest(parked().tokenAsRead).afterOrNull!!.unknownRequest.assert().isNull()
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
