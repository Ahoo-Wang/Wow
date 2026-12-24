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
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * The parking an operator acts on, part of the [FailureLedger] contract every backend passes: an operator's mark, retry
 * spec or request applies only to the parking it names by its failure time, checked in the ledger's own write, and a
 * request belongs to the parking it was made for, so a park or a repark of another failure time clears it; one the
 * owner claims stays on its entry until what it asks settles it, the entry not due before the claim lapses. A
 * backend's test extends it and supplies a ledger from [createLedger].
 */
@WowSpi
abstract class FailureLedgerParkingSpec {
    /** A ledger. Ledgers may share storage: each test uses subscriptions of its own. */
    protected abstract fun createLedger(): FailureLedger

    private val subscription = SubscriptionId(CONTEXT, "sub-" + UUID.randomUUID())
    private val ref: AggregateRef = AggregateType(CONTEXT, "order").ref("tenant", "a")
    private val ledger: FailureLedger by lazy { createLedger() }

    private fun entry(fromVersion: Int, failedAt: Long, partition: Int = 0, reason: String = "failed") =
        ParkedAggregate(subscription, ref, partition, fromVersion, reason, failedAt)

    private suspend fun parked(): ParkedAggregate = checkNotNull(ledger.parked(subscription, ref))

    @Test
    fun `an operator's mark, retry spec or request should apply only to the parking it names`(): Unit = runBlocking {
        ledger.park(entry(5, FAILED_AT))
        val other = FAILED_AT + 1
        val amendments = listOf<(Long?) -> ParkedAmendment>(
            { ParkedAmendment.MarkRecoverable(Recoverable.UNRECOVERABLE, it) },
            { ParkedAmendment.ApplyRetrySpec(SPEC, it) },
            { ParkedAmendment.Request(LedgerRequest.SKIP, it) },
        )
        amendments.forEach { amendment ->
            val before = parked()
            ledger.amend(subscription, ref, amendment(other)).assert().isNull()
            parked().assert().isEqualTo(before)
            ledger.amend(subscription, ref, amendment(FAILED_AT))!!.revision.assert().isEqualTo(before.revision + 1)
            // Null names no parking: whichever is there.
            ledger.amend(subscription, ref, amendment(null))!!.revision.assert().isEqualTo(before.revision + 2)
        }
        parked().recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        parked().retrySpec.assert().isEqualTo(SPEC)
        parked().request.assert().isEqualTo(LedgerRequest.SKIP)
    }

    @Test
    fun `an entry should keep the incarnation of the topic it was parked in, and one parked without it reads none`():
        Unit = runBlocking {
        // An entry of a topic: its position is of one incarnation of the topic, the topic's id on Kafka.
        val parked = entry(5, FAILED_AT).copyWith(fromPosition = 40, fromIncarnation = INCARNATION)
        ledger.park(parked).assert().isTrue()
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        ledger.list(subscription).single().fromIncarnation.assert().isEqualTo(INCARNATION)
        // An operator's amendment keeps it.
        ledger.amend(subscription, ref, ParkedAmendment.ApplyRetrySpec(SPEC, FAILED_AT))
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        // A repark writes it as it writes the position: none, for an entry of a source that tells no incarnation.
        ledger.repark(entry(3, FAILED_AT + 1).copyWith(fromPosition = 30)).assert().isTrue()
        parked().fromIncarnation.assert().isNull()
        ledger.repark(
            entry(3, FAILED_AT + 2).copyWith(fromPosition = 31, fromIncarnation = INCARNATION)
        ).assert().isTrue()
        parked().fromIncarnation.assert().isEqualTo(INCARNATION)
        ledger.resolveAnywhere(subscription, ref)!!.fromIncarnation.assert().isEqualTo(INCARNATION)
        // Parked anew after its resolve, by a source that tells none.
        ledger.park(entry(4, FAILED_AT + 3)).assert().isTrue()
        parked().fromIncarnation.assert().isNull()
    }

