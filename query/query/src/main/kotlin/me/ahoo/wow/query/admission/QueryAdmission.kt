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

package me.ahoo.wow.query.admission

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterCapable
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.RewritableFilter
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.SortCapable
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.dataset.DatasetAccessSql
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.dataset.SourceGrant
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.mask.Drops
import me.ahoo.wow.query.memory.InMemoryFilters
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import me.ahoo.wow.query.memory.RecordScope
import me.ahoo.wow.query.observe.QueryAuditTrail
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.allows
import me.ahoo.wow.query.policy.authorizeOrThrow
import me.ahoo.wow.query.resolve.AggregationResolution
import me.ahoo.wow.query.resolve.QueryResolver
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelProfile
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.SnapshotQueryModelProfile
import me.ahoo.wow.query.schema.cursorUniqueKey
import me.ahoo.wow.query.schema.requireValid
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.toJavaDuration

/**
 * The one admission pipeline of an aggregate type's queries: it turns what a caller submitted into the
 * [AdmittedQuery] a [QueryBackend] may execute, in this fixed order:
 *
 * 0. the caller is refused when it is no service and carries a subject the framework reserves
 *    ([QueryTargets.checkSubject]), before anything runs with it; the entry is accepted by the
 *    [entry policy][QueryEntryPolicy], the caller is authorized to read the model
 *    ([ReadAuthorizer], before anything of the query is judged or the schema loads), and the submitted query plus the
 *    caller's scope fit the entry's budget;
 * 1. the [QueryFilter]s rewrite the query, in order;
 * 2. the caller's [scope][QueryCaller.scope] and every [QueryPolicy] restriction are appended,
 *    after all rewrites, so no filter can see or remove any of them;
 * 3. the model's [default scope][QueryModelProfile.defaultScope] is appended, judged on the query steps 1 and 2
 *    produced: a snapshot query already carrying any deletion scope, a policy's included, keeps it;
 * 4. to 6. the [operation][QueryOperation] finishes the query (a cursor's unique tie-breaker sort, a count's limit),
 *    then it is validated, normalized and resolved ([Trusted]).
 *
 * The caller's entry and scope come from the explicit [QueryCaller]. The admitted
 * query carries the execution timeout the entry's budget gives. Every rejection is thrown.
 *
 * [admitRecord] runs step 0 (without a budget), 2 and 3 for a record read without a backend query (a state point read).
 *
 * Code that drives a backend directly and owns governance itself (backend conformance tests, tools, benchmarks)
 * admits through [Trusted] instead, whose name says it skips steps 0 to 3.
 */
