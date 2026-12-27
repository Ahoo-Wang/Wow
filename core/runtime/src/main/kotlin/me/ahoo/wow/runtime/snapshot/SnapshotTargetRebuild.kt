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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.lacksLessThan
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap

/**
 * Rebuilds a single aggregate's snapshot across one or all of its [SnapshotTargets], sharing one log replay
 * (including any replay failure) across every target store of the aggregate's type.
 */
internal class SnapshotTargetRebuild(
    private val targets: SnapshotTargets,
    private val records: RebuiltSnapshots,
    private val membership: ModelMembership,
    private val epochs: ClaimEpochs<Pair<String, AggregateType>>,
    private val tables: ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>,
    private val matchesModel: (AggregateType, SnapshotTable) -> Boolean,
) {
    /** Rebuilds [ref] in a single target [store]; true when that target was rewritten here. */
    suspend fun rebuildSingle(store: String, model: AggregateModel<*>, ref: AggregateRef): Boolean =
        rebuildTarget(store, ref, replayOnce(model, ref))

    /** Memoizes one log replay of [ref] (its result or non-fatal failure) across all targets of one request. */
    @Suppress("TooGenericExceptionCaught") // Remember non-fatal replay failure so sibling targets share it.
    fun replayOnce(model: AggregateModel<*>, ref: AggregateRef): suspend () -> SnapshotRecord? {
        var settled: Result<SnapshotRecord?>? = null
        return {
            val outcome = settled ?: try {
                Result.success(records.recordOf(model, ref))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                Fatals.fatalIn(failure)?.let { throw it }
                Result.failure(failure)
            }.also { settled = it }
            outcome.getOrThrow()
        }
    }

    /** Rebuilds [ref] in target [name], gated on [ModelMembership.held] and [name]'s current table claim. */
    suspend fun rebuildTarget(
        name: String,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ): Boolean {
        if (!membership.held) {
            throw StorageUnavailableException("Model membership is not held; cannot rebuild $ref.")
        }
        val store = targets.stores.getValue(name)
        val storeRebuilds = store.rebuilds
        val table = storeRebuilds.table(ref.type) ?: return rewriteBeforeClaim(store, storeRebuilds, ref, once)
        if (table.removed) return true
        val ownClaim = matchesModel(ref.type, table)
        epochs.learn(name to ref.type, table.epoch, ownClaim)
        if (!ownClaim) {
            markForeignTarget(name, store, storeRebuilds, table, ref, once)
            return false
        }
        return rewriteOwnTarget(name, store, storeRebuilds, table, ref, once)
    }

    private suspend fun markForeignTarget(
        name: String,
        store: SnapshotStore,
        storeRebuilds: SnapshotRebuildStore,
        table: SnapshotTable,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ) {
        if (!storeRebuilds.markStale(ref)) {
            once()?.copyWith(epoch = 0)?.let { store.save(it) }
        }
        SnapshotTableMarks.markTable(storeRebuilds, ref.type, table)?.let { tables[name to ref.type] = it }
    }

    private suspend fun rewriteOwnTarget(
        name: String,
        store: SnapshotStore,
        storeRebuilds: SnapshotRebuildStore,
        table: SnapshotTable,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ): Boolean {
        val stored = store.load(ref)
        val record = once()?.copyWith(epoch = table.epoch) ?: return true
        if (stored == null) {
            val outcome = store.save(record)
            if (outcome === SnapshotSaveOutcome.WrittenPending || outcome === SnapshotSaveOutcome.RefusedPending) {
                SnapshotTableMarks.markTable(storeRebuilds, ref.type, table)?.let { tables[name to ref.type] = it }
            }
            return !record.incomplete
        }
        if (record.incomplete && keepsFrom(stored, record)) {
            if (leftInDoubt(storeRebuilds, stored, record)) {
                SnapshotTableMarks.markTable(storeRebuilds, ref.type, table)?.let { tables[name to ref.type] = it }
            }
            return false
        }
        if (stored.tag.epoch > table.epoch) return false
        val rewritten = storeRebuilds.rewrite(record, stored.tag)
        if (record.incomplete) {
            SnapshotTableMarks.markTable(storeRebuilds, ref.type, table)?.let { tables[name to ref.type] = it }
        }
        return rewritten && !record.incomplete
    }

    /** Whether [stored] stays instead of [candidate], incomplete: whatever access attributes either holds, it lacks less. */
    private fun keepsFrom(stored: SnapshotRecord, candidate: SnapshotRecord): Boolean =
        stored.lacksLessThan(candidate) && stored.version >= candidate.version &&
            stored.stateRevision >= candidate.stateRevision

    /**
     * Marks [stored], which [keepsFrom] keeps, stale when its access attributes are not those of [candidate]: this node
     * cannot tell which are the aggregate's, so what it was asked to rebuild is left to one that computes the whole
     * state. Whether it is marked.
     */
    private suspend fun leftInDoubt(
        storeRebuilds: SnapshotRebuildStore,
        stored: SnapshotRecord,
        candidate: SnapshotRecord,
    ): Boolean = stored.access != candidate.access && storeRebuilds.markStale(stored.ref)

    private suspend fun rewriteBeforeClaim(
        store: SnapshotStore,
        storeRebuilds: SnapshotRebuildStore,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ): Boolean {
        val stored = store.load(ref)
        val record = once()?.copyWith(epoch = 0) ?: return true
        if (stored == null) {
            store.save(record)
            return !record.incomplete
        }
        if (record.incomplete && keepsFrom(stored, record)) {
            leftInDoubt(storeRebuilds, stored, record)
            return false
        }
        if (stored.tag.epoch > 0) {
            storeRebuilds.markStale(ref)
            return false
        }
        val rewritten = storeRebuilds.rewrite(record, stored.tag)
        return rewritten && !record.incomplete
    }
}
