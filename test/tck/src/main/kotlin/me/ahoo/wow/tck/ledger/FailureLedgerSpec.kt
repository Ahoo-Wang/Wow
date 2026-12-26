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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenAsRead
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The [FailureLedger] contract (documentation/designs/04-subscriptions.md §2) every backend passes: raw row storage
 * (`parked`, `replace`, `hold`, `list`, `due`, `count`, `parkedSubscriptions`) and [ParkedAggregates] rules over it.
 * What an entry that parks nothing is to each of them, `row` included, is [FailureLedgerRemainsSpec]'s.
 * A backend's test extends it and supplies a ledger from [createLedger].
 */
@WowSpi
abstract class FailureLedgerSpec {
    /** A ledger. Ledgers may share storage: each test uses subscriptions of its own. */
    protected abstract fun createLedger(): FailureLedger

    /**
     * A ledger over the same storage as [createLedger] whose next write (`replace` or `hold`) lands in storage and
     * then loses its answer (calls [lost] and throws as a dropped connection does), or null when this backend has no
     * answer to lose or the kit cannot reach its writes.
     */
    protected open fun losingAnswer(lost: () -> Unit): FailureLedger? = null

    private val subscription = SubscriptionId(CONTEXT, "sub-" + UUID.randomUUID())
    private val another = SubscriptionId(CONTEXT, "${subscription.name}-another")
    private val type = AggregateType("ledger", "order")

    private val ledger: FailureLedger by lazy { createLedger() }
    private val entries: ParkedAggregates by lazy { ParkedAggregates(ledger) }

    private fun ref(id: String, tenant: String = "tenant") = type.ref(tenant, id)

    private fun entry(
        ref: AggregateRef,
        fromVersion: Int,
        reason: String = "failed at $fromVersion",
        subscription: SubscriptionId = this.subscription,
        partition: Int = 0,
        parkingId: String = "park-${ref.id}-$fromVersion",
    ) = ParkedAggregate.of(
        subscription = subscription,
        ref = ref,
        partition = partition,
        fromVersion = fromVersion,
        reason = reason,
        failedAt = FAILED_AT + fromVersion,
        parkingId = parkingId,
    )

    @Test
    fun `replace inserts if absent, rejects invalid inputs, and guards update and delete on parkingId and revision`():
        Unit = runBlocking {
        val first = entry(ref("a"), 3, reason = "boom: ü \" é").copyWith(
            fromPosition = 42L,
            fromIncarnation = "inc-1",
            retries = 1,
            lastRetryAt = FAILED_AT + 10,
            retrySpec = SPEC,
            recoverable = Recoverable.RECOVERABLE,
            request = LedgerRequest.RETRY,
            nextAttemptAt = FAILED_AT + 100,
            revision = 2,
        )
        assertThrownBy<IllegalArgumentException> { runBlocking { ledger.replace(null, null) } }
        ledger.replace(first, first.copyWith(revision = 3)).assert().isFalse()
        ledger.replace(first, null).assert().isFalse()
        ledger.replace(null, first).assert().isTrue()
        ledger.replace(null, first.copyWith(reason = "dup")).assert().isFalse()
        ledger.parked(subscription, ref("a")).assert().isEqualTo(first)

        // Key mutation is refused before touching storage.
        assertThrownBy<IllegalArgumentException> {
            runBlocking { ledger.replace(first, first.copyWith(subscription = another)) }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { ledger.replace(first, first.copyWith(ref = ref("b"))) }
        }

        // Both guard fields (parkingId, revision) must match.
        val mismatched = listOf(
            "parkingId" to first.copyWith(parkingId = "other-parking-id"),
            "revision" to first.copyWith(revision = first.revision + 1),
        )
        mismatched.forEach { (field, wrong) ->
            ledger.replace(wrong, first.copyWith(reason = "bad-$field", revision = first.revision + 1))
                .assert().describedAs("update mismatch on $field").isFalse()
            ledger.replace(wrong, null)
                .assert().describedAs("delete mismatch on $field").isFalse()
        }
        ledger.parked(subscription, ref("a")).assert().isEqualTo(first)

        // Identical row replace succeeds only when the guard matches.
        ledger.replace(first, first).assert().isTrue()

        // Full replacement including parkingId and placement columns, clearing nullable fields, and guarded delete.
        val replaced = first.copyWith(
            parkingId = "park-a-replaced",
            partition = 4,
            fromVersion = 1,
            reason = "moved",
            failedAt = FAILED_AT + 50,
            fromPosition = null,
            fromIncarnation = null,
            skipOnly = true,
            retrySpec = null,
            recoverable = Recoverable.UNRECOVERABLE,
            request = null,
            nextAttemptAt = null,
            revision = 3,
        )
        ledger.replace(first, replaced).assert().isTrue()
        ledger.parked(subscription, ref("a")).assert().isEqualTo(replaced)
        ledger.replace(first, null).assert().isFalse()
        ledger.replace(replaced, null).assert().isTrue()
        ledger.parked(subscription, ref("a")).assert().isNull()
        ledger.replace(replaced, null).assert().isFalse()
    }