@InternalWowApi
class QueryAdmission @InternalWowApi constructor(
    private val aggregateType: AggregateType,
    filters: List<QueryFilter> = emptyList(),
    policies: List<QueryPolicy> = emptyList(),
    private val entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
    /** Who may read the model at all ([ReadAuthorizer]): asked once per query, before anything is read. */
    private val authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    /** The model the queries read, which [authorizer] is told. */
    private val model: QueryModel = QueryModel.SNAPSHOT,
) {
    /** Where a read of [model] tells what its masks leave out, naming the model and [aggregateType]. */
    private val drops: Drops = Drops("the $model model of $aggregateType", writer = false)

    private val filters = filters.sortedBy(QueryFilter::order)
    private val policies = policies.sortedBy(QueryPolicy::order)

    /**
     * Asks [authorizer] whether [caller] may read the model's descriptor ([QueryType.DESCRIBE]), from its entry; a
     * refusal is thrown as its problem, before the schema loads.
     */
    internal suspend fun authorizeDescribe(caller: QueryCaller) {
        authorize(QueryType.DESCRIBE, caller)
    }

    /**
     * Whether [authorizer] allows [caller] to read the model's descriptor ([QueryType.DESCRIBE]), from its entry,
     * after refusing a caller with a reserved subject.
     */
    internal suspend fun allowsDescribe(caller: QueryCaller): Boolean {
        QueryTargets.checkSubject(caller)
        return authorizer.allows(caller) {
            ReadAction(aggregateType, model, QueryType.DESCRIBE, caller.entry, caller.vouched)
        }
    }

    /**
     * Asks [authorizer] whether [caller] may read a list of the model ([QueryType.LIST]), from its entry; a refusal
     * is thrown as its problem, before the schema loads (#7570).
     */
    internal suspend fun authorizeList(caller: QueryCaller) {
        authorize(QueryType.LIST, caller)
    }

    private suspend fun authorize(operation: QueryType, caller: QueryCaller) {
        QueryTargets.checkSubject(caller)
        authorizer.authorizeOrThrow(caller) {
            ReadAction(aggregateType, model, operation, caller.entry, caller.vouched)
        }
    }

    /**
     * Admits [query] for [operation] against [schema], under [caller]'s entry and scope. [freshness] is evaluated
     * once [schema] has loaded, so a storage whose schema load itself records an in-memory freshness signal (such as
     * an Elasticsearch rewrite owed for a newly mapped field, #10373) reports it from the very first query.
     */
    internal suspend fun <Q : RewritableFilter<Q>> admit(
        operation: QueryOperation<Q>,
        query: Q,
        caller: QueryCaller,
        schema: suspend () -> QueryModelSchema,
        trail: QueryAuditTrail? = null,
        freshness: () -> FreshnessSignal = { FreshnessSignal.UNKNOWN },
    ): AdmittedQuery<Q> {
        QueryTargets.checkSubject(caller)
        val entry = caller.entry
        authorizer.authorizeOrThrow(caller) {
            ReadAction(aggregateType, model, operation.queryType, entry, caller.vouched)
        }
        val budget = entryPolicy.budget(entry)
        budget?.let { operation.budget(it, query, caller.scope) }
        val model = schema()
        trail?.schema(model)
        fun context(current: Q) = QueryContext(current, aggregateType, model, operation.queryType, entry)
        val appended = mutableListOf<FilterExpression>()
        val rewritten = rewrite(query, ::context)
        val restricted = restrict(rewritten, caller, ::context, trail, appended)
        model.profile?.defaultScope(restricted.filter)?.let(appended::add)
        return operation.finish(rewritten, model, entry, appended, budget, freshness())
            .also { admitted -> budget?.let { requireIndexedSorts(it, query, admitted) } }
            .withTimeout(entryPolicy.timeout(entry)?.toJavaDuration())
    }

    /**
     * With [QueryBudget.unindexedSortExpensive] on an entry that refuses expensive operators, rejects a sort the caller
     * wrote ([submitted]) whose leading field the storage sorts without an index: an index leading with it, after the
     * tenant, reads the sort in its order and sorts only within each of its values. The default order of a query that
     * writes none, and the tie-breakers admission appends, are not the caller's, so they never count; a field whose
     * storage does not say ([me.ahoo.wow.query.schema.QueryFieldBinding.indexed] `null`) is never refused. An
     * aggregation's sort names its groups' and metrics' aliases, no record field, so it is never judged here: the
     * budget judges an aggregation's sort ([QueryBudget], a metric's sort is expensive) (#9810).
     */
    private fun requireIndexedSorts(budget: QueryBudget, submitted: Any, admitted: AdmittedQuery<*>) {
        if (!budget.unindexedSortExpensive || budget.allowExpensiveOperators || submitted is AggregationQuery) return
        val written = (submitted as? SortCapable)?.sort ?: return
        if (written.isEmpty()) return
        // The admitted query is the one submitted, resolved: it keeps the sort, which admission may only extend.
        val leading = (admitted.query as SortCapable).sort.first()
        val field = admitted.field(leading.field)
        requireValid(field.indexed != false) {
            QueryViolation.ExpensiveOperatorDisabled(
                budget.label,
                "unindexed sort on [${field.logicalField.path}]",
                location = "sort",
            )
        }
    }

    /**
     * Point-read admission of [record], the snapshot-shaped record of a state that [selection] chose (by id; a
     * tracing read also states its deletion scope), under [caller]'s entry and scope.
     *
     * Steps 2 and 3 run on a [QueryType.SINGLE] query of [selection], against [schema]'s profile (the snapshot profile
     * without one): the caller's scope and every [QueryPolicy] restriction are appended,
     * then the snapshot model's default scope. There is no submitted query to budget or rewrite, so the budget and
     * step 1 do not apply. The resulting filter is then admitted as trusted code's query of a record ([Trusted.single]
     * against [schema]'s in-memory form, [recordSchema]): aliases replaced, validated, normalized, relative time
     * resolved to its range, and evaluated on [record] by the same code the in-memory backend runs ([InMemoryFilters]),
     * so a policy admits the same rows on a point read as on a query. Resolution refuses everything the evaluation
     * cannot run (a full-text search, which the in-memory facts do not grant; a field the schema does not know; a value
     * its type refuses; an element's field outside its `ELEMENT_MATCH`), and relative time is lowered to a range
     * first: a refused restriction fails closed, the record hidden, and a failure past resolution is a defect, not a
     * policy's answer.
     *
     * Returns [record], or `null` when the caller may not read it. The record returned is masked by [schema]'s response
     * masks ([maskRecord]).
     */
    @InternalWowApi
    suspend fun admitRecord(
        selection: FilterExpression,
        record: ObjectNode,
        schema: QueryModelSchema,
        caller: QueryCaller,
    ): ObjectNode? =
        record.takeIf(recordFilter(selection, schema, caller))?.let {
            schema.maskRecord(it, caller.revealsDisplay, drops)
        }

    /** The in-memory condition [admitRecord] evaluates on the record [selection] chooses. */
    private suspend fun recordFilter(
        selection: FilterExpression,
        schema: QueryModelSchema,
        caller: QueryCaller,
    ): (ObjectNode) -> Boolean {
        val entry = caller.entry
        val profile = schema.profile ?: SnapshotQueryModelProfile
        fun context(current: SingleQuery): QueryContext<SingleQuery> =
            QueryContext(current, aggregateType, schema, QueryType.SINGLE, entry)
        val appended = mutableListOf<FilterExpression>()
        val restricted = restrict(SingleQuery(selection), caller, ::context, null, appended)
        appended += profile.defaultScope(restricted.filter)
        val admitted = try {
            Trusted.single(SingleQuery(selection), recordSchema(schema), entry, appended)
        } catch (_: QuerySchemaValidationException) {
            return { false }
        }
        val evaluation = InMemoryFilters(admitted)
        return { record -> evaluation.matches(admitted.query.filter, RecordScope(record)) }
    }

    /**
     * [schema] over the in-memory storage's facts: a record of its model as it is read, each logical path its own
     * physical path, with every operator the in-memory backend grants. Compiled once per schema.
     */
    private suspend fun recordSchema(schema: QueryModelSchema): QueryModelSchema {
        recordSchema?.takeIf { it.first === schema }?.let { return it.second }
        val compiled = InMemoryQueryStorageAdapter.facts(schema.definition)
            .compile(schema.model, schema.definition, schema.profile)
        recordSchema = schema to compiled
        return compiled
    }

    @Volatile
    private var recordSchema: Pair<QueryModelSchema, QueryModelSchema>? = null

    /** Step 1: the [QueryFilter]s in order, each seeing the query the previous one produced. */
    private suspend fun <Q : RewritableFilter<Q>> rewrite(query: Q, context: (Q) -> QueryContext<Q>): Q =
        filters.fold(query) { current, filter -> filter.prepare(context(current)) }

    /**
     * Step 2: the caller's scope, then every policy's restriction of the scoped query,
     * appended. Each condition admission appends is recorded in [appended], so validation treats it as trusted.
     */
    private suspend fun <Q : RewritableFilter<Q>> restrict(
        query: Q,
        caller: QueryCaller,
        context: (Q) -> QueryContext<Q>,
        trail: QueryAuditTrail?,
        appended: MutableList<FilterExpression>,
    ): Q {
        val callerScope = caller.scope.also(appended::add)
        val scoped = query.restrict(callerScope)
        if (policies.isEmpty()) {
            return scoped
        }
        val policyContext = context(scoped)
        val combined = policies.fold<QueryPolicy, FilterExpression>(MatchAllFilter) { combined, policy ->
            val restriction = policy.evaluate(caller, policyContext)
            appended += restriction
            if (restriction !== MatchAllFilter) trail?.policy(policy)
            combined.restrict(restriction)
        }
        return scoped.restrict(combined)
    }

    private val <Q : RewritableFilter<Q>> Q.filter: FilterExpression
        get() = when (this) {
            is FilterExpression -> this
            is FilterCapable<*> -> filter
        }

    private fun <Q : RewritableFilter<Q>> Q.restrict(restriction: FilterExpression): Q =
        if (restriction === MatchAllFilter) this else appendFilter(restriction)

    /**
     * Admission steps 4 to 6 alone, for code that drives a [QueryBackend] directly and owns governance itself:
     * backend conformance tests, tools and benchmarks. Field aliases are replaced by their canonical fields, the
     * operation finishes the query (a cursor's unique tie-breaker sort), and the query is validated against the
     * schema, normalized and resolved. Normalization resolves relative time against one server `now` per admitted
     * query, encoded as each field stores time, lowers derived operators and simplifies logical nodes. Resolution
     * rebuilds every field-carrying node as a fresh instance and registers its [ResolvedField].
     *
     * **No governance runs here**: no entry budget or gate, no [QueryFilter], no caller scope, no [QueryPolicy] and
     * no model default scope; the query runs with the [timeout][AdmittedQuery.timeout] it is given, none by default,
     * and a count with its own limit. The caller gets exactly the query it wrote, validated, normalized and resolved.
     * A query from anyone but trusted code goes through a [QueryAdmission] instance, as the gateway does.
     */
    @InternalWowApi
    object Trusted {
        @JvmStatic
        @JvmOverloads
        fun single(query: SingleQuery, schema: QueryModelSchema, entry: QueryEntry = QueryEntry.IN_PROCESS) =
            resolve(schema, entry, emptyList(), trustedSources = true) { single(query) }

        @JvmStatic
        @JvmOverloads
        fun list(query: ListQuery, schema: QueryModelSchema, entry: QueryEntry = QueryEntry.IN_PROCESS) =
            resolve(schema, entry, emptyList(), trustedSources = true) { list(query) }

        @JvmStatic
        @JvmOverloads
        fun paged(query: PagedQuery, schema: QueryModelSchema, entry: QueryEntry = QueryEntry.IN_PROCESS) =
            resolve(schema, entry, emptyList(), trustedSources = true) { paged(query) }

        /**
         * Appends the model's unique key ([QueryModelProfile.cursorUniqueKey]: a snapshot's tenant, then its
         * aggregate id) as the tie-breaker sort before resolving.
         */
        @JvmStatic
        @JvmOverloads
        fun cursor(query: CursorQuery, schema: QueryModelSchema, entry: QueryEntry = QueryEntry.IN_PROCESS) =
            resolve(schema, entry, emptyList(), trustedSources = true) {
                cursor(
                    query.withCanonicalSort(schema),
                    schema.cursorUniqueKey(),
                    query.size ?: QueryGateway.DEFAULT_STREAM_CHUNK_SIZE,
                )
            }

        /** A count with the query's own limit; `null` counts exactly. */
        @JvmStatic
        @JvmOverloads
        fun count(query: CountQuery, schema: QueryModelSchema, entry: QueryEntry = QueryEntry.IN_PROCESS) =
            resolve(schema, entry, emptyList(), trustedSources = true) { count(query, query.limit) }

        /** Resolves every relative time of the aggregation's filters against [now], one moment for all of them. */
        @JvmStatic
        @JvmOverloads
        fun aggregate(
            query: AggregationQuery,
            schema: QueryModelSchema,
            entry: QueryEntry = QueryEntry.IN_PROCESS,
            now: Instant = Instant.now(),
        ) = resolve(schema, entry, emptyList(), now, trustedSources = true) {
            AggregationResolution(this).aggregate(query)
        }

        internal fun single(
            query: SingleQuery,
            schema: QueryModelSchema,
            entry: QueryEntry,
            trusted: Collection<FilterExpression>,
            freshness: FreshnessSignal = FreshnessSignal.UNKNOWN,
        ): AdmittedQuery<SingleQuery> = resolve(schema, entry, trusted, freshness = freshness) { single(query) }

        internal fun list(
            query: ListQuery,
            schema: QueryModelSchema,
            entry: QueryEntry,
            trusted: Collection<FilterExpression>,
            freshness: FreshnessSignal = FreshnessSignal.UNKNOWN,
        ): AdmittedQuery<ListQuery> = resolve(schema, entry, trusted, freshness = freshness) { list(query) }

        internal fun paged(
            query: PagedQuery,
            schema: QueryModelSchema,
            entry: QueryEntry,
            trusted: Collection<FilterExpression>,
            freshness: FreshnessSignal = FreshnessSignal.UNKNOWN,
        ): AdmittedQuery<PagedQuery> = resolve(schema, entry, trusted, freshness = freshness) { paged(query) }

        internal fun cursor(
            query: CursorQuery,
            schema: QueryModelSchema,
            entry: QueryEntry,
            trusted: Collection<FilterExpression>,
            size: Int,
            freshness: FreshnessSignal = FreshnessSignal.UNKNOWN,
        ): AdmittedQuery<CursorQuery> = resolve(schema, entry, trusted, freshness = freshness) {
            cursor(query.withCanonicalSort(schema), schema.cursorUniqueKey(), size)
        }

        internal fun count(
            query: CountQuery,
            schema: QueryModelSchema,
            entry: QueryEntry,
            trusted: Collection<FilterExpression>,
            limit: Int?,
            freshness: FreshnessSignal = FreshnessSignal.UNKNOWN,
        ): AdmittedQuery<CountQuery> = resolve(schema, entry, trusted, freshness = freshness) { count(query, limit) }

        internal fun aggregate(
            query: AggregationQuery,
            schema: QueryModelSchema,
            entry: QueryEntry,
            trusted: Collection<FilterExpression>,
            freshness: FreshnessSignal = FreshnessSignal.UNKNOWN,
        ): AdmittedQuery<AggregationQuery> =
            resolve(schema, entry, trusted, Instant.now(), freshness = freshness) {
                AggregationResolution(this).aggregate(query)
            }

        private inline fun <Q : Any> resolve(
            schema: QueryModelSchema,
            entry: QueryEntry,
            trusted: Collection<FilterExpression>,
            now: Instant = Instant.now(),
            trustedSources: Boolean = false,
            freshness: FreshnessSignal = FreshnessSignal.UNKNOWN,
            resolve: QueryResolver.() -> Q,
        ): AdmittedQuery<Q> {
            val resolver = QueryResolver(schema, now, trusted)
            val query = resolver.resolve()
            val grants = grantsOf(schema, resolver.trustedFilter, trustedSources)
            return AdmittedQuery(
                query,
                schema,
                entry,
                resolver.fields,
                AtomicReference(freshness),
                clientFilter = resolver.clientFilter,
                trustedFilter = resolver.trustedFilter,
                sourceGrants = grants,
            )
        }

        /**
         * Derives explicit [SourceGrant] decisions for governed dataset sources:
         * - trusted entry points ([Trusted]) explicitly grant [SourceGrant.Trusted] to every active source;
         * - governed admission derives grants strictly from policy-appended restrictions (or [SourceGrant.Denied] when
         *   a trusted policy simplified the entire trusted filter to [MatchNoneFilter]); any source omitted from
         *   policies has no grant and fails closed at [AdmittedQuery.grantOf].
         */
        private fun grantsOf(
            schema: QueryModelSchema,
            trustedFilter: FilterExpression,
            trustedSources: Boolean,
        ): Map<String, SourceGrant> {
            val dataset = (schema.profile as? DatasetQueryModelProfile)?.dataset ?: return emptyMap()
            val active = dataset.scope.accessSources.filter { it.mode != DatasetJoinAccessMode.REFERENCE_ONLY }
            if (active.isEmpty()) return emptyMap()
            if (trustedSources) {
                return active.associate { it.alias to SourceGrant.Trusted }
            }
            if (trustedFilter === MatchNoneFilter) {
                return active.associate { it.alias to SourceGrant.Denied }
            }
            val (byAlias, _) = DatasetAccessSql.extractSourceRestrictions(trustedFilter)
            return byAlias.mapValues { (_, predicate) -> SourceGrant.of(predicate) }
        }

        /** The cursor's sort with aliases replaced, so the identity tie-breaker is found under any name. */
        private fun CursorQuery.withCanonicalSort(schema: QueryModelSchema): CursorQuery =
            if (!schema.hasAliases) {
                this
            } else {
                CursorQuery(
                    filter,
                    projection,
                    sort.map { it.copy(field = schema.definition.canonical(it.field)) },
                    size,
                    cursor
                )
            }
    }
}

