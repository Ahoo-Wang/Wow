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

package me.ahoo.wow.query.engine

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.read.MinVersionNotReachedException
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.events.EventStreamRecords
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.mask.MaskedPaths
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.observe.QueryAuditTrail
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.observe.audits
import me.ahoo.wow.query.observe.finished
import me.ahoo.wow.query.observe.started
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.authorizeOrThrow
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.state.IncompleteHistoryException
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.query.state.StateNotFoundException
import me.ahoo.wow.query.state.StateNotFoundException.Reason
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.query.state.StateVisibility
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.observation.observe
import tools.jackson.databind.JsonNode

/**
 * The committed states a node reads: the latest committed state of an aggregate, as the write side
 * keeps it (`:runtime`'s state reads, injected here so that `:query` does not depend on the runtime).
 *
 * Each answer's tree belongs to the read it is given to, which may mask it in place ([ReadFacade.admitted]): an
 * implementation that keeps the instance it answers hands a copy.
 */
@InternalWowApi
fun interface CommittedStates {
    /** [ref]'s latest committed state, or null when it has none. */
    suspend fun committed(ref: AggregateRef): Snapshot<JsonNode>?

    /**
     * [ref]'s latest committed state at version [minVersion] or later, waited for a bounded time: the state read
     * last, below [minVersion] when the wait ran out, or null when it has none. By default the latest one as it is;
     * the runtime's catches a lagging snapshot up and waits. A catch-up longer than the node replays is
     * [InvalidStateReadException] with the violation `replay-too-long`.
     */
    suspend fun committed(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? = committed(ref)

    /**
     * [ref]'s latest committed state caught up with its log once, without waiting: [CatchUp.NoSnapshot] when it has no
     * snapshot to catch up from (its latest state is then its log already) or by default, [CatchUp.Missing] when a
     * snapshot was stored but the log holds no stream of [ref], or [CatchUp.Head] with the verified state at the log's
     * head. A catch-up longer than the node replays is [InvalidStateReadException] with the violation
     * `replay-too-long`.
     */
    suspend fun caughtUp(ref: AggregateRef): CatchUp = CatchUp.NoSnapshot

    /** What catching an aggregate's stored snapshot up with its log found ([caughtUp]). */
    @InternalWowApi
    sealed interface CatchUp {
        /** No snapshot was stored (or catch-up is not supported): the latest state is already the log's or the only one. */
        @InternalWowApi
        data object NoSnapshot : CatchUp

        /** A snapshot was stored, but the log holds no stream of the aggregate. */
        @InternalWowApi
        data object Missing : CatchUp

        /** The aggregate's verified state at its log's head. */
        @InternalWowApi
        class Head(val state: Snapshot<JsonNode>) : CatchUp
    }

    @InternalWowApi
    companion object {
        /** No state: every read finds none. */
        @JvmField
        val NONE: CommittedStates = CommittedStates { null }
    }
}

/**
 * The one read path of every entry that reads an aggregate's state (HTTP, synchronous calls, ops):
 * read the state, check that the caller may see it, mask it. [read] loads a state (its latest, at a version or a time,
 * as the entry asks, from the runtime's state reads), hands it to [admitted], which checks it against the snapshot
 * query policies of its type ([StateVisibility]: the caller scope and the application's policies, through the
 * type's snapshot query gateway or, when its snapshots are not queried, its policy gateway) and masks it
 * as the snapshot queries mask a state; [event] masks an event body the same way.
 *
 * A query policy that refuses the caller throws its query error, which the entry answers as its own problem.
 *
 * An entry runs each state read in [observed], so that [observer] (the query log and the application's observers,
 * the audit trail among them) sees it as it sees a query.
 */
@InternalWowApi
class ReadFacade(
    private val visibility: (AggregateType) -> QueryGateway?,
    private val masks: PayloadMasks = PayloadMasks.NONE,
    private val observer: QueryObserver = QueryObserver.NONE,
    private val targets: QueryTargets = QueryTargets.DEFAULT,
    /** Who may read each model at all ([ReadAuthorizer]): asked before a state or a trace is read ([observed]). */
    private val authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
) {
    /** What reading a state found: [Missing], [Hidden] from the caller, or [Visible] with its masked tree. */
    @InternalWowApi
    sealed interface Read<out V> {
        /** No such state. */
        @InternalWowApi
        data object Missing : Read<Nothing>

        /** A state the caller may not see, answered as a missing one. */
        @InternalWowApi
        data object Hidden : Read<Nothing>

        /** The [view] read, its state [state] as the caller sees it. */
        @InternalWowApi
        class Visible<V>(val view: V, val state: JsonNode) : Read<V>
    }

    /**
     * Reads a state with [load], and admits it for [caller]: [committed] gives what its policies read of the [view][V]
     * [load] found, after the entry's own [check] of it (its scope, say), which throws to refuse it.
     */
    suspend fun <V : Any> read(
        caller: QueryCaller,
        load: suspend () -> V?,
        committed: (V) -> Snapshot<JsonNode>,
        check: (V) -> Unit = {},
    ): Read<V> {
        val view = load() ?: return Read.Missing
        check(view)
        val state = admitted(caller, committed(view)) ?: return Read.Hidden
        return Read.Visible(view, state)
    }

    /**
     * The latest state of [ref] at version [minVersion] or later from [states] (read your writes), as [caller] may see
     * it after the entry's own [check] of it (its scope), which throws [StateNotFoundException] to refuse it. The one
     * rule of every entry's read of a minimum version:
     *
     * 1. The caller is checked on the latest state first. Even when the latest state is visible and has reached
     *    [minVersion], [reached] still verifies it against the log through [CommittedStates.committed] of a version so
     *    a stale snapshot from a lost history is never returned unverified.
     * 2. A latest state that hides the aggregate from it and is below [minVersion] is caught up with the log, and the
     *    caller is checked on the aggregate at its log's head ([head]): what the commits after the snapshot let it see,
     *    it sees (and if that verified head has already reached [minVersion], it is the answer). Hidden there, hidden
     *    on a latest state at [minVersion] or on one that is its log already (no snapshot), missing from the log, or
     *    with a catch-up longer than the node replays, it is not found at once: a caller who may not see the aggregate
     *    never waits, is never told how long a replay would be, and makes the node read at most one bounded catch-up
     *    beyond the latest state.
     * 3. A caller who may see the latest state (or a verified catch-up head below [minVersion]) verifies and waits for
     *    [minVersion] ([CommittedStates.committed] of a version), and so does every caller of an aggregate with no
     *    commit yet, so the time a not-found takes (as well as bulkhead or replay statuses) can distinguish a missing
     *    aggregate from a hidden one ([StateNotFoundException]: 404 promises no content disclosure, not timing or
     *    capacity side-channel resistance). The caller is checked on the state the wait ends at, the one whose version
     *    it is told: it is the answer, and below [minVersion] it is [MinVersionNotReachedException] with its version.
     *
     * A state not found, outside the caller's scope or hidden by its policies is [StateNotFoundException], for the
     * reason of its last check.
     */
    suspend fun reached(
        caller: QueryCaller,
        ref: AggregateRef,
        minVersion: Int,
        states: CommittedStates,
        check: (Snapshot<JsonNode>) -> Unit,
    ): Read.Visible<Snapshot<JsonNode>> {
        val caughtUp = states.committed(ref)?.let { checkLatest(caller, it, minVersion, states, check) }
        if (caughtUp != null && caughtUp.view.version >= minVersion) {
            return caughtUp
        }
        val last = states.committed(ref, minVersion) ?: throw StateNotFoundException(ref, Reason.MISSING)
        val reached = visible(caller, last, check)
        if (last.version < minVersion) {
            throw MinVersionNotReachedException(ref, minVersion, last.version)
        }
        return reached
    }

    /**
     * The aggregate [ref] as it is now, at its log's head, as [caller] may see it after the entry's own [check] of it
     * (its scope), which throws [StateNotFoundException] to refuse it: the state a read of the aggregate's history is
     * admitted on, since the history is read as the aggregate is now, whatever it recorded then ([history]). The one
     * rule of every entry's read of a state at a version or a time and of a trace:
     *
     * 1. The caller is checked on the aggregate at its log's head ([head]), whoever it is: a snapshot that lags its
     *    log does not decide who reads the commits after it. Hidden there, it is not found, whatever the snapshot let
     *    it see; shown there, it reads the history, whatever the snapshot hid. The entry reads no version after that
     *    state's.
     * 2. A catch-up longer than the node replays (from a snapshot that lags its log by more, or from version 1 past
     *    one that no longer fits the model) or meeting an incomplete history reaches no head the node can read, so the
     *    caller is checked on the latest state as stored, the one state it can: hidden there, it is not found, never
     *    told how far the log runs or which version is missing; shown there, it is refused with the catch-up's
     *    [InvalidStateReadException] (`replay-too-long`, the bound in its detail) or [IncompleteHistoryException],
     *    never answered on the snapshot's word.
     *
     * A caller who may not see the aggregate makes the node read at most one bounded catch-up beyond the latest state.
     * With no snapshot, the latest state is the log replayed, so a log longer than the node replays answers
     * `400 replay-too-long` and one that lost a version or holds one twice answers
     * `500 wow.aggregate.history-incomplete` before any caller is checked, as a read of the latest state does
     * ([StateNotFoundException]: 404 promises no content disclosure, not timing or capacity side-channel resistance).
     */
    suspend fun current(
        caller: QueryCaller,
        ref: AggregateRef,
        states: CommittedStates,
        check: (Snapshot<JsonNode>) -> Unit,
    ): Read.Visible<Snapshot<JsonNode>> {
        val head = head(states, ref) { states.committed(ref) ?: throw StateNotFoundException(ref, Reason.MISSING) }
        return visible(caller, head.state, check).also { head.beyond?.let { throw it } }
    }

    /**
     * Checks [caller] on [latest], the unverified latest state, before verifying/waiting for [minVersion]:
     * - When [caller] may see [latest], returns null so [reached] still verifies [minVersion] against the log.
     * - When [latest] hides the aggregate and has reached [minVersion], throws [StateNotFoundException] at once.
     * - When [latest] hides the aggregate and is below [minVersion], catches up once via [head]: returns the verified
     *   head if [caller] may now see it, or throws [StateNotFoundException] when it stays hidden, is missing from the
     *   log, or is past the replay bound.
     */
    private suspend fun checkLatest(
        caller: QueryCaller,
        latest: Snapshot<JsonNode>,
        minVersion: Int,
        states: CommittedStates,
        check: (Snapshot<JsonNode>) -> Unit,
    ): Read.Visible<Snapshot<JsonNode>>? = try {
        visible(caller, latest, check)
        null
    } catch (hidden: StateNotFoundException) {
        if (latest.version >= minVersion) throw hidden
        // With no snapshot to catch up from, an empty log, past the bound, or a broken history, the head stays hidden.
        visible(caller, head(states, latest.ref) { throw hidden }.state, check)
    }

    /**
     * The aggregate at its log's head as the node can read it for a verdict on a caller: its [state], and the failure
     * a caller it shows is answered when the catch-up reached no head within the bound ([InvalidStateReadException]) or
     * met an incomplete history ([IncompleteHistoryException]).
     */
    private class Head(val state: Snapshot<JsonNode>, val beyond: RuntimeException?)

    /**
     * The aggregate [ref] at its log's head, the one statement of it that [current] and [reached] read: its latest
     * state caught up with the log once, without waiting and within the bound the node replays
     * ([CommittedStates.caughtUp]); with no snapshot to catch up from ([CommittedStates.CatchUp.NoSnapshot]), its
     * latest state as [stored], which is its log at its head already; when a stale snapshot was stored over an empty
     * log ([CommittedStates.CatchUp.Missing]), [StateNotFoundException] with [Reason.MISSING], never falling back to
     * [stored]. A catch-up longer than the node replays or meeting a broken history reaches no head the node can read:
     * the head is then the latest state as [stored], the one state it can read, with [Head.beyond] holding the
     * catch-up's [InvalidStateReadException] (`replay-too-long`) or [IncompleteHistoryException], so a caller hidden on
     * the stored snapshot is still answered 404 while a visible caller gets the failure. Any other failure of the
     * catch-up is thrown as it is.
     */
    private suspend fun head(
        states: CommittedStates,
        ref: AggregateRef,
        stored: suspend () -> Snapshot<JsonNode>,
    ): Head {
        val caughtUp = try {
            states.caughtUp(ref)
        } catch (tooLong: InvalidStateReadException) {
            if (tooLong.code != QueryErrorCodes.REPLAY_TOO_LONG) throw tooLong
            return Head(stored(), tooLong)
        } catch (broken: IncompleteHistoryException) {
            return Head(stored(), broken)
        }
        return when (caughtUp) {
            is CommittedStates.CatchUp.Head -> Head(caughtUp.state, null)
            CommittedStates.CatchUp.NoSnapshot -> Head(stored(), null)
            CommittedStates.CatchUp.Missing -> throw StateNotFoundException(ref, Reason.MISSING)
        }
    }

    /** [state] after the entry's [check], as [caller] sees it: [StateNotFoundException] when its policies hide it. */
    private suspend fun visible(
        caller: QueryCaller,
        state: Snapshot<JsonNode>,
        check: (Snapshot<JsonNode>) -> Unit,
    ): Read.Visible<Snapshot<JsonNode>> {
        check(state)
        return Read.Visible(state, admitted(caller, state) ?: throw StateNotFoundException(state.ref, Reason.HIDDEN))
    }

    /**
     * The tree of [state] as [caller] may see it, masked, or null when its policies hide it from the caller. The caller
     * itself was admitted before the state was read ([observed]).
     */
    suspend fun admitted(caller: QueryCaller, state: Snapshot<JsonNode>): JsonNode? =
        StateVisibility.admitted(visibility(state.ref.type), caller, state, masks)

    /**
     * The tree of [state], of the history of an aggregate that [current] let [caller] see at its log's head, masked as
     * the snapshot queries mask a state for [caller], as its latest state is. No policy is evaluated on it again: an
     * aggregate's history is read as the aggregate is now, whatever it recorded then.
     */
    suspend fun history(caller: QueryCaller, state: Snapshot<JsonNode>): JsonNode =
        StateVisibility.masked(visibility(state.ref.type), caller, state, masks)

    /**
     * Runs [read], one state read of [type] for [caller] asking [what], observed as a query is:
     * [observer] starts it as a stage of work of [StateRead.queryType], is told how it ended, and audits it with the
     * [rows] it returned (one state, or the commits of a trace) and the fields it masks and reveals, named from the
     * schemas it is masked by ([maskedFields]). [read] runs as an [Observed] read, whose [Observed.event] masks an
     * event's body and names in the audit the fields of a scheduled command it holds. A read answered as not found
     * throws [me.ahoo.wow.query.state.StateNotFoundException], whose reason only the audit records.
     *
     * Before anything is read, the caller is admitted as every read of the engine admits it: checked against the read
     * side's rules over the scope, the tenants and the target it names, whoever built it ([QueryTargets.recheck]), then
     * authorized to read the type's snapshot model by [what]'s operation ([ReadAuthorizer]). A refused caller learns
     * nothing, not even whether the state exists.
     */
    @Suppress("TooGenericExceptionCaught") // Every failure is observed, then propagates.
    suspend fun <T> observed(
        type: AggregateType,
        what: StateRead,
        caller: QueryCaller,
        rows: (T) -> Long = { 1 },
        read: suspend Observed.() -> T,
    ): T {
        val queryType = what.queryType
        return observer.started(
            type,
            queryType,
            if (queryType == QueryType.TRACE) QueryModel.EVENTS else QueryModel.SNAPSHOT
        )
            .observe {
                val trail = if (observer.audits(caller)) QueryAuditTrail(type, queryType, what, caller) else null
                try {
                    targets.recheck(type, caller)
                    authorizer.authorizeOrThrow(caller) {
                        ReadAction(type, QueryModel.SNAPSHOT, queryType, caller.entry, caller.vouched)
                    }
                    trail?.read(maskedFields(type, queryType))
                    Observed(caller, trail).read().also { result ->
                        trail?.rows(rows(result))
                        observer.finished(type, queryType, trail, null)
                    }
                } catch (error: Throwable) {
                    observer.finished(type, queryType, trail, error)
                    throw error
                }
            }
    }

    /**
     * The masked fields of a read of [type] by [queryType], named from the schemas it is masked by, as [admitted],
     * [history] and [event] mask it: a state by the type's snapshot query or policy gateway's schema when it has one,
     * else by [masks]'s, the Manifest's (`state.<path>`); a trace's events' bodies too, every event's of the type, each
     * by its own schema in [masks], named as the `events` model names them (`events.body.<path>`).
     */
    private suspend fun maskedFields(type: AggregateType, queryType: QueryType): MaskedPaths {
        val gateway = visibility(type)
        val state = if (gateway == null) {
            masks.stateFields(type).under(SnapshotFields.STATE)
        } else {
            gateway.recordSchema()?.let(MaskedPaths::of) ?: MaskedPaths.NONE
        }
        if (queryType != QueryType.TRACE) return state
        return state + masks.eventFields(type).under(EventStreamRecords.BODIES)
    }

    /** One read [observed] runs, for [caller]: what it masks of a body beyond its event's schema goes to [trail]. */
    @InternalWowApi
    inner class Observed internal constructor(private val caller: QueryCaller, private val trail: QueryAuditTrail?) {
        /**
         * The body of an event [name] of [type] at [revision] as the read's caller sees it ([ReadFacade.event]), the
         * fields of a scheduled command it holds named in the read's audit, from the schema of the command's type.
         */
        fun event(type: AggregateType, name: String, revision: Int, body: JsonNode): JsonNode {
            val masked = this@ReadFacade.event(caller, type, name, revision, body)
            trail?.met(masks.heldFields(type, name, masked).under(EventStreamRecords.BODIES))
            return masked
        }
    }

    /**
     * The body of an event [name] of [type] at [revision] as [caller] sees it: masked as the Manifest declares, its
     * `DISPLAY` values raw for a caller that reveals them, whole when it does not know the event ([PayloadMasks.event]).
     */
    fun event(caller: QueryCaller, type: AggregateType, name: String, revision: Int, body: JsonNode): JsonNode =
        masks.event(type, name, revision, body, caller.revealsDisplay)

    @InternalWowApi
    companion object {
        /** No policy and no mask: every state is seen as it is. */
        @JvmField
        val NONE: ReadFacade = ReadFacade({ null })
    }
}