    @Test
    fun `hold increments revision and raises how far is held back, and returns false when absent`(): Unit = runBlocking {
        ledger.hold(subscription, ref("a"), through = 4L).assert().isFalse()
        val stored = entry(ref("a"), 3).copyWith(
            retrySpec = SPEC,
            request = LedgerRequest.RETRY,
            nextAttemptAt = ParkedAggregate.NEVER,
            revision = 0,
        )
        ledger.replace(null, stored).assert().isTrue()
        // A lower sequence, or the same one again, changes the revision alone.
        val last = Long.MAX_VALUE
        listOf(0L to 0L, 4L to 4L, 2L to 4L, 4L to 4L, last to last).forEachIndexed { index, (through, held) ->
            ledger.hold(subscription, ref("a"), through).assert().isTrue()
            ledger.parked(subscription, ref("a")).assert()
                .isEqualTo(stored.at(index + 1L).copyWith(heldThrough = held))
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { ledger.hold(subscription, ref("a"), through = -1L) }
        }
        val held = stored.at(5).copyWith(heldThrough = last)
        ledger.parked(subscription, ref("a")).assert().isEqualTo(held)
        // A stale guard from before hold is refused.
        ledger.replace(stored, null).assert().isFalse()
        ledger.replace(held, null).assert().isTrue()
        ledger.hold(subscription, ref("a"), through = 4L).assert().isFalse()
    }

    @Test
    fun `unknownRequest and unknownRecoverable round-trip through replace, parked, list, due, and hold`(): Unit =
        runBlocking {
            val unknown = entry(ref("u"), 2).copyWith(
                unknownRequest = "later-request",
                unknownRecoverable = "later-mark",
            )
            ledger.replace(null, unknown).assert().isTrue()
            ledger.parked(subscription, ref("u")).assert().isEqualTo(unknown)
            ledger.list(subscription).assert().containsExactly(unknown)
            ledger.due(subscription, listOf(0), ParkedAggregate.NEVER).assert().containsExactly(unknown)
            ledger.hold(subscription, ref("u"), through = 6L).assert().isTrue()
            val held = unknown.at(1).copyWith(heldThrough = 6L)
            ledger.parked(subscription, ref("u")).assert().isEqualTo(held)
            val scheduled = held.copyWith(nextAttemptAt = FAILED_AT + 50, revision = 2)
            ledger.replace(held, scheduled).assert().isTrue()
            ledger.parked(subscription, ref("u")).assert().isEqualTo(scheduled)
        }

    @Test
    fun `parkedSubscriptions returns the subset holding at least one parked entry`(): Unit = runBlocking {
        val emptySub = SubscriptionId(CONTEXT, "${subscription.name}-empty")
        val otherCtx = SubscriptionId("$CONTEXT-other", subscription.name)
        ledger.parkedSubscriptions(emptyList()).assert().isEmpty()
        ledger.parkedSubscriptions(listOf(subscription, another, emptySub, otherCtx)).assert().isEmpty()

        entries.park(entry(ref("a"), 1)).changed.assert().isTrue()
        entries.park(entry(ref("b"), 1, subscription = otherCtx)).changed.assert().isTrue()

        ledger.parkedSubscriptions(listOf(subscription, another, emptySub, otherCtx, subscription))
            .assert().containsExactlyInAnyOrder(subscription, otherCtx)
    }

