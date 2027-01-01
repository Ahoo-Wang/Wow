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

package me.ahoo.wow.api.read

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedList
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import tools.jackson.databind.node.ObjectNode

/**
 * The typed read API: the snapshots, the events and the datasets of the read side,
 * queried as someone. There is no entry that names nobody: [of] a caller reads within that caller's scope (or a
 * [TargetScope] it names, admitted by the read side's scope rules), under the
 * same admission, visibility, bulkhead and budget as the public port's queries. A client's reads another service's
 * over HTTP this way alone; the node's own, a [NodeQueryApi], also reads as trusted code.
 *
 * Every query takes the query protocol's types (`me.ahoo.wow.api.query`, built with its DSL) and fails with the query
 * errors of the read side: a query the read side refuses is `wow.query.invalid`, one that runs out of time
 * `wow.query.timeout`, one its store has no room for `wow.query.busy`.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface QueryApi {
    /**
     * The queries [caller] may run: restricted to its tenant (or the fixed tenant of an aggregate type that has one),
     * its owner and space, and to the rows its attributes see (the application's query policies), under the
     * in-process budget (`wow.query.budgets.in-process.*`, the HTTP defaults).
     */
    fun of(caller: Caller): Queries

    /**
     * The queries [caller] may run in the [target] scope it names, as a request carrying `Wow-Scope` names one:
     * admitted by the read side's scope rules ([Caller.crossScope], or a target the service reserves), so a caller
     * that may not read there is refused (`wow.auth.forbidden`), and a type whose tenant is fixed refuses a target
     * naming another (`wow.query.malformed`). A target naming only [caller]'s own tenant and scope is none unless the
     * service reserves it. Over HTTP, the client sends [target] as `Wow-Scope` in user mode and in `Wow-Call`'s root
     * in service mode, and the peer's read side admits it by its own rules.
     */
    fun of(caller: Caller, target: TargetScope): Queries
}

/**
 * The node's read API, its own read side in process: a caller's queries ([of]) and trusted code's ([trusted]), which
 * runs on the node and nowhere else (a job, a projection's rebuild, a route of the service's own); a peer reads for a
 * caller, so a client's [QueryApi] has no trusted queries.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface NodeQueryApi : QueryApi {
    /**
     * The queries of trusted code: no caller, so no tenant, owner or space restricts them, and no query policy that
     * reads the caller hides a row. They keep the in-process budget unless [TrustedQueries.unbounded] drops it.
     */
    fun trusted(): TrustedQueries
}

/**
 * Receives the [ReadFreshness] of each query answer run through [QueryModels.observing]: called once per successful
 * query answer (`single`, `list`, `paged`, `cursor`, `count`, `aggregate`), before the value or first element is
 * returned (including a `single` no-match `null` / `404`), and never on a failed query. For a `stream` it is
 * called before the first element, and again, before the next element, when a stream resumes from an answer worse than
 * any reported so far (`current` < `unknown` < `rebuilding` < `behind`); an answer a stream completes in without an
 * element is reported as it completes (on resume, only when worse than any reported so far), and one that broke off
 * without an element is not. Aggregate [SnapshotQueries.state] reads are log-backed committed reads and invoke no
 * freshness listener.
 */
fun interface FreshnessListener {
    /** Called with the [freshness] of one query answer. */
    fun read(freshness: ReadFreshness)
}

