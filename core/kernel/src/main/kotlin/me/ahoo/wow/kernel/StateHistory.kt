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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import java.time.Instant

/**
 * The reads of an aggregate's committed state outside the write path: the state at a version or a
 * time, evolved from a base, folded from given streams, and the trace of its commits. They read the log and the
 * snapshot handed in, never the state cache; the [Kernel] gives them, with its defaults, as [Kernel.stateAt],
 * [Kernel.fromSnapshot], [Kernel.replay], [Kernel.replayed], [Kernel.evolved] and [Kernel.trace].
 *
 * They answer nothing only for what the log ends before. A log that has lost a version and goes on past it, or holds one
 * twice, fails the read as it fails a command, naming the aggregate and both versions ([NonContiguousHistoryException]):
 * such a version is never answered as one there is not, whether the read meets it on the way or it is the very version
 * asked for ([reached]). A log restored to an earlier point ends there: what it held after is not told from what was
 * never committed. [replayed] and [evolved], which fold streams the caller hands them, answer null for a gap in those,
 * for the caller to report.
 *
 * The log's timeout bounds a read as a whole where a caller waits for it (a state at a version or a time, a trace), and
 * each answer of the log where a subscription rebuilds a state from a base or a snapshot it hands in ([perAnswer]).
 */
internal class StateHistory(
    private val source: StateSourcing,
    private val log: EventLog,
    private val codec: EventCodec,
) {
    /** The log as a subscription's rebuild reads it (#10416): its handler's timeout bounds the read as a whole. */
    private val rebuilds: EventLog = log.perAnswer()

    suspend fun <S : Any> stateAt(
        model: AggregateModel<S>,
        ref: AggregateRef,
        version: Int,
        snapshot: SnapshotRecord?,
        maxReplay: Int,
    ): CachedState? {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        require(version >= 1) { "A committed state has a version from 1." }
        require(maxReplay >= 1) { "A replay folds at least one stream." }
        if (snapshot != null && snapshot.ref == ref && snapshot.version <= version) {
            if (version - snapshot.version > maxReplay) {
                source.handOver(model, snapshot)
                throw ReplayLimitExceededException(ref, maxReplay)
            }
            source.fromSnapshot(model, snapshot, version, maxReplay = maxReplay)?.let {
                return it.takeIf { reached(ref, it, version) }
            }
        }
        if (version > maxReplay) {
            throw ReplayLimitExceededException(ref, maxReplay)
        }
        val initial = CachedState(model.initialState(ref), 0)
        return source.replay(model, ref, initial, log.read(ref, 1, version), maxReplay)
            .takeIf { reached(ref, it, version) }
    }

    suspend fun <S : Any> fromSnapshot(
        model: AggregateModel<S>,
        snapshot: SnapshotRecord,
        restored: CachedState,
        until: Int,
        told: (AggregateRef, SnapshotRejected.Reason?) -> Unit = source.discarded,
    ): CachedState? {
        require(snapshot.ref.type == model.type) { "${snapshot.ref} is not a ${model.type}." }
        require(until >= snapshot.version) { "The target version $until is before ${snapshot.version}." }
        val tail = rebuilds.read(snapshot.ref, snapshot.version, until)
        return source.fromSnapshot(model, snapshot, restored, tail, bounded = until < Int.MAX_VALUE, told = told)
            ?.takeIf { reached(snapshot.ref, it, until, rebuilds) }
    }

    fun <S : Any> replay(
        model: AggregateModel<S>,
        ref: AggregateRef,
        streams: List<EventStreamRecord>,
    ): CachedState? {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        if (streams.isEmpty()) {
            return null
        }
        return source.replay(model, CachedState(model.initialState(ref), 0), streams)
    }

    suspend fun <S : Any> replay(
        model: AggregateModel<S>,
        ref: AggregateRef,
        streams: Flow<EventStreamRecord>,
        fold: (() -> CachedState) -> CachedState,
    ): ReplayedHistory? {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        var current: CachedState? = null
        var first: EventStreamRecord? = null
        var last: EventStreamRecord? = null
        streams.collect { stream ->
            val base = current ?: fold { CachedState(model.initialState(ref), 0) }
            val next = fold { source.evolve(model, base, stream) }
            if (first == null) first = stream
            last = stream
            current = next
        }
        return first?.let { ReplayedHistory(checkNotNull(current), it, checkNotNull(last)) }
    }

    fun <S : Any> replayed(
        model: AggregateModel<S>,
        ref: AggregateRef,
        streams: List<EventStreamRecord>,
    ): CachedState? {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        if (streams.isEmpty() || streams.withIndex().any { (index, stream) -> stream.version != index + 1 }) {
            return null
        }
        return source.replay(model, CachedState(model.initialState(ref), 0), streams)
    }

    fun <S : Any> evolved(model: AggregateModel<S>, base: CachedState, stream: EventStreamRecord): CachedState? {
        require(stream.ref.type == model.type) { "${stream.ref} is not a ${model.type}." }
        if (stream.version != base.version + 1) {
            return null
        }
        return source.evolve(model, base, stream)
    }

    suspend fun <S : Any> stateAt(
        model: AggregateModel<S>,
        ref: AggregateRef,
        version: Int,
        base: CachedState,
    ): CachedState? {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        require(base.version in 0..version) { "The base at version ${base.version} is past $version." }
        if (base.version == version) {
            return base
        }
        // Folded as the log is read, never held whole: a subscription far behind its base folds a long tail.
        return source.replay(model, ref, base, rebuilds.read(ref, base.version + 1, version), Int.MAX_VALUE)
            .takeIf { reached(ref, it, version, rebuilds) }
    }

    suspend fun <S : Any> stateAt(
        model: AggregateModel<S>,
        ref: AggregateRef,
        at: Instant,
        snapshot: SnapshotRecord?,
        maxReplay: Int,
    ): CachedState? {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        require(maxReplay >= 1) { "A replay folds at least one stream." }
        val by = at.epochMillis()
        if (snapshot != null && snapshot.ref == ref && snapshot.lastEventTime <= by) {
            source.fromSnapshot(model, snapshot, committedBy = by, maxReplay = maxReplay)?.let { return it }
        }
        return source.replay(model, ref, CachedState(model.initialState(ref), 0), log.read(ref), maxReplay, by)
            .takeIf { it.version > 0 }
    }

    suspend fun <S : Any> trace(
        model: AggregateModel<S>,
        ref: AggregateRef,
        fromVersion: Int,
        toVersion: Int,
        limit: Int,
        snapshot: SnapshotRecord?,
        maxReplay: Int,
    ): List<CommitTrace> {
        require(ref.type == model.type) { "$ref is not a ${model.type}." }
        require(fromVersion >= 1) { "A commit has a version from 1." }
        require(toVersion >= fromVersion) { "A trace ends at or after its first version." }
        require(limit >= 1) { "A trace holds at least one commit." }
        var current = if (fromVersion == 1) {
            CachedState(model.initialState(ref), 0)
        } else {
            stateAt(model, ref, fromVersion - 1, snapshot, maxReplay) ?: return emptyList()
        }
        val last = minOf(toVersion.toLong(), fromVersion.toLong() + limit - 1).toInt()
        val traces = ArrayList<CommitTrace>()
        log.read(ref, fromVersion, last).collect { stream ->
            current = source.evolve(model, current, stream)
            // The state may be mutable and evolve further: the trace keeps a tree of it as it is now.
            val state = current.state
            // Decoded apart from those that evolved the state, which an evolve function may keep and a later one
            // change: the trace shows each event as the log holds it.
            val events = codec.decodeEvents(model, stream.events)
            traces += CommitTrace(stream, events, codec.stateTree(state), current.deleted, codec.accessOf(model, state))
        }
        reached(ref, current, last)
        return traces
    }

    /**
     * Whether [state], the last one a read up to [version] folded, is the one at [version]; false when the log ends
     * before it. A read that stops short of [version] in a log that goes on past it has met a version the log lost,
     * which only the stream after it shows: that fails as any other gap ([NonContiguousHistoryException]). It is one
     * more read of the log, on such a read alone, bounded as that read was ([source]); the very next version, committed
     * since the read, is no gap.
     */
    private suspend fun reached(
        ref: AggregateRef,
        state: CachedState,
        version: Int,
        source: EventLog = log,
    ): Boolean {
        if (state.version == version) {
            return true
        }
        val expected = state.version + 1
        val next = source.read(ref, expected).firstOrNull()
        if (next != null && next.version != expected) {
            throw NonContiguousHistoryException(ref, expected, next.version)
        }
        return false
    }

    fun lacksFields(model: AggregateModel<*>, snapshot: SnapshotRecord): Boolean = codec.lacksFields(model, snapshot)

    private companion object {
        /** [this] in epoch milliseconds, the unit of commit times; an instant beyond them is the first or the last. */
        fun Instant.epochMillis(): Long = try {
            toEpochMilli()
        } catch (_: ArithmeticException) {
            if (isBefore(Instant.EPOCH)) Long.MIN_VALUE else Long.MAX_VALUE
        }
    }
}

