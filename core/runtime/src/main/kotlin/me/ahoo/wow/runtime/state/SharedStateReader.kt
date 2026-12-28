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

package me.ahoo.wow.runtime.state

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.FirstCommit
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.fromSnapshot
import me.ahoo.wow.kernel.startSnapshot
import me.ahoo.wow.kernel.verifiedSnapshot
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import tools.jackson.core.JacksonException

/**
 * Reads the state after a committed stream for one state consumer, the [reader] of the context's [views],
 * in this order:
 *
 * 1. the view taken at the stream's version ([SharedStates.get]): what the executor recorded as it committed (or
 *    expected just before, when the log hands this node's commit over first), or what another reader rebuilt;
 * 2. otherwise the stream in hand evolved from the state right before it, reading no store:
 *    the view at the previous version, such as the one this reader handled last, or the initial state for the
 *    aggregate's first stream;
 * 3. otherwise the state rebuilt from the nearest base before the version: the latest view before it
 *    ([SharedStates.floor], such as the one this reader rebuilt for the aggregate's previous commit) or the aggregate's
 *    snapshot in [snapshots], whichever is later, evolved with the log's tail up to the version ([Kernel.stateAt]);
 *    a stored snapshot is proven against the log at its own version first (against the stream in hand when at the same
 *    version, else via [Kernel.stateAt]), and ignored if it disagrees with the log;
 * 4. without either (no view, and no snapshot or one already past the version), the log replayed up to the version.
 *
 * A rebuild (3. and 4.) runs one an aggregate at a time across the readers of the [views] ([SharedStates.rebuild]):
 * a reader that misses an aggregate another reader is rebuilding waits for that rebuild, then reads again, so the view
 * it left, at this version or the one before, is evolved rather than the log replayed again. One that replays more
 * than a page of the log runs under the node's [ReplayGate]; a gate that refuses it fails the read as a busy store,
 * which the subscription retries as backpressure. One of a page or less runs at once. The log's read timeout bounds
 * the wait for each of its answers; the rebuild as a whole is bounded by the handler's own timeout (#10416).
 *
 * A rebuilt state is put back into the views, so the next commit of the aggregate, for this reader or another
 * behind it, evolves it with one stream rather than replaying the log again: a subscription behind the snapshot
 * replays its aggregate once, not on every commit. Each read [pass]es the version, so the views this reader no longer
 * needs can be evicted.
 *
 * [rejected] is told of each stored snapshot a rebuild gives up, and why, in place of the kernel's `discarded`: a reader
 * whose [snapshots] are not those the kernel loads names their store. [logRead] is told of each read of the log a
 * rebuild makes, for a diagnostic count.
 *
 * [codec] must be the kernel's, so a view decodes as it was encoded. It runs inside the subscription's retries: a
 * state that cannot be read is retried, then parks the aggregate like a failing handler.
 */
