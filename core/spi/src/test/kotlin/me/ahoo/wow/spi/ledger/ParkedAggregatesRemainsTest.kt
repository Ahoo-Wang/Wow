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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/**
 * [ParkedAggregates] over an entry that keeps something besides its parking, or once it ended: what each operation
 * makes of it, and what the one that loses a race to another writer does.
 */
class ParkedAggregatesRemainsTest {
    private val subscription = SubscriptionId("shop", "OrderSaga.onPlaced")
    private val ref = AggregateType("shop", "order").ref("tenant", "o-1")
    private val entry = ParkedAggregate.of(subscription, ref, 0, 3, "failed", 100, parkingId = "park-1")
    private val range = SkippedRange.of(3, 9)
    private val pending = AwaitedReceipts.of(3, 1, true, setOf("c-1"))
    private val marker = entry.copyWith(parked = false, skipped = range, revision = 1)
    private val waiting = entry.copyWith(parked = false, awaited = pending, nextAttemptAt = 900, revision = 1)
    private val receipt = ReceiptMark.of(2, 10)

    @Test
    fun `an entry that parks nothing is absent to whoever acts on a parking`(): Unit = runBlocking {
        listOf(marker, waiting).forEach { remains ->
            val ledger = ScriptedLedger(stored = remains)
            val entries = ParkedAggregates(ledger)
            entries.parked(subscription, ref).assert().isNull()
            entries.row(subscription, ref).assert().isEqualTo(remains)
            entries.hold(subscription, ref, through = 9L).assert().isFalse()
            listOf(
                entries.resolve(remains.token),
                entries.skipTo(remains.token) { range },
                entries.handOver(remains.token, expiresAt = 900),
                entries.awaitCommands(remains.token, 3, 0, false, setOf("c-2")),
                entries.repark(remains.token, entry),
                entries.request(remains.token, LedgerRequest.RETRY),
                entries.markRecoverable(remains.token, Recoverable.RECOVERABLE),
                entries.claimRetry(remains.tokenAsRead, until = 200),
                entries.schedule(remains.tokenAsRead, at = 200),
            ).forEach { it.assert().isEqualTo(Parking.Absent) }
            ledger.replaces.assert().isZero()
            ledger.stored.assert().isEqualTo(remains)
        }
    }