    @Test
    fun `of many concurrent inserts or guarded replaces on one key, exactly one lands`(): Unit = runBlocking {
        val candidates = (1..CONCURRENT_PARKS).map { entry(ref("ins"), it) }
        val inserted = coroutineScope {
            candidates.map { candidate -> async(Dispatchers.Default) { ledger.replace(null, candidate) } }.awaitAll()
        }
        inserted.count { it }.assert().isEqualTo(1)
        val winner = candidates[inserted.indexOf(true)]
        ledger.parked(subscription, ref("ins")).assert().isEqualTo(winner)

        val updates = (1..CONCURRENT_PARKS).map { writer ->
            if (writer % 2 == 0) winner.copyWith(reason = "w-$writer", revision = 1) else null
        }
        val replaced = coroutineScope {
            updates.map { next -> async(Dispatchers.Default) { ledger.replace(winner, next) } }.awaitAll()
        }
        replaced.count { it }.assert().isEqualTo(1)
        ledger.parked(subscription, ref("ins")).assert().isEqualTo(updates[replaced.indexOf(true)])
    }

    @Test
    fun `a replace or hold whose write lost its answer stands, and never returns false`(): Unit = runBlocking {
        val first = entry(ref("lost"), 3, reason = "first")
        lostWrite(first) { it.replace(null, first) }
        val second = first.copyWith(reason = "second", revision = 1)
        lostWrite(second) { it.replace(first, second) }
        val held = second.at(2).copyWith(heldThrough = 5L)
        lostWrite(held) { it.hold(subscription, first.ref, through = 5L) }
        lostWrite(null) { it.replace(held, null) }
    }

    private suspend fun lostWrite(expected: ParkedAggregate?, write: suspend (FailureLedger) -> Boolean) {
        val lost = AtomicBoolean()
        val probe = losingAnswer { lost.set(true) }
        Assumptions.assumeTrue(
            probe != null,
            "losingAnswer is null: this backend has no answer to lose, or the kit cannot reach its writes.",
        )
        val answer = try {
            write(checkNotNull(probe))
        } catch (
            // A throw signals an unknown outcome; only a false value would be wrong when the write landed.
            @Suppress("TooGenericExceptionCaught", "SwallowedException")
            thrown: Exception,
        ) {
            null
        }
        lost.get().assert().describedAs("losingAnswer's ledger lost the answer of its write").isTrue()
        ledger.parked(subscription, ref("lost")).assert().isEqualTo(expected)
        answer?.let { it.assert().describedAs("a write that landed must not return false").isTrue() }
    }

    @Test
    fun `a parked aggregate reads back for its subscription only and keeps earliest version on park`(): Unit =
        runBlocking {
            val parked = entry(ref("a"), 5, reason = "boom: ü \" é").copyWith(fromPosition = 40)
            entries.park(parked).changed.assert().isTrue()
            ledger.parked(subscription, ref("a")).assert().isEqualTo(parked)
            ledger.parked(subscription, ref("b")).assert().isNull()
            ledger.parked(another, ref("a")).assert().isNull()
            ledger.parked(subscription, ref("a", tenant = "other")).assert().isNull()
            ledger.parked(subscription, AggregateType("other", "order").ref("tenant", "a")).assert().isNull()

            entries.park(parked).assert().isEqualTo(Parking.Refused(parked))
            entries.park(entry(ref("a"), 7).copyWith(fromPosition = 60)).changed.assert().isFalse()
            entries.park(entry(ref("a"), 5, reason = "again")).changed.assert().isFalse()
            ledger.parked(subscription, ref("a"))!!.fromPosition.assert().isEqualTo(40L)

            val earlier = entry(ref("a"), 2).copyWith(fromPosition = Long.MAX_VALUE)
            entries.park(earlier).changed.assert().isTrue()
            val expectedEarlier = earlier.copyWith(failedAt = parked.failedAt + 1, revision = 1)
            ledger.parked(subscription, ref("a")).assert().isEqualTo(expectedEarlier)

            val skipOnly = earlier.copyWith(
                parkingId = "park-a-skip",
                reason = "gone",
                fromPosition = 0,
                skipOnly = true
            )
            entries.repark(earlier.tokenInPartition, skipOnly).changed.assert().isTrue()
            val expectedSkipOnly = skipOnly.copyWith(failedAt = parked.failedAt + 2, revision = 2)
            ledger.parked(subscription, ref("a")).assert().isEqualTo(expectedSkipOnly)

            val withoutPosition = earlier.copyWith(parkingId = "park-a-nopos", fromPosition = null)
            entries.repark(skipOnly.tokenInPartition, withoutPosition).changed.assert().isTrue()
            val expectedWithoutPosition = withoutPosition.copyWith(failedAt = parked.failedAt + 3, revision = 3)
            ledger.parked(subscription, ref("a")).assert().isEqualTo(expectedWithoutPosition)
            entries.resolve(withoutPosition.token).removedOrNull.assert().isEqualTo(expectedWithoutPosition)
        }

