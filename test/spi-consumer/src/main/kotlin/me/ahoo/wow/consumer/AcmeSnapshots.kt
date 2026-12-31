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

package me.ahoo.wow.consumer

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import java.util.concurrent.ConcurrentHashMap

/**
 * The provider of the `acme-snapshots` stores: a third-party backend, written as one outside Wow would write it, on
 * the public store SPI and query facet alone, in a module that opts in to nothing. Found by `ServiceLoader`.
 *
 * Its stores hold snapshots only: the log SPI's public closure is checked by the ABI-closure rule, not here, so
 * StoreTck's log specs skip for it by design.
 */
class AcmeSnapshotsProvider : StoreProvider {
    override val type: String = TYPE

    /** A store a store names, never chosen for `wow.backend=auto`. */
    override fun available(config: StoreConfig): Boolean = false

    override val options: List<ProviderOption<*>> = listOf(REGION)

    override fun open(config: StoreConfig): Store = AcmeSnapshotsStore(config, config.settings.option(REGION))

    companion object {
        const val TYPE: String = "acme-snapshots"

        /** Where the store's snapshots live: `wow.acme-snapshots.region` for every store, or one store's own. */
        val REGION: ProviderOption.Defaulted<String> = ProviderOption.string(
            "region",
            "the region an Acme store keeps its snapshots in; local when not set.",
            "local",
        )
    }
}

/**
 * An `acme-snapshots` store: each context's snapshots in memory, standing in for a database ([AcmeSnapshotStore]),
 * and its queries as its facet ([StoreQueries]), over the in-memory reference query storage every snapshot it writes
 * is copied to. It holds no log, so it refuses the log and the control plane, naming itself.
 */
class AcmeSnapshotsStore(config: StoreConfig, val region: String) : Store(config) {
    private val queryStorage = InMemoryQueryStorage()
    private val queries = AcmeQueries(queryStorage)

    override val location: Any get() = "acme:$region:$name"

    override val durable: Boolean get() = false

    override val holdsLogs: Boolean get() = false

    override suspend fun probe() = Unit

    override fun <F : Any> facet(type: Class<F>): F? = when (type) {
        StoreQueries::class.java -> type.cast(queries)
        else -> null
    }

    override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(AcmeSnapshotStore(queryStorage))

    override fun openCheckpoints(): Opened<CheckpointStore> = throw noLog()

    override fun openLeases(): Opened<LeaseStore> = throw noLog()

    override fun openLedger(): Opened<FailureLedger> = throw noLog()

    override fun openReservations(): Opened<ReservationStore> = throw noLog()

    override fun openLog(context: String, partitions: Int): Opened<EventLog> = throw noLog()

    override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = throw noLog()

    private fun noLog(): UnsupportedOperationException =
        UnsupportedOperationException("The acme-snapshots store $name holds no log: snapshots only.")
}

/**
 * The snapshots of one context: the version guard of [SnapshotStore.save] as one atomic compute per ref, together with
 * the in-place rebuild control plane ([SnapshotRebuildStore]).
 *
 * Each snapshot written, rewritten or retracted is copied to [queries] inside that compute, so the queries change with
 * the snapshot and in its order, whatever else writes the ref. That holds the ref's lock for a write of memory alone:
 * the query storage suspends nowhere, and never calls back into this store, so the two locks are always taken in one
 * order.
 */