/**
 * The query models one caller ([Queries]) or trusted code ([TrustedQueries]) reads. A row of a type the reader names no
 * class of, a state read by its type or an event no class of the model has, is an [ObjectNode], in process and over
 * HTTP alike.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface QueryModels {
    /**
     * These queries reporting each answer's [ReadFreshness] to [listener] before the value or first element is
     * returned. Calling [observing] on already-observing queries composes listeners in registration order, and
     * derived views (`unbounded`, `revealed`, `trusted`, `dynamic`) preserve the listener.
     */
    fun observing(listener: FreshnessListener): QueryModels

    /**
     * The snapshots of the aggregate whose state is of [stateType] (its root's class when the root is its own state),
     * their rows decoded as [Snapshot]s of it. The node finds the aggregate type from its models.
     *
     * @throws IllegalArgumentException when no aggregate of the node has a state of [stateType], or this node serves
     * no snapshot query of it.
     */
    fun <S : Any> snapshots(stateType: Class<S>): SnapshotQueries<S>

    /**
     * The snapshots of [type], their states as stored ([ObjectNode]): read their fields by the constants of the
     * aggregate's contract.
     *
     * @throws IllegalArgumentException when this node serves no snapshot query of [type].
     */
    fun snapshots(type: AggregateType): SnapshotQueries<ObjectNode>

    /**
     * The event streams of [type]: one row per commit, each event's body decoded as the model's class of it, an
     * [ObjectNode] for an event it has no class of.
     *
     * @throws IllegalArgumentException when this node serves no events query of [type].
     */
    fun events(type: AggregateType): EventQueries

    /**
     * The rows of the dataset [name] (`context.dataset`), decoded as [rowType]: a class of the dataset's
     * columns, or [ObjectNode].
     *
     * @throws IllegalArgumentException when no dataset of that name is served to this reader.
     */
    fun <R : Any> datasets(name: DatasetName, rowType: Class<R>): DatasetQueries<R>
}

/**
 * The queries of one caller ([QueryApi.of]), or of a commit's tenant ([SubscriptionQueries]): they read in a tenant,
 * so a state is read by its aggregate id too ([TenantSnapshotQueries]).
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface Queries : QueryModels {
    override fun observing(listener: FreshnessListener): Queries

    override fun <S : Any> snapshots(stateType: Class<S>): TenantSnapshotQueries<S>

    override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode>
}

/**
 * The queries of a subscription handler ([me.ahoo.wow.api.subscribe.SubscriptionContext.queries]): the
 * whole tenant of the commit it handles, as trusted code pinned to that tenant (no owner, space or caller attribute
 * restricts them, and no policy that reads the caller hides a row), under the in-process budget. Another tenant's
 * rows only through an explicit [trusted].
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface SubscriptionQueries : Queries {
    /** The tenant these queries read: the commit's. */
    val tenantId: String

    override fun observing(listener: FreshnessListener): SubscriptionQueries

    /** The queries of trusted code across every tenant; see [NodeQueryApi.trusted]. Revealing when these are. */
    fun trusted(): TrustedQueries

    /**
     * These queries returning the raw value of every `@Sensitive(DISPLAY)` field, still pinned to [tenantId]: the
     * handler's own read of a value it must use, such as a phone number it sends a message to. Every `CONFIDENTIAL`
     * value is still masked, and every query derived from these ([trusted]) reveals too. A peer's model is read asking
     * the peer to reveal (`Wow-Reveal`, as this service): the peer answers raw unless it shares none
     * (`wow.query.sensitivity.display-shared` off), and then refuses; a peer reached in user mode refuses.
     */
    fun revealed(): SubscriptionQueries
}

/**
 * The queries of trusted code ([NodeQueryApi.trusted]): no tenant restricts them, so a state is read by its ref alone
 * ([SnapshotQueries]). [unbounded] lifts the in-process budget for a job that must read everything; [revealed] returns
 * the raw `DISPLAY` values the queries mask otherwise. Each keeps the other: `revealed().unbounded()` and
 * `unbounded().revealed()` are the same queries.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface TrustedQueries : QueryModels {
    override fun observing(listener: FreshnessListener): TrustedQueries

    /**
     * These queries without a budget: no list, page or count bound, exact counts; only the in-process timeout
     * (`wow.query.unbounded-timeout`) applies. For jobs that read a whole model, not for anything a request drives.
     */
    fun unbounded(): TrustedQueries

    /**
     * These queries returning the raw value of every `@Sensitive(DISPLAY)` field, which every other query masks: the
     * service's own read of a value it must use, asked in so many words, because the result of a trusted read often
     * goes straight into a response, where a default would leak the field the day it is marked `DISPLAY`. Every
     * `CONFIDENTIAL` value is still masked, and so is a state of an aggregate's history; a custom mask strategy is not
     * asked for a revealed value. A dataset's `DISPLAY` columns are revealed alike. Never hand these to a caller: a
     * caller's queries ([QueryApi.of]) have no such member.
     */
    fun revealed(): TrustedQueries
}

