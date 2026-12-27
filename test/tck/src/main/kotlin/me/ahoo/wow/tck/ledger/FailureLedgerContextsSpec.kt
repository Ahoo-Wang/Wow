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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.ParkingToken
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenInPartition
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * The [FailureLedger] keys an entry by its subscription's identity, its context and name ([SubscriptionId]), every
 * backend alike: names are unique within a context only, and the contexts of a service whose stores are one store
 * share one ledger. Two subscriptions of one name in two contexts, which park the same aggregate in the same partition,
 * never see, list, count, hold, re-park, amend or resolve each other's entries, through any method of the port.
 *
 * A backend's test extends it and supplies a ledger from [createLedger].
 */
@WowSpi
abstract class FailureLedgerContextsSpec {
    /** A ledger. Ledgers may share storage: each test uses contexts of its own. */
    protected abstract fun createLedger(): FailureLedger

    private val unique = UUID.randomUUID().toString()
    private val board = SubscriptionId("sales-$unique", NAME)

    /** The other context's subscription of the same name. */
    private val other = SubscriptionId("stock-$unique", NAME)

    private val ref = AggregateType("sales", "order").ref("tenant", "o-1")

    private val ledger: FailureLedger by lazy { createLedger() }
    private val entries: ParkedAggregates by lazy { ParkedAggregates(ledger) }

    private fun entry(
        subscription: SubscriptionId,
        fromVersion: Int,
        reason: String = "$subscription failed",
        parkingId: String = "park-${subscription.context}-$fromVersion",
    ) = ParkedAggregate.of(
        subscription,
        ref,
        PARTITION,
        fromVersion,
        reason,
        FAILED_AT + fromVersion,
        parkingId = parkingId
    )

    /** Both subscriptions park [ref], from different versions; returns the other's entry as stored. */
    private suspend fun bothParked(): ParkedAggregate {
        entries.park(entry(board, 3)).changed.assert().isTrue()
        entries.park(entry(other, 5)).changed.assert().isTrue()
        return entry(other, 5)
    }

    @Test
    fun `each context's subscription parks, and reads back, its own entry`(): Unit = runBlocking {
        entries.park(entry(board, 3)).changed.assert().isTrue()
        ledger.parked(other, ref).assert().isNull()
        entries.park(entry(other, 5)).changed.assert().isTrue()
        ledger.parked(board, ref).assert().isEqualTo(entry(board, 3))
        ledger.parked(other, ref).assert().isEqualTo(entry(other, 5))
        ledger.parked(other, ref)!!.subscription.context.assert().isEqualTo(other.context)
        entries.park(entry(other, 1)).changed.assert().isTrue()
        ledger.parked(board, ref).assert().isEqualTo(entry(board, 3))
        ledger.parked(SubscriptionId("third-$unique", NAME), ref).assert().isNull()
    }

    @Test
    fun `a listing reads its own subscription's entries only, with a tenant or after a key`(): Unit = runBlocking {
        val others = bothParked()
        ledger.list(board).assert().containsExactly(entry(board, 3))
        ledger.list(other).assert().containsExactly(others)
        ledger.list(board, tenantId = ref.tenantId).assert().containsExactly(entry(board, 3))
        ledger.list(board, after = AggregateType("sales", "a").ref("tenant", "a")).assert()
            .containsExactly(entry(board, 3))
        ledger.list(board, after = ref).assert().isEmpty()
    }

    @Test
    fun `a due scan reads its own subscription's entries only`(): Unit = runBlocking {
        val others = bothParked()
        ledger.due(board, listOf(PARTITION), FAILED_AT).assert().containsExactly(entry(board, 3))
        ledger.due(board, listOf(PARTITION), ParkedAggregate.NEVER).assert().containsExactly(entry(board, 3))
        ledger.due(other, listOf(PARTITION), ParkedAggregate.NEVER).assert().containsExactly(others)
        ledger.due(board, listOf(PARTITION), ParkedAggregate.NEVER, after = DueCursor.of(PARTITION, null, ref))
            .assert().isEmpty()
    }

