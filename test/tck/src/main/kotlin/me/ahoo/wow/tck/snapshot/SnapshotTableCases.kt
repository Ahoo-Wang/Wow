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
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The records of a store's snapshot tables ([me.ahoo.wow.spi.snapshot.SnapshotRebuildStore]): `prepare`, whole-record
 * compare-and-set `replace`, a table removed under its record, and renewals. A family of the [SnapshotStoreSpec] chain
 * ([SnapshotStoreFixtures]).
 */
@WowSpi
abstract class SnapshotTableCases internal constructor() : SnapshotStoreFixtures() {
    private fun firstTable(
        revision: Int = 1,
        accessSchema: String = "",
        rebuilding: Boolean = true,
        backfilled: Boolean = false,
        fill: me.ahoo.wow.spi.snapshot.SnapshotFill = SUBSCRIPTION,
    ) = SnapshotTable(
        revision = revision,
        accessSchema = accessSchema,
        epoch = 1,
        rebuilding = rebuilding,
        backfilled = backfilled,
        fill = fill,
    )

    @Test
    fun `a table's first replace records it, and whole-record replace checks every field`(): Unit = runBlocking {
        val store = createStore()
        val other = AggregateType(context, "other")
        store.rebuild.table(type).assert().isNull()
        store.rebuild.prepare(type)
        val first = firstTable(revision = 1, accessSchema = "region:string", fill = SUBSCRIPTION)
        store.rebuild.replace(type, before = null, after = first).assert().isTrue()
        store.rebuild.table(type).assert().isEqualTo(first)
        // A second insert from null is refused.
        store.rebuild.replace(type, before = null, after = firstTable(fill = BACKFILL)).assert().isFalse()
        store.rebuild.table(type).assert().isEqualTo(first)

        // Marking bumps marks and keeps rebuilding; a seal with stale marks is refused.
        val marked = first.marked()
        store.rebuild.replace(type, first, marked).assert().isTrue()
        store.rebuild.replace(type, first, first.finished()).assert().isFalse()
        val finished = marked.finished()
        store.rebuild.replace(type, marked, finished).assert().isTrue()
        store.rebuild.table(type).assert().isEqualTo(finished)

        // Filling and claiming advance fields atomically.
        val filled = finished.filled()
        store.rebuild.replace(type, finished, filled).assert().isTrue()
        val claimed = filled.claimed(revision = 2, accessSchema = "region:string,tier:integer")
        store.rebuild.replace(type, filled, claimed).assert().isTrue()
        store.rebuild.table(type).assert().isEqualTo(claimed)

        // Replacing a missing record with non-null before is refused.
        store.rebuild.replace(other, first, first.finished()).assert().isFalse()
        store.rebuild.table(other).assert().isNull()
    }

    @Test
    fun `concurrent first replaces leave one record, which every reader sees`(): Unit = runBlocking {
        val store = createStore()
        store.rebuild.prepare(type)
        val outcomes = coroutineScope {
            (1..CONCURRENT_VERSIONS).map { index ->
                val fill = if (index % 2 == 0) SUBSCRIPTION else BACKFILL
                async(Dispatchers.Default) {
                    store.rebuild.replace(type, before = null, after = firstTable(fill = fill))
                }
            }.awaitAll()
        }
        outcomes.count { it }.assert().isEqualTo(1)
        val recorded = checkNotNull(store.rebuild.table(type))
        recorded.epoch.assert().isEqualTo(1)
    }

    @Test
    fun `a table's record should keep a field a later version added through every write of it`(): Unit = runBlocking {
        val store = createStore()
        store.rebuild.prepare(type)
        val initial = firstTable(fill = SUBSCRIPTION)
        store.rebuild.replace(type, null, initial).assert().isTrue()
        // No version of Wow writes it; a node of a later version does, and every write of this version keeps it.
        recordField(type, LATER_FIELD).assert().isNull()
        assumeTrue(writeRecordField(type, LATER_FIELD, "kept"), "The spec cannot write a field into a table's record.")
        suspend fun keptAfter(write: String) =
            recordField(type, LATER_FIELD).assert().describedAs("after $write").isEqualTo("kept")

        val claimed = initial.claimed(2, "region:string")
        store.rebuild.replace(type, initial, claimed).assert().isTrue()
        store.rebuild.table(type).assert().isEqualTo(claimed)
        keptAfter("a claim")

        val marked = claimed.marked()
        store.rebuild.replace(type, claimed, marked).assert().isTrue()
        keptAfter("a mark")

        val finished = marked.finished().filled()
        store.rebuild.replace(type, marked, finished).assert().isTrue()
        keptAfter("a finish and fill")

        store.rebuild.prepare(type)
        val renewed = finished.renewed(2)
        store.rebuild.replace(type, finished, renewed).assert().isTrue()
        store.rebuild.table(type).assert().isEqualTo(renewed)
        keptAfter("a renewal")

        // The removal's mark last: it needs a table the spec can remove, as an operator would.
        assumeTrue(removeTable(type), "The store cannot remove a table.")
        createStore().rebuild.table(type).assert().isEqualTo(renewed.copyWith(removed = true))
        keptAfter("a removal's mark")
    }

