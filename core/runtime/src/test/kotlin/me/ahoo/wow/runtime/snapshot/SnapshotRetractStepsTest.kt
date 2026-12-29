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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.GROUP
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.STORE
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.TENANT
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.TYPE
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.FailingLog
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.hours

/**
 * How [SnapshotTargetRebuild] ends when what it read changes under it, step by step: the row between two reads, the log
 * between two replays, and the store's answers. False keeps the aggregate parked, and nothing of a row that moved is lost.
 */
class SnapshotRetractStepsTest {
    private val fixture = SnapshotRepairFixture()
    private val store get() = fixture.store
    private val model = fixture.model()
    private val tables = ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>()

    /** The store, with what it does at a mark, a retract or a save replaced. */
    private inner class Scripted(
        private val onMark: suspend (AggregateRef) -> Boolean = { store.markStale(it) },
        private val onRetract: suspend (AggregateRef, SnapshotTag, SnapshotRecord?) -> Boolean =
            { ref, before, snapshot -> store.retract(ref, before, snapshot) },
        private val onSave: suspend (SnapshotRecord) -> SnapshotSaveOutcome = { store.save(it) },
    ) : SnapshotStore by store, SnapshotRebuildStore by store {
        override val rebuilds: SnapshotRebuildStore get() = this
        override suspend fun markStale(ref: AggregateRef): Boolean = onMark(ref)
        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome = onSave(snapshot)
        override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean =
            onRetract(ref, before, snapshot)
    }

    /** The rebuilds of a node over [store] and [log], whose table's claim is its [own] or another model's. */
    private suspend fun rebuilds(
        store: SnapshotStore = this.store,
        log: EventLog = fixture.log,
        own: Boolean = true,
        held: Boolean = true,
    ): SnapshotTargetRebuild {
        val membership = ModelMembership(GROUP, "node-1", listOf(model), fixture.leases, 2.hours)
        if (held) membership.heartbeat()
        val records = RebuiltSnapshots(Kernel(log, fixture.codec), fixture.codec, log)
        return SnapshotTargetRebuild(fixture.targets(store), records, membership, ClaimEpochs(), tables) { _, _ -> own }
    }

    private suspend fun SnapshotTargetRebuild.retried(ref: AggregateRef) = rebuildSingle(STORE, model, ref)

    private suspend fun SnapshotTargetRebuild.requested(ref: AggregateRef) =
        rebuildTarget(STORE, ref, replayOnce(model, ref))

