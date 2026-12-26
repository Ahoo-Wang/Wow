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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/**
 * [ParkedAggregates]'s CAS loop over [FailureLedger.parked] and [FailureLedger.replace]: exercises exact
 * interleavings (lost CAS races, resolve-and-repark at revision 0, mid-flight resolution during park/adopt,
 * `Parking.Absent` vs `Parking.Refused` vs `Parking.Changed`, and busy exhaustion).
 */
class ParkedAggregatesTest {
    private val subscription = SubscriptionId("shop", "Projector.on")
    private val ref = AggregateType("shop", "cart").ref("tenant", "x")
    private val entry = ParkedAggregate.of(subscription, ref, 0, 1, "failed", 100, parkingId = "park-1")

    private class ScriptedLedger(
        var stored: ParkedAggregate? = null,
        var onRead: (Int) -> Unit = {},
        var onReplace: (ParkedAggregate?, ParkedAggregate?) -> Boolean? = { _, _ -> null },
    ) : FailureLedger {
        var reads = 0
        var replaces = 0
        var holds = 0

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            reads++
            val current = stored
            onRead(reads)
            return current
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            replaces++
            onReplace(before, after)?.let { return it }
            return when {
                before == null -> (stored == null).also { if (it) stored = after }
                after == null -> matches(stored, before).also { if (it) stored = null }
                else -> matches(stored, before).also { if (it) stored = after }
            }
        }

