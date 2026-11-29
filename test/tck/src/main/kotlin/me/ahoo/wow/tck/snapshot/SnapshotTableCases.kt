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

package me.ahoo.wow.tck.snapshot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.snapshot.SnapshotFill.BACKFILL
import me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The records of a store's snapshot tables ([me.ahoo.wow.spi.snapshot.SnapshotRebuildStore]): claims, a table removed
 * under its record and a renewal. A family of the [SnapshotStoreSpec] chain ([SnapshotStoreFixtures]).
 */
@WowSpi
abstract class SnapshotTableCases internal constructor() : SnapshotStoreFixtures() {
    @Test
    fun `a table's first claim records it at the revision, not yet backfilled, with who fills it`(): Unit =
        runBlocking {
            val store = createStore()
            val other = AggregateType(context, "other")
            store.rebuild.table(type).assert().isNull()
            store.rebuild.claim(type, 1, SUBSCRIPTION).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, backfilled = false, fill = SUBSCRIPTION))
            store.rebuild.table(type).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, backfilled = false, fill = SUBSCRIPTION))
            store.rebuild.claim(other, 2, BACKFILL).assert()
                .isEqualTo(SnapshotTable(2, rebuilding = true, backfilled = false, fill = BACKFILL))
            store.rebuild.table(other).assert()
                .isEqualTo(SnapshotTable(2, rebuilding = true, backfilled = false, fill = BACKFILL))
            store.rebuild.claim(type, 1, BACKFILL).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, backfilled = false, fill = SUBSCRIPTION))
        }

    @Test
    fun `a claim raises the revision, and lowers it only for a rollback, keeping who fills the table`(): Unit =
        runBlocking {
            val store = createStore()
            store.rebuild.claim(type, 1, BACKFILL)
            store.rebuild.mark(type, 1, backfilled = true).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = false, fill = BACKFILL))
            store.rebuild.claim(type, 2, SUBSCRIPTION).assert()
                .isEqualTo(SnapshotTable(2, rebuilding = true, fill = BACKFILL))
            store.rebuild.mark(type, 1, rebuilding = false).assert().isNull()
            store.rebuild.mark(type, 2, rebuilding = false).assert().isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.mark(type, 2).assert().isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.mark(type, 1).assert().isNull()
            store.rebuild.claim(type, 1, SUBSCRIPTION).assert().isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.claim(type, 2, SUBSCRIPTION, lower = true).assert()
                .isEqualTo(SnapshotTable(2, fill = BACKFILL))
            store.rebuild.claim(type, 1, SUBSCRIPTION, lower = true).assert()
                .isEqualTo(SnapshotTable(1, rebuilding = true, fill = BACKFILL))
            store.rebuild.table(type).assert().isEqualTo(SnapshotTable(1, rebuilding = true, fill = BACKFILL))
            store.rebuild.mark(AggregateType(context, "unclaimed"), 1, rebuilding = false).assert().isNull()
        }

    @Test
    fun `concurrent claims leave one revision`(): Unit = runBlocking {
        val store = createStore()
        val claimed = coroutineScope {
            (1..CONCURRENT_VERSIONS).map { index ->
                async(Dispatchers.Default) { store.rebuild.claim(type, index % 3 + 1, SUBSCRIPTION) }
            }.awaitAll()
        }
        claimed.forEach { it.revision.assert().isBetween(1, 3) }
        store.rebuild.table(type)!!.revision.assert().isEqualTo(3)
        store.rebuild.claim(type, 3, SUBSCRIPTION).revision.assert().isEqualTo(3)
    }

    @Test
    fun `concurrent first claims of two fills leave one, which every later claim reads`(): Unit = runBlocking {
        val store = createStore()
        val claimed = coroutineScope {
            (1..CONCURRENT_VERSIONS).map { index ->
                val fill = if (index % 2 == 0) SUBSCRIPTION else BACKFILL
                async(Dispatchers.Default) { store.rebuild.claim(type, 1, fill) }
            }.awaitAll()
        }
        // Certain: only the claim that creates the record writes its fill, which the store makes atomic, and each claim
        // returns the record after it, so every one of them reads the fill that first claim wrote.
        val recorded = store.rebuild.table(type)!!.fill
        claimed.map { it.fill }.distinct().assert().containsExactly(recorded)
    }

    @Test
    fun `a table's record should keep a field a later version added through every write of it`(): Unit = runBlocking {
        val store = createStore()
        store.rebuild.claim(type, 1, SUBSCRIPTION)
        // No version of Wow writes it; a node of a later version does, and every write of this version keeps it.
        recordField(type, LATER_FIELD).assert().isNull()
        assumeTrue(writeRecordField(type, LATER_FIELD, "kept"), "The spec cannot write a field into a table's record.")
        store.assumeRenews()
        suspend fun keptAfter(write: String) =
            recordField(type, LATER_FIELD).assert().describedAs("after $write").isEqualTo("kept")
        store.rebuild.claim(type, 2, SUBSCRIPTION).assert()
            .isEqualTo(SnapshotTable(2, rebuilding = true, backfilled = false, fill = SUBSCRIPTION))
        keptAfter("a claim")
        store.rebuild.mark(type, 2, rebuilding = false, backfilled = true).assert()
            .isEqualTo(SnapshotTable(2, fill = SUBSCRIPTION))
        keptAfter("a mark")
        store.rebuild.renew(type, 2).assert()
            .isEqualTo(SnapshotTable(2, backfilled = false, fill = BACKFILL, generation = 2))
        keptAfter("a renewal")
        store.rebuild.markBackfilled(type, 2, 2).assert().isEqualTo(SnapshotTable(2, fill = BACKFILL, generation = 2))
        keptAfter("a backfill's mark")
        // The removal's mark last: it needs a table the spec can remove, as an operator would.
        assumeTrue(removeTable(type), "The store cannot remove a table.")
        createStore().rebuild.table(type).assert()
            .isEqualTo(SnapshotTable(2, fill = BACKFILL, removed = true, generation = 2))
        keptAfter("a removal's mark")
    }

    @Test
    fun `a table removed under its record should be served no more, its record saying removed from then on`(): Unit =
        runBlocking {
            val store = createStore()
            val claimedOnly = AggregateType(context, "claimed")
            store.rebuild.claim(type, 1, SUBSCRIPTION)
            store.rebuild.claim(claimedOnly, 1, SUBSCRIPTION)
            store.rebuild.mark(type, 1, backfilled = true)
            store.save(snapshot("a", 1)).assert().isTrue()
            assumeTrue(removeTable(type), "The store cannot remove a table.")
            // As a node that starts again finds it.
            val restarted = createStore()
            restarted.rebuild.table(type).assert().isEqualTo(SnapshotTable(1, fill = SUBSCRIPTION, removed = true))
            // The first claim made the table before recording it: one claimed and never written is not removed.
            restarted.rebuild.table(claimedOnly)!!.removed.assert().isFalse()
            val ref = type.ref("tenant", "a")
            restarted.save(snapshot("a", 2)).assert().isFalse()
            restarted.saveAll(listOf(snapshot("a", 3), snapshot("b", 1))).map { it.written }.assert()
                .containsExactly(false, false)
            restarted.rebuild.rewrite(snapshot("a", 3)).assert().isFalse()
            restarted.rebuild.markStale(ref).assert().isFalse()
            restarted.load(ref).assert().isNull()
            restarted.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
            restarted.rebuild.claim(type, 2, SUBSCRIPTION).removed.assert().isTrue()
            restarted.rebuild.mark(type, 2, rebuilding = false, backfilled = true)!!.removed.assert().isTrue()
            // Recorded, it stays removed for every store after, which does not create it again.
            val later = createStore()
            later.rebuild.table(type)!!.removed.assert().isTrue()
            later.save(snapshot("a", 4)).assert().isFalse()
            later.load(ref).assert().isNull()
            later.rebuild.table(claimedOnly)!!.removed.assert().isFalse()
        }

    @Test
    fun `a renewal should reset a table's record while its generation is lower, a removed table served again`(): Unit =
        runBlocking {
            val store = createStore()
            store.rebuild.claim(type, 1, SUBSCRIPTION)
            store.assumeRenews()
            store.rebuild.mark(type, 1, rebuilding = true, backfilled = true)
            store.save(snapshot("a", 1)).assert().isTrue()
            // Another node renews it, of a store whose tables it can remove, as it does what an operator removed.
            val other = if (removeTable(type)) {
                // The running store finds it removed, by its round's read of the record or by a write that misses.
                store.rebuild.table(type)
                store.save(snapshot("a", 2)).assert().isFalse()
                store.rebuild.table(type)!!.removed.assert().isTrue()
                createStore()
            } else {
                store
            }
            // The structure made, the record reset; its revision and rebuilding stay.
            val renewed = SnapshotTable(1, rebuilding = true, backfilled = false, fill = BACKFILL, generation = 2)
            other.rebuild.renew(type, 2).assert().isEqualTo(renewed)
            // The running store reads the record at its next round, and serves the table again.
            store.rebuild.table(type).assert().isEqualTo(renewed)
            store.save(snapshot("a", 3)).assert().isTrue()
            store.load(type.ref("tenant", "a")).assertSameAs(snapshot("a", 3))
            // The same generation again is one renewal, a lower one leaves the record.
            other.rebuild.renew(type, 2).assert().isEqualTo(renewed)
            store.rebuild.renew(type, 1).assert().isEqualTo(renewed)
            // A table with no record is claimed first.
            store.rebuild.renew(AggregateType(context, "unclaimed"), 2).assert().isNull()
        }

    @Test
    fun `a removal found before a renewal should mark only the record it checked, the renewed table served`(): Unit =
        runBlocking {
            val gate = RecordWriteGate()
            val checking = gatedStore(gate)
            val store = createStore()
            store.rebuild.claim(type, 1, SUBSCRIPTION)
            store.assumeRenews()
            store.rebuild.mark(type, 1, backfilled = true)
            store.save(snapshot("a", 1)).assert().isTrue()
            assumeTrue(removeTable(type), "The store cannot remove a table.")
            // A node of generation 1 starts and finds the structure missing; its mark waits while a node of generation
            // 2 renews the table, as the operator's rolling restart has them.
            val renewed = SnapshotTable(1, backfilled = false, fill = BACKFILL, generation = 2)
            gate.arm()
            val check = async(Dispatchers.Default) { checking.rebuild.table(type) }
            try {
                gate.held(check).assert().isTrue()
                createStore().rebuild.renew(type, 2).assert().isEqualTo(renewed)
            } finally {
                gate.release()
            }
            // Its mark lands on no record: it answers the renewed one, not removed, and both nodes serve it.
            check.await().assert().isEqualTo(renewed)
            store.rebuild.table(type).assert().isEqualTo(renewed)
            checking.rebuild.table(type).assert().isEqualTo(renewed)
            checking.save(snapshot("a", 2)).assert().isTrue()
        }

    @Test
    fun `two nodes that find a table removed at once should both serve it no more, a node after them writing nothing`():
        Unit = runBlocking {
        val gate = RecordWriteGate()
        val late = gatedStore(gate)
        val store = createStore()
        store.rebuild.claim(type, 1, SUBSCRIPTION)
        store.save(snapshot("a", 1)).assert().isTrue()
        assumeTrue(removeTable(type), "The store cannot remove a table.")
        // Both nodes find the structure missing; the late one's mark waits while the other's lands.
        gate.arm()
        val check = async(Dispatchers.Default) { late.rebuild.table(type) }
        try {
            gate.held(check).assert().isTrue()
            createStore().rebuild.table(type)!!.removed.assert().isTrue()
        } finally {
            gate.release()
        }
        // The late mark lands on a record already removed: it answers removed all the same.
        check.await()!!.removed.assert().isTrue()
        late.save(snapshot("a", 2)).assert().isFalse()
        // A node that starts after them, its first call a write, finds it removed by its record and writes nothing.
        createStore().save(snapshot("a", 3)).assert().isFalse()
        store.rebuild.table(type).assert()
            .isEqualTo(SnapshotTable(1, backfilled = false, fill = SUBSCRIPTION, removed = true))
    }

    @Test
    fun `two renewals at once should reset the record once, the later write changing nothing`(): Unit = runBlocking {
        val gate = RecordWriteGate()
        val late = gatedStore(gate)
        val store = createStore()
        store.rebuild.claim(type, 1, SUBSCRIPTION)
        store.assumeRenews()
        // The late node has used the table, as a running node has, so its renewal's first record write is its reset.
        late.rebuild.table(type)!!.generation.assert().isEqualTo(1)
        // Both nodes read generation 1; the late one's reset waits while the other renews and its backfill is marked.
        gate.arm()
        val renewal = async(Dispatchers.Default) { late.rebuild.renew(type, 2) }
        val marked = SnapshotTable(1, fill = BACKFILL, generation = 2)
        try {
            gate.held(renewal).assert().isTrue()
            store.rebuild.renew(type, 2).assert()
                .isEqualTo(SnapshotTable(1, backfilled = false, fill = BACKFILL, generation = 2))
            store.rebuild.markBackfilled(type, 1, 2).assert().isEqualTo(marked)
        } finally {
            gate.release()
        }
        // The late reset finds the record at its generation already: the mark stays.
        renewal.await().assert().isEqualTo(marked)
        store.rebuild.table(type).assert().isEqualTo(marked)
    }

    @Test
    fun `a backfill's mark should hold only at the generation it was checked at`(): Unit = runBlocking {
        val store = createStore()
        store.rebuild.claim(type, 1, SUBSCRIPTION)
        store.assumeRenews()
        store.rebuild.markBackfilled(type, 1, 1)!!.backfilled.assert().isTrue()
        store.rebuild.renew(type, 2)
        store.rebuild.renew(type, 3)
        // Checked at 2 while another node renewed it to 3: nothing is marked, nor at another revision.
        store.rebuild.markBackfilled(type, 1, 2).assert().isNull()
        store.rebuild.markBackfilled(type, 2, 3).assert().isNull()
        store.rebuild.table(type)!!.backfilled.assert().isFalse()
        val marked = SnapshotTable(1, fill = BACKFILL, generation = 3)
        store.rebuild.markBackfilled(type, 1, 3).assert().isEqualTo(marked)
        store.rebuild.markBackfilled(type, 1, 3).assert().isEqualTo(marked)
        store.rebuild.markBackfilled(AggregateType(context, "unclaimed"), 1, 1).assert().isNull()
    }
}