/**
 * The committed [state] of an aggregate replayed from its log as a stream, together with its [first] and [last]
 * committed streams — everything a snapshot rebuild or access walk needs without retaining the full history in memory.
 */
@InternalWowApi
class ReplayedHistory(
    val state: CachedState,
    val first: EventStreamRecord,
    val last: EventStreamRecord,
)

/**
 * Replays [streams] of [ref] from version 1 as they arrive, never materializing the whole history; null when [streams]
 * emits nothing. Each state initialization and evolve runs inside [fold] so callers can classify replay failures
 * separately from store read failures thrown while pulling [streams].
 */
@InternalWowApi
suspend fun <S : Any> Kernel.replay(
    model: AggregateModel<S>,
    ref: AggregateRef,
    streams: Flow<EventStreamRecord>,
    fold: (() -> CachedState) -> CachedState = { it() },
): ReplayedHistory? = history.replay(model, ref, streams, fold)

/**
 * Whether the state of [snapshot], one of [model], was computed without a field of its events that this node does not
 * leave out itself ([EventCodec.lacksFields]): this node reads the state from the log instead.
 */
@InternalWowApi
fun Kernel.lacksFields(model: AggregateModel<*>, snapshot: SnapshotRecord): Boolean =
    history.lacksFields(model, snapshot)

