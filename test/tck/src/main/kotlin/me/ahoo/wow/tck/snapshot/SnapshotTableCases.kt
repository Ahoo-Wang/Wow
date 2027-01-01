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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.snapshot.SnapshotFill.BACKFILL
import me.ahoo.wow.spi.snapshot.SnapshotFill.SUBSCRIPTION
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The records of a store's snapshot tables ([me.ahoo.wow.spi.snapshot.SnapshotRebuildStore]): `prepare`, whole-record
 * compare-and-set `replace`, a table removed under its record, and renewals; and the rows a rebuild visits: stale marks,
 * and `committedAfter` with `retract`. A family of the [SnapshotStoreSpec] chain ([SnapshotStoreFixtures]).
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
            val stale = snapshot("a", 3).copyWith(epoch = 1, staleVersion = 3).tag
            restarted.rebuild.retract(ref, stale, snapshot("a", 2).copyWith(epoch = 1)).assert().isFalse()
            restarted.rebuild.retract(ref, stale, null).assert().isFalse()
            restarted.rebuild.committedAfter(type, 0L, limit = 10).assert().isEmpty()
            // Recorded, it stays removed for every store after, which does not create it again implicitly.
            val later = createStore()
            later.rebuild.table(type)!!.removed.assert().isTrue()
            later.save(snapshot("a", 4)).written.assert().isFalse()
            later.load(ref).assert().isNull()
            (later.rebuild.newest(type) is SnapshotNewest.Found).assert().isFalse()
            later.rebuild.outdated(type, "0123456789abcdef").assert().isFalse()
            later.rebuild.committedAfter(type, 0L, limit = 10).assert().isEmpty()
            later.rebuild.table(claimedOnly)!!.removed.assert().isFalse()
            // A store that asks it first reads the record too.
            createStore().rebuild.committedAfter(type, 0L, limit = 10).assert().isEmpty()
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

    @Test
    fun `retract lowers version and keeps row stale at that version only when stale tag matches`(): Unit = runBlocking {
        val store = createStore()
        val ahead = snapshot("a", 10).copyWith(epoch = 2)
        val lower = snapshot("a", 5).copyWith(epoch = 2)
        store.save(ahead).assert().isEqualTo(SnapshotSaveOutcome.Written)
        // A row nobody marked stale is left as it is, though its tag matches.
        val clean = checkNotNull(store.load(ahead.ref)).tag
        store.rebuild.retract(ahead.ref, clean, lower).assert().isFalse()
        store.load(ahead.ref).assertSameAs(ahead)

        store.rebuild.markStale(ahead.ref).assert().isTrue()
        val stale = checkNotNull(store.load(ahead.ref)).tag
        stale.staleVersion.assert().isEqualTo(10)
        // Any mismatch in version, epoch, schemaFingerprint, or staleVersion refuses the retract, the tag read before
        // the mark among them.
        (mismatched(stale) + clean).forEach { tag ->
            store.rebuild.retract(ahead.ref, tag, lower).assert().describedAs(tag.toString()).isFalse()
        }
        // So does a snapshot of no lower version, or of a lower epoch than the tag.
        listOf(ahead, snapshot("a", 11).copyWith(epoch = 2), lower.copyWith(epoch = 1)).forEach { refused ->
            store.rebuild.retract(ahead.ref, stale, refused).assert().describedAs(refused.toString()).isFalse()
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store.rebuild.retract(ahead.ref, stale, snapshot("b", 5).copyWith(epoch = 2)) }
        }
        store.load(ahead.ref).assertSameAs(ahead.copyWith(staleVersion = 10))
        // Retract never inserts a missing row.
        val missing = type.ref("tenant", "missing")
        store.rebuild.retract(missing, stale, snapshot("missing", 5).copyWith(epoch = 2)).assert().isFalse()
        store.load(missing).assert().isNull()

        // The exact tag matches: the older snapshot stays pending until a rewrite confirms it.
        store.rebuild.retract(ahead.ref, stale, lower).assert().isTrue()
        store.load(ahead.ref).assertSameAs(lower.copyWith(staleVersion = 5))
        store.rebuild.retract(ahead.ref, stale, lower).assert().isFalse()
        val pending = store.rebuild.pending(type, 2, limit = 10).single()
        pending.ref.assert().isEqualTo(ahead.ref)
        pending.tag.assert().isEqualTo(SnapshotTag(5, 2, lower.schemaFingerprint, 5))
        store.rebuild.rewrite(lower, pending.tag).assert().isTrue()
        store.load(ahead.ref).assertSameAs(lower)
        store.rebuild.pending(type, 2, limit = 10).assert().isEmpty()

        // A mark above the row's version comes down with it too.
        val marked = snapshot("b", 3).copyWith(stateRevision = 2, epoch = 2)
        store.save(marked).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.save(snapshot("b", 6).copyWith(epoch = 1)).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        val above = checkNotNull(store.load(marked.ref)).tag
        above.staleVersion.assert().isEqualTo(6)
        val older = snapshot("b", 2).copyWith(epoch = 2)
        store.rebuild.retract(marked.ref, above, older).assert().isTrue()
        store.load(marked.ref).assertSameAs(older.copyWith(staleVersion = 2))
    }

    @Test
    fun `retract with null snapshot deletes row only when stale tag matches`(): Unit = runBlocking {
        val store = createStore()
        val gone = snapshot("gone", 4).copyWith(epoch = 1)
        val kept = snapshot("kept", 4).copyWith(epoch = 1)
        store.saveAll(listOf(gone, kept)).assert().allMatch { it == SnapshotSaveOutcome.Written }
        val clean = checkNotNull(store.load(gone.ref)).tag
        store.rebuild.retract(gone.ref, clean, null).assert().isFalse()
        store.rebuild.markStale(gone.ref).assert().isTrue()
        store.rebuild.markStale(kept.ref).assert().isTrue()
        val stale = checkNotNull(store.load(gone.ref)).tag
        (mismatched(stale) + clean).forEach { tag ->
            store.rebuild.retract(gone.ref, tag, null).assert().describedAs(tag.toString()).isFalse()
        }
        store.load(gone.ref).assertSameAs(gone.copyWith(staleVersion = 4))

        store.rebuild.retract(gone.ref, stale, null).assert().isTrue()
        store.load(gone.ref).assert().isNull()
        store.rebuild.pending(type, 1, limit = 10).map { it.ref }.assert().containsExactly(kept.ref)
        store.rebuild.retract(gone.ref, stale, null).assert().isFalse()
        store.load(kept.ref).assertSameAs(kept.copyWith(staleVersion = 4))
        // The aggregate starts again from its first version.
        val again = snapshot("gone", 1).copyWith(epoch = 1)
        store.save(again).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(gone.ref).assertSameAs(again)

        // A save refused over the stale row, its mark not raised, or a second mark leaves the tag as it was: the
        // retract still deletes the row, which is why its caller reads the log again and saves what it holds.
        val ahead = snapshot("raced", 10).copyWith(epoch = 1)
        val first = snapshot("raced", 1).copyWith(epoch = 1)
        store.save(ahead).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.rebuild.markStale(ahead.ref).assert().isTrue()
        val read = checkNotNull(store.load(ahead.ref)).tag
        store.save(first).assert().isEqualTo(SnapshotSaveOutcome.RefusedPending)
        store.rebuild.markStale(ahead.ref).assert().isTrue()
        checkNotNull(store.load(ahead.ref)).tag.assert().isEqualTo(read)
        store.rebuild.retract(ahead.ref, read, null).assert().isTrue()
        store.load(ahead.ref).assert().isNull()
        store.save(first).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.load(ahead.ref).assertSameAs(first)
    }

    @Test
    fun `committedAfter returns refs strictly after commitTime in key order, page by page, without creating missing tables`():
        Unit = runBlocking {
        val store = createStore()
        // Above 2^53, where a commit time compared as a double would equal the one after it.
        val cutoff = 9_007_199_254_740_992L
        suspend fun saved(id: String, time: Long, tenant: String = "tenant", of: AggregateType = type): AggregateRef {
            val record = snapshot(id, 1, tenant, of).copyWith(lastEventTime = time)
            store.save(record).assert().isEqualTo(SnapshotSaveOutcome.Written)
            return record.ref
        }
        saved("before", cutoff - 1)
        saved("at", cutoff)
        saved("other", cutoff + 1, of = AggregateType(context, "other"))
        // By code point: U+FF5E before U+1F600, whose UTF-16 form starts lower.
        val expected = listOf(
            saved("a", cutoff + 2),
            saved("b", cutoff + 1),
            saved("\uFF5E", cutoff + 1),
            saved("\uD83D\uDE00", cutoff + 1),
            saved("a", cutoff + 1, tenant = "tenant-2"),
        )
        store.rebuild.committedAfter(type, cutoff, limit = 10).assert().isEqualTo(expected)
        val pages = mutableListOf(store.rebuild.committedAfter(type, cutoff, limit = 2))
        while (pages.last().size == 2) {
            pages.add(store.rebuild.committedAfter(type, cutoff, after = pages.last().last(), limit = 2))
        }
        pages.assert().isEqualTo(expected.chunked(2))
        store.rebuild.committedAfter(type, cutoff, after = expected.last(), limit = 2).assert().isEmpty()
        store.rebuild.committedAfter(type, Long.MAX_VALUE, limit = 10).assert().isEmpty()
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store.rebuild.committedAfter(type, cutoff, limit = 0) }
        }

        // A type it asked of and one it did not, both recorded and neither prepared, are found the same: a store that
        // finds a structure missing under its record finds both, so asking created none. A store in memory, whose
        // next one shares nothing with it, finds neither record.
        val asked = AggregateType(context, "asked")
        val unasked = AggregateType(context, "unasked")
        store.rebuild.committedAfter(asked, 0L, limit = 10).assert().isEmpty()
        listOf(asked, unasked).forEach { store.rebuild.replace(it, null, firstTable()).assert().isTrue() }
        val fresh = createStore()
        fresh.rebuild.table(asked)?.removed.assert().isEqualTo(fresh.rebuild.table(unasked)?.removed)
    }

    /** By it a snapshot is told from one of a history the log lost: a store that lost it would have both agree. */
    @Test
    fun `the append a snapshot names is given back by every read, whatever wrote it`(): Unit = runBlocking {
        val store = createStore()
        fun named(id: String, version: Int, append: String) =
            snapshot(id, version).copyWith(epoch = 1, appendId = append)
        val saved = named("saved", 3, "append-saved")
        val batched = named("batched", 3, "append-batched")
        store.save(saved).assert().isEqualTo(SnapshotSaveOutcome.Written)
        store.saveAll(listOf(batched)).assert().containsExactly(SnapshotSaveOutcome.Written)
        store.load(saved.ref).assertSameAs(saved)
        val loadedAll = store.loadAll(listOf(saved.ref, batched.ref))
        loadedAll[saved.ref].assertSameAs(saved)
        loadedAll[batched.ref].assertSameAs(batched)
        // The same version of another history, in place: verify every field reads back unchanged.
        val rewritten = named("saved", 3, "append-rewritten")
        store.rebuild.rewrite(rewritten, checkNotNull(store.load(saved.ref)).tag).assert().isTrue()
        store.load(saved.ref).assertSameAs(rewritten)
        val later = named("batched", 4, "append-later").copyWith(lastEventTime = 1_800_000_000_000L)
        store.saveAll(listOf(later)).assert().containsExactly(SnapshotSaveOutcome.Written)
        val newest = store.rebuild.newest(type)
        if (newest is SnapshotNewest.Found) newest.snapshot.assertSameAs(later)
        store.rebuild.markStale(batched.ref).assert().isTrue()
        store.rebuild.retract(batched.ref, checkNotNull(store.load(batched.ref)).tag, batched).assert().isTrue()
        store.load(batched.ref).assertSameAs(batched.copyWith(staleVersion = batched.version))
    }

    /** [tag] with each of its four fields changed in turn. */
    private fun mismatched(tag: SnapshotTag): List<SnapshotTag> {
        val stale = checkNotNull(tag.staleVersion)
        return listOf(
            SnapshotTag(tag.version + 1, tag.epoch, tag.schemaFingerprint, stale),
            SnapshotTag(tag.version, tag.epoch - 1, tag.schemaFingerprint, stale),
            SnapshotTag(tag.version, tag.epoch, "other", stale),
            SnapshotTag(tag.version, tag.epoch, tag.schemaFingerprint, stale + 1),
        )
    }
}
