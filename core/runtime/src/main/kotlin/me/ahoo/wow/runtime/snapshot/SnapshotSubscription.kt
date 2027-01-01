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
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FirstCommit
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.reportRejected
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.state.SerializedState
import me.ahoo.wow.runtime.state.SharedStateOptions
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.EntryAdmission
import me.ahoo.wow.runtime.subscription.EntryDecoder
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionStops
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveDecision
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.StoredHead

/**
 * The built-in `wow.snapshot` subscription of one bounded [context]: keeps the latest
 * snapshot of every aggregate of the [models] given, the aggregate types whose snapshots are enabled. Register
 * [subscription] in the context's [me.ahoo.wow.runtime.subscription.SubscriptionRuntime] and give [views] to the
 * [me.ahoo.wow.runtime.Executor]: it then runs on each partition's owner, checkpoints, parks and signals like any
 * subscription, and completes the default wait, `snapshot` (`handled(wow.snapshot)`). An aggregate
 * type not among [models] has no snapshot, and its default wait is `committed`.
 *
 * - **Merged writes**: of an aggregate's entries waiting together, only the latest is written; the waits on the
 *   earlier ones complete with it ([Subscription.coalesces]).
 * - **Batched writes**: the snapshots built while a write runs are written together, with one
 *   [SnapshotStore.saveAll] of at most [writeBatch] ([SnapshotWrites]), one commit on a transactional store. The
 *   partitions share one queue and its committers, at most the store's [SnapshotStore.writesInFlight] writes at once,
 *   as the log's appends merge across partitions: a write carries what any partition handed meanwhile. Each entry's
 *   handling, and so its wait signal and checkpoint, ends only once the write that covers it has returned: its snapshot
 *   is then in the store, durable at the latest with the checkpoint saved after it, or the store refused it for a
 *   reason that still held when the row was read again ([requireRefusalStands]). A snapshot the store fails parks only
 *   its own aggregate.
 * - **Batched loads**: an entry without a view loads its aggregate's snapshot with the loads waiting with it, one
 *   [SnapshotStore.loadAll] of at most [writeBatch] ([SnapshotLoads]), at most the store's steady writes in flight at
 *   once.
 * - **The state**: read as every state consumer of the context reads it ([EntryDecoder.stateEvents]),
 *   as the reader [SystemSubscriptions.SNAPSHOT] of the context's shared [views]: the view taken when the stream
 *   committed on this node; without one (a replay, an ownership change, a command run on another node) the stored
 *   snapshot or a nearer view evolved with the log's tail up to the stream ([Kernel.stateAt]), else the log replayed.
 * - **The record**: built by [EventCodec.snapshotOf]; its scope is the stream's, its deleted mark and
 *   schedules the kernel's after the stream, its last event time and operator the stream's, its first event time and
 *   first operator those of the aggregate's first stream. The kernel reloads a deleted aggregate from it as such.
 * - **Idempotent**: [SnapshotStore.save] only ever replaces a lower version, so a replay or an old owner running
 *   alongside the new one never moves a snapshot back. When the store already holds the stream's own snapshot, or one
 *   of a higher version, nothing is rebuilt or saved, and the subscription passes the aggregate's views up to the
 *   stream's version. It remembers that version, never the higher one: the log has not confirmed it, and a rebuild may
 *   move it back, so each later entry asks the store again. Once the log reaches the stored version, the stored
 *   snapshot is checked against the log and rewritten in place on a same-version mismatch (such as a snapshot left
 *   behind after restoring the log to an earlier backup).
 * - **What it remembers of the store ends with a partition**: a snapshot this subscription wrote may be lost with a
 *   crash of the store ([me.ahoo.wow.spi.store.CoveredSnapshots]), and the partition then starts again from a
 *   checkpoint before it. So whenever the runtime stops a partition, for whatever reason, everything remembered is
 *   forgotten, and a write or a load under way then, of any partition, does not bring its own back ([LruMap.putIn]).
 * - **A parked aggregate's retry** ([SubscribedEntry.retried]) is behind the checkpoint, which covers its snapshot no
 *   more: the entry is always offered to the store, whatever this subscription remembers or the store holds, by itself
 *   and durably ([SnapshotWrites]), before the retry takes the parking off the ledger. The store may refuse it for what
 *   it holds, as it may any other.
 *
 * - **Snapshot targets**: the subscription writes one [store], the target it is [name]d after
 *   ([SnapshotTargets.subscriptionOf]); a context with several targets runs one per store, each with its own
 *   checkpoints. A wait's `snapshot` hop of an aggregate is answered by the subscription of its type's own store, its
 *   `queryable` hop by the one of the store its queries read ([answers]); a subscription that backfills a target stops
 *   writing a type once it is no longer [active] for it.
 * - **State revisions**: the snapshot carries the model's state revision; the store never lets it
 *   replace one of a higher revision, and marks that one stale instead, for the rebuild.
 * - **Incomplete snapshots**: one computed without fields of its events, which this node's classes do not know, is
 *   written as it is and stale at once, and its table marked rebuilding ([SnapshotTableMarks]): a node that knows the
 *   fields rewrites it from the log.
 *
 * [codec] must be the kernel's, so the views and the fingerprints are what the kernel reads back. [views] are the
 * context's, where this subscription is the reader [name] of the snapshotted types; by default its own, bounded by
 * [capacity]. [capacity] also bounds the versions, first event times and first operators kept per aggregate.
 */