/**
 * The query operations of one model, each row decoded as [R]. A row a policy hides is never returned; a field the
 * schema masks is masked as on the public port, but for a `DISPLAY` field of revealing queries
 * ([TrustedQueries.revealed], [SubscriptionQueries.revealed]).
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface RowQueries<R : Any> {
    /** The first row [query] matches, or `null` when none does. */
    suspend fun single(query: SingleQuery): R?

    /**
     * The rows [query] matches, at most its limit; read whole within the query's timeout. One that names no limit
     * (`null`) reads up to the default list size of the budget, and is refused before its first row as
     * `wow.query.invalid` (`size-out-of-range`) when it matches more, rather than stopping unannounced at the default:
     * name a limit to read a part, or [stream] it to read every row of a large result.
     */
    fun list(query: ListQuery): Flow<R>

    /**
     * The rows [query] matches as a resumable stream: read in keyset chunks, each its own query under
     * the store's bulkhead, so no permit is held while the collector works, and bounded by neither the list size nor
     * the budget. Each row comes with its [position][Positioned.position]: the same query streamed again [after] it
     * goes on strictly after that row, on this node or another. A query whose sort cannot order a cursor streams as
     * [list] does, under its bounds, its rows without positions, and cannot be resumed ([after] is then
     * `wow.query.invalid`); such a query names its limit, or it is refused as `wow.query.invalid`
     * (`stream-not-resumable`) rather than stopping unannounced at the default list size.
     */
    fun stream(query: ListQuery, after: String? = null): Flow<Positioned<R>>

    /** One page of the rows [query] matches, with its total as [PagedQuery.total] asks. */
    suspend fun paged(query: PagedQuery): PagedList<R>

    /** One keyset page of the rows [query] matches, with the cursor of the next one. */
    suspend fun cursor(query: CursorQuery): CursorPage<R>

    /** How many rows [query] matches, bounded by its limit or the budget's count limit. */
    suspend fun count(query: CountQuery): CountResult

    /**
     * The groups of [query], each decoded as [groupType]: a class of its groups and metrics, or a `Map`. A query that
     * names both a sort and a limit is answered with its first groups; any other that has more groups than its limit,
     * [AggregationQuery.DEFAULT_LIMIT] when it names none, is refused before its first group as
     * `wow.query.too-many-groups`.
     *
     * Plain-field `sum`, `min`, and `max` metrics over an integer field answer as whole numbers (`Long`, or
     * `BigInteger` when past 64 bits; `null` when a group has no values, so callers should declare `Long?`).
     */
    fun <G : Any> aggregate(query: AggregationQuery, groupType: Class<G>): Flow<G>
}

/**
 * The queries of an aggregate's model, its rows typed, with the same queries returning the rows as stored.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface ModelQueries<R : Any> : RowQueries<R> {
    /** The aggregate type these queries read. */
    val type: AggregateType

    /**
     * The same queries with each row decoded as [rowType] rather than typed: for a projection, which leaves out
     * fields a typed row needs, or a reader that walks the record as stored ([ObjectNode]).
     */
    fun <T : Any> dynamic(rowType: Class<T>): RowQueries<T>
}

/**
 * The snapshot queries of an aggregate type: one row per aggregate, a [Snapshot] of its state [S], and the latest
 * state of an aggregate by its ref. A typed row reads the whole record: a query with a projection is refused, run it
 * through [dynamic].
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface SnapshotQueries<S : Any> : ModelQueries<Snapshot<S>> {
    /**
     * The latest committed state of the aggregate [ref] (its snapshot, else its log before the first one), as the
     * public port's state read reads it: `null` when there is none or the reader may not see it, alike, and for a
     * caller when [ref] is outside its tenant. Trusted code reads any tenant's.
     *
     * @throws IllegalArgumentException when [ref] is not an aggregate of [type].
     */
    suspend fun state(ref: AggregateRef): Snapshot<S>?

    /**
     * The committed state of the aggregate [ref] at version [minVersion] or later (read your writes,
     * [me.ahoo.wow.api.result.CommandResult.version] the version a command wrote): the latest state, its snapshot
     * caught up with its log when the snapshot lags; `null` when the reader may not see it.
     *
     * @throws MinVersionNotReachedException when the aggregate stays below [minVersion] through the read's wait
     * (`wow.query.state.min-version-wait`): the command has not committed yet.
     */
    suspend fun state(ref: AggregateRef, minVersion: Int): Snapshot<S>?
}