    @Test
    fun `concurrent parks of one aggregate keep the earliest from version`(): Unit = runBlocking {
        val changed = coroutineScope {
            (CONCURRENT_PARKS downTo 1).map { version ->
                async(Dispatchers.Default) { entries.park(entry(ref("a"), version)).changed }
            }.awaitAll()
        }
        changed.assert().contains(true)
        val first = entry(ref("a"), 1)
        val standing = ledger.parked(subscription, ref("a"))!!
        standing.failedAt.assert().isGreaterThanOrEqualTo(first.failedAt)
        standing.copyWith(failedAt = first.failedAt, revision = 0).assert().isEqualTo(first)
    }

    @Test
    fun `reparking replaces a parked entry, respects partition fence, and does nothing when absent`(): Unit =
        runBlocking {
            val absent = entry(ref("absent"), 4)
            entries.repark(absent.tokenInPartition, absent).assert().isEqualTo(Parking.Absent)
            val initial = entry(ref("a"), 3, partition = 0)
            entries.park(initial)
            entries.park(entry(ref("a"), 3, subscription = another))
            val rehomed = initial.copyWith(reason = "moved", partition = 1, fromPosition = null, skipOnly = true)
            entries.repark(initial.tokenInPartition, rehomed).changed.assert().isTrue()
            ledger.parked(another, ref("a")).assert().isEqualTo(entry(ref("a"), 3, subscription = another))
            ledger.due(subscription, listOf(1), ParkedAggregate.NEVER).map { it.ref }.assert().containsExactly(ref("a"))
            ledger.due(subscription, listOf(0), ParkedAggregate.NEVER).assert().isEmpty()

            // Stale partition fence refuses both repark and resolve.
            val staleToken = rehomed.token.inPartition(0)
            entries.repark(staleToken, entry(ref("a"), 5, reason = "stale", partition = 0)).changed.assert().isFalse()
            entries.repark(staleToken, entry(ref("a"), 5, partition = 2)).changed.assert().isFalse()
            entries.resolve(staleToken).removedOrNull.assert().isNull()
            ledger.parked(subscription, ref("a")).assert().isEqualTo(rehomed.at(1))

            entries.repark(rehomed.tokenInPartition, rehomed.copyWith(reason = "still moved")).changed.assert().isTrue()
            entries.resolve(rehomed.tokenInPartition).removedOrNull!!.partition.assert().isEqualTo(1)
            entries.repark(rehomed.tokenInPartition, rehomed).assert().isEqualTo(Parking.Absent)
        }

    @Test
    fun `a subscription's parked aggregates are listed in pages by code point, filtered by tenant, and counted`(): Unit =
        runBlocking {
            val refs = listOf(
                ref("b"),
                ref("a", tenant = "u2"),
                ref("a"),
                ref("c"),
                ref("a", tenant = "u1"),
                ref("\uD83D\uDE00", tenant = "u2"),
                ref("\uFF21", tenant = "u2"),
            )
            refs.forEach { entries.park(entry(it, 1)) }
            entries.park(entry(ref("z", tenant = "u2"), 1, subscription = another))
            val expected = listOf(
                ref("a"),
                ref("b"),
                ref("c"),
                ref("a", tenant = "u1"),
                ref("a", tenant = "u2"),
                ref("\uFF21", tenant = "u2"),
                ref("\uD83D\uDE00", tenant = "u2"),
            )
            val pages = buildList {
                var after: AggregateRef? = null
                do {
                    val page = ledger.list(subscription, after, limit = 2)
                    addAll(page.map { it.ref })
                    after = page.lastOrNull()?.ref
                } while (page.size == 2)
            }
            pages.assert().isEqualTo(expected)
            ledger.due(subscription, listOf(0), ParkedAggregate.NEVER).map { it.ref }.assert().isEqualTo(expected)
            ledger.list(SubscriptionId(CONTEXT, "${subscription.name}-none")).assert().isEmpty()

            val firstTenant = ledger.list(subscription, limit = 1, tenantId = "u2")
            firstTenant.map { it.ref }.assert().containsExactly(ref("a", tenant = "u2"))
            ledger.list(subscription, after = firstTenant.last().ref, limit = 1, tenantId = "u2").map { it.ref }
                .assert().containsExactly(ref("\uFF21", tenant = "u2"))
            ledger.list(subscription, tenantId = "nobody").assert().isEmpty()

            ledger.count(subscription, 10).assert().isEqualTo(7)
            ledger.count(subscription, 3).assert().isEqualTo(3)
            ledger.count(another, 10).assert().isEqualTo(1)
            ledger.count(SubscriptionId(CONTEXT, "${subscription.name}-none"), 10).assert().isEqualTo(0)
        }