    /** The table claimed at epoch 1 and sealed. */
    private suspend fun claimed(removed: Boolean = false) {
        val table = SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION, removed = removed)
        store.replace(TYPE, null, table).assert().isTrue()
    }

    private suspend fun saved(snapshot: SnapshotRecord): SnapshotRecord {
        store.save(snapshot).written.assert().isTrue()
        return snapshot
    }

    /** The row of [ref] removed, as another actor's retry removes it. */
    private suspend fun removed(ref: AggregateRef) {
        store.markStale(ref)
        store.retract(ref, checkNotNull(store.load(ref)).tag, null).assert().isTrue()
    }

    private suspend fun isRebuilding() = store.table(TYPE)!!.rebuilding

    /** What another part of the service may do to the row of a snapshot while it is marked: each changes its tag. */
    private val moves: List<suspend (SnapshotRecord) -> Boolean> = listOf(
        { store.save(it.copyWith(version = it.version + 1)).written },
        { store.rewrite(it.copyWith(epoch = 1), it.tag) },
        { store.rewrite(it.copyWith(schemaFingerprint = "another"), it.tag) },
    )

    @Test
    fun `a snapshot of a later claim than the table read is neither moved back nor deleted`(): Unit = runBlocking {
        claimed()
        val ahead = saved(fixture.commit("ahead").copyWith(version = 7, epoch = 5))
        val ghost = saved(fixture.commit("ghost", into = fixture.lost).copyWith(epoch = 5))

        listOf(ahead, ghost).forEach {
            rebuilds().retried(it.ref).assert().isFalse()
            store.load(it.ref).assert().isEqualTo(it)
        }
    }

    @Test
    fun `a row gone as it is marked leaves what the log holds to be saved`(): Unit = runBlocking {
        claimed()
        val held = fixture.commit("ahead")
        saved(held.copyWith(version = 7))
        val ghost = saved(fixture.commit("ghost", into = fixture.lost))
        val none = saved(fixture.commit("none", into = fixture.lost))
        val rebuilds = rebuilds(
            Scripted(onMark = {
                removed(it)
                if (it == ghost.ref) fixture.commit("ghost")
                // Whether the store tells that it is gone, or it goes just after, the next load finds none.
                it == ghost.ref
            }),
        )

        listOf(held.ref, ghost.ref, none.ref).forEach { rebuilds.retried(it).assert().isTrue() }

        store.load(held.ref).assert().isEqualTo(held.copyWith(epoch = 1))
        store.load(ghost.ref)!!.version.assert().isEqualTo(1)
        store.load(none.ref).assert().isNull()
    }

    @Test
    fun `a row that moved as it is marked is neither moved back nor deleted, and is left to the rebuild`(): Unit =
        runBlocking {
            claimed()
            moves.forEachIndexed { index, move ->
                val ahead = saved(fixture.commit("ahead-$index").copyWith(version = 7))
                val ghost = saved(fixture.commit("ghost-$index", into = fixture.lost))
                val moving = rebuilds(
                    Scripted(onMark = {
                        move(store.load(it)!!).assert().isTrue()
                        store.markStale(it)
                    }),
                )
                listOf(ahead, ghost).forEach {
                    moving.retried(it.ref).assert().isFalse()
                    store.load(it.ref)!!.version.assert().isGreaterThanOrEqualTo(it.version)
                }
            }
            isRebuilding().assert().isTrue()
        }

    @Test
    fun `a retract the store refuses keeps the row, and its aggregate parked`(): Unit = runBlocking {
        claimed()
        val ahead = saved(fixture.commit("ahead").copyWith(version = 7))
        val ghost = saved(fixture.commit("ghost", into = fixture.lost))
        val refusing = rebuilds(Scripted(onRetract = { _, _, _ -> false }))

        listOf(ahead, ghost).forEach {
            refusing.retried(it.ref).assert().isFalse()
            store.load(it.ref)!!.version.assert().isEqualTo(it.version)
        }
        isRebuilding().assert().isTrue()
    }

    @Test
    fun `a row moved back that nothing confirms stays parked`(): Unit = runBlocking {
        claimed()
        val log = FailingLog(fixture.log)
        val gone = saved(fixture.commit("gone").copyWith(version = 7))
        val removing = Scripted(onRetract = { ref, before, snapshot ->
            store.retract(ref, before, snapshot).also { removed(ref) }
        })
        rebuilds(removing).retried(gone.ref).assert().isFalse()
        store.load(gone.ref).assert().isNull()

        // The log was restored once more in between.
        val lost = saved(fixture.commit("lost").copyWith(version = 7))
        val emptying = Scripted(onRetract = { ref, before, snapshot ->
            store.retract(ref, before, snapshot).also { log.emptied = true }
        })
        rebuilds(emptying, log).retried(lost.ref).assert().isFalse()
        store.load(lost.ref)!!.staleVersion.assert().isEqualTo(1)
    }

    /** Only a node that reads every field confirms it: this one leaves it stale, in a table that is rebuilding. */
    @Test
    fun `a row moved back to a state that lacks a field stays marked for a newer release`(): Unit = runBlocking {
        claimed()
        val held = fixture.commit("noted", by = fixture.noting)
        held.incomplete.assert().isTrue()
        saved(held.copyWith(version = 7))

        rebuilds().retried(held.ref).assert().isFalse()

        store.load(held.ref)!!.let {
            it.version.assert().isEqualTo(1)
            it.staleVersion.assert().isEqualTo(1)
        }
        isRebuilding().assert().isTrue()
    }

    @Test
    fun `what stops the node stops a delete, whether the store or the log throws it`(): Unit = runBlocking {
        claimed()
        val stops = listOf(CancellationException("The node stops."), OutOfMemoryError("Out of memory."))
        stops.forEach { stop ->
            val ghost = saved(fixture.commit("ghost-${stop.javaClass.simpleName}", into = fixture.lost))
            val throwing = rebuilds(Scripted(onRetract = { _, _, _ -> throw stop }))
            assertThrows<Throwable> { throwing.retried(ghost.ref) }.assert().isSameAs(stop)

            val log = FailingLog(fixture.log)
            val unanswered = Scripted(onRetract = { _, _, _ ->
                log.failure = stop
                throw StorageUnavailableException("The connection dropped.")
            })
            assertThrows<Throwable> { rebuilds(unanswered, log).retried(ghost.ref) }.message.assert()
                .isEqualTo(stop.message)
        }
    }

    /** A commit made as the row is deleted: what is saved of it is left to the table's own rebuild where that must look. */
    @Test
    fun `what is saved after a delete is left to a rebuild when this node cannot vouch for it`(): Unit = runBlocking {
        claimed()
        val foreign = saved(fixture.commit("foreign", into = fixture.lost))
        val committing = Scripted(onRetract = { ref, before, snapshot ->
            store.retract(ref, before, snapshot).also { fixture.commit(ref.id) }
        })
        rebuilds(committing, own = false).retried(foreign.ref).assert().isTrue()
        store.load(foreign.ref)!!.epoch.assert().isEqualTo(0)
        isRebuilding().assert().isTrue()

        val noted = saved(fixture.commit("noted", into = fixture.lost))
        val noting = Scripted(onRetract = { ref, before, snapshot ->
            store.retract(ref, before, snapshot).also { fixture.commit(ref.id, by = fixture.noting) }
        })
        rebuilds(noting).retried(noted.ref).assert().isFalse()
        store.load(noted.ref)!!.staleVersion.assert().isEqualTo(1)

        val refused = saved(fixture.commit("refused", into = fixture.lost))
        val marks = store.table(TYPE)!!.marks
        val refusing = Scripted(
            onRetract = { ref, before, snapshot ->
                store.retract(ref, before, snapshot).also { fixture.commit(ref.id) }
            },
            onSave = { SnapshotSaveOutcome.RefusedPending },
        )
        store.markStale(refused.ref).assert().isTrue()
        rebuilds(refusing).retried(refused.ref).assert().isTrue()
        store.table(TYPE)!!.marks.assert().isEqualTo(marks + 1)
    }

    @Test
    fun `a table removed under its record leaves nothing to do, and a lapsed membership does nothing`(): Unit =
        runBlocking {
            claimed(removed = true)
            val ref = TYPE.ref(TENANT, "a")
            rebuilds().retried(ref).assert().isTrue()
            rebuilds().requested(ref).assert().isTrue()
            assertThrows<StorageUnavailableException> { rebuilds(held = false).retried(ref) }
        }

    @Test
    fun `an absent snapshot is saved from the log where it holds one, by its own claim or none`(): Unit = runBlocking {
        val none = TYPE.ref(TENANT, "none")
        val before = fixture.commit("before")
        val noted = fixture.commit("noted", by = fixture.noting)
        rebuilds().retried(none).assert().isTrue()
        rebuilds().retried(before.ref).assert().isTrue()
        rebuilds().retried(noted.ref).assert().isFalse()
        listOf(before, noted).forEach { store.load(it.ref)!!.epoch.assert().isEqualTo(0) }

        claimed()
        val own = fixture.commit("own")
        val foreign = fixture.commit("foreign")
        rebuilds().requested(none).assert().isTrue()
        rebuilds().requested(own.ref).assert().isTrue()
        store.load(own.ref)!!.epoch.assert().isEqualTo(1)
        rebuilds(own = false).requested(foreign.ref).assert().isFalse()
        store.load(foreign.ref)!!.epoch.assert().isEqualTo(0)
        rebuilds(own = false).requested(none).assert().isFalse()
        store.load(none).assert().isNull()
    }

    /** Before a claim nothing tells which table the row is of: a request changes only one the log confirms as it is. */
    @Test
    fun `before a table is claimed a request marks what it cannot confirm and deletes nothing`(): Unit = runBlocking {
        val clean = saved(fixture.commit("clean"))
        val noted = saved(fixture.commit("noted", by = fixture.noting))
        val ghost = saved(fixture.commit("ghost", into = fixture.lost))
        val later = saved(fixture.commit("later").copyWith(epoch = 3))
        val ahead = saved(fixture.commit("ahead").copyWith(version = 7))

        rebuilds().requested(clean.ref).assert().isTrue()
        listOf(noted, ghost, later, ahead).forEach { rebuilds().requested(it.ref).assert().isFalse() }

        store.load(ghost.ref).assert().isEqualTo(ghost)
        store.load(later.ref)!!.staleVersion.assert().isEqualTo(1)
        store.load(ahead.ref)!!.staleVersion.assert().isEqualTo(7)

        // An operator's retry deletes there too.
        rebuilds().retried(ghost.ref).assert().isTrue()
        store.load(ghost.ref).assert().isNull()
    }
}
