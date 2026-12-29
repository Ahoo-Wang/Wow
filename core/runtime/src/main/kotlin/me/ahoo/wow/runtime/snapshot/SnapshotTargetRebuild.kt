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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.lacksLessThan
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap

/**
 * Rebuilds a single aggregate's snapshot across one or all of its [SnapshotTargets], sharing one log replay
 * (including any replay failure) across every target store of the aggregate's type.
 *
 * Only an operator's retry of a parked aggregate ([rebuildSingle]) moves a snapshot back to a log that ends before it,
 * or deletes one the log holds no stream of; a rebuild request ([rebuildTarget]) leaves the first to its table's rebuild
 * and the second as it is.
 */
internal class SnapshotTargetRebuild(
    private val targets: SnapshotTargets,
    private val records: RebuiltSnapshots,
    private val membership: ModelMembership,
    private val epochs: ClaimEpochs<Pair<String, AggregateType>>,
    private val tables: ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>,
    private val matchesModel: (AggregateType, SnapshotTable) -> Boolean,
) {
    /**
     * One target of a rebuild: the [store] named [name], and the [table] record read of it, null before its first
     * claim, which is this node's [own] or another model's.
     */
    private class Target(val name: String, val store: SnapshotStore, val table: SnapshotTable?, val own: Boolean) {
        val rebuilds: SnapshotRebuildStore get() = store.rebuilds

        /** The claim epoch of what this node writes there: none, 0, unless the claim is its own. */
        val epoch: Int get() = if (own) checkNotNull(table).epoch else 0

        /** Whether [stored] is of a later claim than the [table] read: this node knows too little to change it. */
        fun isOutrunBy(stored: SnapshotRecord): Boolean = stored.epoch > (table?.epoch ?: 0)
    }

    /**
     * An operator's retry of [ref], which [skips] parks for target [name], fenced to [parkingId] when given
     * ([MaintenanceSkips.retry]). One whose delete the store did not confirm stays parked: the next retry finds out.
     */
    suspend fun retry(
        skips: MaintenanceSkips,
        name: String,
        model: AggregateModel<*>,
        ref: AggregateRef,
        parkingId: String?,
    ): RetryOutcome = try {
        skips.retry(ref, parkingId) { rebuildSingle(name, model, ref) }
    } catch (unconfirmed: UnconfirmedDeleteException) {
        logger.warn(unconfirmed.cause.redacted()) {
            "The store $name failed to say whether it deleted the snapshot of $ref, which its log holds no stream of: " +
                "it stays parked under ${skips.subscription.name}. Retry it again once the store answers."
        }
        RetryOutcome.PARKED
    }

    /**
     * What a [retry] of [ref] does in target [name]: true when nothing of it is left to do there, so its entry in the
     * skip ledger may be resolved. A snapshot past the end of its log is moved back ([movedBack]), and one the log holds
     * no stream of is deleted ([deleted]); any other is rebuilt as a request rebuilds it. In a table of another model's
     * claim, one past the end of its log is left to that model's rebuild, as every rewrite there is.
     *
     * @throws UnconfirmedDeleteException when the store did not say whether it deleted the snapshot.
     */
    suspend fun rebuildSingle(name: String, model: AggregateModel<*>, ref: AggregateRef): Boolean {
        val target = targetOf(name, ref) ?: return true
        val once = replayOnce(model, ref)
        // Read before the log: a snapshot found past the log's end is then not one of a commit made in between.
        val stored = target.store.load(ref) ?: return rebuild(target, ref, once)
        if (target.table != null && !target.own) {
            return if (records.holdsNone(ref)) deleted(target, model, stored) else rebuild(target, ref, once, stored)
        }
        val record = once() ?: return deleted(target, model, stored)
        return if (record.version < stored.version) {
            movedBack(target, model, stored, record)
        } else {
            rebuild(target, ref, once, stored)
        }
    }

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

    /**
     * Rebuilds [ref] in target [name], gated on [ModelMembership.held] and [name]'s current table claim; true when that
     * target was rewritten here, or keeps nothing of it. A snapshot past the end of its log is marked for the table's
     * rebuild, which reads the log again before it moves it back, and one the log holds no stream of is never deleted
     * here: false for both.
     */
    suspend fun rebuildTarget(
        name: String,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
    ): Boolean {
        val target = targetOf(name, ref) ?: return true
        return rebuild(target, ref, once)
    }

    /** Target [name] of [ref]'s type as its table stands now; null when the table was removed under its record. */
    private suspend fun targetOf(name: String, ref: AggregateRef): Target? {
        if (!membership.held) {
            throw StorageUnavailableException("Model membership is not held; cannot rebuild $ref.")
        }
        val store = targets.stores.getValue(name)
        val table = store.rebuilds.table(ref.type) ?: return Target(name, store, null, own = false)
        if (table.removed) return null
        val own = matchesModel(ref.type, table)
        epochs.learn(name to ref.type, table.epoch, own)
        return Target(name, store, table, own)
    }

    /** Rebuilds [ref] in [target], whose snapshot of it is [loaded] when the caller read it already. */
    private suspend fun rebuild(
        target: Target,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
        loaded: SnapshotRecord? = null,
    ): Boolean {
        val table = target.table ?: return rewriteBeforeClaim(target, ref, once, loaded)
        if (!target.own) {
            markForeignTarget(target, ref, once)
            return false
        }
        return rewriteOwnTarget(target, table, ref, once, loaded)
    }

    /** Marks [target]'s table rebuilding, for a snapshot of [type] left to its rebuild. */
    private suspend fun markTable(target: Target, type: AggregateType) {
        SnapshotTableMarks.markTable(target.rebuilds, type, target.table)?.let { tables[target.name to type] = it }
    }

    private suspend fun markForeignTarget(target: Target, ref: AggregateRef, once: suspend () -> SnapshotRecord?) {
        if (!target.rebuilds.markStale(ref)) {
            once()?.copyWith(epoch = 0)?.let { target.store.save(it) }
        }
        markTable(target, ref.type)
    }

    private suspend fun rewriteOwnTarget(
        target: Target,
        table: SnapshotTable,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
        loaded: SnapshotRecord?,
    ): Boolean {
        val stored = loaded ?: target.store.load(ref)
        val record = once()?.copyWith(epoch = table.epoch) ?: return stored == null
        if (stored == null) {
            return saved(target, record)
        }
        if (record.version < stored.version) {
            target.rebuilds.markStale(ref)
            markTable(target, ref.type)
            return false
        }
        if (record.incomplete && keepsFrom(stored, record)) {
            if (leftInDoubt(target.rebuilds, stored, record)) {
                markTable(target, ref.type)
            }
            return false
        }
        if (stored.tag.epoch > table.epoch) return false
        val rewritten = target.rebuilds.rewrite(record, stored.tag)
        if (record.incomplete) {
            markTable(target, ref.type)
        }
        return rewritten && !record.incomplete
    }

    /**
     * Saves [record] in [target], which held no snapshot of it, and marks its table where the row is left to a rebuild:
     * by the save's outcome, or since the claim is not this node's. Whether nothing of it is left to a newer release.
     */
    private suspend fun saved(target: Target, record: SnapshotRecord): Boolean {
        val outcome = target.store.save(record)
        val pending = outcome === SnapshotSaveOutcome.WrittenPending || outcome === SnapshotSaveOutcome.RefusedPending
        if (pending || !target.own) {
            markTable(target, record.ref.type)
        }
        return !record.incomplete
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
        target: Target,
        ref: AggregateRef,
        once: suspend () -> SnapshotRecord?,
        loaded: SnapshotRecord?,
    ): Boolean {
        val stored = loaded ?: target.store.load(ref)
        val record = once()?.copyWith(epoch = 0) ?: return stored == null
        if (stored == null) {
            target.store.save(record)
            return !record.incomplete
        }
        // Past the end of its log, or of a claim made since: the table's rebuild, once it is claimed, judges it.
        if (record.version < stored.version || stored.tag.epoch > 0) {
            target.rebuilds.markStale(ref)
            return false
        }
        if (record.incomplete && keepsFrom(stored, record)) {
            leftInDoubt(target.rebuilds, stored, record)
            return false
        }
        val rewritten = target.rebuilds.rewrite(record, stored.tag)
        return rewritten && !record.incomplete
    }

    /**
     * Moves [stored], past the end of its log, back to [record], what the log holds, and confirms it by a second replay,
     * as the rebuild's two visits do ([SnapshotRebuildLoop]). The table is marked before the first, so that the rebuild
     * confirms it when this node stops in between.
     */
    private suspend fun movedBack(
        target: Target,
        model: AggregateModel<*>,
        stored: SnapshotRecord,
        record: SnapshotRecord,
    ): Boolean {
        if (target.isOutrunBy(stored)) return false
        val ref = stored.ref
        val current = markedStale(target, stored) ?: return savedAgain(target, model, ref)
        markTable(target, ref.type)
        if (!current.isRowOf(stored)) return false
        if (!target.rebuilds.retract(ref, current.tag, record.copyWith(epoch = target.epoch))) return false
        val back = target.store.load(ref) ?: return false
        val confirmed = records.recordOf(model, ref)?.copyWith(epoch = target.epoch) ?: return false
        return !confirmed.incomplete && target.rebuilds.rewrite(confirmed, back.tag)
    }

    /**
     * Deletes [stored], which the log holds no stream of; true once the log was read again after it. A first commit's
     * save may have been refused over the row just before it was deleted, and nothing writes that snapshot again before
     * the aggregate's next commit: so what the log holds by then is saved here ([savedAgain]), and only after it is the
     * aggregate's entry in the skip ledger resolved, which a node that stops in between leaves to the next retry.
     *
     * A store that throws may have deleted the row all the same: the log is read again too, and the entry stays. One
     * that answers false changed nothing: the row was gone, and the log is read again, or it stands, moved, and the entry
     * stays.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever the store threw, the row may be gone.
    private suspend fun deleted(target: Target, model: AggregateModel<*>, stored: SnapshotRecord): Boolean {
        if (target.isOutrunBy(stored)) return false
        val ref = stored.ref
        val current = markedStale(target, stored) ?: return savedAgain(target, model, ref)
        if (stored.staleVersion == null) {
            // Marked here: a rebuild meets the row when this node stops before it is deleted.
            markTable(target, ref.type)
        }
        if (!current.isRowOf(stored)) return false
        val deleted = try {
            target.rebuilds.retract(ref, current.tag, null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            unconfirmed(failure, target, model, ref)
        }
        return (deleted || target.store.load(ref) == null) && savedAgain(target, model, ref)
    }

    /** Ends a delete that failed with [failure], which may have deleted the row all the same: [savedAgain] first. */
    private suspend fun unconfirmed(
        failure: Throwable,
        target: Target,
        model: AggregateModel<*>,
        ref: AggregateRef,
    ): Nothing {
        savedAgainAfter(failure, target, model, ref)
        throw UnconfirmedDeleteException(ref, failure)
    }

    /** [savedAgain] after a delete that failed with [failure], which keeps what this fails with as suppressed. */
    @Suppress("TooGenericExceptionCaught") // The delete's failure is the one thrown.
    private suspend fun savedAgainAfter(
        failure: Throwable,
        target: Target,
        model: AggregateModel<*>,
        ref: AggregateRef,
    ) {
        try {
            savedAgain(target, model, ref)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (recoveryFailure: Throwable) {
            Fatals.fatalIn(recoveryFailure)?.let { throw it }
            failure.addSuppressed(recoveryFailure)
        }
    }

    /**
     * Saves what the log holds of [ref] now, read again rather than remembered; true when it holds nothing still, or
     * when what was saved is whole.
     */
    private suspend fun savedAgain(target: Target, model: AggregateModel<*>, ref: AggregateRef): Boolean {
        val fresh = records.recordOf(model, ref)?.copyWith(epoch = target.epoch) ?: return true
        return saved(target, fresh)
    }

    /** [stored] once it is marked stale, as a retract asks; null when its row is gone meanwhile. */
    private suspend fun markedStale(target: Target, stored: SnapshotRecord): SnapshotRecord? = when {
        stored.staleVersion != null -> stored
        target.rebuilds.markStale(stored.ref) -> target.store.load(stored.ref)
        else -> null
    }

    /** Whether this is the row [before] was read of, but for its stale mark: what was found of that one holds of it. */
    private fun SnapshotRecord.isRowOf(before: SnapshotRecord): Boolean =
        version == before.version && epoch == before.epoch && schemaFingerprint == before.schemaFingerprint

    private companion object {
        /** The maintenance's own: an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
    }
}

/**
 * The store failed, with [cause], to say whether it deleted the snapshot of [ref], which its log held no stream of. What
 * the log held after that is saved, and the aggregate stays parked until a retry finds the snapshot gone.
 */
internal class UnconfirmedDeleteException(val ref: AggregateRef, override val cause: Throwable) :
    RuntimeException("Whether the snapshot of $ref was deleted is not known.", cause)
