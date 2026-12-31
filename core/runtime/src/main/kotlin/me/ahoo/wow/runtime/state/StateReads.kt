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
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.kernel.ReplayLimitExceededException
import me.ahoo.wow.kernel.lacksFields
import me.ahoo.wow.kernel.streamFrom
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The state point reads of the node's aggregates: the public port's
 * `GET /{context}/{aggregate}/{id}/state` reads [latest], `?version=` and `?at=` read [at], `GET …/{id}/state/trace`
 * reads [trace].
 * They read what is committed, for no caller: an entry checks the caller's scope against the state's and
 * admits and masks the state as the snapshot queries do (`me.ahoo.wow.query.state.StateVisibility`).
 */
@InternalWowApi
interface StateReads {
    /**
     * The latest state of [ref]: the one the read model holds, else, before its first snapshot is written (or with
     * its snapshots off, or while the snapshot is of an older node that left out a field this one reads), the state its
     * log holds; null when no commit of [ref] is known. So is the state of a type that declares access attributes while
     * its snapshot does not fit the model (of another state revision or schema, or not decodable): who may read it is
     * derived from the state, never taken from what another release stored. A read that replays the log runs under the
     * node's [ReplayGate] (its log store's query bulkhead) and is bounded as [at] a version is
     * ([StateReplayLimitException]).
     */
    suspend fun latest(ref: AggregateRef): Snapshot<JsonNode>?