        override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef): Boolean {
            holds++
            val current = stored ?: return false
            stored = current.copyWith(revision = current.revision + 1)
            return true
        }

        override suspend fun list(
            subscription: SubscriptionId,
            after: AggregateRef?,
            limit: Int,
            tenantId: String?,
        ): List<ParkedAggregate> = listOfNotNull(stored)

        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> = listOfNotNull(stored)

        override suspend fun count(subscription: SubscriptionId, max: Int): Int = if (stored == null) 0 else 1

        private fun matches(current: ParkedAggregate?, expected: ParkedAggregate): Boolean = current != null &&
            current.parkingId == expected.parkingId &&
            current.revision == expected.revision
    }

    @Test
    fun `park inserts in 1 RTT without reading when absent and re-inserts if resolved mid-flight`(): Unit = runBlocking {
        val fast = ScriptedLedger()
        val inserted = ParkedAggregates(fast).park(entry.copyWith(revision = 5))
        inserted.assert().isEqualTo(Parking.Changed(null, entry))
        fast.reads.assert().isZero()
        fast.replaces.assert().isEqualTo(1)

        // First insert loses to an entry that is then resolved before park reads it back.
        var first = true
        val midFlight = ScriptedLedger(
            stored = entry.copyWith(fromVersion = 5),
            onReplace = { before, _ ->
                if (first && before == null) {
                    first = false
                    false
                } else {
                    null
                }
            },
            onRead = { /* resolved before read */ },
        )
        midFlight.stored = null
        val recovered = ParkedAggregates(midFlight).park(entry)
        recovered.assert().isEqualTo(Parking.Changed(null, entry))
        midFlight.reads.assert().isEqualTo(1)
        midFlight.replaces.assert().isEqualTo(2)
    }

    @Test
    fun `a write that lost to another reads the entry again and applies the transition to what that write left`(): Unit =
        runBlocking {
            val ledger = ScriptedLedger(stored = entry)
            ledger.onRead = { count ->
                if (count == 1) ledger.stored = ledger.stored!!.requested(LedgerRequest.RETRY)
            }
            val spec = ParkedRetrySpec.of(maxRetries = 2)
            val result = ParkedAggregates(ledger).applyRetrySpec(entry.token, spec)
            ledger.reads.assert().isEqualTo(2)
            result.afterOrNull.assert().isEqualTo(ledger.stored)
            ledger.stored!!.revision.assert().isEqualTo(2)
            ledger.stored!!.retrySpec.assert().isEqualTo(spec)
            ledger.stored!!.request.assert().isEqualTo(LedgerRequest.RETRY)
        }

    @Test
    fun `a resolve and new park at revision 0 between read and write never overwrites the new parking (#8969)`(): Unit =
        runBlocking {
            val second = entry.copyWith(parkingId = "park-2", fromVersion = 2, reason = "second", failedAt = 200)
            val spec = ParkedRetrySpec.of(maxRetries = 5)

            // Token naming park-1: after park-1 is replaced by park-2 at revision 0, replace rejects and re-read returns Refused(park-2).
            val named = ScriptedLedger(stored = entry)
            named.onRead = { count -> if (count == 1) named.stored = second }
            val stale = ParkedAggregates(named).applyRetrySpec(entry.token, spec)
            stale.assert().isEqualTo(Parking.Refused(second))
            named.reads.assert().isEqualTo(2)
            named.stored.assert().isEqualTo(second)
        }

    @Test
    fun `Parking distinguishes Absent from Refused and rejects invalid tokens and revisions`(): Unit = runBlocking {
        val empty = ScriptedLedger()
        val entries = ParkedAggregates(empty)
        entries.request(entry.token, LedgerRequest.SKIP).assert().isEqualTo(Parking.Absent)
        entries.resolve(entry.token).assert().isEqualTo(Parking.Absent)
        entries.repark(entry.token, entry).assert().isEqualTo(Parking.Absent)
        empty.replaces.assert().isZero()

        val held = ScriptedLedger(stored = entry)
        val populated = ParkedAggregates(held)
        populated.claimRetry(entry.token.atRevision(3), until = 200).assert().isEqualTo(Parking.Refused(entry))
        populated.markRecoverable(entry.copyWith(parkingId = "other").token, Recoverable.RECOVERABLE)
            .assert().isEqualTo(Parking.Refused(entry))
        held.replaces.assert().isZero()

        assertThrownBy<IllegalArgumentException> { ParkingToken(subscription, ref, " ") }
        assertThrownBy<IllegalArgumentException> { ParkingToken(subscription, ref, "p", partition = -1) }
        assertThrownBy<IllegalArgumentException> { ParkingToken(subscription, ref, "p", revision = -1) }
        assertThrownBy<IllegalArgumentException> { runBlocking { populated.claimRetry(entry.token, 0) } }
        assertThrownBy<IllegalArgumentException> { runBlocking { populated.schedule(entry.token, 0) } }
        assertThrownBy<IllegalArgumentException> { runBlocking { populated.claimRequest(entry.token, 0) } }
        assertThrownBy<IllegalArgumentException> { runBlocking { populated.takeRequest(entry.token) } }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { populated.restate(entry.token, "r", 0, 0, null, null, Recoverable.UNKNOWN) }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { populated.restate(entry.tokenAsRead, "r", 0, -1, null, null, Recoverable.UNKNOWN) }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking {
                populated.repark(
                    ParkingToken(subscription, AggregateType("shop", "cart").ref("tenant", "other"), "park-1"),
                    entry,
                )
            }
        }
    }

    @Test
    fun `a claimed retry is leased alone, and counted once as it starts (#10767)`(): Unit = runBlocking {
        val ledger = ScriptedLedger(stored = entry)
        val entries = ParkedAggregates(ledger)
        val leased = entries.claimRetry(entry.tokenAsRead, until = 200).afterOrNull!!
        leased.assert().isEqualTo(entry.copyWith(nextAttemptAt = 200, revision = 1))
        leased.retries.assert().isZero()
        leased.lastRetryAt.assert().isNull()

        val counted = entry.copyWith(retries = 1, lastRetryAt = 150, revision = 2)
        entries.countRetry(entry.token, until = 200, at = 150).assert().isEqualTo(Parking.Changed(leased, counted))
        // The count took the lease off: it starts one run, and no other owner's.
        entries.countRetry(entry.token, until = 200, at = 160).assert().isEqualTo(Parking.Refused(counted))
        ledger.stored.assert().isEqualTo(counted)
    }

    @Test
    fun `a retry is not counted once another owner leased it or an operator changed the entry (#10767)`(): Unit =
        runBlocking {
            val leased = entry.claimedRetry(200)
            listOf(
                leased.claimedRetry(300),
                leased.markedRecoverable(Recoverable.RECOVERABLE),
                leased.withRetrySpec(ParkedRetrySpec.of(maxRetries = 2)),
                leased.requested(LedgerRequest.SKIP),
                // An operator's request another owner claimed until the same time is no lease of this retry.
                leased.requested(LedgerRequest.RETRY).claimedRequest(200),
                leased.copyWith(parkingId = "park-2"),
            ).forEach { changed ->
                val ledger = ScriptedLedger(stored = changed)
                ParkedAggregates(ledger).countRetry(entry.token, until = 200, at = 150)
                    .assert().isEqualTo(Parking.Refused(changed))
                ledger.stored.assert().isEqualTo(changed)
            }
            ParkedAggregates(ScriptedLedger()).countRetry(entry.token, until = 200, at = 150)
                .assert().isEqualTo(Parking.Absent)
        }

    @Test
    fun `an entry held back behind the parking since the lease does not keep the retry from being counted (#10767)`():
        Unit = runBlocking {
        val ledger = ScriptedLedger(stored = entry)
        val entries = ParkedAggregates(ledger)
        val leased = entries.claimRetry(entry.tokenAsRead, until = 200).afterOrNull!!
        entries.hold(subscription, ref).assert().isTrue()
        // What stood before the count is told: the retry sees from its revision that an entry came in between.
        entries.countRetry(leased.token, until = 200, at = 150).assert().isEqualTo(
            Parking.Changed(
                leased.copyWith(revision = 2),
                entry.copyWith(retries = 1, lastRetryAt = 150, revision = 3),
            ),
        )
    }

    @Test
    fun `exhausted CAS retries throw StorageBusyException`() {
        val contended = ScriptedLedger(stored = entry, onReplace = { _, _ -> false })
        assertThrownBy<StorageBusyException> {
            runBlocking { ParkedAggregates(contended).markRecoverable(entry.token, Recoverable.RECOVERABLE) }
        }
    }
}
