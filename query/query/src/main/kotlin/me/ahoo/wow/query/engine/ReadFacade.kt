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
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.query.state.StateVisibility
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.observation.observe
import tools.jackson.databind.JsonNode

/**
 * The committed states a node reads: the latest committed state of an aggregate, as the write side
 * keeps it (`:runtime`'s state reads, injected here so that `:query` does not depend on the runtime).
 */
@InternalWowApi
fun interface CommittedStates {
    /** [ref]'s latest committed state, or null when it has none. */
    suspend fun committed(ref: AggregateRef): Snapshot<JsonNode>?

    /**
     * [ref]'s latest committed state at version [minVersion] or later; by default the latest one
     * as it is, which fails when it is below [minVersion]. The runtime's catches a lagging snapshot up and waits.
     *
     * @throws MinVersionNotReachedException when it stays below [minVersion].
     */
    suspend fun committed(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? {
        val state = committed(ref)
        if (state == null || state.version < minVersion) {
            throw MinVersionNotReachedException(ref, minVersion, state?.version ?: 0)
        }
        return state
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
     * The tree of [state] as [caller] may see it, masked, or null when its policies hide it from the caller. An HTTP
     * caller naming a scope or tenants it may not is refused first ([QueryTargets.recheck]).
     */
    suspend fun admitted(caller: QueryCaller, state: Snapshot<JsonNode>): JsonNode? {
        // Whoever built the caller, an HTTP one reaches no further than the read side's rules.
        targets.recheck(state.ref.type, caller)
        return StateVisibility.admitted(visibility(state.ref.type), caller, state, masks)
    }

    /**
     * The tree of [state], of the history of an aggregate whose latest state [admitted] let [caller] see, masked as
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
     * The caller is first authorized to read the type's snapshot model by [what]'s operation ([ReadAuthorizer]),
     * before anything is read: a refused caller learns nothing, not even whether the state exists.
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
                val trail = if (observer.audits) QueryAuditTrail(type, queryType, what, caller) else null
                try {
                    authorizer.authorizeOrThrow(caller) {
                        ReadAction(type, QueryModel.SNAPSHOT, queryType, caller.entry)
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
            trail?.met(masks.heldFields(name, masked).under(EventStreamRecords.BODIES))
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