    /**
     * The latest state of [ref] at version [minVersion] or later (read your writes): its snapshot when it has reached
     * [minVersion] and [latest] reads it, else its log replayed to its head as [caughtUp] replays it, and from version 1 without a snapshot;
     * and while the log too is below [minVersion] (the command has not committed yet), read again until a bounded wait
     * runs out. It answers the state it read last: one below [minVersion] when the wait ran out, which the entry checks
     * its caller on before it says so; null when no commit of [ref] is known.
     */
    suspend fun latest(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>?

    /**
     * The latest state of [ref] caught up with its log once, without waiting: the log replayed to its head under the
     * node's [ReplayGate], from its snapshot when the snapshot fits the model and matches the log, and from version 1
     * when it does not (of another state revision or schema, not decodable, past the log, or of a lost history), at
     * most as many streams as [at] a version replays (past them it throws [StateReplayLimitException]).
     *
     * Distinguishes [CatchUp.NoSnapshot] (no snapshot stored or aggregate type not served; [latest] is its log
     * already) from [CatchUp.Missing] (a snapshot was stored, but the log holds no stream of [ref]) and
     * [CatchUp.Head] (the verified state at the log's head).
     */
    suspend fun caughtUp(ref: AggregateRef): CatchUp

    /** What catching an aggregate's stored snapshot up with its log found ([caughtUp]). */
    @InternalWowApi
    sealed interface CatchUp {
        /** No snapshot was stored for the aggregate (its latest state is its log already). */
        @InternalWowApi
        data object NoSnapshot : CatchUp

        /** A snapshot was stored, but the log holds no stream of the aggregate. */
        @InternalWowApi
        data object Missing : CatchUp

        /** The aggregate's verified state at its log's head. */
        @InternalWowApi
        class Head(val state: Snapshot<JsonNode>) : CatchUp
    }

    /**
     * The committed state of [ref] at [version], or null when the log does not hold that version. Its replay runs
     * under the node's [ReplayGate] and folds a bounded number of streams: past the bound, it
     * throws [StateReplayLimitException]. A log that lost a version the replay needs, [version] among them, or holds
     * one twice fails the read with [StateHistoryIncompleteException], as it fails every read here that replays it: a
     * gap is never answered as a version there is not.
     */
    suspend fun at(ref: AggregateRef, version: Int): Snapshot<JsonNode>?

    /**
     * The committed state of [ref] as of [instant]: after the last commit at or before it by commit time; null when
     * none had committed by then. Replayed as [at] a version is.
     */
    suspend fun at(ref: AggregateRef, instant: Instant): Snapshot<JsonNode>?

    /**
     * The commits of [ref] from version [fromVersion] up to [toVersion], at most [limit], in version order, each with
     * its events and the state after it; empty when the log holds none of those versions. Replayed as [at] a version
     * is, the state before [fromVersion] included.
     */
    suspend fun trace(ref: AggregateRef, fromVersion: Int, toVersion: Int, limit: Int): List<CommitView>

    @InternalWowApi
    companion object {
        /** Reads nothing: every state is not found. */
        @JvmField
        val NONE: StateReads = object : StateReads {
            override suspend fun latest(ref: AggregateRef): Snapshot<JsonNode>? = null

            override suspend fun latest(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? = null

            override suspend fun caughtUp(ref: AggregateRef): CatchUp = CatchUp.NoSnapshot

            override suspend fun at(ref: AggregateRef, version: Int): Snapshot<JsonNode>? = null

            override suspend fun at(ref: AggregateRef, instant: Instant): Snapshot<JsonNode>? = null

            override suspend fun trace(ref: AggregateRef, fromVersion: Int, toVersion: Int, limit: Int): List<CommitView> =
                emptyList()
        }
    }
}

/**
 * How a node's replays of the log that could take every connection the store's appends draw from run, inside
 * [replay], which the host runs under the query bulkhead of the aggregate's log store:
 *
 * - the point reads of [KernelStateReads]: an aggregate's latest state without a snapshot, a state at a version or a
 *   time, and a trace;
 * - a subscription's rebuild of a shared state ([SharedStates.rebuild]) that replays more than one page of the log
 *   ([me.ahoo.wow.spi.log.VersionPages.SIZE] streams). A rebuild of a page or less is one statement, as the executor's
 *   own load of a state on a cache miss, and does not run inside it.
 *
 * Background replays (the access walk's, and that of a single snapshot written again) run inside it too, and also ask
 * whether that store's writes are pressed ([pressed]), to give way while they are.
 */
@InternalWowApi
interface ReplayGate {
    /** Runs [read], the replay of [ref]'s log, or throws to refuse it (the bulkhead's `wow.query.busy`). */
    suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T

    /**
     * Whether the writes of [type]'s log store pressed in their last period, as the store's adaptive query bound read
     * them (callers waiting for a connection, or appends slower than their baseline); false when nothing reads them.
     */
    fun pressed(type: AggregateType): Boolean = false

    @InternalWowApi
    companion object {
        /** Runs every replay at once. */
        @JvmField
        val OPEN: ReplayGate = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T = read()

            override fun toString(): String = "ReplayGate.OPEN"
        }
    }
}

/**
 * A state read of [ref] that would replay more than [limit] streams of its log: refused before the
 * stream past [limit] is folded. The state exists; it is only too far from the snapshot, or from version 1, to be
 * replayed for a point read, which an entry answers as the client's request asking too much.
 */
@InternalWowApi
class StateReplayLimitException(val ref: AggregateRef, val limit: Int, cause: Throwable? = null) :
    RuntimeException("Reading this state of $ref replays more than $limit commits of its log.", cause)

/**
 * A state read of [ref] whose log lost a version or holds one twice ([NonContiguousHistoryException]): its [message]
 * names [ref] and the missing or duplicate version and never its domain data, and entries map it to
 * `wow.aggregate.history-incomplete` (HTTP 500, no retry). Extends [IllegalStateException].
 */
@InternalWowApi
class StateHistoryIncompleteException(val ref: AggregateRef, override val message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * One commit of a trace: the stream at [version], committed at [commitTime] (epoch milliseconds) for
 * the command [commandId] of type [commandType] sent with [requestId] in the name of [operator], its
 * [events], and the aggregate after it: its [scope], [deleted] mark, declared [access] attributes and [state].
 */
@InternalWowApi
data class CommitView(
    val version: Int,
    val commitTime: Long,
    val commandId: String,
    val requestId: String,
    val commandType: String,
    val events: List<EventView>,
    val scope: Scope,
    val deleted: Boolean,
    val access: Map<String, Any?>,
    val state: JsonNode,
    val operator: Operator? = null,
) {
    // The state left out and the access attributes by name: their values are the domain's data.
    override fun toString(): String =
        "CommitView(version=$version, commitTime=$commitTime, commandId=$commandId, requestId=$requestId, " +
            "commandType=$commandType, events=$events, scope=$scope, deleted=$deleted, access=${access.keys}, " +
            "operator=$operator)"
}

/** An event of a commit: its [name] and [body] as the model reads it now, upgraded to [revision]. */
@InternalWowApi
data class EventView(val name: String, val revision: Int, val body: JsonNode) {
    // Its name and revision alone: the body holds the domain's data.
    override fun toString(): String = "EventView(name=$name, revision=$revision)"
}

/**
 * [StateReads] of the contexts a node serves: the latest state is the snapshot ([SnapshotStore], the default read
 * model), else, while an aggregate has none, its log replayed by the context's [Kernel] from version 1
 * ([Kernel.stateAt], as the write side loads a state without a snapshot) under [gate]; a state at a
 * version or a time, and a trace, are the log replayed ([Kernel.stateAt], [Kernel.trace]) from the snapshot when it
 * comes before what is asked, else from version 1, under [gate] too. Every replay but [committed]'s
 * folds the log as it reads it and at most [maxReplay] streams of it: a read that needs more is refused with
 * [StateReplayLimitException].
 *
 * A snapshot's declared access attributes, which a read is admitted on, are what its state derives now under the
 * model, as a replayed state's are, and a derivation that throws on it fails the read. Those it stored are never
 * trusted: a snapshot the kernel does not read back as it would to source a command ([Kernel.snapshotState]: of another
 * state revision or schema, or not decodable) is given up for the log, replayed under [gate] within [maxReplay], when
 * the model declares any attribute. A model that declares none decodes nothing, and such a snapshot is its latest state.
 *
 * A snapshot behind the log's head is the latest state as it is: the snapshot is the read model, which the default
 * wait (`SNAPSHOT`) has caught up before a command's answer. On a store apart from its log ([ContextReads.apart]) it is
 * first proven against its own stream there, and given up for the log when it is of another history or past the log's
 * end, as after a restore of one of the two. One that says it was computed without a field of its
 * events that this node reads ([lacksFields]) is given up as the [Kernel] gives it up, which has it written again,
 * and the log replayed. A read that asks for a minimum version
 * ([latest] of a version) catches a lagging snapshot up with the log instead, under [gate] and
 * [maxReplay] too, and waits at most [minVersionWait] for a version not committed yet; [caughtUp] catches it up
 * once, and does not wait. An aggregate whose model [registry] does
 * not know, or whose context has no [ContextReads], is not found, and so is one with no commit. States are trees of
 * Wow's JSON, so a decimal keeps its digits and its scale, one of negative scale as the integer it is ([WowJson]).
 */
@InternalWowApi
class KernelStateReads(
    private val registry: ModelRegistry,
    contexts: Map<String, ContextReads>,
    private val gate: ReplayGate = ReplayGate.OPEN,
    private val maxReplay: Int = DEFAULT_MAX_REPLAY,
    private val minVersionWait: Duration = DEFAULT_MIN_VERSION_WAIT,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : StateReads {
    init {
        require(maxReplay >= 1) { "A state read replays at least one stream." }
        require(!minVersionWait.isNegative()) { "A state read waits no negative time for its minimum version." }
    }

    private val contexts: Map<String, ContextReads> = contexts.toMap()

    /**
     * What [KernelStateReads] reads a context from: its kernel and its snapshot store, and which types' snapshots are
     * [apart] from their log, on a database of their own ([me.ahoo.wow.runtime.snapshot.SnapshotTargets.isApart]).
     */
    @InternalWowApi
    class ContextReads(
        val kernel: Kernel,
        val snapshots: SnapshotStore,
        val apart: (AggregateType) -> Boolean = { false },
    )

    /**
     * The snapshot of [ref], unless an older node computed it without a field this node reads ([Kernel.lacksFields]),
     * it is not JSON, or who may read it cannot be derived from it ([view]); else its log replayed as [caughtUp] replays
     * it. One on a store apart from the log is answered only once its own stream in the log proves it ([verifiedAt]):
     * the two may be restored to different points in time. That is one more read of the log, whose failure fails this.
     */
    override suspend fun latest(ref: AggregateRef): Snapshot<JsonNode>? {
        val reads = contexts[ref.type.context] ?: return null
        val model = registry.find(ref.type)?.erased() ?: return null
        val snapshot = reads.snapshots.load(ref)
        val whole = snapshot?.takeUnless { reads.kernel.lacksFields(model, it) }
        val accepted = if (reads.apart(ref.type)) verifiedAt(reads, ref, whole, minVersion = 1) else whole
        accepted?.view(reads.kernel, model)?.let { return it }
        return caughtUp(reads, model, ref, snapshot)?.view(ref, reads.kernel, model)
    }

    override suspend fun latest(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? {
        require(minVersion >= 1) { "A committed state has a version from 1." }
        val reads = contexts[ref.type.context] ?: return null
        val model = registry.find(ref.type)?.erased() ?: return null
        val deadline = timeSource.markNow() + minVersionWait
        var snapshot = reads.snapshots.load(ref)
        // A snapshot beyond or disagreeing with its log warns once on its first replay; later polls skip it (#7647).
        var rejected: SnapshotRecord? = null
        // The state read last: each poll goes on from it, so a history that is replayed is replayed once.
        var last: CachedState? = null
        while (true) {
            val candidate = snapshot?.takeIf { it != rejected }
            val whole = candidate?.takeUnless { reads.kernel.lacksFields(model, it) }
            verifiedAt(reads, ref, whole, minVersion)?.view(reads.kernel, model)?.let { return it }
            last = last?.let { goneOn(reads, model, ref, it, minVersion) } ?: caughtUp(reads, model, ref, candidate)
            if (last != null && last.version >= minVersion || deadline.hasPassedNow()) {
                return last?.view(ref, reads.kernel, model)
            }
            if (candidate != null && (last == null || !last.fromSnapshot)) {
                rejected = candidate
            }
            delay(MIN_VERSION_POLL.coerceAtMost(-deadline.elapsedNow()))
            snapshot = reads.snapshots.load(ref)
        }
    }

    /**
     * [state], of [ref], evolved with the streams its log holds after it, up to [minVersion]. A log that goes on past a
     * version it lost fails the read ([bounded]), rather than reading as one that ends before it.
     */
    private suspend fun goneOn(
        reads: ContextReads,
        model: AggregateModel<Any>,
        ref: AggregateRef,
        state: CachedState,
        minVersion: Int,
    ): CachedState = gate.replay(ref) {
        bounded {
            var latest = state
            while (latest.version < minVersion) {
                val expected = latest.version + 1
                val next = reads.kernel.streamFrom(ref, expected) ?: break
                if (next.version != expected) {
                    throw NonContiguousHistoryException(ref, expected, next.version)
                }
                latest = checkNotNull(reads.kernel.evolved(model, latest, next)) { "$next does not follow $latest." }
            }
            latest
        }
    }

    /** [candidate] when it has reached [minVersion] and matches its stream in the log; null otherwise. */
    private suspend fun verifiedAt(
        reads: ContextReads,
        ref: AggregateRef,
        candidate: SnapshotRecord?,
        minVersion: Int,
    ): SnapshotRecord? {
        if (candidate == null || candidate.version < minVersion) {
            return null
        }
        val stream = reads.kernel.streamAt(ref, candidate.version) ?: return null
        return candidate.takeIf { reads.kernel.snapshotMatches(it, stream) }
    }

    override suspend fun caughtUp(ref: AggregateRef): StateReads.CatchUp {
        val reads = contexts[ref.type.context] ?: return StateReads.CatchUp.NoSnapshot
        val model = registry.find(ref.type)?.erased() ?: return StateReads.CatchUp.NoSnapshot
        val snapshot = reads.snapshots.load(ref) ?: return StateReads.CatchUp.NoSnapshot
        val head = caughtUp(reads, model, ref, snapshot)?.view(ref, reads.kernel, model)
            ?: return StateReads.CatchUp.Missing
        return StateReads.CatchUp.Head(head)
    }

    /**
     * [ref]'s state at its log's head, replayed under [gate] from [snapshot] when it fits [model], else from version 1;
     * null when the log holds none of [ref]'s streams.
     */
    private suspend fun caughtUp(
        reads: ContextReads,
        model: AggregateModel<Any>,
        ref: AggregateRef,
        snapshot: SnapshotRecord?,
    ): CachedState? = gate.replay(ref) {
        bounded { reads.kernel.stateAt(model, ref, Instant.MAX, snapshot, maxReplay) }
    }

    override suspend fun at(ref: AggregateRef, version: Int): Snapshot<JsonNode>? {
        require(version >= 1) { "A committed state has a version from 1." }
        return replayed(ref) { kernel, model, snapshot -> kernel.stateAt(model, ref, version, snapshot, maxReplay) }
    }

    override suspend fun at(ref: AggregateRef, instant: Instant): Snapshot<JsonNode>? =
        replayed(ref) { kernel, model, snapshot -> kernel.stateAt(model, ref, instant, snapshot, maxReplay) }

    override suspend fun trace(ref: AggregateRef, fromVersion: Int, toVersion: Int, limit: Int): List<CommitView> {
        val reads = contexts[ref.type.context] ?: return emptyList()
        val model = registry.find(ref.type)?.erased() ?: return emptyList()
        val snapshot = reads.snapshots.load(ref)
        val commits = gate.replay(ref) {
            bounded { reads.kernel.trace(model, ref, fromVersion, toVersion, limit, snapshot, maxReplay) }
        }
        return commits.map { commit ->
            val stream = commit.stream
            CommitView(
                version = commit.version,
                commitTime = stream.commitTime,
                commandId = stream.commandId,
                requestId = stream.requestId,
                commandType = stream.commandType,
                events = commit.events.map { event ->
                    val type = model.eventType(event.javaClass)
                    EventView(type.name, type.revision, WowJson.mapper.valueToTree(event))
                },
                scope = commit.scope,
                deleted = commit.deleted,
                access = commit.access,
                state = commit.state,
                operator = stream.operator,
            )
        }
    }

    /**
     * The view of the state [read] gives under [gate] from the context's kernel, its model and the aggregate's
     * snapshot.
     */
    private suspend fun replayed(
        ref: AggregateRef,
        read: suspend (Kernel, AggregateModel<Any>, snapshot: SnapshotRecord?) -> CachedState?,
    ): Snapshot<JsonNode>? {
        val reads = contexts[ref.type.context] ?: return null
        val model = registry.find(ref.type)?.erased() ?: return null
        val snapshot = reads.snapshots.load(ref)
        return gate.replay(ref) { bounded { read(reads.kernel, model, snapshot) } }
            ?.view(ref, reads.kernel, model)
    }

    /**
     * [replay]'s result; a replay past the kernel's bound is this read's [StateReplayLimitException], and a
     * non-contiguous log is [StateHistoryIncompleteException], logged at error.
     */
    private inline fun <T> bounded(replay: () -> T): T = try {
        replay()
    } catch (tooLong: ReplayLimitExceededException) {
        throw StateReplayLimitException(tooLong.ref, tooLong.limit, tooLong)
    } catch (broken: NonContiguousHistoryException) {
        // Its message is the kernel's own: the aggregate and the version its log lacks or holds twice.
        logger.error(FailureReasons.DEFAULT.forLog(broken)) { "State read of ${broken.ref} failed: ${broken.message}" }
        throw StateHistoryIncompleteException(broken.ref, broken.detail, broken)
    }

    @InternalWowApi
    companion object {
        /**
         * The most streams a state read replays by default: a point read of a history longer than
         * this, counted from the snapshot when it fits, else from version 1, is refused rather than replayed.
         */
        const val DEFAULT_MAX_REPLAY: Int = KernelOptions.DEFAULT_MAX_REPLAY

        /**
         * How long a state read waits by default for an aggregate to reach the minimum version it asks for:
         * a command answered at `ACCEPTED` commits within it.
         */
        val DEFAULT_MIN_VERSION_WAIT: Duration = 2.seconds

        /** How often a state read waiting for its minimum version reads again. */
        private val MIN_VERSION_POLL: Duration = 50.milliseconds

        private val logger = KotlinLogging.logger { }

        @Suppress("UNCHECKED_CAST") // The kernel takes the model and its state together; nothing here names the type.
        private fun AggregateModel<*>.erased(): AggregateModel<Any> = this as AggregateModel<Any>

        /**
         * This snapshot as the latest state of [model]'s aggregate: its state as stored. Its declared access attributes,
         * which a read is admitted on, are what that state derives now under [model] (#7471), as a replayed state's
         * are; owner and space are the snapshot's scope. Null when [model] declares some and the kernel does not read
         * the snapshot back as it does to source a command ([Kernel.snapshotState]: the model's state revision and
         * schema, and the text's round trip), a newer release's among them: nothing says that what it stored is what
         * [model] derives, so the log is to be read. A model that declares none decodes nothing. Null too when the state
         * is not JSON: the kernel, replaying the log in its place, tells of it as undecodable.
         */
        private fun SnapshotRecord.view(kernel: Kernel, model: AggregateModel<Any>): Snapshot<JsonNode>? {
            val current =
                if (model.accessAttributes.isEmpty()) access else derivedAccess(kernel, model) ?: return null
            val tree = try {
                WowJson.mapper.readTree(state)
            } catch (_: JacksonException) {
                return null
            }
            return Snapshot.of(
                ref = ref,
                version = version,
                scope = scope,
                access = current,
                deleted = deleted,
                operator = operator,
                firstEventTime = firstEventTime,
                lastEventTime = lastEventTime,
                state = tree,
                firstOperator = firstOperator,
                schedules = schedules,
            )
        }

        /**
         * The declared access attributes the state of this snapshot, a snapshot of [model], derives now, in their stored
         * form; null when the kernel does not read it back ([Kernel.snapshotState]). A derivation that throws on the
         * state fails the read, as it fails one of a replayed state and a command: what decides who may read the state
         * is not known, so the read is not admitted on what an earlier release derived.
         */
        private fun SnapshotRecord.derivedAccess(kernel: Kernel, model: AggregateModel<Any>): Map<String, Any?>? =
            kernel.snapshotState(model, this)?.let { kernel.accessOf(model, it.state) }

        /**
         * This replayed state of [ref] as a snapshot of it: the time and operator of its last commit are its stream's,
         * those of its first from [CachedState.first] (the verified snapshot's or stream 1's from the replay).
         */
        private suspend fun CachedState.view(
            ref: AggregateRef,
            kernel: Kernel,
            model: AggregateModel<*>,
        ): Snapshot<JsonNode> {
            val last = checkNotNull(kernel.streamAt(ref, version)) { "The log holds no version $version of $ref." }
            val origin = checkNotNull(first) { "The log holds no $ref." }
            return Snapshot.of(
                ref = ref,
                version = version,
                scope = scope,
                access = kernel.accessOf(model, state),
                deleted = deleted,
                operator = last.operator,
                firstEventTime = origin.eventTime,
                lastEventTime = last.commitTime,
                state = WowJson.mapper.valueToTree(state),
                firstOperator = origin.operator,
                schedules = schedules,
            )
        }
    }
}
