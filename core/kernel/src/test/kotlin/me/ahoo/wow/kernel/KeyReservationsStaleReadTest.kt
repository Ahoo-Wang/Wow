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

package me.ahoo.wow.kernel

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a deposed MongoDB primary answers a plain read: the row as it was. A write finds out, its text being another; what
 * writes nothing has to ask a majority, or a key would never be confirmed, or never be released, and nobody would know.
 */
class KeyReservationsStaleReadTest {
    private val type = AggregateType("test", "user")
    private val scope = ReservationScope(type, "t", "user.name")
    private val key = ReservationKey(scope.namespace, scope.digestOf("ahoo"))
    private val owner = type.ref("t", "u-1")
    private val hold = ReservationHold("h-1", owner, "r-1", version = 1, sourceAppendId = null)

    private val rows = InMemoryReservationStore()

    /** Answers [stale] to every read but a majority's, and loses every write while [losing]. */
    private inner class Deposed : ReservationStore by rows {
        var stale: String? = null
        var losing = false
        var writes = 0

        override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? =
            if (majority) rows.read(scope, digest) else stale

        override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
            writes++
            return !losing && rows.replace(scope, digest, before, after)
        }
    }

    private val deposed = Deposed()
    private val keys = KeyReservations(deposed, InMemoryEventLog(partitions = 1))

    private suspend fun row() = ReservationRows(rows).read(scope, key.digest)

    @Test
    fun `a commit whose hold a plain read does not show is confirmed by what a majority holds`(): Unit = runBlocking {
        KeyReservations(rows, InMemoryEventLog(partitions = 1)).reserve(scope, key, hold).assert().isTrue()
        keys.confirm(scope, key, owner, 1, hold.id).lost.assert().isFalse()
        row()!!.conf.assert().isEqualTo(ReservationRow.Conf(owner, 1))
        // Confirmed already, as a majority says: neither a loss nor a write.
        deposed.writes = 0
        keys.confirm(scope, key, owner, 1, hold.id).lost.assert().isFalse()
        deposed.writes.assert().isEqualTo(0)
    }

    @Test
    fun `a release a plain read finds nothing for asks a majority when it is the subscription's`(): Unit = runBlocking {
        ReservationRows(rows).import(scope, key.digest, owner).assert().isEqualTo(owner)
        // The kernel's own release may miss it: the subscription's comes after it.
        keys.release(scope, key.digest, owner, 2).assert().isFalse()
        row().assert().isNotNull()
        keys.release(scope, key.digest, owner, 2, majority = true).assert().isTrue()
        row().assert().isNull()
    }

    @Test
    fun `a row that keeps changing under a write makes the store busy, after a bounded number of tries`(): Unit =
        runBlocking {
            keys.reserve(scope, key, hold).assert().isTrue()
            deposed.stale = row()!!.text
            deposed.losing = true
            val changes = listOf<suspend () -> Any>(
                { keys.confirm(scope, key, owner, 1, hold.id) },
                { keys.release(scope, key.digest, owner, 1) },
                { keys.abandon(scope, key.digest, hold) },
                { ReservationRows(deposed).import(scope, key.digest, owner) },
            )
            for (change in changes) {
                deposed.writes = 0
                val busy = assertThrows<StorageBusyException> { runBlocking { change() } }
                busy.message.assert().contains("user.name").doesNotContain("ahoo").doesNotContain(key.digest)
                deposed.writes.assert().isEqualTo(64)
            }
            row()!!.holds.map(ReservationHold::id).assert().containsExactly(hold.id)
        }

    @Test
    fun `a key is reserved by an aggregate of its own type only`(): Unit = runBlocking {
        val other = AggregateType("test", "team").ref("t", "t-1")
        assertThrows<IllegalArgumentException> {
            runBlocking {
                keys.reserve(
                    scope,
                    key,
                    ReservationHold("h-1", other, "r-1", version = 1, sourceAppendId = null)
                )
            }
        }
        assertThrows<IllegalArgumentException> {
            runBlocking { ReservationRows(rows).import(scope, key.digest, other) }
        }
        deposed.writes.assert().isEqualTo(0)
    }

    @Test
    fun `a non-positive time to live is refused before touching the store`(): Unit = runBlocking {
        for (bad in listOf(Duration.ZERO, (-1).seconds)) {
            assertThrows<IllegalArgumentException> {
                runBlocking {
                    KeyReservations(deposed, InMemoryEventLog(partitions = 1), ttl = bad).reserve(scope, key, hold)
                }
            }
        }
        deposed.writes.assert().isEqualTo(0)
    }

    @Test
    fun `releasedSince checks key changes via readKeyChanges without scanning full event streams`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog(partitions = 1)
            backing.append(
                EventStreamRecord(
                    ref = owner,
                    version = 1,
                    commandId = "c-1",
                    requestId = "r-1",
                    commandType = "test.user.Register",
                    commitTime = 1L,
                    events = listOf(EventRecord("test.user.Registered", 1, "{}")),
                    scope = Scope.NONE,
                    keyChanges = KeyChanges.of(reserved = listOf(key), hold = hold.id),
                    appendId = "a-1",
                ),
                null,
            )
            backing.append(
                EventStreamRecord(
                    ref = owner,
                    version = 2,
                    commandId = "c-2",
                    requestId = "r-2",
                    commandType = "test.user.Rename",
                    commitTime = 2L,
                    events = listOf(EventRecord("test.user.Renamed", 1, "{}")),
                    scope = Scope.NONE,
                    keyChanges = KeyChanges.of(released = listOf(key)),
                    appendId = "a-2",
                ),
                null,
            )
            var fullReads = 0
            var keyChangeReads = 0
            val countingLog = object : EventLog by backing {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int) =
                    backing.read(ref, fromVersion, toVersion).also { fullReads++ }

                override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> {
                    keyChangeReads++
                    return backing.readKeyChanges(ref, fromVersion)
                }
            }
            val reservations = KeyReservations(InMemoryReservationStore(), countingLog)
            // Missing hold triggers releasedSince(key, owner, 1) which must use readKeyChanges, never full stream read.
            reservations.confirm(scope, key, owner, 1, hold.id).lost.assert().isFalse()
            fullReads.assert().isEqualTo(0)
            keyChangeReads.assert().isEqualTo(1)
        }
}