    @Test
    fun `due pages across partitions, unscheduled, scheduled ties, cursor boundaries, and timestamp extremes`(): Unit =
        runBlocking {
            listOf(
                entry(ref("u2"), 1, partition = 0),
                entry(ref("u1"), 1, partition = 0),
                entry(ref("min"), 1, partition = 0).copyWith(nextAttemptAt = Long.MIN_VALUE),
                entry(ref("t1b"), 1, partition = 0).copyWith(nextAttemptAt = FAILED_AT + 10),
                entry(ref("t1a"), 1, partition = 0).copyWith(nextAttemptAt = FAILED_AT + 10),
                entry(ref("t2"), 1, partition = 0).copyWith(nextAttemptAt = FAILED_AT + 20),
                entry(ref("never2"), 1, partition = 0).copyWith(nextAttemptAt = ParkedAggregate.NEVER),
                entry(ref("never1"), 1, partition = 0).copyWith(nextAttemptAt = ParkedAggregate.NEVER),
                entry(ref("p2u"), 1, partition = 2),
                entry(ref("p2s"), 1, partition = 2).copyWith(nextAttemptAt = FAILED_AT + 5),
                entry(ref("p2future"), 1, partition = 2).copyWith(nextAttemptAt = FAILED_AT + 50),
            ).forEach { entries.park(it).changed.assert().isTrue() }

            pageDue(listOf(2, 0), FAILED_AT + 20, limit = 2).assert().isEqualTo(
                listOf(ref("u1"), ref("u2"), ref("min"), ref("t1a"), ref("t1b"), ref("t2"), ref("p2u"), ref("p2s")),
            )
            pageDue(listOf(0, 2), ParkedAggregate.NEVER, limit = 1).assert().isEqualTo(
                listOf(
                    ref("u1"),
                    ref("u2"),
                    ref("min"),
                    ref("t1a"),
                    ref("t1b"),
                    ref("t2"),
                    ref("never1"),
                    ref("never2"),
                    ref("p2u"),
                    ref("p2s"),
                    ref("p2future"),
                ),
            )
            ledger.due(subscription, listOf(0), Long.MIN_VALUE).map { it.ref }.assert()
                .containsExactly(ref("u1"), ref("u2"), ref("min"))
            ledger.due(subscription, listOf(0), Long.MIN_VALUE, after = DueCursor.of(0, null, ref("u2")))
                .map { it.ref }.assert().containsExactly(ref("min"))
            ledger.due(subscription, listOf(0, 2), FAILED_AT + 20, after = DueCursor.of(1, FAILED_AT + 10, ref("z")))
                .map { it.ref }.assert().containsExactly(ref("p2u"), ref("p2s"))
            ledger.due(subscription, listOf(0, 2), FAILED_AT + 15, after = DueCursor.of(0, FAILED_AT + 30, ref("a")))
                .map { it.ref }.assert().containsExactly(ref("p2u"), ref("p2s"))
            ledger.due(subscription, listOf(0), FAILED_AT + 10, after = DueCursor.of(0, FAILED_AT + 10, ref("t1a")))
                .map { it.ref }.assert().containsExactly(ref("t1b"))
            ledger.due(subscription, emptyList(), ParkedAggregate.NEVER).assert().isEmpty()
            assertThrownBy<IllegalArgumentException> {
                runBlocking { ledger.due(subscription, emptyList(), FAILED_AT, limit = 0) }
            }
        }

