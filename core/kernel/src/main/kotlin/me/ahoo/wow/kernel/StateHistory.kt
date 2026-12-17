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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import java.time.Instant

/**
 * The reads of an aggregate's committed state outside the write path: the state at a version or a
 * time, evolved from a base, folded from given streams, and the trace of its commits. They read the log and the
 * snapshot handed in, never the state cache; the [Kernel] gives them, with its defaults, as [Kernel.stateAt],
 * [Kernel.fromSnapshot], [Kernel.replay], [Kernel.replayed], [Kernel.evolved] and [Kernel.trace].
 */
internal class StateHistory(
    private val source: StateSourcing,
    private val log: EventLog,
    private val codec: EventCodec,
) {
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
        return contiguous {
            if (snapshot != null && snapshot.ref == ref && snapshot.version <= version) {
                if (version - snapshot.version > maxReplay) {
                    throw ReplayLimitExceededException(ref, maxReplay)
                }
                source.fromSnapshot(model, snapshot, version, maxReplay = maxReplay)?.let {
                    return@contiguous it.takeIf { state -> state.version == version }
                }
            }
            if (version > maxReplay) {
                throw ReplayLimitExceededException(ref, maxReplay)
            }
            source.replay(model, ref, CachedState(model.initialState(ref), 0), log.read(ref, 1, version), maxReplay)
                .takeIf { it.version == version }
        }
    }

    suspend fun <S : Any> fromSnapshot(
        model: AggregateModel<S>,
        snapshot: SnapshotRecord,
        restored: CachedState,
        until: Int,
    ): CachedState? {
        require(snapshot.ref.type == model.type) { "${snapshot.ref} is not a ${model.type}." }
        require(until >= snapshot.version) { "The target version $until is before ${snapshot.version}." }
        return contiguous {
            source.fromSnapshot(model, snapshot, restored, log.read(snapshot.ref, snapshot.version, until))
                ?.takeIf { it.version == until }
        }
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
        return contiguous {
            source.replay(model, ref, base, log.read(ref, base.version + 1, version), Int.MAX_VALUE)
                .takeIf { it.version == version }
        }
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
        return contiguous {
            if (snapshot != null && snapshot.ref == ref && snapshot.lastEventTime <= by) {
                source.fromSnapshot(model, snapshot, committedBy = by, maxReplay = maxReplay)?.let {
                    return@contiguous it
                }
            }
            source.replay(model, ref, CachedState(model.initialState(ref), 0), log.read(ref), maxReplay, by)
                .takeIf { it.version > 0 }
        }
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
        return contiguous {
            var current = if (fromVersion == 1) {
                CachedState(model.initialState(ref), 0)
            } else {
                stateAt(model, ref, fromVersion - 1, snapshot, maxReplay) ?: return@contiguous emptyList()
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
            traces
        } ?: emptyList()
    }

    /** Runs [read], answering null and logging a warning (without domain data) when the log's history is not contiguous. */
    private inline fun <T> contiguous(read: () -> T?): T? = try {
        read()
    } catch (broken: NonContiguousHistoryException) {
        logger.warn { "${broken.message} Answering nothing." }
        null
    }

    private companion object {
        /** [this] in epoch milliseconds, the unit of commit times; an instant beyond them is the first or the last. */
        fun Instant.epochMillis(): Long = try {
            toEpochMilli()
        } catch (_: ArithmeticException) {
            if (isBefore(Instant.EPOCH)) Long.MIN_VALUE else Long.MAX_VALUE
        }
    }
}

private val logger = KotlinLogging.logger(Kernel::class.java.name)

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