@InternalWowApi
class SnapshotSubscription(
    context: String,
    models: Collection<AggregateModel<*>>,
    private val store: SnapshotStore,
    private val kernel: Kernel,
    private val log: EventLog,
    private val codec: EventCodec = EventCodec(),
    views: SharedStates? = null,
    capacity: Int = SharedStateOptions.DEFAULT_CAPACITY,
    /** The subscription's name, and its reader's: `wow.snapshot` unless it writes another target than the default. */
    val name: String = SystemSubscriptions.SNAPSHOT,
    /**
     * The hops of a wait the subscription answers for an aggregate of a type ([hopsOf]): `snapshot` where it writes the
     * type's own store, `queryable` where it writes the store the type's queries read; both for a store alone.
     */
    answers: (AggregateType) -> Set<String> = { OWN_AND_QUERIED },
    /** Whether the subscription still writes the snapshots of a type: a backfill stops once its target caught up. */
    private val active: (AggregateType) -> Boolean = { true },
    /** How many snapshots one write of a partition holds at most ([SnapshotOptions.writeBatch]). */
    private val writeBatch: Int = SnapshotOptions.DEFAULT_WRITE_BATCH,
    /**
     * How many writes run at once over the store's own counts ([SnapshotOptions.writesInFlight]), steady and behind
     * alike; null, the store's ([SnapshotStore.writesInFlight], [SnapshotStore.catchUpWritesInFlight]).
     */
    private val writesInFlight: Int? = null,
    /** How the rebuilds of its own [views], when none are given, replay the log ([SharedStates.rebuild]). */
    gate: ReplayGate = ReplayGate.OPEN,
    /** When given, stamps each saved snapshot with this node's current claim epoch for this store and aggregate type. */
    private val epochOf: ((AggregateType) -> Int)? = null,
    /** Whether this node's model membership is still live; false refuses saves and passing without retry. */
    private val membershipHeld: () -> Boolean = { true },
    /** Optional pre-attempt admission gate (e.g. backfill pacing, outside handler timeout and abortable on stop). */
    private val admission: EntryAdmission? = null,
    /**
     * Told of each snapshot of [store] that is given up, and why; null, the kernel's `discarded`, which takes it for one
     * of the type's own store: a subscription that writes another names its store itself ([SnapshotAssembly]).
     */
    rejected: ((AggregateRef, SnapshotRejected.Reason?) -> Unit)? = null,
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val written = LruMap<AggregateRef, Written>(capacity)
    private val told: (AggregateRef, SnapshotRejected.Reason?) -> Unit = rejected ?: kernel::reportRejected

    /** The batched writes of every partition. */
    // The override, when set, fixes the count steady and behind alike. Else the store's two, a catch-up count under its
    // writes in flight (a wrapper that raised one and delegated the other) being the latter.
    private val writes = SnapshotWrites(
        store,
        writeBatch,
        committers = writesInFlight ?: store.writesInFlight,
        catchUp = writesInFlight ?: maxOf(store.writesInFlight, store.catchUpWritesInFlight),
        epochOf = epochOf,
        membershipHeld = membershipHeld,
    )

    /**
     * The loads of the entries without a view, read together ([SnapshotLoads]): at most a write batch a call, at most the
     * steady writes' count of calls at once.
     */
    private val loads = SnapshotLoads(store, writeBatch, inFlight = writesInFlight ?: store.writesInFlight)

    init {
        require(models.isNotEmpty()) { "A snapshot subscription needs the aggregate types it snapshots." }
        require(models.all { it.type.context == context }) { "Every snapshotted aggregate type is of $context." }
    }

    /** The shared states the executor records for the snapshotted aggregate types, this subscription one of their readers. */
    val views: SharedStates = views ?: SharedStates(
        codec,
        mapOf(name to this.models.keys),
        SharedStateOptions(capacity),
        gate = gate,
    )

    private val reader = SharedStateReader(name, models, kernel, codec, this.views, store, told)

    /** The subscription to register: [name]d, of the snapshotted aggregate types only. */
    val subscription: Subscription = Subscription.coalescing(
        name,
        SubscriptionFilter(context, this.models.keys.mapTo(LinkedHashSet()) { it.name }),
        FunctionKind.SYSTEM,
        EntryDecoder.stateEvents(reader, decodeEvents = false),
        answers = answers,
        // A stop gives up the saves of its partitions that wait: a cache the next owner writes again.
        stops = object : SubscriptionStops {
            override fun stopping(partitions: Set<Int>) = writes.abandon(partitions)

            override fun stopped(partitions: Set<Int>) {
                written.clear()
                writes.resume(partitions)
            }
        },
        admission = admission,
        handler = ::write,
    )

    private suspend fun write(entry: SubscribedEntry) {
        // Before anything is read of the store: what this write learns is kept only while no partition stops.
        val generation = written.generation
        // An entry made by hand has no position: its save is of no partition, which no stop gives up.
        val partition = entry.position?.partition
        val stream = entry.stream
        val ref = stream.ref
        val version = stream.version
        val model = checkNotNull(models[ref.type]) { "${ref.type} has no snapshot." }
        if (!active(ref.type)) {
            reader.pass(ref, version)
            return
        }
        val held = heldFor(entry)
        if (held != null && held.version >= version) {
            // A view recorded after this subscription wrote its version, without one, is never written again.
            requireMembership("Model membership is not held; deferring snapshot pass until a heartbeat succeeds.")
            reader.pass(ref, held.version)
            return
        }
        val view = views.get(stream)
        // The view knows the first stream when the kernel loaded the aggregate: no store read.
        val known = if (version == 1) FirstCommit.of(stream) else held?.first ?: view?.first
        if (view != null && known != null) {
            save(snapshotOf(model, stream, view, known), stream, partition, entry.retried, generation)
            return
        }
        val stored = loads.load(ref)
        // A retried entry is saved even then: the row it reads may not be durable, and nothing covers it.
        if (stored != null && stored.version >= version && !entry.retried) {
            handleStored(model, entry, stored, known, generation)
            return
        }
        // A retried entry's row of another history is no base, and the refused save tells of it.
        val state = entry.state(stored?.takeUnless { diverges(it, stream) })
        val first = known ?: state.first ?: firstOf(ref)
        save(snapshotOf(model, stream, state, first), stream, partition, entry.retried, generation)
    }

    /** Whether [stored] is of [stream]'s version, but of another history than the log's. */
    private fun diverges(stored: SnapshotRecord, stream: EventStreamRecord): Boolean =
        stored.version == stream.version && !kernel.snapshotMatches(stored, stream)

    private suspend fun handleStored(
        model: AggregateModel<*>,
        entry: SubscribedEntry,
        stored: SnapshotRecord,
        known: FirstCommit?,
        generation: Long,
    ) {
        val stream = entry.stream
        val ref = stream.ref
        if (diverges(stored, stream)) {
            // Told here, and not handed on: a state evolved from a view held never looks at it, and any other tells of it
            // a second time.
            told(ref, SnapshotRejected.Reason.DIVERGED)
            val state = entry.state(null)
            val first = known ?: state.first ?: firstOf(ref)
            rewriteMismatch(snapshotOf(model, stream, state, first), stream, stored, generation)
            return
        }
        passStored(ref, stream, stored, known, generation)
    }

    private suspend fun passStored(
        ref: AggregateRef,
        stream: EventStreamRecord,
        stored: SnapshotRecord,
        known: FirstCommit?,
        generation: Long,
    ) {
        requireMembership("Model membership is not held; deferring snapshot pass until a heartbeat succeeds.")
        // The node that wrote it may have ended before it marked the table, or wrote at a lower epoch.
        writes.tableMarks.passing(stored, epochOf?.invoke(ref.type) ?: 0)
        requireMembership("Model membership lapsed while passing stored snapshot; refusing checkpoint advancement.")
        // The entry's version, not a higher stored one: a rebuild may move that row back before the log reaches it.
        remember(ref, firstOf(stored, stream) ?: known, stream.version, generation)
    }

    /**
     * The snapshot of [stream]: [state] with the kernel's deleted mark and schedules after it, its scope and operator,
     * its access attributes ([EventCodec.accessAfter]; those of [stream] alone, or none, where [state] lacks a field of
     * its events, [snapshotAccess]), and what [first] says of the aggregate's first stream.
     */
    private fun snapshotOf(
        model: AggregateModel<*>,
        stream: EventStreamRecord,
        state: SerializedState,
        first: FirstCommit,
    ): SnapshotRecord = codec.snapshotOf(
        model,
        stream.ref,
        state.state,
        stream.version,
        stream.scope,
        first.eventTime,
        stream.commitTime,
        stream.appendId,
        state.deleted,
        stream.operator,
        first.operator,
        state.schedules,
        model.snapshotAccess(stream, state.leftOut) { codec.accessAfter(model, stream, state.state) },
        state.leftOut,
    )

    /**
     * Saves [snapshot] with the saves waiting, of any partition, or [alone] and durably. One written, or coalesced into
     * a higher version of the same batch, asks nothing more of the store. When the store itself refuses the save, the
     * row is read again, a retried entry's too: a same-version mismatch from a lost history is told of and rewritten in
     * place from the log, or marked stale for the rebuild under a higher claim epoch ([rewriteMismatch]), and any other
     * refusal must still stand ([requireRefusalStands]) before the entry passes. What is remembered is [snapshot]'s own
     * version, whatever version the row holds.
     */
    private suspend fun save(
        snapshot: SnapshotRecord,
        stream: EventStreamRecord,
        partition: Int?,
        alone: Boolean,
        generation: Long,
    ) {
        if (writes.saveOutcome(snapshot, partition, alone) == SnapshotWriteOutcome.REFUSED) {
            val stored = loads.load(snapshot.ref)
            if (stored != null && diverges(stored, stream)) {
                told(snapshot.ref, SnapshotRejected.Reason.DIVERGED)
                rewriteMismatch(snapshot, stream, stored, generation)
                return
            }
            requireRefusalStands(snapshot, stored)
        }
        remember(snapshot.ref, FirstCommit.of(snapshot), snapshot.version, generation)
    }

    /**
     * Returns only when the store, which holds [stored] now (null, no row), would still leave it untouched
     * ([SnapshotSaveDecision.Keep]), and model membership is held. The entry then passes without writing: for a row of
     * its version or later, for one of a newer state revision already marked stale at least up to [snapshot]'s version,
     * or for a table recorded removed, whose record is read only when the row is missing. A mismatch under a higher
     * claim epoch comes here once its row is marked stale for the rebuild ([markHigherEpochMismatch]).
     *
     * A row deleted or moved back meanwhile, as a rebuild does with one ahead of a restored log, would leave the
     * aggregate without this snapshot or without a stale mark covering it: that fails as the store unavailable, so the
     * subscription retries the entry as on any systemic failure instead of passing the checkpoint over it.
     */
    private suspend fun requireRefusalStands(snapshot: SnapshotRecord, stored: SnapshotRecord?) {
        val ref = snapshot.ref
        if (stored == null) {
            if (store.rebuilds.table(ref.type)?.removed != true) {
                throw StorageUnavailableException(
                    "The store holds no snapshot of $ref after refusing version ${snapshot.version}; trying it again.",
                )
            }
        } else {
            val head = StoredHead(stored.version, stored.stateRevision, stored.epoch, stored.staleVersion)
            val incoming = epochOf?.invoke(ref.type)?.let { snapshot.copyWith(epoch = it) } ?: snapshot
            if (SnapshotSaveDecision.decide(head, incoming) !is SnapshotSaveDecision.Keep) {
                throw StorageUnavailableException(
                    "The snapshot of $ref at version ${stored.version} no longer keeps out " +
                        "version ${snapshot.version}; trying it again.",
                )
            }
        }
        requireMembership("Model membership lapsed after a refused snapshot save; refusing checkpoint advancement.")
    }

    /**
     * Rewrites a same-version snapshot whose stored row disagrees with [stream] via tag compare-and-set. Respects live
     * model membership and the table claim epoch: if another node holds a higher claim epoch, marks the row stale and
     * the table rebuilding instead of forging a higher epoch.
     */
    private suspend fun rewriteMismatch(
        snapshot: SnapshotRecord,
        stream: EventStreamRecord,
        initialStored: SnapshotRecord,
        generation: Long,
    ) {
        val ref = snapshot.ref
        var current = initialStored
        repeat(MAX_MISMATCH_REWRITES) {
            requireMembership(
                "Model membership is not held; deferring snapshot mismatch rewrite until a heartbeat succeeds.",
            )
            val ownEpoch = epochOf?.invoke(ref.type)
            if (ownEpoch != null && ownEpoch < current.tag.epoch) {
                markHigherEpochMismatch(snapshot, current, ownEpoch, generation)
                return
            }
            val candidate = snapshot.copyWith(epoch = ownEpoch ?: current.tag.epoch)
            if (store.rebuilds.rewrite(candidate, current.tag)) {
                if (candidate.incomplete || ownEpoch == null || ownEpoch == 0) {
                    SnapshotTableMarks.markTable(store.rebuilds, ref.type)
                }
                requireMembership(
                    "Model membership lapsed during snapshot mismatch rewrite; refusing checkpoint advancement.",
                )
                logger.warn {
                    "The snapshot of $ref at version ${snapshot.version} does not match its log; rewrote it in place."
                }
                remember(ref, FirstCommit.of(snapshot), snapshot.version, generation)
                return
            }
            current = nextMismatchTarget(snapshot, stream, ownEpoch, generation) ?: return
        }
        throw StorageUnavailableException(
            "Could not rewrite mismatched snapshot of $ref at version ${snapshot.version} after " +
                "$MAX_MISMATCH_REWRITES attempts.",
        )
    }

    private suspend fun markHigherEpochMismatch(
        snapshot: SnapshotRecord,
        current: SnapshotRecord,
        ownEpoch: Int,
        generation: Long,
    ) {
        val ref = snapshot.ref
        logger.warn {
            "The snapshot of $ref at version ${snapshot.version} does not match its log, and its claim epoch " +
                "(${current.tag.epoch}) is above this node's ($ownEpoch); marking it stale for rebuild."
        }
        if (store.rebuilds.markStale(ref)) {
            SnapshotTableMarks.markTable(store.rebuilds, ref.type)
            // Some row was marked, perhaps one a rebuild moved back since the mismatch was read.
            requireRefusalStands(snapshot, loads.load(ref))
        } else {
            // No row to mark: deleted since it was read, unless the table was removed.
            requireRefusalStands(snapshot, null)
        }
        remember(ref, FirstCommit.of(snapshot), snapshot.version, generation)
    }

    private suspend fun nextMismatchTarget(
        snapshot: SnapshotRecord,
        stream: EventStreamRecord,
        ownEpoch: Int?,
        generation: Long,
    ): SnapshotRecord? {
        val ref = snapshot.ref
        val reloaded = loads.load(ref)
        return when {
            reloaded == null || reloaded.version < snapshot.version -> {
                requireRefusalStands(snapshot, reloaded)
                remember(ref, FirstCommit.of(snapshot), snapshot.version, generation)
                null
            }
            reloaded.version > snapshot.version -> {
                writes.tableMarks.passing(reloaded, ownEpoch ?: 0)
                requireMembership(RELOAD_LAPSED)
                remember(ref, FirstCommit.of(snapshot), snapshot.version, generation)
                null
            }
            kernel.snapshotMatches(reloaded, stream) -> {
                writes.tableMarks.passing(reloaded, ownEpoch ?: 0)
                requireMembership(RELOAD_LAPSED)
                remember(ref, FirstCommit.of(reloaded), reloaded.version, generation)
                null
            }
            else -> reloaded
        }
    }

    private fun requireMembership(message: String) {
        if (!membershipHeld()) {
            throw StorageUnavailableException(message)
        }
    }

    /**
     * The store has nothing left to take of [ref] up to [version], the handled entry's: it holds that version or later,
     * or it refuses it for a row of a newer state revision, which a rebuild rewrites, or for a table recorded removed.
     * This subscription is done with its views up to [version], and remembers it unless a partition stopped since the
     * [generation] its write began in. A higher version the store holds is never given here: the log has not confirmed
     * it, and once a rebuild moved it back, the entries up to it would pass without a snapshot of them stored. [first]
     * is null when nothing read so far tells of the aggregate's first stream.
     */
    private fun remember(ref: AggregateRef, first: FirstCommit?, version: Int, generation: Long) {
        written.putIn(generation, ref, Written(first, version))
        reader.pass(ref, version)
    }

    /** The last handled [version] of an aggregate, and the [first] commit known with it, as [remember] tells. */
    private class Written(val first: FirstCommit?, val version: Int)

    /** What this subscription remembers for [entry]: nothing for a retried one, which is written whatever was. */
    private fun heldFor(entry: SubscribedEntry): Written? = if (entry.retried) null else written[entry.ref]

    /** What [stored] keeps of the first stream, when it is [stream]'s own verified state; null when at a later version. */
    private fun firstOf(stored: SnapshotRecord, stream: EventStreamRecord): FirstCommit? =
        if (stored.version == stream.version) FirstCommit.of(stored) else null

    /** What the snapshot keeps of [ref]'s first stream, read from the log. */
    private suspend fun firstOf(ref: AggregateRef): FirstCommit {
        val stream = checkNotNull(log.read(ref, 1, 1).firstOrNull()) { "The log does not hold $ref@1." }
        return FirstCommit.of(stream)
    }

    internal companion object {
        private const val MAX_MISMATCH_REWRITES = 3
        private const val RELOAD_LAPSED =
            "Model membership lapsed during snapshot mismatch reload; refusing checkpoint advancement."
        private val logger = KotlinLogging.logger {}
        private val OWN = setOf(SystemSubscriptions.SNAPSHOT)
        private val QUERIED = setOf(SystemSubscriptions.QUERYABLE)
        private val OWN_AND_QUERIED = OWN + QUERIED

        /** The hops a snapshot subscription answers for a type whose [own] store it writes, or whose [queried] one. */
        fun hopsOf(own: Boolean, queried: Boolean): Set<String> = when {
            own && queried -> OWN_AND_QUERIED
            own -> OWN
            queried -> QUERIED
            else -> emptySet()
        }
    }
}