    @Test
    fun `a table removed under its record should be served no more, its record saying removed from then on`(): Unit =
        runBlocking {
            val store = createStore()
            val claimedOnly = AggregateType(context, "claimed")
            store.rebuild.prepare(type)
            store.rebuild.prepare(claimedOnly)
            val initial = firstTable(fill = SUBSCRIPTION).finished().filled()
            store.rebuild.replace(type, null, initial).assert().isTrue()
            store.rebuild.replace(claimedOnly, null, firstTable(fill = SUBSCRIPTION)).assert().isTrue()
            store.save(snapshot("a", 1).copyWith(epoch = 1)).written.assert().isTrue()
            assumeTrue(removeTable(type), "The store cannot remove a table.")
            // As a node that starts again finds it.
            val restarted = createStore()
            val removed = initial.copyWith(removed = true)
            restarted.rebuild.table(type).assert().isEqualTo(removed)
            // Prepare created the structure before the first claim: one claimed and never written is not removed.
            restarted.rebuild.table(claimedOnly)!!.removed.assert().isFalse()
            val ref = type.ref("tenant", "a")
            restarted.save(snapshot("a", 2).copyWith(epoch = 1)).written.assert().isFalse()
            restarted.saveAll(listOf(snapshot("a", 3), snapshot("b", 1))).map { it.written }.assert()
                .containsExactly(false, false)
            restarted.rebuild.rewrite(snapshot("a", 3).copyWith(epoch = 1), snapshot("a", 1).copyWith(epoch = 1).tag)
                .assert().isFalse()
            restarted.rebuild.markStale(ref).assert().isFalse()
            restarted.load(ref).assert().isNull()
            restarted.rebuild.pending(type, 2, limit = 10).assert().isEmpty()
            restarted.rebuild.outdated(type, "0123456789abcdef").assert().isFalse()
            // Recorded, it stays removed for every store after, which does not create it again implicitly.
            val later = createStore()
            later.rebuild.table(type)!!.removed.assert().isTrue()
            later.save(snapshot("a", 4)).written.assert().isFalse()
            later.load(ref).assert().isNull()
            (later.rebuild.newest(type) is SnapshotNewest.Found).assert().isFalse()
            later.rebuild.outdated(type, "0123456789abcdef").assert().isFalse()
            later.rebuild.table(claimedOnly)!!.removed.assert().isFalse()
        }

    @Test
    fun `a renewal via prepare and replace should restore a removed table`(): Unit = runBlocking {
        val store = createStore()
        store.rebuild.prepare(type)
        val initial = firstTable(fill = SUBSCRIPTION).filled()
        store.rebuild.replace(type, null, initial).assert().isTrue()
        store.save(snapshot("a", 1).copyWith(epoch = 1)).written.assert().isTrue()
        val other = if (removeTable(type)) {
            store.rebuild.table(type)
            store.save(snapshot("a", 2).copyWith(epoch = 1)).written.assert().isFalse()
            store.rebuild.table(type)!!.removed.assert().isTrue()
            createStore()
        } else {
            store
        }
        val beforeRenew = checkNotNull(other.rebuild.table(type))
        val renewed = beforeRenew.renewed(2)
        other.rebuild.prepare(type)
        other.rebuild.replace(type, beforeRenew, renewed).assert().isTrue()
        store.rebuild.table(type).assert().isEqualTo(renewed)
        store.save(snapshot("a", 3).copyWith(epoch = 2)).written.assert().isTrue()
        store.load(type.ref("tenant", "a")).assertSameAs(snapshot("a", 3).copyWith(epoch = 2))
    }

    @Test
    fun `a removal found before a renewal should mark only the record it checked, the renewed table served`(): Unit =
        runBlocking {
            val gate = RecordWriteGate()
            val checking = gatedStore(gate)
            val store = createStore()
            store.rebuild.prepare(type)
            val initial = firstTable(fill = SUBSCRIPTION).finished().filled()
            store.rebuild.replace(type, null, initial).assert().isTrue()
            store.save(snapshot("a", 1).copyWith(epoch = 1)).written.assert().isTrue()
            assumeTrue(removeTable(type), "The store cannot remove a table.")
            val renewed = initial.renewed(2)
            gate.arm()
            val check = async(Dispatchers.Default) { checking.rebuild.table(type) }
            try {
                gate.held(check).assert().isTrue()
                val renewer = createStore()
                renewer.rebuild.prepare(type)
                renewer.rebuild.replace(type, initial, renewed).assert().isTrue()
            } finally {
                gate.release()
            }
            check.await().assert().isEqualTo(renewed)
            store.rebuild.table(type).assert().isEqualTo(renewed)
            checking.rebuild.table(type).assert().isEqualTo(renewed)
            checking.save(snapshot("a", 2).copyWith(epoch = 2)).written.assert().isTrue()
        }