    @Test
    fun `a count and parkedSubscriptions count their own subscription's entries only`(): Unit = runBlocking {
        val others = bothParked()
        ledger.count(board, 10).assert().isEqualTo(1)
        ledger.count(other, 10).assert().isEqualTo(1)
        ledger.parkedSubscriptions(listOf(board, other)).assert().containsExactlyInAnyOrder(board, other)
        entries.resolve(others.token)
        ledger.count(board, 10).assert().isEqualTo(1)
        ledger.count(other, 10).assert().isEqualTo(0)
        ledger.parkedSubscriptions(listOf(board, other)).assert().containsExactly(board)
    }

    @Test
    fun `a repark and hold replace their own subscription's entry only`(): Unit = runBlocking {
        val others = bothParked()
        val boardEntry = entry(board, 3)
        val again = entry(board, 4, reason = "failed again")
        entries.repark(boardEntry.token, again).changed.assert().isTrue()
        ledger.parked(board, ref).assert().isEqualTo(again.copyWith(revision = 1))
        ledger.parked(other, ref).assert().isEqualTo(others)
        ledger.hold(board, ref, through = 9L).assert().isTrue()
        ledger.parked(board, ref)!!.revision.assert().isEqualTo(2L)
        ledger.parked(other, ref).assert().isEqualTo(others)
        entries.resolve(others.token)
        entries.repark(others.token, entry(other, 2)).changed.assert().isFalse()
        ledger.hold(other, ref, through = 9L).assert().isFalse()
        ledger.parked(other, ref).assert().isNull()
    }

    @Test
    fun `every amendment changes its own subscription's entry only`(): Unit = runBlocking {
        val others = bothParked()
        val boardToken = entry(board, 3).token
        val ops = listOf<suspend (ParkingToken) -> Boolean>(
            { entries.markRecoverable(it, Recoverable.RECOVERABLE).changed },
            { entries.applyRetrySpec(it, SPEC).changed },
            { entries.request(it, LedgerRequest.SKIP).changed },
            { entries.takeRequest(it.atRevision(3)).changed },
            { entries.claimRetry(it.atRevision(4), FAILED_AT + 10).changed },
            { entries.countRetry(it, FAILED_AT + 10, FAILED_AT + 5).changed },
            { entries.schedule(it.atRevision(6), FAILED_AT + 20).changed },
            {
                entries.restate(
                    it.atRevision(7),
                    "restated",
                    FAILED_AT + 30,
                    3,
                    FAILED_AT + 25,
                    SPEC,
                    Recoverable.UNRECOVERABLE,
                ).changed
            },
        )
        ops.forEach { op ->
            op(boardToken).assert().isTrue()
            ledger.parked(other, ref).assert().isEqualTo(others)
        }
        ledger.parked(board, ref)!!.revision.assert().isEqualTo(ops.size.toLong())
        entries.resolve(others.token)
        ops.forEach { op -> op(others.token).assert().isFalse() }
        ledger.parked(board, ref)!!.revision.assert().isEqualTo(ops.size.toLong())
    }

    @Test
    fun `a resolve, fenced or not, removes its own subscription's entry only`(): Unit = runBlocking {
        val others = bothParked()
        val boardEntry = entry(board, 3)
        entries.resolve(boardEntry.tokenInPartition).removedOrNull.assert().isEqualTo(boardEntry)
        ledger.parked(other, ref).assert().isEqualTo(others)
        entries.resolve(boardEntry.tokenInPartition).removedOrNull.assert().isNull()
        entries.resolve(boardEntry.token).removedOrNull.assert().isNull()
        ledger.parked(other, ref).assert().isEqualTo(others)
        entries.park(boardEntry).changed.assert().isTrue()
        entries.resolve(others.token).removedOrNull.assert().isEqualTo(others)
        ledger.parked(board, ref).assert().isEqualTo(boardEntry)
    }

    protected companion object {
        private const val NAME = "Board.onOrder"
        private const val PARTITION = 1
        internal const val FAILED_AT = 1_700_000_000_000L
        val SPEC = ParkedRetrySpec(maxRetries = 4, initialBackoff = 2.minutes, claimTtl = 2.minutes)
    }
}
