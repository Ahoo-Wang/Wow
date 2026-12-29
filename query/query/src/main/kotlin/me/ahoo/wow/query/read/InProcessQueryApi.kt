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

package me.ahoo.wow.query.read

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedList
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.ProjectionCapable
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.EventQueries
import me.ahoo.wow.api.read.EventStream
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Positioned
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.QueryModels
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.SnapshotQueries
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.admission.withDefaultLimit
import me.ahoo.wow.query.admission.withDefaultSize
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.engine.CommittedStates
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.policy.queryTenantOf
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.state.StateNotFoundException
import me.ahoo.wow.query.state.StateNotFoundException.Reason
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.spi.json.query.decode
import me.ahoo.wow.spi.json.query.toEventStream
import me.ahoo.wow.spi.json.query.toSnapshot
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.read.defaultListSizeExceeded
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * The node's [QueryApi]: a thin layer over the [engine]'s gateways and read facade, so a query
 * asked in process is admitted, scoped, hidden, bulkheaded, budgeted and resumed as the same query over the public
 * port is; only the rows differ, decoded as the [models]' classes rather than written as JSON.
 *
 * - [of] a caller queries as that caller on [QueryEntry.IN_PROCESS]: the scope policy restricts it to the tenant
 *   the engine's [QueryEngine.tenants] gives it (a type's fixed tenant, else the caller's) and to its owner and space, the application's
 *   policies see its attributes; the in-process budget (the engine's [me.ahoo.wow.query.policy.QueryEntryPolicy.inProcess])
 *   bounds it.
 * - [trusted] code queries with no caller on the same entry and budget, [TrustedQueries.unbounded] on
 *   [QueryEntry.UNBOUNDED] without the budget, and [TrustedQueries.revealed] with the caller's
 *   [revealsDisplay][QueryCaller.revealsDisplay] set; each keeps the other, and a handler's [SubscriptionQueries.revealed]
 *   keeps its tenant.
 * - A `list` that names no limit runs with the budget's list default ([defaultListSize], at most its list size), as over
 *   HTTP, and is refused when it matches more ([defaultListSizeExceeded]), where HTTP answers it `limited`; a `cursor`
 *   page that names no size runs with the same default, at most the budget's page size; a `stream` reads keyset chunks
 *   of [chunkSize].
 * - A state read ([SnapshotQueries.state]) reads [latest] through the engine's [ReadFacade]: the caller's scope is
 *   checked against the state's (its owner only for an aggregate [QueryEngine.ownerships] says belongs to its owner), then the
 *   snapshot policies of its type, and it is masked and observed as the public port's state read is.
 */
@InternalWowApi
class InProcessQueryApi @InternalWowApi constructor(
    private val engine: QueryEngine,
    private val models: ReadModels,
    private val latest: CommittedStates = CommittedStates.NONE,
    private val defaultListSize: Int = DEFAULT_LIST_SIZE,
    private val chunkSize: Int = QueryGateway.DEFAULT_STREAM_CHUNK_SIZE,
    private val statusOverrides: Map<String, Int> = emptyMap(),
) : TenantQueryApi {
    init {
        require(defaultListSize >= 0) { "defaultListSize must be greater than or equal to 0." }
        require(chunkSize >= 1) { "A stream reads at least one record per chunk, not $chunkSize." }
    }

    private val trusted = Trusted()

    override fun of(caller: Caller): Queries = Scoped(QueryCaller(caller, QueryEntry.IN_PROCESS))

    /**
     * The queries of [caller] naming a [target] scope in process: admitted through [QueryEngine.targets] on
     * [QueryEntry.IN_PROCESS] for each model it reads, after checking [QueryTargets.checkSubject], so the read side's
     * scope rules (caller reach, reserved targets, fixed tenants) hold in process as on the HTTP read routes.
     */
    override fun of(caller: Caller, target: TargetScope): Queries = Targeted(caller, target)

    /**
     * The queries of [caller] admitted in [target] as [acting]: read as [acting], its in-process caller carrying
     * [target] and [caller]'s own tenant, which the engine holds each read of a type to ([QueryTargets.recheck]): a type
     * whose tenant is fixed refuses a target naming another, and a reserved target of another tenant than [caller]'s
     * opens no type of its tenant (#8454). This node reads no peer, so [caller] is read for its tenant alone.
     */
    override fun of(caller: Caller, acting: Caller, target: TargetScope): Queries =
        Scoped(QueryCaller(acting, QueryEntry.IN_PROCESS, targetScope = target, originTenantId = caller.tenantId))

    internal fun queriesOf(caller: QueryCaller): Queries = Scoped(caller)

    override fun trusted(): TrustedQueries = trusted

    /**
     * The queries of a subscription handler of a commit of [tenantId]: trusted code whose authenticated
     * scope pins [tenantId], so it reads that whole tenant and no other, and [SubscriptionQueries.trusted] for the
     * rest. A type whose tenant is fixed to another one shows such queries nothing.
     */
    override fun tenant(tenantId: String): SubscriptionQueries = TenantScoped(tenantId)

    /** The queries of [caller]; a state read by id reads in the [pinned] tenant when given, else in the caller's. */
    private open inner class Scoped(
        val caller: QueryCaller,
        val pinned: String? = null,
        val listener: FreshnessListener? = null,
    ) : Queries {
        override fun observing(listener: FreshnessListener): Queries =
            Scoped(caller, pinned, this.listener.andThen(listener))

        override fun <S : Any> snapshots(stateType: Class<S>): TenantSnapshotQueries<S> =
            Snapshots(models.typeOf(stateType), stateType, { caller }, pinned, listener)

        override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode> =
            Snapshots(type, ObjectNode::class.java, { caller }, pinned, listener)

        override fun events(type: AggregateType): EventQueries = Events(type, { caller }, listener)

        override fun <R : Any> datasets(name: DatasetName, rowType: Class<R>): DatasetQueries<R> {
            // The caller is admitted before the dataset's visibility is asked of it, as every read admits it first.
            mapped(name.context) { QueryTargets.checkSubject(caller) }
            datasetGateway(name, caller)
            return Datasets(name, { datasetGateway(name, it) }, { caller }, listener) { decode(it, rowType) }
        }
    }

    /**
     * The queries of [caller] naming a [target] scope: each model admits [caller] and [target] through
     * [QueryEngine.targets] on [QueryEntry.IN_PROCESS] after checking [QueryTargets.checkSubject].
     */
    private inner class Targeted(
        private val caller: Caller,
        private val target: TargetScope,
        private val listener: FreshnessListener? = null,
    ) : Queries {
        override fun observing(listener: FreshnessListener): Queries =
            Targeted(caller, target, this.listener.andThen(listener))

        override fun <S : Any> snapshots(stateType: Class<S>): TenantSnapshotQueries<S> {
            val type = models.typeOf(stateType)
            return Snapshots(type, stateType, { admit(QueryModelRef.Snapshot(type)) }, null, listener)
        }

        override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode> =
            Snapshots(type, ObjectNode::class.java, { admit(QueryModelRef.Snapshot(type)) }, null, listener)

        override fun events(type: AggregateType): EventQueries =
            Events(type, { admit(QueryModelRef.Events(type)) }, listener)

        override fun <R : Any> datasets(name: DatasetName, rowType: Class<R>): DatasetQueries<R> {
            val ref = QueryModelRef.Dataset(name)
            datasetGateway(name, admit(ref))
            return Datasets(name, { datasetGateway(name, it) }, { admit(ref) }, listener) { decode(it, rowType) }
        }

        private fun admit(ref: QueryModelRef): QueryCaller = mapped(ref.context) {
            QueryTargets.checkSubject(QueryCaller.of(caller))
            engine.targets.of(ref, caller, target, entry = QueryEntry.IN_PROCESS)
        }
    }

    /**
     * Trusted code's queries, of [caller]'s entry, the in-process budget's or none ([unbounded]), revealing `DISPLAY`
     * values or not ([revealed]): each keeps the other.
     */
    private inner class Trusted(
        private val caller: QueryCaller = QueryCaller.IN_PROCESS,
        private val listener: FreshnessListener? = null,
    ) : TrustedQueries, QueryModels by Scoped(caller, listener = listener) {
        private val unbounded: TrustedQueries by lazy {
            if (caller.entry == QueryEntry.UNBOUNDED) {
                this
            } else {
                Trusted(caller.copy(entry = QueryEntry.UNBOUNDED), listener)
            }
        }

        private val revealed: TrustedQueries by lazy {
            if (caller.revealsDisplay) this else Trusted(caller.copy(revealsDisplay = true), listener)
        }

        override fun observing(listener: FreshnessListener): TrustedQueries =
            Trusted(caller, this.listener.andThen(listener))

        override fun unbounded(): TrustedQueries = unbounded

        override fun revealed(): TrustedQueries = revealed
    }

    private inner class TenantScoped(
        override val tenantId: String,
        revealsDisplay: Boolean = false,
        listener: FreshnessListener? = null,
    ) : Scoped(
        QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = revealsDisplay)
            .withScope(TenantIdFilter(tenantId)),
        tenantId,
        listener,
    ),
        SubscriptionQueries {
        override fun observing(listener: FreshnessListener): SubscriptionQueries =
            TenantScoped(tenantId, caller.revealsDisplay, this.listener.andThen(listener))

        override fun trusted(): TrustedQueries {
            val base = if (caller.revealsDisplay) {
                this@InProcessQueryApi.trusted.revealed()
            } else {
                this@InProcessQueryApi.trusted
            }
            return listener?.let(base::observing) ?: base
        }

        override fun revealed(): SubscriptionQueries =
            if (caller.revealsDisplay) this else TenantScoped(tenantId, revealsDisplay = true, listener = listener)
    }

    /**
     * The queries of the gateway [gatewayOf] resolves for each query's [callerOf], each record read by [row];
     * refused by [check] first when typed.
     */
    private open inner class Rows<R : Any>(
        protected val context: String,
        protected val gatewayOf: (QueryCaller) -> QueryGateway,
        val callerOf: () -> QueryCaller,
        protected val listener: FreshnessListener? = null,
        private val check: (ProjectionCapable) -> Unit = {},
        private val row: (ObjectNode) -> R,
    ) : RowQueries<R> {
        constructor(
            gateway: QueryGateway,
            callerOf: () -> QueryCaller,
            listener: FreshnessListener?,
            check: (ProjectionCapable) -> Unit,
            row: (ObjectNode) -> R,
        ) : this(gateway.ref.context, { gateway }, callerOf, listener, check, row)

        override suspend fun single(query: SingleQuery): R? {
            check(query)
            return observeQuery(listener) {
                val raw = mapped(context) {
                    val caller = callerOf()
                    gatewayOf(caller).single(query, caller)
                }
                raw?.let(row)
            }
        }

        override fun list(query: ListQuery): Flow<R> = flow {
            check(query)
            val caller = callerOf()
            val gateway = mapped(context) { gatewayOf(caller) }
            val default = gateway.entryPolicy.budget(caller.entry)?.listDefault(defaultListSize)
            if (query.limit != null || default == null) {
                emitAll(gateway.list(query, caller).mapped(context).map(row).observeFlow(listener))
            } else {
                // Read whole before its first row, so nobody acts on a part of a list taken for every match.
                val rows = observeQuery(listener) {
                    val read = mapped(context) { gateway.listResult(query.withDefaultLimit(default), caller) }.also {
                        if (it.limited) throw problemOf(defaultSizeExceeded(default), context)
                    }
                    read.list.map(row)
                }
                emitAll(rows.asFlow())
            }
        }

        override fun stream(query: ListQuery, after: String?): Flow<Positioned<R>> = flow {
            check(query)
            val caller = callerOf()
            val gateway = mapped(context) { gatewayOf(caller) }
            if (mapped(context) { gateway.resumes(query, caller) }) {
                emitAll(
                    gateway.stream(query, caller, after, chunkSize).mapped(context)
                        .map { Positioned.of(row(it.record), it.position) }
                        .observeFlow(listener),
                )
            } else {
                if (after != null) throw problemOf(QueryViolation.InvalidCursor.rejection(), context)
                // Without positions it cannot be resumed: it reads the limit it names, or is refused.
                if (query.limit == null) throw problemOf(QueryViolation.StreamNotResumable.rejection(), context)
                emitAll(
                    gateway.list(query, caller).mapped(context).map { Positioned.of(row(it), null) }
                        .observeFlow(listener),
                )
            }
        }

        override suspend fun paged(query: PagedQuery): PagedList<R> {
            check(query)
            return observeQuery(listener) {
                val page = mapped(context) {
                    val caller = callerOf()
                    gatewayOf(caller).paged(query, caller)
                }
                PagedList(page.total, page.list.map(row), page.exact)
            }
        }

        override suspend fun cursor(query: CursorQuery): CursorPage<R> {
            check(query)
            val caller = callerOf()
            val gateway = mapped(context) { gatewayOf(caller) }
            return observeQuery(listener) {
                val page = mapped(context) { gateway.cursor(query.withCursorDefault(gateway, caller), caller) }
                CursorPage(page.list.map(row), page.nextCursor)
            }
        }

        override suspend fun count(query: CountQuery): CountResult = observeQuery(listener) {
            mapped(context) {
                val caller = callerOf()
                gatewayOf(caller).count(query, caller)
            }
        }

        override fun <G : Any> aggregate(query: AggregationQuery, groupType: Class<G>): Flow<G> = flow {
            val caller = callerOf()
            val gateway = mapped(context) { gatewayOf(caller) }
            val groups = gateway.aggregate(query, caller).mapped(context).map { decode(it, groupType) }
            emitAll(groups.observeFlow(listener))
        }

        /**
         * This cursor query with a page of the default list size, at most the budget's page size, when it names none
         * (`null`), as the public port runs it; [defaultListSize] itself without a budget.
         */
        private fun CursorQuery.withCursorDefault(gateway: QueryGateway, caller: QueryCaller): CursorQuery {
            val budget = gateway.entryPolicy.budget(caller.entry)
            val default = if (budget == null) {
                defaultListSize.takeIf { it > 0 }
            } else {
                budget.cursorDefault(defaultListSize)
            }
            return withDefaultSize(default)
        }
    }

    private inner class Snapshots<S : Any>(
        override val type: AggregateType,
        private val stateType: Class<S>,
        callerOf: () -> QueryCaller,
        private val tenantId: String?,
        listener: FreshnessListener? = null,
    ) : Rows<Snapshot<S>>(
        snapshotGateway(type),
        callerOf,
        listener,
        ::wholeRecords,
        { it.toSnapshot(type, stateType) },
    ),
        TenantSnapshotQueries<S> {
        override fun <T : Any> dynamic(
            rowType: Class<T>
        ): RowQueries<T> = Rows(context, gatewayOf, callerOf, listener) { decode(it, rowType) }

        override suspend fun state(id: String): Snapshot<S>? {
            val caller = callerOf()
            val tenant = checkNotNull(tenantOf(caller)) {
                "Trusted queries name no tenant: read the state of $type by its ref."
            }
            return state(type.ref(tenant, id), caller)
        }

        override suspend fun state(ref: AggregateRef): Snapshot<S>? = state(ref, callerOf())

        private suspend fun state(ref: AggregateRef, caller: QueryCaller): Snapshot<S>? = read(ref, caller) { reads ->
            when (val read = reads.read(caller, { latest.committed(ref) }, { it }) { checkScope(ref, it, caller) }) {
                is ReadFacade.Read.Visible -> read
                ReadFacade.Read.Missing -> throw StateNotFoundException(ref, Reason.MISSING)
                ReadFacade.Read.Hidden -> throw StateNotFoundException(ref, Reason.HIDDEN)
            }
        }

        override suspend fun state(id: String, minVersion: Int): Snapshot<S>? {
            val caller = callerOf()
            val tenant = checkNotNull(tenantOf(caller)) {
                "Trusted queries name no tenant: read the state of $type by its ref."
            }
            return state(type.ref(tenant, id), minVersion, caller)
        }

        /**
         * Read as the public port reads a minimum version, by the read facade's one rule ([ReadFacade.reached]): only a
         * state the caller may see answers that it is below [minVersion]; a hidden one, and one with no commit, are not
         * found, as they are without a minimum version.
         */
        override suspend fun state(ref: AggregateRef, minVersion: Int): Snapshot<S>? =
            state(ref, minVersion, callerOf())

        private suspend fun state(ref: AggregateRef, minVersion: Int, caller: QueryCaller): Snapshot<S>? {
            requireUse(minVersion >= 1) { "A committed state has a version from 1." }
            return read(
                ref,
                caller
            ) { reads -> reads.reached(caller, ref, minVersion, latest) { checkScope(ref, it, caller) } }
        }

        /**
         * The state of [ref] that [admit] reads through the engine's read facade, as the public port's state read
         * answers it.
         */
        private suspend fun read(
            ref: AggregateRef,
            caller: QueryCaller,
            admit: suspend (ReadFacade) -> ReadFacade.Read.Visible<Snapshot<JsonNode>>,
        ): Snapshot<S>? {
            requireUse(ref.type == type) { "$ref is not an aggregate of $type." }
            // A state read checks no scope without a caller, so it asks here, whoever reads.
            engine.access.requireReadable(type)
            val reads = engine.reads
            return try {
                mapped(type.context) {
                    reads.observed(type, StateRead.LATEST, caller) {
                        // A ref outside the caller's tenant(s) needs no state: fail before loading, catching up or
                        // waiting (#7647, #9821), after observed has checked the caller's target and ReadAuthorizer.
                        val tenant = tenantOf(caller)
                        val forbidden = (tenant != null && tenant != ref.tenantId) ||
                            caller.crossTenant?.covers(ref.tenantId) == false
                        if (forbidden) {
                            throw StateNotFoundException(ref, Reason.OUT_OF_SCOPE)
                        }
                        val read = admit(reads)
                        read.view.let {
                            Snapshot.of(
                                it.ref,
                                it.version,
                                it.scope,
                                it.access,
                                it.deleted,
                                it.operator,
                                it.firstEventTime,
                                it.lastEventTime,
                                stateOf(read.state),
                                it.firstOperator,
                                it.schedules,
                            )
                        }
                    }
                }
            } catch (_: StateNotFoundException) {
                null
            }
        }

        private fun stateOf(state: JsonNode): S = decode(state, stateType)

        private fun tenantOf(caller: QueryCaller): String? = tenantId ?: engine.tenants.queryTenantOf(type, caller)

        /**
         * The read of [ref] as the public port's: by the default rule its type holds the caller to
         * ([AccessPolicies.defaultRuleOf]), else not found (tenant is checked before any state is read in [read]).
         */
        private fun checkScope(ref: AggregateRef, state: Snapshot<JsonNode>, caller: QueryCaller) {
            val rule = engine.access.defaultRuleOf(type, engine.ownerships.ownershipOf(type), caller.caller)
            if (!ScopeAccess.allows(rule, state.scope)) {
                throw StateNotFoundException(ref, Reason.OUT_OF_SCOPE)
            }
        }
    }

    private inner class Events(
        override val type: AggregateType,
        callerOf: () -> QueryCaller,
        listener: FreshnessListener? = null,
    ) : Rows<EventStream>(
        eventGateway(type),
        callerOf,
        listener,
        ::wholeRecords,
        // The events query answers each event as the model reads it now, at its revision: the name decides.
        { record -> record.toEventStream(type) { name, _ -> models.eventTypeOf(type, name) } },
    ),
        EventQueries {
        override fun <T : Any> dynamic(
            rowType: Class<T>
        ): RowQueries<T> = Rows(context, gatewayOf, callerOf, listener) { decode(it, rowType) }
    }

    private inner class Datasets<R : Any>(
        override val name: DatasetName,
        gatewayOf: (QueryCaller) -> QueryGateway,
        callerOf: () -> QueryCaller,
        listener: FreshnessListener? = null,
        row: (ObjectNode) -> R,
    ) : Rows<R>(name.context, gatewayOf, callerOf, listener, row = row),
        DatasetQueries<R> {
        override fun <T : Any> dynamic(rowType: Class<T>): DatasetQueries<T> =
            Datasets(name, gatewayOf, callerOf, listener) { decode(it, rowType) }
    }

    private fun problemOf(failure: Throwable, context: String? = null): Throwable =
        problemOfQueryError(failure, engine, statusOverrides, context)

    /** [read], its failures as [problemOf] maps them. */
    @Suppress("TooGenericExceptionCaught") // Each failure is mapped once here, a QueryError to its problem.
    private inline fun <T> mapped(context: String? = null, read: () -> T): T = try {
        read()
    } catch (failure: RuntimeException) {
        throw problemOf(failure, context)
    }

    /** This flow, its failures as [problemOf] maps them. */
    private fun <T> Flow<T>.mapped(context: String? = null): Flow<T> = catch { throw problemOf(it, context) }

    private fun datasetGateway(name: DatasetName, caller: QueryCaller): QueryGateway =
        engine.datasets[name]?.takeIf {
            engine.datasetVisibility.visible(it.dataset, caller)
        } ?: throw Misuse.Argument(
            "No dataset $name is served. A dataset a peer hosts is queried through of(caller), with " +
                "wow.peers.<context>.datasets listing it for that peer.",
        )

    private fun snapshotGateway(type: AggregateType): QueryGateway =
        engine.snapshots(type) ?: throw QueryNotServedException(QueryModelRef.Snapshot(type))

    private fun eventGateway(type: AggregateType): QueryGateway =
        engine.events(type) ?: throw QueryNotServedException(QueryModelRef.Events(type))

    @InternalWowApi
    companion object {
        /** The list size a `list` that names none runs with by default, the public port's. */
        const val DEFAULT_LIST_SIZE: Int = 100

        /** The refusal of a list that names no limit and matches more than its default of [size] rows. */
        private fun defaultSizeExceeded(size: Int): RuntimeException = defaultListSizeExceeded(size).let {
            QueryRequestException(it.message, it.code, it.path, problem = QueryErrors.INVALID)
        }

        /** A typed row reads the whole record: a projection leaves out fields it needs. */
        private fun wholeRecords(query: ProjectionCapable) {
            val projection = query.projection
            requireUse(projection.include.isEmpty() && projection.exclude.isEmpty()) {
                "A typed query reads whole records: run a projection through dynamic()."
            }
        }
    }
}