/**
 * The snapshot queries of a tenant's reader ([Queries]): a state is read by its aggregate id too, in the tenant the
 * queries read (the caller's, or the commit's).
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface TenantSnapshotQueries<S : Any> : SnapshotQueries<S> {
    /** The latest committed state of the aggregate [id] in the queries' tenant, as [state] of a ref reads it. */
    suspend fun state(id: String): Snapshot<S>?

    /** The committed state of the aggregate [id] at version [minVersion] or later, as [state] of a ref reads it. */
    suspend fun state(id: String, minVersion: Int): Snapshot<S>?
}

/**
 * The queries of a dataset, its rows decoded as [R]: a first-class subtype of [RowQueries] carrying the dataset's
 * [name] and allowing the same queries with each row decoded as another type ([dynamic]).
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface DatasetQueries<R : Any> : RowQueries<R> {
    /** The dataset these queries read. */
    val name: DatasetName

    /**
     * The same queries with each row decoded as [rowType] rather than [R]: for a projection, which leaves out
     * fields a typed row needs, or a reader that walks the row as stored ([ObjectNode]).
     */
    fun <T : Any> dynamic(rowType: Class<T>): DatasetQueries<T>
}

/**
 * The events queries of an aggregate type: one row per commit, an [EventStream].
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface EventQueries : ModelQueries<EventStream>

/** The snapshots of the aggregate whose state is [S], in the queries' tenant; see [Queries.snapshots]. */
inline fun <reified S : Any> Queries.snapshots(): TenantSnapshotQueries<S> = snapshots(S::class.java)

/** The snapshots of the aggregate whose state is [S], as trusted code; see [QueryModels.snapshots]. */
inline fun <reified S : Any> TrustedQueries.snapshots(): SnapshotQueries<S> = snapshots(S::class.java)

/** The rows of the dataset [name] decoded as [R]; see [QueryModels.datasets]. */
inline fun <reified R : Any> QueryModels.datasets(name: DatasetName): DatasetQueries<R> = datasets(name, R::class.java)

/** These dataset queries with each row decoded as [T]; see [DatasetQueries.dynamic]. */
inline fun <reified T : Any> DatasetQueries<*>.dynamic(): DatasetQueries<T> = dynamic(T::class.java)

/** These queries with each row decoded as [T]; see [ModelQueries.dynamic]. */
inline fun <reified T : Any> ModelQueries<*>.dynamic(): RowQueries<T> = dynamic(T::class.java)

/** The groups of [query] decoded as [G]; see [RowQueries.aggregate]. */
inline fun <reified G : Any> RowQueries<*>.aggregate(query: AggregationQuery): Flow<G> =
    aggregate(query, G::class.java)

/**
 * A state read that asked for at least [minVersion] of [ref] (read your writes) while the aggregate stayed at
 * [version], a state the reader may see, through the read's wait: the command whose version was asked for has not
 * committed yet. An aggregate with no commit, or one the reader may not see, is not found instead. The HTTP state
 * route answers it `409` [me.ahoo.wow.api.result.FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED] with the version, and
 * `Retry-After`, and the HTTP client reads that problem back as this exception. It is not a
 * [me.ahoo.wow.api.problem.WowProblemException]: it carries the [ref] and both versions, which a reader acts on, and
 * each boundary maps it to the problem once.
 */
class MinVersionNotReachedException(val ref: AggregateRef, val minVersion: Int, val version: Int) :
    RuntimeException("$ref is at version $version, not yet at $minVersion.")