class AcmeSnapshotStore internal constructor(
    private val queries: InMemoryQueryStorage,
    /** Runs right before each copy to [queries]: where a test holds one write of a ref while another comes. */
    private val beforeCopy: () -> Unit,
) : SnapshotStore, SnapshotRebuildStore {
    constructor(queries: InMemoryQueryStorage) : this(queries, {})

    override val rebuilds: SnapshotRebuildStore get() = this

    private val snapshots = ConcurrentHashMap<AggregateRef, Stored>()
    private val tables = ConcurrentHashMap<AggregateType, SnapshotTable>()

    private data class Stored(val snapshot: SnapshotRecord, val staleVersion: Int? = null) {
        val tag: SnapshotTag
            get() = SnapshotTag.of(snapshot.version, snapshot.epoch, snapshot.schemaFingerprint, staleVersion)

        fun record(): SnapshotRecord = withStaleVersion(snapshot, staleVersion)

        fun replacedBy(written: SnapshotRecord): Stored {
            val clean = withStaleVersion(written, null)
            return Stored(clean, staleVersion?.takeIf { it > clean.version } ?: staleOf(clean))
        }
    }

    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
        val clean = withStaleVersion(snapshot, null)
        var outcome: SnapshotSaveOutcome = SnapshotSaveOutcome.Refused
        snapshots.compute(clean.ref) { _, stored ->
            val (result, next) = applySave(stored, clean)
            outcome = result
            if (result.written) {
                beforeCopy()
                queries.save(clean)
            }
            next
        }
        return outcome
    }

    private fun applySave(stored: Stored?, clean: SnapshotRecord): Pair<SnapshotSaveOutcome, Stored> {
        if (stored == null) {
            val inserted = Stored(clean, staleOf(clean))
            return writtenOutcome(inserted) to inserted
        }
        if (clean.version > stored.snapshot.version) {
            return applyNewerVersion(stored, clean)
        }
        val needsRebuild = stored.staleVersion != null ||
            (clean.epoch > 0 && stored.snapshot.epoch < clean.epoch)
        if (!needsRebuild) {
            return SnapshotSaveOutcome.Refused to stored
        }
        val stale = maxOf(stored.staleVersion ?: 0, stored.snapshot.version, clean.version)
        return SnapshotSaveOutcome.RefusedPending to stored.copy(staleVersion = stale)
    }

    private fun applyNewerVersion(stored: Stored, clean: SnapshotRecord): Pair<SnapshotSaveOutcome, Stored> {
        if (clean.stateRevision < stored.snapshot.stateRevision) {
            val stale = maxOf(stored.staleVersion ?: 0, stored.snapshot.version, clean.version)
            return SnapshotSaveOutcome.RefusedPending to stored.copy(staleVersion = stale)
        }
        if (clean.epoch < stored.snapshot.epoch) {
            val stale = maxOf(stored.staleVersion ?: 0, clean.version)
            return SnapshotSaveOutcome.WrittenPending to Stored(clean, stale)
        }
        val next = stored.replacedBy(clean)
        return writtenOutcome(next) to next
    }

    private fun writtenOutcome(stored: Stored): SnapshotSaveOutcome =
        if (stored.staleVersion != null) SnapshotSaveOutcome.WrittenPending else SnapshotSaveOutcome.Written

    override suspend fun load(ref: AggregateRef): SnapshotRecord? = snapshots[ref]?.record()

    override suspend fun prepare(type: AggregateType) = Unit

    override suspend fun table(type: AggregateType): SnapshotTable? = tables[type]

    override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
        var replaced = false
        tables.compute(type) { _, current ->
            if (current == before) {
                replaced = true
                after
            } else {
                current
            }
        }
        return replaced
    }

    override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
        if (snapshot.version < before.version || before.epoch > snapshot.epoch) {
            return false
        }
        val clean = withStaleVersion(snapshot, null)
        var written = false
        snapshots.computeIfPresent(clean.ref) { _, stored ->
            if (stored.tag == before) {
                written = true
                beforeCopy()
                queries.rewrite(clean)
                stored.replacedBy(clean)
            } else {
                stored
            }
        }
        return written
    }

    override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
        require(snapshot == null || snapshot.ref == ref) { "A retract of $ref takes a snapshot of its own." }
        val refused = snapshot != null && (snapshot.version >= before.version || before.epoch > snapshot.epoch)
        if (refused || before.staleVersion == null || tables[ref.type]?.removed == true) {
            return false
        }
        val clean = snapshot?.let { withStaleVersion(it, null) }
        var retracted = false
        snapshots.computeIfPresent(ref) { _, stored ->
            if (stored.tag == before) {
                retracted = true
                beforeCopy()
                queries.retract(ref, clean)
                // Null deletes the row.
                clean?.let { Stored(it, it.version) }
            } else {
                stored
            }
        }
        return retracted
    }

    override suspend fun markStale(ref: AggregateRef): Boolean {
        var marked = false
        snapshots.computeIfPresent(ref) { _, stored ->
            marked = true
            stored.copy(staleVersion = maxOf(stored.staleVersion ?: 0, stored.snapshot.version))
        }
        return marked
    }

    override suspend fun pending(
        type: AggregateType,
        epoch: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<PendingSnapshot> {
        require(limit >= 1) { "A page holds at least one ref." }
        return snapshots.values.asSequence()
            .filter { it.snapshot.ref.type == type }
            .filter { it.snapshot.epoch != epoch || it.staleVersion != null }
            .filter { after == null || KEY_ORDER.compare(it.snapshot.ref, after) > 0 }
            .sortedWith { left, right -> KEY_ORDER.compare(left.snapshot.ref, right.snapshot.ref) }
            .take(limit)
            .map { PendingSnapshot.of(it.snapshot.ref, it.tag) }
            .toList()
    }

    override suspend fun newest(type: AggregateType): SnapshotNewest {
        if (tables[type]?.removed == true) {
            return SnapshotNewest.None
        }
        val found = snapshots.values.asSequence()
            .filter { it.snapshot.ref.type == type }
            .maxWithOrNull(NEWEST_ORDER)
            ?: return SnapshotNewest.None
        return SnapshotNewest.Found.of(found.record())
    }

    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
        require(fingerprint.isNotBlank() && " without " !in fingerprint) {
            "A schema fingerprint is non-blank and carries no ' without ' suffix."
        }
        if (tables[type]?.removed == true) {
            return false
        }
        return snapshots.values.any { stored ->
            stored.snapshot.ref.type == type &&
                stored.snapshot.schemaFingerprint.substringBefore(" without ") != fingerprint
        }
    }

    override suspend fun committedAfter(
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> {
        require(limit >= 1) { "A page holds at least one ref." }
        if (tables[type]?.removed == true) {
            return emptyList()
        }
        return snapshots.values.asSequence()
            .filter { it.snapshot.ref.type == type && it.snapshot.lastEventTime > commitTime }
            .map { it.snapshot.ref }
            .filter { after == null || KEY_ORDER.compare(it, after) > 0 }
            .sortedWith(KEY_ORDER)
            .take(limit)
            .toList()
    }

    private companion object {
        val KEY_ORDER: Comparator<AggregateRef> = Comparator { left, right ->
            compareCodePoints(left.tenantId, right.tenantId).takeIf { it != 0 }
                ?: compareCodePoints(left.id, right.id)
        }

        val NEWEST_ORDER: Comparator<Stored> = compareBy<Stored>(
            { it.snapshot.lastEventTime },
            { it.snapshot.version },
        ).thenComparator { left, right -> KEY_ORDER.compare(left.snapshot.ref, right.snapshot.ref) }

        fun staleOf(snapshot: SnapshotRecord): Int? = snapshot.version.takeIf { snapshot.incomplete }

        fun withStaleVersion(snapshot: SnapshotRecord, staleVersion: Int?): SnapshotRecord = SnapshotRecord.of(
            ref = snapshot.ref,
            version = snapshot.version,
            schemaFingerprint = snapshot.schemaFingerprint,
            state = snapshot.state,
            scope = snapshot.scope,
            deleted = snapshot.deleted,
            firstEventTime = snapshot.firstEventTime,
            lastEventTime = snapshot.lastEventTime,
            access = snapshot.access,
            operator = snapshot.operator,
            firstOperator = snapshot.firstOperator,
            schedules = snapshot.schedules,
            stateRevision = snapshot.stateRevision,
            epoch = snapshot.epoch,
            staleVersion = staleVersion,
            appendId = snapshot.appendId,
        )

        fun compareCodePoints(left: String, right: String): Int {
            var i = 0
            var j = 0
            while (i < left.length && j < right.length) {
                val a = left.codePointAt(i)
                val b = right.codePointAt(j)
                if (a != b) {
                    return a.compareTo(b)
                }
                i += Character.charCount(a)
                j += Character.charCount(b)
            }
            return (left.length - i).compareTo(right.length - j)
        }
    }
}

/** The queries of an `acme-snapshots` store: its snapshots, over the reference query storage; no `events`. */
