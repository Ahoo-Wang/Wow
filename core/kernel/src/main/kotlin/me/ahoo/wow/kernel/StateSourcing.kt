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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore

/**
 * Where the [Kernel] gets an aggregate's committed state, and how the log's streams fold into it. On a cache miss, the
 * state comes from the aggregate's snapshot in [snapshots] and the log's tail after it when the snapshot fits the
 * model's state schema (03-snapshots.md §3), else from replaying the whole log. A snapshot is only a cache: one
 * that does not fit, or a store that fails, is logged and costs a full replay, never the command. One that the log is
 * replayed in place of is told to [discarded] before that replay, so also when the replay is refused as too long: with
 * no reason when it does not fit for its fingerprint and a rewrite may have it fit ([SnapshotMisfit.rewritten]), and
 * with its [SnapshotRejected.Reason] when it fits but does not decode, or does not go with the log. A caller that hands
 * in a snapshot of a store it knows names who is told instead (`told`). The fold is the one [StateHistory]'s reads use
 * too.
 */
internal class StateSourcing(
    private val log: EventLog,
    private val codec: EventCodec,
    private val observer: Observer,
    snapshots: SnapshotStore?,
    snapshotTailReaders: (AggregateType) -> SnapshotTailReader?,
    options: KernelOptions,
    internal val discarded: (AggregateRef, SnapshotRejected.Reason?) -> Unit,
) {
    /**
     * The snapshots a cache miss reads with the log's tail, a failing load, or one late past
     * [KernelOptions.snapshotLoadTimeout], as none.
     */
    private val loading: TolerantSnapshots? =
        snapshots?.let { TolerantSnapshots(it, observer, options.snapshotLoadTimeout) }

    /** How a cache miss reads the snapshot with the tail: in one round trip where the log can, within that timeout. */
    private val snapshotTails = SnapshotTailReads(log, snapshotTailReaders, observer, options.snapshotLoadTimeout)

    /**
     * The aggregate's committed state, version and scope: cached, else from its snapshot and tail, else replayed;
     * records whether it came from the cache on [RequestCheck.loadedFromCache]. A state loaded from the log carries the
     * aggregate's recent requests, which [requests] derives from what was read; see [RequestCheck.cached] for when a
     * cached state is used. A load holds the log by pages ([VersionPages]), never the whole of a long tail, and waits
     * for it one [KernelOptions.logReadTimeout] in all ([forLoad]). One that runs out of it while the log answers fails
     * with [DecideTimeoutException.load], naming the version it reached: the aggregate's history is long, the store is
     * not down (#10696). A log that never answered fails it as unavailable.
     */
    internal suspend fun <S : Any> load(model: AggregateModel<S>, requests: RequestCheck): CachedState {
        val ref = requests.ref
        requests.cached()?.let {
            observer.observed(ObservedEvent.StateCache(ref.type.context, ObservedEvent.StateCache.Outcome.HIT))
            requests.loadedFromCache = true
            return it
        }
        requests.loadedFromCache = false
        observer.observed(ObservedEvent.StateCache(ref.type.context, ObservedEvent.StateCache.Outcome.MISS))
        val reads = log.forLoad()
        var reached = 0
        val folded = { version: Int -> reached = version }
        try {
            val read = loading?.let { store ->
                snapshotTails.over(reads).read(ref, store, requests.earlier) { codec.misfitOf(model, it) != null }
            }
            if (read != null) {
                // A one-round-trip read is the log's answer too, though it is not read from [reads].
                reads.noteAnswered()
                fromTail(model, requests, read, reads, folded)?.let { return it }
                // Its snapshot does not fit: the replay starts again from nothing.
                folded(0)
            }
            return replayFromLog(model, requests, reads, folded)
        } catch (overrun: LogReadOverrunException) {
            throw DecideTimeoutException.load(ref, reached, overrun.timeout)
        }
    }

    /**
     * The state [read] gives, evolved with the whole of its tail ([wholeTail]): from its snapshot, or from version 1
     * when it has none, whose first page a one-round-trip reader already fetched. Null when its snapshot does not fit:
     * the tail starts at the snapshot, so the log is to be replayed. [folded] is told each version the state reaches,
     * the snapshot's own once the tail proved it.
     */
    private suspend fun <S : Any> fromTail(
        model: AggregateModel<S>,
        requests: RequestCheck,
        read: SnapshotTail,
        reads: EventLog,
        folded: (Int) -> Unit,
    ): CachedState? {
        val recent = requests.recentOf(read.tail)
        val tail = wholeTail(requests.ref, read.tail.streams, reads, recent, folded)
        val snapshot = read.snapshot
        val loaded = if (snapshot == null) {
            val initial = CachedState(model.initialState(requests.ref), 0)
            replay(model, requests.ref, initial, tail, maxReplay = Int.MAX_VALUE)
        } else {
            startOf(model, snapshot)?.let { restored -> fromSnapshot(model, snapshot, restored, tail) }
        }
        return loaded?.also { it.requests = recent }
    }

    /**
     * [ref]'s streams of [page], the first of a tail, then, when it is full, those after it, read on from [reads] and
     * given one by one, never held. A page of fewer than [VersionPages.SIZE] streams is the end of the tail, and
     * nothing more is read. [recent] holds the page's requests, and is given those after it. [folded] is told the
     * version of each stream once it is folded: an emission returns only then.
     */
    private fun wholeTail(
        ref: AggregateRef,
        page: List<EventStreamRecord>,
        reads: EventLog,
        recent: RecentRequests?,
        folded: (Int) -> Unit,
    ): Flow<EventStreamRecord> = flow {
        page.forEach { stream ->
            emit(stream)
            folded(stream.version)
        }
        if (page.size >= VersionPages.SIZE) {
            reads.read(ref, page.last().version + 1).collect { stream ->
                recent?.add(stream.requestId, stream.version)
                emit(stream)
                folded(stream.version)
            }
        }
    }

    /**
     * Folds [requests]'s aggregate directly from [reads], keeping only the bounded [RecentRequests] ring in memory, and
     * telling [folded] each version it reaches.
     */
    private suspend fun <S : Any> replayFromLog(
        model: AggregateModel<S>,
        requests: RequestCheck,
        reads: EventLog,
        folded: (Int) -> Unit,
    ): CachedState {
        var current = CachedState(model.initialState(requests.ref), 0)
        val recent = requests.emptyRecent()
        reads.read(requests.ref).collect { stream ->
            current = evolve(model, current, stream)
            recent?.add(stream.requestId, stream.version)
            folded(stream.version)
        }
        return current.also { it.requests = recent }
    }

    /**
     * The state of [snapshot] evolved with the log's tail after it, or null when the snapshot does not fit: written
     * at another state revision or for another state schema, not decodable, or newer than the log.
     * The tail is read from the snapshot's own version, so the same read proves the log holds that version; that
     * stream is already folded and is skipped. The
     * tail stops at [until], and before the first stream committed after [committedBy] (epoch milliseconds): a
     * snapshot whose own stream committed after it does not fit either. The tail is folded as it is read, at most
     * [maxReplay] streams of it ([ReplayLimitExceededException] past them).
     */
    internal suspend fun <S : Any> fromSnapshot(
        model: AggregateModel<S>,
        snapshot: SnapshotRecord,
        until: Int = Int.MAX_VALUE,
        committedBy: Long = Long.MAX_VALUE,
        maxReplay: Int = Int.MAX_VALUE,
    ): CachedState? {
        val restored = startOf(model, snapshot) ?: return null
        return fromSnapshot(
            model,
            snapshot,
            restored,
            log.read(snapshot.ref, snapshot.version, until),
            committedBy,
            maxReplay,
            bounded = until < Int.MAX_VALUE,
        )
    }

    /**
     * [stateOf], where the log is replayed when it is null, so [told], [discarded] by default, hears of [snapshot]: with
     * no reason when it does not fit and a rewrite may help ([misfitOf]), and as undecodable when it fits but does not
     * decode.
     */
    internal fun <S : Any> startOf(
        model: AggregateModel<S>,
        snapshot: SnapshotRecord,
        told: (AggregateRef, SnapshotRejected.Reason?) -> Unit = discarded,
    ): CachedState? {
        if (snapshot.ref.type != model.type) {
            return null
        }
        val decoded = codec.decodeFitting(model, snapshot)
        decoded.logUnread(snapshot)
        when (decoded) {
            is DecodedSnapshot.State -> return cachedOf(model, snapshot, decoded.state)
            is DecodedSnapshot.Misfit -> if (decoded.misfit.rewritten) told(snapshot.ref, null)
            is DecodedSnapshot.Undecodable -> told(snapshot.ref, SnapshotRejected.Reason.UNDECODABLE)
        }
        return null
    }

    /**
     * [startOf] of [snapshot] once [stream], the one the log holds at its version, proves it ([matches]); null, and
     * [told] that it diverged, when it disagrees.
     */
    internal fun <S : Any> verifiedSnapshot(
        model: AggregateModel<S>,
        snapshot: SnapshotRecord,
        stream: EventStreamRecord,
        told: (AggregateRef, SnapshotRejected.Reason?) -> Unit = discarded,
    ): CachedState? {
        if (!matches(snapshot, stream)) {
            diverged(snapshot, told)
            return null
        }
        return startOf(model, snapshot, told)
    }

    /** Tells [discarded] of [snapshot], of no use to the read under way, when a rewrite may help ([misfitOf]). */
    internal fun handOver(model: AggregateModel<*>, snapshot: SnapshotRecord) {
        if (snapshot.ref.type == model.type && codec.misfitOf(model, snapshot)?.rewritten == true) {
            discarded(snapshot.ref, null)
        }
    }

    /** [snapshot] is of another history than its log's: one the log lost to a point-in-time restore, say. */
    private fun diverged(snapshot: SnapshotRecord, told: (AggregateRef, SnapshotRejected.Reason?) -> Unit) {
        logger.warn {
            "The snapshot of ${snapshot.ref} at version ${snapshot.version} does not match its log; replaying it."
        }
        told(snapshot.ref, SnapshotRejected.Reason.DIVERGED)
    }

    /** [snapshot] is past the end of its log. */
    private fun ahead(snapshot: SnapshotRecord, told: (AggregateRef, SnapshotRejected.Reason?) -> Unit) {
        logger.warn {
            "The snapshot of ${snapshot.ref} is at version ${snapshot.version}, beyond its log; replaying it."
        }
        told(snapshot.ref, SnapshotRejected.Reason.AHEAD)
    }

    /** Whether the log ends before [snapshot]'s version, rather than going on past it with that version lost. */
    private suspend fun endsBefore(snapshot: SnapshotRecord): Boolean =
        log.read(snapshot.ref, snapshot.version).firstOrNull() == null

    /**
     * The state [snapshot] holds, with the metadata it keeps beside it (its version, scope, deleted mark and schedules),
     * or null when it does not fit [model]: of another aggregate type, written at another state revision or for another
     * state schema, computed without a field this node reads, or not decodable. Each call decodes a fresh copy; nothing
     * is read, and [discarded] is not told: that is [startOf]'s, for a caller that replays the log instead.
     */
    internal fun <S : Any> stateOf(model: AggregateModel<S>, snapshot: SnapshotRecord): CachedState? {
        if (snapshot.ref.type != model.type) {
            return null
        }
        return codec.fitting(model, snapshot)?.let { cachedOf(model, snapshot, it) }
    }

    /**
     * [state], decoded from [snapshot], with the metadata the snapshot keeps beside it. The one place a snapshot becomes
     * a state, so a field the snapshot gains reaches every path.
     */
    private fun cachedOf(model: AggregateModel<*>, snapshot: SnapshotRecord, state: Any): CachedState = CachedState(
        state,
        snapshot.version,
        snapshot.scope,
        snapshot.deleted,
        snapshot.schedules,
        codec.leftOutOf(model, snapshot),
    )

    /**
     * [restored], the state [snapshot] holds ([stateOf]), evolved with [tail], the log's streams of its aggregate from
     * the snapshot's own version on, or null when the tail does not start with the snapshot's own matching stream (see
     * [matches] and the other [fromSnapshot]). [told], [discarded] by default, hears of it then: the snapshot is ahead of
     * a log that ends before it, and diverged from one that holds another stream at its version. A log that lost that
     * version and goes on past it says nothing of the snapshot: the replay in its place fails on the gap. An empty [tail]
     * does not tell the two apart when it was read [bounded] at a version, which costs one more read of the log, then
     * alone ([endsBefore]).
     */
    internal suspend fun <S : Any> fromSnapshot(
        model: AggregateModel<S>,
        snapshot: SnapshotRecord,
        restored: CachedState,
        tail: Flow<EventStreamRecord>,
        committedBy: Long = Long.MAX_VALUE,
        maxReplay: Int = Int.MAX_VALUE,
        bounded: Boolean = false,
        told: (AggregateRef, SnapshotRejected.Reason?) -> Unit = discarded,
    ): CachedState? {
        var current: CachedState? = null
        var first: EventStreamRecord? = null
        var replayed = 0
        tail
            // The first stream must be the snapshot's own: else the snapshot is beyond the log or of another history,
            // and nothing is folded.
            .takeWhile { stream ->
                val base = current
                if (base != null) {
                    checkContiguous(base, stream)
                    stream.commitTime <= committedBy
                } else {
                    first = stream
                    stream.commitTime <= committedBy && matches(snapshot, stream)
                }
            }
            .collect { stream ->
                val base = current
                current = if (base == null) {
                    // Its own stream is proven and already folded.
                    restored.first = FirstCommit.of(snapshot)
                    restored.fromSnapshot = true
                    restored
                } else {
                    if (++replayed > maxReplay) {
                        throw ReplayLimitExceededException(snapshot.ref, maxReplay)
                    }
                    evolve(model, base, stream)
                }
            }
        if (current == null) {
            rejected(snapshot, first, bounded, told)
        }
        return current
    }

    /** Tells [told] what [first], the first stream of [snapshot]'s tail, says of it ([fromSnapshot]). */
    private suspend fun rejected(
        snapshot: SnapshotRecord,
        first: EventStreamRecord?,
        bounded: Boolean,
        told: (AggregateRef, SnapshotRejected.Reason?) -> Unit,
    ) {
        if (first == null) {
            if (!bounded || endsBefore(snapshot)) ahead(snapshot, told)
        } else if (first.version == snapshot.version) {
            diverged(snapshot, told)
        }
    }

    /**
     * Evolves [initial] with the events of [streams]: the state, and the deleted mark and schedules by the
     * lifecycle and schedule events; the version and the scope are the last stream's, or [initial]'s when there is none.
     */
    internal fun <S : Any> replay(
        model: AggregateModel<S>,
        initial: CachedState,
        streams: List<EventStreamRecord>,
    ): CachedState = streams.fold(initial) { current, stream -> evolve(model, current, stream) }

    /**
     * Evolves [initial] with [streams] of [ref] as they are read, never holding them, as the other [replay] does,
     * stopping before the first stream committed after [committedBy] (epoch milliseconds) once its version contiguity
     * is verified; [ReplayLimitExceededException] before folding a stream past [maxReplay].
     */
    internal suspend fun <S : Any> replay(
        model: AggregateModel<S>,
        ref: AggregateRef,
        initial: CachedState,
        streams: Flow<EventStreamRecord>,
        maxReplay: Int,
        committedBy: Long = Long.MAX_VALUE,
    ): CachedState {
        var current = initial
        var replayed = 0
        val selected = if (committedBy == Long.MAX_VALUE) {
            streams
        } else {
            streams.takeWhile { stream ->
                checkContiguous(current, stream)
                stream.commitTime <= committedBy
            }
        }
        selected.collect { stream ->
            checkContiguous(current, stream)
            if (++replayed > maxReplay) {
                throw ReplayLimitExceededException(ref, maxReplay)
            }
            current = evolve(model, current, stream)
        }
        return current
    }

    /**
     * Evolves [current] with the events of [stream], read as the model's current schema: the state, and the deleted
     * mark and schedules by the lifecycle and schedule events; the version and the scope become the stream's. The
     * events it decodes are the state's from then on, which an evolve function may keep and a later one change: they
     * are never handed out. The state is settled once its stream's events have evolved it, as its commit settled it
     * ([EventCodec.settledState]).
     */
    internal fun <S : Any> evolve(
        model: AggregateModel<S>,
        current: CachedState,
        stream: EventStreamRecord,
    ): CachedState {
        checkContiguous(current, stream)
        @Suppress("UNCHECKED_CAST") // The state is built by this model, or read as its state type.
        var state = current.state as S
        var metadata = current.metadata
        var leftOut = current.leftOut
        // A retired event is skipped: the stream still counts as a version, the state stays as it is.
        val decoded = stream.events.mapNotNull { record ->
            val read = try {
                if (model.isRetired(record.name)) null else codec.read(model, record)
            } catch (@Suppress("TooGenericExceptionCaught") unreadable: RuntimeException) {
                // An event the model cannot read, an upgrade that refuses a record among them, names its aggregate.
                throw UnreadableEventException(stream.ref, stream.version, record.name, record.revision, unreadable)
            }
            if (read is PartlyRead) {
                leftOut = read.leftOut.fold(leftOut, LeftOutFields::plus)
                read.event
            } else {
                read
            }
        }
        // The commit as the log records it, which an evolve function that reads it reads alike on every rebuild.
        val commit = if (model.readsCommits) {
            model.commitOf(
                stream.ref,
                stream.version,
                stream.commitTime,
                stream.commandId,
                stream.requestId,
                stream.commandType,
                stream.scope,
                stream.operator,
                decoded,
            )
        } else {
            null
        }
        decoded.forEach { event ->
            state = model.evolve(state, event, commit)
            metadata = KernelLifecycle.evolve(metadata, event)
        }
        state = codec.settledState(model, state)
        return current.with(state, stream.version, metadata.copy(scope = stream.scope), leftOut).also { next ->
            if (stream.version == 1 && next.first == null) {
                next.first = FirstCommit.of(stream)
            }
        }
    }

    internal companion object {
        /**
         * Whether [snapshot] matches [stream], the stream the log holds at its version: the same aggregate, version,
         * commit time, scope and operator. A snapshot of a history the log lost to a point-in-time restore disagrees
         * with the stream the new history committed at its version.
         */
        fun matches(snapshot: SnapshotRecord, stream: EventStreamRecord): Boolean =
            stream.ref == snapshot.ref &&
                stream.version == snapshot.version &&
                stream.commitTime == snapshot.lastEventTime &&
                stream.scope == snapshot.scope &&
                stream.operator == snapshot.operator
    }

    /** Enforces the `EventLog` contract that each folded stream's version is exactly one more than the state before it. */
    private fun checkContiguous(current: CachedState, stream: EventStreamRecord) {
        if (stream.version != current.version + 1) {
            throw NonContiguousHistoryException(stream.ref, current.version + 1, stream.version)
        }
    }
}

/**
 * The log of [ref] handed out a stream of version [actual] where [expected] was next, breaking the `EventLog` contract
 * of contiguous versions from 1. Extends [IllegalStateException]: command execution refuses before deciding, and a state
 * read fails ([StateHistory]), with [message] for logs and [detail] for clients naming the aggregate and the missing or
 * duplicate version and nothing of its data.
 */
@InternalWowApi
class NonContiguousHistoryException(
    val ref: AggregateRef,
    val expected: Int,
    val actual: Int,
) : IllegalStateException("The history of $ref is not contiguous: expected version $expected, got $actual."),
    AggregateOwnFailure {
    /** The client-facing problem detail naming [ref] and the missing or duplicate version, with no domain data. */
    val detail: String
        get() = when {
            actual < expected -> "The history of $ref is inconsistent: version $actual is stored more than once."
            actual == expected + 1 -> "The history of $ref is incomplete: version $expected is missing."
            else -> "The history of $ref is incomplete: versions $expected to ${actual - 1} are missing."
        }
}

// The kernel's category, which the moved log lines keep.
private val logger = KotlinLogging.logger(Kernel::class.java.name)