/**
 * The first stream of [ref] the log holds from [version] on, or null when it ends before [version]. One of a later
 * version says that the log lost [version] and goes on past it, which [Kernel.streamAt] does not tell from its end. The
 * state cache is not touched.
 */
@InternalWowApi
suspend fun Kernel.streamFrom(ref: AggregateRef, version: Int): EventStreamRecord? {
    require(version >= 1) { "A stream has a version from 1." }
    return boundedLog.read(ref, version).firstOrNull()
}

/**
 * [Kernel.snapshotState] of [snapshot], for a caller that replays the log when it is null: [rejected], or the kernel's
 * `discarded` without one, is then told of the snapshot, as undecodable or as one that a rewrite may have fit.
 */
@InternalWowApi
fun <S : Any> Kernel.startSnapshot(
    model: AggregateModel<S>,
    snapshot: SnapshotRecord,
    rejected: ((AggregateRef, SnapshotRejected.Reason?) -> Unit)? = null,
): CachedState? = source.startOf(model, snapshot, rejected ?: source.discarded)

/**
 * [startSnapshot] of [snapshot] once [stream], the one the log holds at its version, proves it
 * ([Kernel.snapshotMatches]); null, and [rejected] told that it diverged, when it disagrees.
 */
@InternalWowApi
fun <S : Any> Kernel.verifiedSnapshot(
    model: AggregateModel<S>,
    snapshot: SnapshotRecord,
    stream: EventStreamRecord,
    rejected: ((AggregateRef, SnapshotRejected.Reason?) -> Unit)? = null,
): CachedState? = source.verifiedSnapshot(model, snapshot, stream, rejected ?: source.discarded)

/**
 * [Kernel.fromSnapshot], with [rejected], or the kernel's `discarded` when null, told of a [snapshot] that is ahead of
 * its log or diverged from it: for a snapshot of another store than the one the kernel loads from.
 */
@InternalWowApi
suspend fun <S : Any> Kernel.fromSnapshot(
    model: AggregateModel<S>,
    snapshot: SnapshotRecord,
    restored: CachedState,
    until: Int,
    rejected: ((AggregateRef, SnapshotRejected.Reason?) -> Unit)?,
): CachedState? = history.fromSnapshot(model, snapshot, restored, until, rejected ?: source.discarded)

/** Tells the kernel's `discarded` that the caller gave up the snapshot of [ref] for [reason], as a load here would. */
@InternalWowApi
fun Kernel.reportRejected(ref: AggregateRef, reason: SnapshotRejected.Reason?): Unit = source.discarded(ref, reason)