/**
 * One gateway operation as [QueryAdmission] runs it: its [queryType], the entry budget of step 0 and the finishing
 * steps 4 to 6, which read the budget for a count's limit.
 */
internal class QueryOperation<Q : RewritableFilter<Q>> private constructor(
    val queryType: QueryType,
    private val budget: QueryBudget.(Q, FilterExpression) -> Unit,
    private val finish:
    (Q, QueryModelSchema, QueryEntry, Collection<FilterExpression>, QueryBudget?, FreshnessSignal) -> AdmittedQuery<Q>,
) {
    internal fun budget(budget: QueryBudget, query: Q, scope: FilterExpression) = budget.budget(query, scope)

    internal fun finish(
        query: Q,
        schema: QueryModelSchema,
        entry: QueryEntry,
        trusted: Collection<FilterExpression>,
        budget: QueryBudget?,
        freshness: FreshnessSignal,
    ): AdmittedQuery<Q> = finish.invoke(query, schema, entry, trusted, budget, freshness)

    override fun toString(): String = "QueryOperation($queryType)"

    companion object {
        @JvmField
        val SINGLE = QueryOperation<SingleQuery>(QueryType.SINGLE, QueryBudget::check) {
                query, schema, entry, trusted, _, freshness ->
            QueryAdmission.Trusted.single(query, schema, entry, trusted, freshness)
        }

        @JvmField
        val LIST = QueryOperation<ListQuery>(QueryType.LIST, QueryBudget::check) {
                query, schema, entry, trusted, _, freshness ->
            QueryAdmission.Trusted.list(query, schema, entry, trusted, freshness)
        }

        @JvmField
        val PAGED = QueryOperation<PagedQuery>(QueryType.PAGED, QueryBudget::check) {
                query, schema, entry, trusted, _, freshness ->
            QueryAdmission.Trusted.paged(query, schema, entry, trusted, freshness)
        }

        /**
         * A cursor page of the size the query names, which its entry fills in from its default list size when the
         * caller names none ([QueryBudget.cursorDefault]). One that reaches the gateway without either pages by the
         * budget's page limit, else by a stream chunk ([QueryGateway.DEFAULT_STREAM_CHUNK_SIZE]).
         */
        @JvmField
        val CURSOR = QueryOperation<CursorQuery>(QueryType.CURSOR, QueryBudget::check) {
                query, schema, entry, trusted, budget, freshness ->
            val size = query.size ?: budget?.cursorDefault(0) ?: QueryGateway.DEFAULT_STREAM_CHUNK_SIZE
            QueryAdmission.Trusted.cursor(query, schema, entry, trusted, size, freshness)
        }

        /**
         * A list streamed as keyset chunks: a cursor query of the chunk size, admitted as a cursor (its
         * unique tie-breaker appended) under the stream's budget, and observed as a list.
         */
        @JvmField
        val STREAM = QueryOperation<CursorQuery>(QueryType.LIST, QueryBudget::checkStream) {
                query, schema, entry, trusted, _, freshness ->
            QueryAdmission.Trusted.cursor(query, schema, entry, trusted, checkNotNull(query.size), freshness)
        }

        /** An unbudgeted entry counts as the query asks, exactly without a limit; a budgeted one at most its limit. */
        @JvmField
        val COUNT = QueryOperation<CountQuery>(QueryType.COUNT, QueryBudget::check) {
                query, schema, entry, trusted, budget, freshness ->
            QueryAdmission.Trusted.count(
                query,
                schema,
                entry,
                trusted,
                budget?.countLimit(query) ?: query.limit,
                freshness,
            )
        }

        @JvmField
        val AGGREGATION = QueryOperation<AggregationQuery>(QueryType.AGGREGATION, QueryBudget::check) {
                query, schema, entry, trusted, _, freshness ->
            QueryAdmission.Trusted.aggregate(query, schema, entry, trusted, freshness)
        }
    }
}