    @Test
    fun `a failure takes the entry that parks nothing over, never asking a merge about it`(): Unit = runBlocking {
        val failed = entry.copyWith(parkingId = "park-2", fromVersion = 12)
        val taken = failed.copyWith(failedAt = 101, skipped = range, revision = 2)
        val parked = ScriptedLedger(stored = marker)
        ParkedAggregates(parked).park(failed).assert().isEqualTo(Parking.Changed(marker, taken))
        parked.stored.assert().isEqualTo(taken)

        val merged = ScriptedLedger(stored = marker)
        ParkedAggregates(merged).parkOver(failed) { _, _ -> error("There is no parking to merge with.") }
            .assert().isEqualTo(Parking.Changed(marker, taken))

        assertThrownBy<IllegalArgumentException> { runBlocking { ParkedAggregates(merged).park(marker) } }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { ParkedAggregates(merged).takeOverRejection(marker, receipt) }
        }
    }

    @Test
    fun `a failure that meets an entry collected meanwhile parks as new`(): Unit = runBlocking {
        val ledger = ScriptedLedger(stored = marker)
        ledger.onRead = { count -> if (count == 1) ledger.stored = null }
        ParkedAggregates(ledger).park(entry).assert().isEqualTo(Parking.Changed(null, entry))
        ledger.reads.assert().isEqualTo(2)
    }

    @Test
    fun `a skip asks again what to skip once an entry was held back behind the parking`(): Unit = runBlocking {
        val ledger = ScriptedLedger(stored = entry)
        ledger.onRead = { count -> if (count == 1) ledger.stored = entry.copyWith(revision = 1) }
        var through = 4L
        val skipped = ParkedAggregates(ledger).skipTo(entry.token) { read ->
            SkippedRange.of(read.fromVersion.toLong(), ++through)
        }
        skipped.assert().isEqualTo(
            Parking.Changed(
                entry.copyWith(revision = 1),
                entry.copyWith(parked = false, skipped = SkippedRange.of(3, 6), revision = 2),
            ),
        )

        // One that named the revision it read is refused instead: what it would skip is no more what is held back.
        val fenced = ScriptedLedger(stored = entry.copyWith(revision = 1))
        ParkedAggregates(fenced).skipTo(entry.tokenAsRead) { range }
            .assert().isEqualTo(Parking.Refused(entry.copyWith(revision = 1)))
    }

    @Test
    fun `a skip is told how far the parking held back, and keeps what it skipped until its time is over`(): Unit =
        runBlocking {
            val answered = pending.copyWith(receipt = receipt)
            val ledger = ScriptedLedger(stored = entry.copyWith(awaited = answered, heldThrough = 12L))
            val skipped = ParkedAggregates(ledger).skipTo(entry.token, expiresAt = 900) { read ->
                SkippedRange.of(3, checkNotNull(read.heldThrough))
            }
            skipped.afterOrNull.assert().isEqualTo(
                entry.copyWith(
                    parked = false,
                    skipped = SkippedRange.of(3, 12),
                    awaited = answered.copyWith(commands = emptySet()),
                    nextAttemptAt = 900,
                    revision = 1,
                ),
            )
        }

    @Test
    fun `a retry awaits its commands before it sends them, and hands what remains over`(): Unit = runBlocking {
        val ledger = ScriptedLedger(stored = entry)
        val entries = ParkedAggregates(ledger)
        val awaiting = entries.awaitCommands(entry.token, 3, 1, true, setOf("c-1")).afterOrNull!!
        awaiting.assert().isEqualTo(entry.copyWith(awaited = pending, revision = 1))
        entries.awaitCommands(entry.token, 3, 1, true, setOf("c-1")).assert().isEqualTo(Parking.Refused(awaiting))

        // An entry held back since keeps the parking of a retry that names the revision it read.
        entries.hold(subscription, ref, through = 9L).assert().isTrue()
        val held = awaiting.copyWith(revision = 2, heldThrough = 9L)
        entries.handOver(awaiting.tokenAsRead, expiresAt = 900).assert().isEqualTo(Parking.Refused(held))
        entries.handOver(awaiting.token.atRevision(2), expiresAt = 900).assert()
            .isEqualTo(Parking.Changed(held, waiting.copyWith(revision = 3)))

        val nothing = ScriptedLedger(stored = entry)
        ParkedAggregates(nothing).handOver(entry.token, expiresAt = 900).removedOrNull.assert().isEqualTo(entry)
        nothing.stored.assert().isNull()
    }

    @Test
    fun `a receipt settles its command wherever it is awaited, and says so when it is not`(): Unit = runBlocking {
        val gone = ScriptedLedger(stored = waiting)
        ParkedAggregates(gone).settleCommand(subscription, ref, "c-1").removedOrNull.assert().isEqualTo(waiting)
        gone.stored.assert().isNull()
        ParkedAggregates(gone).settleCommand(subscription, ref, "c-1").assert().isEqualTo(Parking.Absent)

        val parked = ScriptedLedger(stored = entry.copyWith(awaited = pending))
        ParkedAggregates(parked).settleCommand(subscription, ref, "c-1").afterOrNull.assert()
            .isEqualTo(entry.copyWith(revision = 1))
        ParkedAggregates(parked).settleCommand(subscription, ref, "c-1").assert()
            .isEqualTo(Parking.Refused(entry.copyWith(revision = 1)))

        // Two receipts of one retry race: neither brings back the command the other took off.
        val both = waiting.copyWith(awaited = pending.copyWith(commands = setOf("c-1", "c-2")))
        val racing = ScriptedLedger(stored = both)
        racing.onRead = { count -> if (count == 1) racing.stored = both.settled("c-2") }
        ParkedAggregates(racing).settleCommand(subscription, ref, "c-1").removedOrNull.assert()
            .isEqualTo(waiting.copyWith(revision = 2))
        racing.stored.assert().isNull()
    }

    @Test
    fun `what remains is taken off only as it was read`(): Unit = runBlocking {
        val both = waiting.copyWith(skipped = range)
        val ledger = ScriptedLedger(stored = both)
        val entries = ParkedAggregates(ledger)
        entries.clearSkipped(entry.tokenAsRead).assert().isEqualTo(Parking.Refused(both))
        entries.clearAwaited(entry.tokenAsRead).assert().isEqualTo(Parking.Refused(both))
        entries.collect(entry.tokenAsRead).assert().isEqualTo(Parking.Refused(both))
        listOf<suspend () -> Parking>(
            { entries.clearSkipped(both.token) },
            { entries.clearAwaited(both.token) },
            { entries.collect(both.token) },
        ).forEach { unfenced -> assertThrownBy<IllegalArgumentException> { runBlocking { unfenced() } } }

        val unskipped = entries.clearSkipped(both.tokenAsRead).afterOrNull!!
        unskipped.assert().isEqualTo(waiting.copyWith(revision = 2))
        entries.clearSkipped(unskipped.tokenAsRead).assert().isEqualTo(Parking.Refused(unskipped))
        entries.clearAwaited(unskipped.tokenAsRead).removedOrNull.assert().isEqualTo(unskipped)
        ledger.stored.assert().isNull()
        entries.collect(both.tokenAsRead).assert().isEqualTo(Parking.Absent)

        val collected = ScriptedLedger(stored = both)
        ParkedAggregates(collected).collect(both.tokenAsRead).removedOrNull.assert().isEqualTo(both)
        collected.stored.assert().isNull()

        // A parking is never collected, though what it keeps besides is taken off.
        val parked = entry.copyWith(skipped = range, awaited = pending)
        val standing = ScriptedLedger(stored = parked)
        ParkedAggregates(standing).collect(parked.tokenAsRead).assert().isEqualTo(Parking.Refused(parked))
        ParkedAggregates(standing).clearSkipped(parked.tokenAsRead).afterOrNull.assert()
            .isEqualTo(entry.copyWith(awaited = pending, revision = 1))
    }

    @Test
    fun `a rejection parks in one step whatever the entry became meanwhile`(): Unit = runBlocking {
        val rejection = entry.copyWith(parkingId = "rejected", failedAt = 200)
        val answered = AwaitedReceipts.of(3, 1, true, emptySet(), receipt)

        // The retry hands over between the rejection's read and its write: its retries still go on.
        val awaiting = entry.copyWith(awaited = pending, retries = 1, lastRetryAt = 150)
        val ledger = ScriptedLedger(stored = awaiting)
        ledger.onRead = { count -> if (count == 1) ledger.stored = awaiting.handedOver(expiresAt = 900) }
        val taken = ParkedAggregates(ledger).takeOverRejection(rejection, receipt).afterOrNull!!
        taken.assert().isEqualTo(
            rejection.copyWith(retries = 1, lastRetryAt = 200, awaited = answered, revision = 2),
        )
        // Asked again, as after an answer that was lost, it tells its own write by the receipt.
        val again = ParkedAggregates(ledger).takeOverRejection(rejection.copyWith(parkingId = "again"), receipt)
        again.assert().isEqualTo(Parking.Refused(taken))
        taken.awaited!!.receipt.assert().isEqualTo(receipt)

        val none = ScriptedLedger()
        ParkedAggregates(none).takeOverRejection(rejection.copyWith(revision = 7), receipt).assert().isEqualTo(
            Parking.Changed(
                null,
                rejection.copyWith(awaited = AwaitedReceipts.of(3, 0, false, emptySet(), receipt)),
            ),
        )
        none.reads.assert().isZero()
    }

    @Test
    fun `a rejection of a skipped execution parks nothing, one from before or after it does`(): Unit = runBlocking {
        val kept = marker.copyWith(nextAttemptAt = 900)
        var asked = 0
        suspend fun reject(ledger: ScriptedLedger, version: Int, sequence: Long?): Parking {
            val rejection = entry.copyWith(parkingId = "rejected", fromVersion = version, failedAt = 200)
            return ParkedAggregates(ledger).takeOverRejection(rejection, receipt) {
                asked++
                sequence
            }
        }
        val skipped = ScriptedLedger(stored = kept)
        reject(skipped, version = 4, sequence = 5).assert().isEqualTo(Parking.Refused(kept))
        skipped.stored.assert().isEqualTo(kept)
        asked.assert().isEqualTo(1)

        // It came after the skip, or where it lies is not known.
        listOf(12 to 10L, 4 to null).forEach { (version, sequence) ->
            val parked = reject(ScriptedLedger(stored = kept), version, sequence).afterOrNull!!
            parked.fromVersion.assert().isEqualTo(version)
            parked.skipped.assert().isEqualTo(range)
        }
        asked.assert().isEqualTo(3)

        // Nobody asks where an execution lies that nothing was skipped before.
        reject(ScriptedLedger(stored = kept), version = 2, sequence = 1).afterOrNull!!.skipped.assert().isEqualTo(range)
        reject(ScriptedLedger(stored = waiting), version = 4, sequence = 5).changed.assert().isTrue()
        reject(ScriptedLedger(), version = 4, sequence = 5).changed.assert().isTrue()
        asked.assert().isEqualTo(3)
    }

    @Test
    fun `where an execution lies is asked once, however often the write is lost to another`(): Unit = runBlocking {
        var lost = 0
        val ledger = ScriptedLedger(stored = marker)
        ledger.onReplace = { before, _ -> if (before != null && ++lost <= 3) false else null }
        var asked = 0
        val later = entry.copyWith(parkingId = "rejected", fromVersion = 12)
        val parked = ParkedAggregates(ledger).takeOverRejection(later, receipt) {
            asked++
            10L
        }
        parked.changed.assert().isTrue()
        lost.assert().isEqualTo(4)
        asked.assert().isEqualTo(1)
    }

    @Test
    fun `a skip of a later execution leaves an earlier one the retries it spent`(): Unit = runBlocking {
        val ledger = ScriptedLedger(stored = waiting)
        val entries = ParkedAggregates(ledger)
        val failed = entry.copyWith(parkingId = "park-5", fromVersion = 5)
        entries.park(failed).changed.assert().isTrue()
        val skipped = entries.skipTo(failed.token, expiresAt = 1_000) { SkippedRange.of(5, 20) }.afterOrNull!!
        skipped.awaited.assert().isEqualTo(pending)
        skipped.nextAttemptAt.assert().isEqualTo(1_000L)

        val rejection = entry.copyWith(parkingId = "rejected", failedAt = 200)
        val parked = entries.takeOverRejection(rejection, receipt) { error("It is not among those skipped.") }
        parked.afterOrNull!!.let {
            it.fromVersion.assert().isEqualTo(3)
            it.retries.assert().isEqualTo(pending.retries)
            it.skipped.assert().isEqualTo(SkippedRange.of(5, 20))
        }
    }

    @Test
    fun `an entry that parks nothing is adopted as one, and what is resolved takes all with it`(): Unit = runBlocking {
        val inserted = ScriptedLedger()
        ParkedAggregates(inserted).adopt(waiting).afterOrNull.assert().isEqualTo(waiting.copyWith(revision = 0))

        val standing = ScriptedLedger(stored = entry)
        val adopted = ParkedAggregates(standing).adopt(waiting.copyWith(skipped = range)).afterOrNull!!
        adopted.assert().isEqualTo(entry.copyWith(skipped = range, awaited = pending, revision = 1))
        ParkedAggregates(standing).resolve(adopted.token).removedOrNull.assert().isEqualTo(adopted)
        standing.stored.assert().isNull()
    }
}