    @Test
    fun `a skip asked of a parking a repark replaced should be refused in the ledger's write`(): Unit = runBlocking {
        ledger.park(entry(5, FAILED_AT))
        val seen = parked()
        // A retry failed again meanwhile: the aggregate is parked anew, at another time.
        ledger.repark(entry(7, FAILED_AT + 10, reason = "failed again")).assert().isTrue()

        ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, seen.failedAt)).assert().isNull()

        parked().request.assert().isNull()
        ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, FAILED_AT + 10))!!
            .request.assert().isEqualTo(LedgerRequest.SKIP)
    }

    @Test
    fun `a skip racing a repark should never be left on the parking the repark made`(): Unit = runBlocking {
        repeat(RACES) { race ->
            val first = FAILED_AT + race * 100
            ledger.park(entry(5, first))
            coroutineScope {
                listOf(
                    async(Dispatchers.Default) { ledger.repark(entry(6, first + 1, reason = "failed again")) },
                    async(Dispatchers.Default) {
                        ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, first))
                    },
                ).awaitAll()
            }
            // Before the repark, the request was made for the parking it replaced, and cleared; after, refused.
            parked().failedAt.assert().isEqualTo(first + 1)
            parked().request.assert().isNull()
            ledger.resolveAnywhere(subscription, ref)
        }
    }

    @Test
    fun `a request should be cleared by a park or repark of another failure time, and kept by a re-home`(): Unit =
        runBlocking {
            ledger.park(entry(5, FAILED_AT, partition = 1))
            ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.RETRY, FAILED_AT))

            // Re-homed to another partition after the source gained some: the same parking, the request stays.
            ledger.repark(entry(5, FAILED_AT, partition = 3), from = 1).assert().isTrue()
            parked().partition.assert().isEqualTo(3)
            parked().request.assert().isEqualTo(LedgerRequest.RETRY)

            // Parked from an earlier version, at another time: another parking, the request goes.
            ledger.park(entry(2, FAILED_AT + 20, partition = 3)).assert().isTrue()
            parked().request.assert().isNull()

            ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, FAILED_AT + 20))
            ledger.repark(entry(4, FAILED_AT + 30, partition = 3), from = 3).assert().isTrue()
            parked().request.assert().isNull()
            parked().failedAt.assert().isEqualTo(FAILED_AT + 30)
        }

    @Test
    fun `a claimed request should stay on its entry, which a due read passes over until the claim lapses`(): Unit =
        runBlocking {
            ledger.park(entry(5, FAILED_AT))
            val requested = ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, FAILED_AT))!!
            val until = FAILED_AT + CLAIM

            val claimed = ledger.amend(subscription, ref, ParkedAmendment.ClaimRequest(requested.revision, until))!!

            claimed.assert().isEqualTo(requested.copyWith(nextAttemptAt = until, revision = requested.revision + 1))
            parked().assert().isEqualTo(claimed)
            ledger.due(subscription, listOf(0), until - 1).assert().isEmpty()
            ledger.due(subscription, listOf(0), until).assert().containsExactly(claimed)
            // Read before it was claimed: claims nothing.
            ledger.amend(subscription, ref, ParkedAmendment.ClaimRequest(requested.revision, until + 1))
                .assert().isNull()
            parked().assert().isEqualTo(claimed)
        }

    @Test
    fun `of two owners' claims of a request read at one revision, one should apply`(): Unit = runBlocking {
        repeat(RACES) { race ->
            val failedAt = FAILED_AT + race * 100
            ledger.park(entry(5, failedAt))
            val requested = ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.RETRY, failedAt))!!
            val claims = coroutineScope {
                (1..2).map { owner ->
                    async(Dispatchers.Default) {
                        val claim = ParkedAmendment.ClaimRequest(requested.revision, failedAt + owner)
                        ledger.amend(subscription, ref, claim)
                    }
                }.awaitAll()
            }
            val applied = claims.filterNotNull()
            applied.size.assert().isEqualTo(1)
            parked().assert().isEqualTo(applied.single())
            ledger.resolveAnywhere(subscription, ref)
        }
    }

    @Test
    fun `what a claimed request asks should settle it, and a repark of another failure time clear it`(): Unit =
        runBlocking {
            // A skip, or a retry that handles what is parked, resolves the entry, and the request with it.
            ledger.park(entry(5, FAILED_AT))
            var requested = ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, FAILED_AT))!!
            ledger.amend(subscription, ref, ParkedAmendment.ClaimRequest(requested.revision, FAILED_AT + CLAIM))!!
            ledger.resolve(subscription, ref, 0).assert().isNotNull()
            ledger.parked(subscription, ref).assert().isNull()

            // A retry that fails again parks the aggregate anew: another parking, without the request or its claim.
            ledger.park(entry(5, FAILED_AT + 10))
            requested = ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.RETRY, FAILED_AT + 10))!!
            ledger.amend(subscription, ref, ParkedAmendment.ClaimRequest(requested.revision, FAILED_AT + CLAIM))!!
            ledger.repark(entry(6, FAILED_AT + 20, reason = "failed again")).assert().isTrue()
            parked().request.assert().isNull()
            parked().nextAttemptAt.assert().isNull()
            parked().failedAt.assert().isEqualTo(FAILED_AT + 20)
        }

    @Test
    fun `a retry's resolve or repark naming its parking should act only while the entry is that parking`(): Unit =
        runBlocking {
            ledger.park(entry(1, FAILED_AT))
            // A rejection read on another node while the retry ran parked the aggregate anew, at a later failure time.
            ledger.repark(entry(1, FAILED_AT + 1, reason = "rejected again"), parking = FAILED_AT).assert().isTrue()
            val anew = parked()

            ledger.resolve(subscription, ref, 0, parking = FAILED_AT).assert().isNull()
            ledger.repark(entry(2, FAILED_AT + 2, reason = "failed again"), parking = FAILED_AT).assert().isFalse()
            parked().assert().isEqualTo(anew)

            // An operator's amendment keeps the failure time: the parking it names is still the one there.
            ledger.amend(subscription, ref, ParkedAmendment.MarkRecoverable(Recoverable.UNRECOVERABLE, null))
            ledger.repark(entry(1, FAILED_AT + 1), parking = FAILED_AT + 1).assert().isTrue()
            ledger.resolve(subscription, ref, 0, parking = FAILED_AT + 1)!!.failedAt.assert().isEqualTo(FAILED_AT + 1)
            ledger.parked(subscription, ref).assert().isNull()

            // Null names no parking: whichever is there.
            ledger.park(entry(1, FAILED_AT + 5))
            ledger.repark(entry(2, FAILED_AT + 6), parking = null).assert().isTrue()
            ledger.resolve(subscription, ref, 0, parking = null)!!.failedAt.assert().isEqualTo(FAILED_AT + 6)
        }

    @Test
    fun `a hold should change the revision alone, and void a resolve at the one read before it (#10760)`(): Unit =
        runBlocking {
            ledger.amend(subscription, ref, ParkedAmendment.Hold).assert().isNull()
            ledger.park(entry(1, FAILED_AT))
            ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.RETRY, FAILED_AT))
            ledger.amend(subscription, ref, ParkedAmendment.ClaimRequest(1, FAILED_AT + CLAIM, FAILED_AT))
            val read = parked()

            val held = ledger.amend(subscription, ref, ParkedAmendment.Hold)
            held.assert().isEqualTo(read.at(read.revision + 1))
            parked().assert().isEqualTo(held)

            ledger.resolve(subscription, ref, 0, FAILED_AT, read.revision).assert().isNull()
            ledger.resolve(subscription, ref, 1, FAILED_AT, read.revision + 1).assert().isNull()
            ledger.resolve(subscription, ref, 0, FAILED_AT + 1, read.revision + 1).assert().isNull()
            parked().assert().isEqualTo(held)
            ledger.resolve(subscription, ref, 0, FAILED_AT, read.revision + 1).assert().isEqualTo(held)
            ledger.parked(subscription, ref).assert().isNull()
        }

    @Test
    fun `a hold racing a retry's resolve should find the parking gone, or void the resolve (#10760)`(): Unit =
        runBlocking {
            repeat(RACES) {
                ledger.park(entry(1, FAILED_AT))
                val (resolved, held) = coroutineScope {
                    val resolve = async(Dispatchers.Default) { ledger.resolve(subscription, ref, 0, FAILED_AT, 0) }
                    val hold = async(Dispatchers.Default) { ledger.amend(subscription, ref, ParkedAmendment.Hold) }
                    resolve.await() to hold.await()
                }
                (resolved == null).assert().isEqualTo(held != null)
                ledger.parked(subscription, ref).assert().isEqualTo(held)
                ledger.resolveAnywhere(subscription, ref)
            }
        }

    @Test
    fun `a retry's resolve racing a park anew of its parking should never remove the new one`(): Unit = runBlocking {
        repeat(RACES) { race ->
            val first = FAILED_AT + race * 100
            ledger.park(entry(1, first))
            val (resolved, anew) = coroutineScope {
                val resolve = async(Dispatchers.Default) { ledger.resolve(subscription, ref, 0, parking = first) }
                val repark = async(Dispatchers.Default) {
                    ledger.repark(entry(1, first + 1, reason = "rejected again"), parking = first)
                }
                resolve.await() to repark.await()
            }
            // One of the two wins: the resolve removed the parking it named, or the new one stands.
            if (resolved != null) {
                anew.assert().isFalse()
                ledger.parked(subscription, ref).assert().isNull()
            } else {
                anew.assert().isTrue()
                parked().failedAt.assert().isEqualTo(first + 1)
                ledger.resolveAnywhere(subscription, ref)
            }
        }
    }

    @Test
    fun `resolveAnywhere naming a parking should remove only that parking (#8949)`(): Unit = runBlocking {
        ledger.park(entry(3, FAILED_AT, partition = 2))
        ledger.resolveAnywhere(subscription, ref, parking = FAILED_AT + 1).assert().isNull()
        parked().failedAt.assert().isEqualTo(FAILED_AT)
        ledger.resolveAnywhere(subscription, ref, parking = FAILED_AT)!!.failedAt.assert().isEqualTo(FAILED_AT)
        ledger.parked(subscription, ref).assert().isNull()
        // Null names no parking: resolves whichever stands, or null when not parked.
        ledger.resolveAnywhere(subscription, ref, parking = FAILED_AT).assert().isNull()
        ledger.park(entry(4, FAILED_AT + 5, partition = 3))
        ledger.resolveAnywhere(subscription, ref, parking = null)!!.failedAt.assert().isEqualTo(FAILED_AT + 5)
        ledger.parked(subscription, ref).assert().isNull()
    }

    @Test
    fun `parking an earlier version at the same failure time should advance failedAt and clear any request (#8988)`():
        Unit = runBlocking {
        ledger.park(entry(5, FAILED_AT, reason = "later"))
        ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, FAILED_AT))!!

        // Merging an earlier version with an equal failedAt produces a distinct parking and clears the request.
        ledger.park(entry(2, FAILED_AT, reason = "earlier")).assert().isTrue()
        val merged = parked()
        merged.fromVersion.assert().isEqualTo(2)
        merged.reason.assert().isEqualTo("earlier")
        merged.failedAt.assert().isEqualTo(FAILED_AT + 1)
        merged.request.assert().isNull()

        // Fences naming the replaced failure time cannot erase or overwrite the merged earlier entry.
        ledger.resolve(subscription, ref, 0, parking = FAILED_AT).assert().isNull()
        ledger.resolveAnywhere(subscription, ref, parking = FAILED_AT).assert().isNull()
        ledger.repark(entry(6, FAILED_AT + 10), parking = FAILED_AT).assert().isFalse()
        ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.SKIP, FAILED_AT)).assert().isNull()
        parked().assert().isEqualTo(merged)
    }

    @Test
    fun `applyRetrySpec racing a resolve and new park at revision 0 should never overwrite the new parking (#8969)`():
        Unit = runBlocking {
        repeat(RACES) { race ->
            val first = FAILED_AT + race * 100
            val second = first + 1
            ledger.park(entry(1, first, reason = "first"))
            coroutineScope {
                val replace = async(Dispatchers.Default) {
                    ledger.resolveAnywhere(subscription, ref, parking = first)
                    ledger.park(entry(2, second, reason = "second"))
                }
                val amend = async(Dispatchers.Default) {
                    ledger.amend(subscription, ref, ParkedAmendment.ApplyRetrySpec(SPEC, failedAt = first))
                }
                replace.await()
                amend.await()
            }
            // Regardless of interleaving, F2 must keep its version, reason, failedAt, and must not receive F1's spec.
            val final = parked()
            final.fromVersion.assert().isEqualTo(2)
            final.reason.assert().isEqualTo("second")
            final.failedAt.assert().isEqualTo(second)
            final.retrySpec.assert().isNull()
            ledger.resolveAnywhere(subscription, ref)
        }
    }

    @Test
    fun `revision amendments naming a parking must not land on a resolved and reparked entry at revision 0 (#9385)`():
        Unit = runBlocking {
        val first = FAILED_AT
        val second = FAILED_AT + 50
        ledger.park(entry(1, first, reason = "first")).assert().isTrue()
        ledger.resolveAnywhere(subscription, ref, parking = first).assert().isNotNull()
        ledger.park(
            entry(2, second, reason = "second")
                .copyWith(request = LedgerRequest.RETRY, recoverable = Recoverable.UNRECOVERABLE),
        ).assert().isTrue()
        val standing = parked()
        standing.revision.assert().isEqualTo(0)

        val stale = listOf(
            ParkedAmendment.Schedule(0, ParkedAggregate.NEVER, failedAt = first),
            ParkedAmendment.ClaimRetry(0, first + 10, failedAt = first),
            ParkedAmendment.TakeRequest(0, failedAt = first),
            ParkedAmendment.ClaimRequest(0, first + CLAIM, failedAt = first),
            ParkedAmendment.Restate(0, "stale", first, 5, first + 5, SPEC, Recoverable.RECOVERABLE, parking = first),
        )
        stale.forEach { ledger.amend(subscription, ref, it).assert().describedAs("$it must not match F2").isNull() }
        parked().assert().isEqualTo(standing)

        val scheduled = ledger.amend(subscription, ref, ParkedAmendment.Schedule(0, second + 100, second))!!
        scheduled.nextAttemptAt.assert().isEqualTo(second + 100)
        val claimedReq =
            ledger.amend(subscription, ref, ParkedAmendment.ClaimRequest(scheduled.revision, second + CLAIM, second))!!
        claimedReq.nextAttemptAt.assert().isEqualTo(second + CLAIM)
        val taken = ledger.amend(subscription, ref, ParkedAmendment.TakeRequest(claimedReq.revision, second))!!
        taken.request.assert().isNull()
        val claimedRetry =
            ledger.amend(subscription, ref, ParkedAmendment.ClaimRetry(taken.revision, second + 10, second))!!
        claimedRetry.retries.assert().isEqualTo(1)
        val restated = ledger.amend(
            subscription,
            ref,
            ParkedAmendment.Restate(
                claimedRetry.revision,
                "restated",
                second + 20,
                4,
                second + 15,
                SPEC,
                Recoverable.RECOVERABLE,
                second,
            ),
        )!!
        restated.failedAt.assert().isEqualTo(second + 20)
        restated.retries.assert().isEqualTo(4)
        restated.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
    }

    @Test
    fun `adopting a new entry should keep a claimed request's TTL and clear an automatic retry schedule (#8961)`():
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
        ledger.adopt(claimed).assert().isTrue()
        val stored = parked()
        stored.assert().isEqualTo(claimed.copyWith(revision = 0))
        ledger.due(subscription, listOf(0), until - 1).assert().isEmpty()
        ledger.due(subscription, listOf(0), until).assert().containsExactly(stored)
        ledger.resolveAnywhere(subscription, ref)

        // Without a request, the former member's automatic schedule is cleared so the adopting owner schedules anew.
        val scheduled = entry(3, FAILED_AT + 5).copyWith(
            retries = 1,
            lastRetryAt = FAILED_AT + 15,
            nextAttemptAt = FAILED_AT + CLAIM,
            revision = 2,
        )
        ledger.adopt(scheduled).assert().isTrue()
        parked().assert().isEqualTo(scheduled.copyWith(nextAttemptAt = null, revision = 0))
    }

    @Test
    fun `adopting into an equal or earlier entry should merge missing operator state and claim TTL (#8961)`():
        Unit = runBlocking {
        ledger.park(entry(2, FAILED_AT))
        val scheduled = ledger.amend(subscription, ref, ParkedAmendment.Schedule(0, ParkedAggregate.NEVER))!!
        val until = FAILED_AT + CLAIM

        // Equal/later entry carrying a claimed request merges the request and its claim TTL.
        val firstMember = entry(3, FAILED_AT + 10, reason = "member")
            .copyWith(request = LedgerRequest.RETRY, nextAttemptAt = until)
        ledger.adopt(firstMember).assert().isTrue()
        val withRequest = parked()
        withRequest.assert().isEqualTo(
            scheduled.copyWith(request = LedgerRequest.RETRY, nextAttemptAt = until, revision = scheduled.revision + 1),
        )
        ledger.due(subscription, listOf(0), until - 1).assert().isEmpty()
        ledger.due(subscription, listOf(0), until).assert().containsExactly(withRequest)

        // A second adoption carrying conflicting request + missing mark & spec keeps the standing request & claim TTL.
        val otherSpec = ParkedRetrySpec(maxRetries = 7, initialBackoff = 5.minutes, claimTtl = 3.minutes)
        val secondMember = entry(2, FAILED_AT + 20, reason = "member-2").copyWith(
            request = LedgerRequest.SKIP,
            nextAttemptAt = until + 100,
            recoverable = Recoverable.UNRECOVERABLE,
            retrySpec = SPEC,
        )
        ledger.adopt(secondMember).assert().isTrue()
        val withMeta = parked()
        withMeta.assert().isEqualTo(
            withRequest.copyWith(
                recoverable = Recoverable.UNRECOVERABLE,
                retrySpec = SPEC,
                revision = withRequest.revision + 1,
            ),
        )

        // When nothing is missing on the standing entry, equal/later adoption writes nothing and keeps its revision.
        val redundant = entry(4, FAILED_AT + 30)
            .copyWith(request = LedgerRequest.SKIP, recoverable = Recoverable.RECOVERABLE, retrySpec = otherSpec)
        ledger.adopt(redundant).assert().isFalse()
        parked().assert().isEqualTo(withMeta)
        ledger.resolveAnywhere(subscription, ref)

        // Adopting only recoverability or retrySpec when no request is present unschedules the standing entry.
        ledger.park(entry(2, FAILED_AT))
        ledger.amend(subscription, ref, ParkedAmendment.Schedule(0, ParkedAggregate.NEVER))!!
        ledger.adopt(entry(3, FAILED_AT + 1).copyWith(recoverable = Recoverable.UNRECOVERABLE)).assert().isTrue()
        parked().assert().isEqualTo(entry(2, FAILED_AT).copyWith(recoverable = Recoverable.UNRECOVERABLE, revision = 2))
        ledger.amend(subscription, ref, ParkedAmendment.Schedule(2, ParkedAggregate.NEVER))!!
        ledger.adopt(entry(2, FAILED_AT + 2).copyWith(retrySpec = SPEC)).assert().isTrue()
        parked().assert().isEqualTo(
            entry(2, FAILED_AT).copyWith(recoverable = Recoverable.UNRECOVERABLE, retrySpec = SPEC, revision = 4),
        )
    }

    @Test
    fun `adopting an earlier entry should keep its request, claim TTL, retry history, and advance equal failedAt (#8961)`():
        Unit = runBlocking {
        val otherSpec = ParkedRetrySpec(maxRetries = 7, initialBackoff = 5.minutes, claimTtl = 3.minutes)
        ledger.park(
            entry(5, FAILED_AT, reason = "later").copyWith(
                retries = 1,
                retrySpec = SPEC,
                recoverable = Recoverable.UNRECOVERABLE,
                request = LedgerRequest.SKIP,
                nextAttemptAt = FAILED_AT + CLAIM,
            ),
        )

        // Earlier unmarked entry with equal failedAt advances failedAt (#8988), clears later's request, falls back on mark/spec.
        ledger.adopt(
            entry(3, FAILED_AT, reason = "earlier-unmarked").copyWith(
                retries = 4,
                lastRetryAt = FAILED_AT - 50,
                nextAttemptAt = FAILED_AT + 999,
            ),
        ).assert().isTrue()
        parked().assert().isEqualTo(
            entry(3, FAILED_AT + 1, reason = "earlier-unmarked").copyWith(
                retries = 4,
                lastRetryAt = FAILED_AT - 50,
                retrySpec = SPEC,
                recoverable = Recoverable.UNRECOVERABLE,
                request = null,
                nextAttemptAt = null,
                revision = 1,
            ),
        )

        // Earlier marked entry with a claimed request takes over all its own fields including claim TTL and incarnation.
        val until = FAILED_AT + CLAIM * 2
        val earliest = entry(1, FAILED_AT + 10, partition = 2, reason = "earliest").copyWith(
            fromPosition = 42L,
            skipOnly = true,
            retries = 2,
            lastRetryAt = FAILED_AT + 5,
            retrySpec = otherSpec,
            recoverable = Recoverable.RECOVERABLE,
            request = LedgerRequest.RETRY,
            nextAttemptAt = until,
            fromIncarnation = INCARNATION,
        )
        ledger.adopt(earliest).assert().isTrue()
        parked().assert().isEqualTo(earliest.copyWith(revision = 2))
    }

    @Test
    fun `a request of a later version should be adopted with its claim, and settled by a request or a take (#10969)`():
        Unit = runBlocking {
        val until = FAILED_AT + CLAIM
        fun member(fromVersion: Int) = entry(fromVersion, FAILED_AT + 10, reason = "member")
            .copyWith(unknownRequest = LATER_REQUEST, nextAttemptAt = until)

        // Inserted as it is, its claim with it.
        ledger.adopt(member(5)).assert().isTrue()
        parked().assert().isEqualTo(member(5))

        // It is a request like any other: one another member carries does not replace it, nor is its claim overwritten.
        val known = member(5).copyWith(
            unknownRequest = null,
            request = LedgerRequest.SKIP,
            recoverable = Recoverable.RECOVERABLE,
            nextAttemptAt = until + 1,
        )
        ledger.adopt(known).assert().isTrue()
        parked().assert().isEqualTo(member(5).copyWith(recoverable = Recoverable.RECOVERABLE, revision = 1))

        // A request an operator leaves replaces it.
        val requested = ledger.amend(subscription, ref, ParkedAmendment.Request(LedgerRequest.RETRY))!!
        requested.request.assert().isEqualTo(LedgerRequest.RETRY)
        requested.unknownRequest.assert().isNull()
        parked().assert().isEqualTo(requested)

        // Adopted from an earlier version it takes the place of the standing request, and a take settles it.
        ledger.adopt(member(2)).assert().isTrue()
        parked().request.assert().isNull()
        parked().unknownRequest.assert().isEqualTo(LATER_REQUEST)
        parked().nextAttemptAt.assert().isEqualTo(until)
        val taken = ledger.amend(subscription, ref, ParkedAmendment.TakeRequest(parked().revision))!!
        taken.unknownRequest.assert().isNull()
        parked().assert().isEqualTo(taken)

        // An entry that stands without a request takes it from a later version, with its claim.
        ledger.adopt(member(4).copyWith(nextAttemptAt = until + 1)).assert().isTrue()
        parked().assert().isEqualTo(
            taken.copyWith(unknownRequest = LATER_REQUEST, nextAttemptAt = until + 1, revision = taken.revision + 1),
        )

        // Adopting an earlier version with no request clears the standing unknown request.
        ledger.adopt(entry(1, FAILED_AT + 20, reason = "earliest")).assert().isTrue()
        parked().fromVersion.assert().isEqualTo(1)
        parked().request.assert().isNull()
        parked().unknownRequest.assert().isNull()
    }

    @Test
    fun `concurrent adoptions of disjoint operator state at the same version should merge all fields atomically (#8961)`():
        Unit = runBlocking {
        repeat(RACES) { race ->
            val failedAt = FAILED_AT + race * 100
            val until = failedAt + CLAIM
            val base = entry(2, failedAt)
            val candidates = listOf(
                base.copyWith(request = LedgerRequest.RETRY, nextAttemptAt = until),
                base.copyWith(recoverable = Recoverable.UNRECOVERABLE),
                base.copyWith(retrySpec = SPEC),
            )
            coroutineScope {
                candidates.map { candidate -> async(Dispatchers.Default) { ledger.adopt(candidate) } }.awaitAll()
            }
            val merged = parked()
            merged.fromVersion.assert().isEqualTo(2)
            merged.request.assert().isEqualTo(LedgerRequest.RETRY)
            merged.nextAttemptAt.assert().isEqualTo(until)
            merged.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            merged.retrySpec.assert().isEqualTo(SPEC)
            ledger.resolveAnywhere(subscription, ref)
        }
    }

    private companion object {
        const val INCARNATION = "5b6f1e0c-7a2e-4c1a-9d8e-2f4b6c8a0e1d"
        const val CONTEXT = "ledger-parking"
        const val FAILED_AT = 1_700_000_000_000L
        const val RACES = 20
        const val CLAIM = 120_000L
        const val LATER_REQUEST = "later-request"
        val SPEC = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.minutes, claimTtl = 2.minutes)
    }
}