    @Test
    fun `two nodes that find a table removed at once should both serve it no more, a node after them writing nothing`():
        Unit = runBlocking {
        val gate = RecordWriteGate()
        val late = gatedStore(gate)
        val store = createStore()
        store.rebuild.prepare(type)
        val initial = firstTable(fill = SUBSCRIPTION)
        store.rebuild.replace(type, null, initial).assert().isTrue()
        store.save(snapshot("a", 1).copyWith(epoch = 1)).written.assert().isTrue()
        assumeTrue(removeTable(type), "The store cannot remove a table.")
        gate.arm()
        val check = async(Dispatchers.Default) { late.rebuild.table(type) }
        try {
            gate.held(check).assert().isTrue()
            createStore().rebuild.table(type)!!.removed.assert().isTrue()
        } finally {
            gate.release()
        }
        check.await()!!.removed.assert().isTrue()
        late.save(snapshot("a", 2).copyWith(epoch = 1)).written.assert().isFalse()
        createStore().save(snapshot("a", 3).copyWith(epoch = 1)).written.assert().isFalse()
        store.rebuild.table(type).assert().isEqualTo(initial.copyWith(removed = true))
    }

    @Test
    fun `two renewals at once should reset the record once, the later replace refused`(): Unit = runBlocking {
        val gate = RecordWriteGate()
        val late = gatedStore(gate)
        val store = createStore()
        store.rebuild.prepare(type)
        val initial = firstTable(fill = SUBSCRIPTION)
        store.rebuild.replace(type, null, initial).assert().isTrue()
        late.rebuild.table(type)!!.generation.assert().isEqualTo(1)
        val renewed = initial.renewed(2)
        val filled = renewed.filled()
        gate.arm()
        val renewal = async(Dispatchers.Default) { late.rebuild.replace(type, initial, renewed) }
        try {
            gate.held(renewal).assert().isTrue()
            store.rebuild.prepare(type)
            store.rebuild.replace(type, initial, renewed).assert().isTrue()
            store.rebuild.replace(type, renewed, filled).assert().isTrue()
        } finally {
            gate.release()
        }
        renewal.await().assert().isFalse()
        store.rebuild.table(type).assert().isEqualTo(filled)
    }

    @Test
    fun `a stale mark keeps a snapshot pending until a rewrite reaches its version`(): Unit = runBlocking {
        val store = createStore()
        val stored = snapshot("a", 2).copyWith(epoch = 1)
        store.save(stored).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        store.rebuild.markStale(stored.ref).assert().isTrue()
        store.load(stored.ref).assertSameAs(stored.copyWith(staleVersion = 2))
        val pendingA = store.rebuild.pending(type, 1, limit = 10).single()
        pendingA.ref.assert().isEqualTo(stored.ref)
        pendingA.tag.staleVersion.assert().isEqualTo(2)
        store.rebuild.rewrite(stored, pendingA.tag).assert().isTrue()
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        store.rebuild.markStale(type.ref("tenant", "missing")).assert().isFalse()

        // Refused save of v5 over rev 2: only a rewrite of v5 or later clears it.
        val newer = snapshot("b", 3).copyWith(stateRevision = 2, epoch = 2)
        store.save(newer).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("b", 5).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        val tag1 = checkNotNull(store.load(newer.ref)).tag
        store.rebuild.rewrite(snapshot("b", 4).copyWith(epoch = 2), tag1).assert().isTrue()
        val pendingB = store.rebuild.pending(type, 2, limit = 10).first { it.ref == newer.ref }
        pendingB.tag.staleVersion.assert().isEqualTo(5)
        store.rebuild.rewrite(snapshot("b", 5).copyWith(epoch = 2), pendingB.tag).assert().isTrue()
        store.rebuild.pending(type, 2, limit = 10).map { it.ref }.assert().doesNotContain(newer.ref)
    }

    @Test
    fun `an incomplete snapshot is pending from its save on until a complete one follows`(): Unit = runBlocking {
        val store = createStore()
        val lacking = snapshot("a", 3).lacking().copyWith(epoch = 1)
        store.save(lacking).assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        store.load(lacking.ref).assertSameAs(lacking.copyWith(staleVersion = 3))
        val complete = snapshot("b", 3).copyWith(epoch = 1)
        store.save(complete).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuild.pending(type, 1, limit = 10).map { it.ref }.assert().containsExactly(lacking.ref)
        store.save(
            snapshot("a", 4).lacking().copyWith(epoch = 1)
        ).assert().isEqualTo(SnapshotSaveOutcome.WrittenPending)
        store.rebuild.pending(type, 1, limit = 10).map { it.ref }.assert().containsExactly(lacking.ref)
        store.save(snapshot("a", 5).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
        // Refused at same or lower version does not mark a clean complete row stale.
        store.save(snapshot("b", 3).lacking().copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
        store.save(snapshot("b", 2).lacking().copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.Refused)
        store.load(complete.ref).assertSameAs(complete)
        store.rebuild.pending(type, 1, limit = 10).assert().isEmpty()
    }
}