@InternalWowApi
class SharedStateReader(
    val reader: String,
    models: Collection<AggregateModel<*>>,
    private val kernel: Kernel,
    val codec: EventCodec,
    private val views: SharedStates,
    private val snapshots: SnapshotStore? = null,
    private val rejected: ((AggregateRef, SnapshotRejected.Reason?) -> Unit)? = null,
    private val logRead: () -> Unit = {},
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }

    /** [snapshots] as a cache-miss load reads them: a load that fails is none, counted ([Kernel.tolerant]). */
    private val loading: SnapshotStore? = snapshots?.let { store -> kernel.tolerant(store) { this.models[it] } }

    /** The model of [type], whose events and state this reader decodes. */
    fun modelOf(type: AggregateType): AggregateModel<*> =
        checkNotNull(models[type]) { "No model of $type to read its state with." }

    /** The state after [stream]. */
    suspend fun read(stream: EventStreamRecord): SerializedState =
        held(stream) ?: rebuild(stream, loadSnapshot(stream.ref))

    /** The state after [stream], with [snapshot], the aggregate's snapshot the caller already loaded, if any. */
    suspend fun read(stream: EventStreamRecord, snapshot: SnapshotRecord?): SerializedState =
        held(stream) ?: rebuild(stream, snapshot)

    /** This reader is done with [ref] up to [version] ([SharedStates.pass]). */
    fun pass(ref: AggregateRef, version: Int) {
        views.pass(reader, ref, version)
    }

    /** The state after [stream] from the views alone, reading no store (1. and 2.); null without its base there. */
    private fun held(stream: EventStreamRecord): SerializedState? =
        views.getAndPass(reader, stream) ?: inHand(stream)

    /**
     * The state after [stream] rebuilt (3. and 4.), by this reader or, when another reader's rebuild of the aggregate
     * runs, from the view that one left: each time a rebuild this reader waited for ends, it looks for that view
     * first, and rebuilds itself only without one, the next in line.
     */
    private suspend fun rebuild(stream: EventStreamRecord, snapshot: SnapshotRecord?): SerializedState {
        var usable = snapshot
        while (true) {
            // Decided once an attempt: the length the gate is asked about is the replay the rebuild makes.
            val base = baseOf(stream, usable)
            // A base before the snapshot means it was given up, and told of: a wait that ends without a view does not
            // look at it, and tell of it, again.
            usable = usable?.takeIf { base != null && base.version >= it.version }
            val streams = when (base) {
                is Base.Verified -> stream.version - base.version
                is Base.Unverified -> stream.version - base.version + 1
                null -> stream.version
            }
            when (val result = views.rebuild(stream.ref, streams) { rebuilt(stream, base) }) {
                is RebuildResult.Built -> return result.view
                RebuildResult.StaleSnapshot -> usable = null
                null -> Unit
            }
            held(stream)?.let { return it }
        }
    }

    /**
     * The state a rebuild of the state after [stream] starts from: the latest view before it or [snapshot], whichever
     * is later, decoded, so a view or a snapshot that does not decode is no base and the other, or none, is; a stored
     * snapshot at [stream]'s version is proven against [stream] in memory and ignored if it disagrees, while an earlier
     * stored snapshot is decoded once and left for [Kernel.fromSnapshot] to prove against the log at its version; null
     * to replay the log from version 1. The kernel logs a stored snapshot it gives up, as a command's load does, and
     * tells [rejected] of it ([Kernel.verifiedSnapshot], [Kernel.startSnapshot]).
     */
    private fun baseOf(stream: EventStreamRecord, snapshot: SnapshotRecord?): Base? {
        val model = modelOf(stream.ref.type)
        val version = stream.version
        val view = views.floor(stream.ref, version)?.let { found ->
            baseOf(model, found)?.let { Base.Verified(it, found.first) }
        }
        val candidate = snapshot?.takeIf { it.ref == stream.ref && it.version <= version }
            ?.takeIf { view == null || it.version > view.version }
            ?: return view
        if (candidate.version == version) {
            return kernel.verifiedSnapshot(model, candidate, stream, rejected)
                ?.let { Base.Verified(it, FirstCommit.of(candidate)) } ?: view
        }
        val restored = kernel.startSnapshot(model, candidate, rejected) ?: return view
        return Base.Unverified(candidate, restored)
    }

    private suspend fun rebuilt(stream: EventStreamRecord, base: Base?): RebuildResult {
        val ref = stream.ref
        val version = stream.version
        val model = modelOf(ref.type)
        val state = when (base) {
            is Base.Verified -> if (base.version == version) {
                base.state
            } else {
                logRead()
                kernel.stateAt(model, ref, version, base.state)
            }
            is Base.Unverified -> {
                logRead()
                // Proves the already-decoded snapshot against its log stream without a second JSON decode; if stale,
                // returns StaleSnapshot so rebuild retries against any earlier trusted view under the true ReplayGate count.
                kernel.fromSnapshot(model, base.snapshot, base.restored, version, rejected)
                    ?: return RebuildResult.StaleSnapshot
            }
            null -> {
                logRead()
                // A subscription sees the state of every commit it handles, however long the history: no replay limit,
                // and the log's timeout bounds each of its answers, as from any other base (#10416).
                kernel.stateAt(model, ref, version, CachedState(model.initialState(ref), 0))
            }
        }
        checkNotNull(state) { "The log does not hold $ref@$version." }
        return RebuildResult.Built(keep(ref, state, state.first ?: (base as? Base.Verified)?.first))
    }

    /**
     * The state after [stream] evolved from the state right before it, without reading a store: the view at the
     * previous version, or the initial state when [stream] is the aggregate's first; null without that base.
     */
    private fun inHand(stream: EventStreamRecord): SerializedState? {
        val ref = stream.ref
        val model = modelOf(ref.type)
        val (base, first) = if (stream.version == 1) {
            CachedState(model.initialState(ref), 0) to FirstCommit.of(stream)
        } else {
            val prior = views.floor(ref, stream.version)?.takeIf { it.version == stream.version - 1 } ?: return null
            val decoded = baseOf(model, prior) ?: return null
            decoded to prior.first
        }
        return kernel.evolved(model, base, stream)?.let { keep(ref, it, first) }
    }

    /** [state], rebuilt by this reader, as a view shared with the other readers, and passed. */
    private fun keep(ref: AggregateRef, state: CachedState, first: FirstCommit?): SerializedState {
        val view =
            SerializedState(
                state.version,
                codec.stateText(state.state),
                state.scope,
                state.deleted,
                state.schedules,
                first,
                stateEncodedByCodec = true,
                leftOut = state.leftOut,
            )
        views.put(ref, view)
        pass(ref, view.version)
        return view
    }

    private sealed interface Base {
        val version: Int

        /** A verified state (an in-memory view, or a snapshot proven against the stream at the same version). */
        class Verified(val state: CachedState, val first: FirstCommit?) : Base {
            override val version: Int get() = state.version
        }

        /** A stored snapshot at an earlier version, decoded once, whose own stream the log must prove before evolving. */
        class Unverified(val snapshot: SnapshotRecord, val restored: CachedState) : Base {
            override val version: Int get() = snapshot.version
        }
    }

    private sealed interface RebuildResult {
        class Built(val view: SerializedState) : RebuildResult

        /** The stored snapshot disagreed with its log stream: retry without it, under the true stream count. */
        data object StaleSnapshot : RebuildResult
    }

    /**
     * [view] as a state the kernel may evolve: decoded afresh, so the view itself never changes; null when it does
     * not decode whole ([EventCodec.decodeState]), as a snapshot that does not fit: the reader then goes without it.
     */
    private fun baseOf(model: AggregateModel<*>, view: SerializedState): CachedState? = try {
        CachedState(
            codec.decodeState(model, view.state),
            view.version,
            view.scope,
            view.deleted,
            view.schedules,
            view.leftOut,
        )
    } catch (failure: IllegalArgumentException) {
        logger.debug {
            "The view of ${model.type}@${view.version} does not decode whole " +
                "(${FailureReasons.DEFAULT.reasonOf(failure)}); not using it."
        }
        null
    } catch (failure: JacksonException) {
        logger.debug {
            "The view of ${model.type}@${view.version} does not decode " +
                "(${FailureReasons.DEFAULT.reasonOf(failure)}); not using it."
        }
        null
    }

    /** The snapshot of [ref]; a store that fails costs a replay, not the entry: a snapshot is only a cache. */
    private suspend fun loadSnapshot(ref: AggregateRef): SnapshotRecord? = loading?.load(ref)

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}