    @Test
    fun `revision increments, stale conditional changes refuse, and concurrent retry claims and specs converge`(): Unit =
        runBlocking {
            val parked = entry(ref("a"), 5)
            entries.park(parked.copyWith(revision = 9)).changed.assert().isTrue()
            val stored = ledger.parked(subscription, ref("a"))!!
            stored.revision.assert().isEqualTo(0L)
            val scheduled = entries.schedule(stored.tokenAsRead, ParkedAggregate.NEVER).afterOrNull!!
            scheduled.revision.assert().isEqualTo(1L)

            // Hold bumps revision without unscheduling, refusing stale conditional ops.
            ledger.hold(subscription, ref("a"), through = 6L).assert().isTrue()
            ledger.parked(subscription, ref("a"))!!.nextAttemptAt.assert().isEqualTo(ParkedAggregate.NEVER)
            conditionalChanges(scheduled.revision, FAILED_AT, SPEC).forEach { op ->
                op.run(entries, stored.token).changed.assert().describedAs(op.name).isFalse()
            }

            // Operator changes unschedule, and concurrent retry specs all land in distinct revisions.
            operatorChanges(SPEC).forEach { op ->
                op.run(entries, stored.token).afterOrNull!!.nextAttemptAt.assert().isNull()
            }
            val startRev = ledger.parked(subscription, ref("a"))!!.revision
            val specs = coroutineScope {
                (1..CONCURRENT_PARKS).map { retries ->
                    async(Dispatchers.Default) {
                        entries.applyRetrySpec(
                            stored.token,
                            SPEC.copyWith(maxRetries = retries),
                        ).afterOrNull!!
                    }
                }.awaitAll()
            }
            specs.map { it.revision }.assert()
                .containsExactlyInAnyOrderElementsOf((startRev + 1)..(startRev + CONCURRENT_PARKS))
            ledger.parked(subscription, ref("a")).assert().isEqualTo(specs.maxBy { it.revision })

            // Concurrent retry claims at one revision admit exactly one winner.
            val claimRev = ledger.parked(subscription, ref("a"))!!.revision
            val claims = coroutineScope {
                (1..CONCURRENT_PARKS).map { attempt ->
                    async(Dispatchers.Default) {
                        entries.claimRetry(stored.token.atRevision(claimRev), FAILED_AT + 100 + attempt).afterOrNull
                    }
                }.awaitAll()
            }.filterNotNull()
            claims.size.assert().isEqualTo(1)
            ledger.parked(subscription, ref("a")).assert().isEqualTo(claims.single())
            countsOnce(claims.single())

            // Zero retry spec, null clearing, and every Recoverable mark round-trip cleanly.
            val zero = ParkedRetrySpec(0, Duration.ZERO, Duration.ZERO)
            entries.applyRetrySpec(stored.token, zero).afterOrNull!!.retrySpec.assert().isEqualTo(zero)
            entries.applyRetrySpec(stored.token, null).afterOrNull!!.retrySpec.assert().isNull()
            Recoverable.entries.forEach { recoverable ->
                entries.markRecoverable(stored.token, recoverable).afterOrNull!!
                    .recoverable.assert().isEqualTo(recoverable)
            }
        }

    /**
     * The retry [leased] is spent by one of several counts at once, not by the lease: whatever was held back behind the
     * parking since, by none that names another lease's end, and by none while an operator's request stands.
     */
    private suspend fun countsOnce(leased: ParkedAggregate) {
        val until = checkNotNull(leased.nextAttemptAt)
        leased.retries.assert().isEqualTo(0)
        leased.lastRetryAt.assert().isNull()
        leased.request.assert().isEqualTo(LedgerRequest.RETRY)
        entries.countRetry(leased.token, until, until - 1).changed.assert().isFalse()
        entries.takeRequest(leased.tokenAsRead).changed.assert().isTrue()
        ledger.hold(subscription, leased.ref, through = 6L).assert().isTrue()
        entries.countRetry(leased.token, until + 1, until - 1).changed.assert().isFalse()
        val counts = coroutineScope {
            (1..CONCURRENT_PARKS).map { by ->
                async(Dispatchers.Default) { entries.countRetry(leased.token, until, until - by).afterOrNull }
            }.awaitAll()
        }.filterNotNull()
        val counted = counts.single()
        counted.retries.assert().isEqualTo(1)
        counted.nextAttemptAt.assert().isNull()
        counted.revision.assert().isEqualTo(leased.revision + 3)
        ledger.parked(subscription, leased.ref).assert().isEqualTo(counted)
    }

    private suspend fun pageDue(partitions: Collection<Int>, now: Long, limit: Int): List<AggregateRef> = buildList {
        var after: DueCursor? = null
        do {
            val page = ledger.due(subscription, partitions, now, after, limit)
            addAll(page.map { it.ref })
            after = page.lastOrNull()?.let(DueCursor::of)
        } while (page.size == limit)
    }

    protected companion object {
        internal const val FAILED_AT = 1_700_000_000_000L
        internal const val CONTEXT = "ledger"
        private const val CONCURRENT_PARKS = 12
        val SPEC = ParkedRetrySpec(maxRetries = 4, initialBackoff = 1500.milliseconds, claimTtl = 2.minutes)
    }
}
