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

package me.ahoo.wow.http.query

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.runtime.snapshot.SnapshotStatus

/**
 * The query models the public routes serve, by aggregate type: the [snapshots] of each
 * aggregate a snapshot query backend serves, and the [events] of each aggregate an events backend serves, every one a
 * [QueryGateway] on the one engine. A model of the Manifest without one here has no route: a request for it is the
 * context's 404.
 *
 * The [datasets] are served under `/wow/dataset/{context}/{dataset}/query`, each by its gateway as it
 * is when the request comes: a dataset that joins or leaves while the node runs is served or not from then on.
 * [datasetVisibility] decides which of them a caller sees, in `GET /wow/dataset` and on its routes. Both are
 * experimental, as dataset queries are.
 *
 * [defaultListSize] is the limit a `list` query that names none runs with over HTTP (a `limit` below 1 is refused
 * as the body is read), at most the HTTP budget's `maxListSize`; `0` gives no default, so such a query reads every
 * match where the budget allows it. It is also the size of a `cursor` page that names none, at most the budget's
 * `maxPageSize`, which a page takes when `0` gives no default
 * ([me.ahoo.wow.query.admission.QueryBudget.cursorDefault]).
 *
 * [snapshotStatus] tells whether an aggregate type's snapshots are being rebuilt or backfilled: its
 * snapshot query and descriptor then answer with `Wow-Rebuilding: true`.
 *
 * [policies] are the gateways that admit the states of each aggregate type whose snapshots are not queried while
 * query policies may hide one ([me.ahoo.wow.query.state.SnapshotPolicyGateway]); no route serves them,
 * and a state read sees a state as [visibility] says. [reads] is the read path of the state reads
 * ([ReadFacade]), the [QueryEngine]'s when it comes from one ([of]). [streams] is how a `list` streams
 * as server-sent events.
 *
 * [access] are the access policies of the aggregates that have one, whose state reads check no owner or space of
 * their own: the policy decides them ([AccessPolicies.governs]).
 *
 * [crossTenant] is whether a caller that may act across scopes may query across tenants
 * (`wow.query.allow-cross-tenant`, off by default): `Wow-Scope: tenant=*` or `tenant=("t1" "t2")` on a query route,
 * answered 403 `wow.auth.forbidden` while it is off.
 */
@InternalWowApi
class HttpQueries(
    snapshots: Collection<QueryGateway> = emptyList(),
    events: Collection<QueryGateway> = emptyList(),
    val defaultListSize: Int = DEFAULT_LIST_SIZE,
    @ExperimentalWowApi
    val datasets: DatasetQueryGateways = DatasetQueryGateways.NONE,
    @ExperimentalWowApi
    val datasetVisibility: DatasetVisibility = DatasetVisibility.DEFAULT,
    @InternalWowApi
    val snapshotStatus: SnapshotStatus = SnapshotStatus.NONE,
    policies: Collection<QueryGateway> = emptyList(),
    @InternalWowApi
    val reads: ReadFacade? = null,
    @InternalWowApi
    val streams: QueryStreams = QueryStreams(),
    val crossTenant: Boolean = false,
    @InternalWowApi
    val access: AccessPolicies = AccessPolicies.NONE,
    /**
     * Whether this service shares the raw value of its `@Sensitive(DISPLAY)` fields with a peer that asks
     * (`Wow-Reveal`, `wow.query.sensitivity.display-shared`): on by default, a call between services being trusted.
     * Off, every peer read that asks is refused (403), whatever service it names: a control that does not depend on
     * who asks, where a list keyed on a peer's self-declared name would be none. It has no default, so no construction
     * shares what the operator turned off by leaving it out.
     */
    val displayShared: Boolean,
    @ExperimentalWowApi
    val datasetActions: DatasetActionsProvider? = null,
) {
    private val snapshots: Map<AggregateType, QueryGateway> = snapshots.associateBy { it.aggregateType }
    private val events: Map<AggregateType, QueryGateway> = events.associateBy { it.aggregateType }
    private val policies: Map<AggregateType, QueryGateway> = policies.associateBy { it.aggregateType }

    init {
        require(defaultListSize >= 0) { "defaultListSize must be greater than or equal to 0." }
        require(this.snapshots.size == snapshots.size) { "One snapshot query gateway per aggregate type." }
        require(this.events.size == events.size) { "One events query gateway per aggregate type." }
        require(this.policies.size == policies.size) { "One snapshot policy gateway per aggregate type." }
        require(this.policies.keys.none(this.snapshots::containsKey)) {
            "A snapshot policy gateway is only for an aggregate type whose snapshots are not queried."
        }
    }

    /** The snapshot query gateway of [type], or null when no backend serves its snapshots. */
    fun snapshots(type: AggregateType): QueryGateway? = snapshots[type]

    /**
     * The gateway whose policies decide which of [type]'s states a caller sees ([me.ahoo.wow.query.state.StateVisibility]):
     * its snapshot query gateway, else its snapshot policy gateway; null when no policy applies to it.
     */
    @InternalWowApi
    fun visibility(type: AggregateType): QueryGateway? = snapshots[type] ?: policies[type]

    /** The events query gateway of [type], or null when no backend serves its events. */
    fun events(type: AggregateType): QueryGateway? = events[type]

    /** The gateway of [type]'s query [model] (`{model}` of its route), or null when none serves it. */
    fun gateway(type: AggregateType, model: String): QueryGateway? = when (model) {
        QueryRoutes.SNAPSHOT -> snapshots(type)
        QueryRoutes.EVENTS -> events(type)
        else -> null
    }

    @InternalWowApi
    companion object {
        /** The default of [defaultListSize], as in 9.x. */
        const val DEFAULT_LIST_SIZE: Int = 100

        /** No query model: the query routes are not served, and no `DISPLAY` value is shared. */
        @JvmField
        val NONE: HttpQueries = HttpQueries(displayShared = false)

        /**
         * The query models [engine] composed, with [defaultListSize], the [snapshotStatus] of the
         * node's snapshots and how lists stream ([streams]); queries cross tenants as the engine lets them
         * ([QueryEngine.crossTenant]).
         */
        @InternalWowApi
        fun of(
            engine: QueryEngine,
            defaultListSize: Int = DEFAULT_LIST_SIZE,
            snapshotStatus: SnapshotStatus = SnapshotStatus.NONE,
            streams: QueryStreams = QueryStreams(),
            displayShared: Boolean,
            datasetActions: DatasetActionsProvider? = null,
        ): HttpQueries = HttpQueries(
            engine.snapshots,
            engine.events,
            defaultListSize,
            engine.datasets,
            engine.datasetVisibility,
            snapshotStatus,
            engine.policies,
            engine.reads,
            streams,
            engine.crossTenant,
            engine.access,
            displayShared,
            datasetActions,
        )
    }
}
