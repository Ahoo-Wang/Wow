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

package me.ahoo.wow.query

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedList
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.RewritableFilter
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.admission.QueryOperation
import me.ahoo.wow.query.admission.maskRecord
import me.ahoo.wow.query.admission.unwrapFreshness
import me.ahoo.wow.query.admission.unwrapRebuilding
import me.ahoo.wow.query.backend.PositionedRecord
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.chunks
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.backend.streamsByKeyset
import me.ahoo.wow.query.cache.QueryCountCache
import me.ahoo.wow.query.descriptor.ConstraintDescriptor
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.mask.Drops
import me.ahoo.wow.query.mask.MaskedPaths
import me.ahoo.wow.query.mask.SchemaMasker
import me.ahoo.wow.query.observe.QueryAuditTrail
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.observe.audits
import me.ahoo.wow.query.observe.finished
import me.ahoo.wow.query.observe.started
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.describe
import me.ahoo.wow.query.schema.withConstraints
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.observe
import tools.jackson.databind.node.ObjectNode

/**
 * The result of a bounded list query ([QueryGateway.listResult]): the matching records up to the query's limit
 * (the entry's default when absent), and whether more records matched than were returned.
 */
@InternalWowApi
data class ListResult(val list: List<ObjectNode>, val limited: Boolean)

/**
 * The queries of one aggregate type's read model, each run for an explicit [QueryCaller]: admitted
 * ([QueryAdmission]), executed on the backend's four primitives (`BackendQueries.kt`) within the timeout the caller's
 * budget gives, and observed. Records are JSON trees as the model stores them; a caller that wants a type reads them
 * with `WowJson`.
 *
 * Internal to Wow: its descriptor and record schema are Wow's own types (#7030).
 */
@InternalWowApi
interface QueryGateway {
    /** The read model this gateway serves (snapshot, events, or dataset). */
    val ref: QueryModelRef

    /** The entry policy this gateway admits every query under: the one source of each entry's budget. */
    val entryPolicy: QueryEntryPolicy

    /** The first record [query] matches, or `null` when none does. */
    suspend fun single(query: SingleQuery, caller: QueryCaller): ObjectNode?

    /** The records [query] matches, streamed. */
    fun list(query: ListQuery, caller: QueryCaller): Flow<ObjectNode>

    /**
     * The records [query] matches, up to its limit, with whether more records matched than were returned
     * ([ListResult.limited]). Admission checks [query]'s own limit before any look-ahead row is asked of the backend.
     */
    suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult

    /**
     * Whether [query] streams as a resumable stream ([stream]): its model's storage pages by keyset and
     * its sort, with the model's unique key appended, orders a cursor. A list that does not is streamed by [list].
     *
     * [caller] is authorized for [QueryType.LIST] before the schema loads, so a refused caller learns nothing of the
     * model's fields (#7570).
     */
    suspend fun resumes(query: ListQuery, caller: QueryCaller): Boolean = false

    /**
     * The records [query] matches as a resumable stream: keyset chunks of [chunkSize] records read one
     * after the other, each record with the cursor token of its position, from strictly after the position [after]
     * names when given. [after] is a token of this model and effective sort (a stream's or a `cursor` query's); any
     * other is `wow.query.invalid`. The query is admitted like a `cursor` query, so a stream resumed with the same
     * query from another node or after a restart reads on from the same place, under its caller's scope again; at most
     * [query]'s limit records are read (`null`: all of them), and its budget bounds neither the limit nor the chunks.
     * Each chunk runs within the query's timeout and under one bulkhead permit, given back before its records are
     * emitted. Chunks are not one snapshot: see [chunks]. Two records that share a cursor position, as when a dataset's
     * identity is not unique to each record, fail the stream with a
     * [QueryExecutionException][me.ahoo.wow.query.error.QueryExecutionException] before any record of their chunk is
     * emitted. Only for a query [resumes].
     */
    fun stream(
        query: ListQuery,
        caller: QueryCaller,
        after: String? = null,
        chunkSize: Int = DEFAULT_STREAM_CHUNK_SIZE,
    ): Flow<PositionedRecord> = flow {
        throw QueryViolation.StorageUnsupported("resumable streams").rejection()
    }

    /** One page of the records [query] matches, with its total as [PagedQuery.total] asks. */
    suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode>

    /**
     * One keyset page of the records [query] matches, with the cursor of the next one. A page that reads two records
     * sharing a cursor position, as when a dataset's identity is not unique to each record, fails with a
     * [QueryExecutionException][me.ahoo.wow.query.error.QueryExecutionException]: the next page would skip one of them.
     */
    suspend fun cursor(query: CursorQuery, caller: QueryCaller): CursorPage<ObjectNode>

    /** How many records [query] matches, bounded by its limit or its budget's. */
    suspend fun count(query: CountQuery, caller: QueryCaller): CountResult

    /** The groups of [query], streamed. */
    fun aggregate(query: AggregationQuery, caller: QueryCaller): Flow<ObjectNode>

    /**
     * How this model can be queried on [entry] (the `GET` of the query route): the capability
     * descriptor of the schema this gateway admits against, under the budget [entryPolicy] gives [entry].
     * [defaultListSize] is the list size the entry's adapter applies when a list query sends none, or `null`. Its
     * [version][QueryModelDescriptor.version] is the route's `ETag`.
     *
     * [caller] is asked about first, as a query's is: the [ReadAuthorizer] is told a
     * [DESCRIBE][me.ahoo.wow.query.filter.QueryType.DESCRIBE] read from [QueryCaller.entry], and a caller refused it sees
     * neither the model's fields nor its budget. Trusted in-process code, which describes with no caller, is
     * not asked.
     */
    suspend fun describe(entry: QueryEntry, caller: QueryCaller, defaultListSize: Int? = null): QueryModelDescriptor

    /**
     * Whether [caller] is authorized to read this model's descriptor ([QueryType.DESCRIBE]): checks the caller's
     * subject and asks the [ReadAuthorizer], without loading the schema. A refusal nobody decided, as while the
     * authorizer is down, is thrown under its code and not answered as `false`.
     */
    suspend fun allowsDescribe(caller: QueryCaller): Boolean = true

    /**
     * The single-aggregate visibility check of the policy chain: [record], the snapshot-shaped record of
     * one aggregate a point read chose by [selection] (a state read by id, its version or its trace, or the aggregate
     * of an events query), as [caller] may read it: admitted by the same caller scope and [QueryPolicy] restrictions
     * and the model's default scope as a query, evaluated in memory, and masked; null when the
     * caller may not read it, so a row a query hides is hidden from a read by id too. A gateway without policies
     * admits every record.
     */
    suspend fun admitRecord(selection: FilterExpression, record: ObjectNode, caller: QueryCaller): ObjectNode? = record

    /**
     * [record], the snapshot-shaped record of one aggregate, masked as this model's records are for [caller], its
     * `DISPLAY` values raw for one that reveals them ([QueryCaller.revealsDisplay]), and admitted by no policy: a state
     * of the history of an aggregate [admitRecord] admitted for [caller], read as the aggregate is now.
     */
    suspend fun maskRecord(record: ObjectNode, caller: QueryCaller): ObjectNode = record

    /**
     * The schema [admitRecord] and [maskRecord] mask a record by, whose masked fields a state read's audit names
     * ([me.ahoo.wow.query.observe.QueryAudit.maskedFields]); null for a gateway that masks none.
     */
    suspend fun recordSchema(): QueryModelSchema? = null

    /** Current [FreshnessSignal] for answers of this model (reads sampled state in memory only). */
    fun freshness(): FreshnessSignal

    /** Refreshes and returns the [FreshnessSignal] for this model (used for descriptors). */
    suspend fun checkFreshness(): FreshnessSignal

    @InternalWowApi
    companion object {
        /** The records a [stream] reads per chunk by default. */
        const val DEFAULT_STREAM_CHUNK_SIZE: Int = 500
    }
}

/**
 * The [QueryGateway] over one [backend]: [schemaProvider] supplies the schema every query is admitted against,
 * [filters] and [policies] run at admission steps 1 and 2, and [observer] sees every outcome. One instance serves
 * every caller.
 *
 * With [counts], the counts and paged totals are cached ([QueryCountCache]): admitted as ever, then
 * served from the cache while the type's snapshot write checkpoint holds; a query served so ends its observation with
 * the outcome [ObservedOutcome.CACHED]. A cache is keyed by aggregate type, not by model: give each model's
 * gateways a cache of their own.
 *
 * Each record a backend returns is masked by the schema's response masks; with [records], it is read by [records]
 * instead (the `events` model reads each event as its aggregate reads it now and masks it by its own schema).
 * [constraints] are rules its [policies] add to the schema's, which [describe] lists after the schema's own (the
 * `events` model's [AGGREGATE_REQUIRED][me.ahoo.wow.query.events.UnpinnedEventsPolicy.AGGREGATE_REQUIRED]).
 * [model] is the model it serves, which its observer is told of each query.
 */
@InternalWowApi
class DefaultQueryGateway(
    override val ref: QueryModelRef,
    private val backend: QueryBackend,
    private val schemaProvider: QueryModelSchemaProvider,
    filters: List<QueryFilter> = emptyList(),
    policies: List<QueryPolicy> = emptyList(),
    private val observer: QueryObserver = QueryObserver.NONE,
    override val entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
    private val counts: QueryCountCache? = null,
    private val records: QueryRecordReader? = null,
    private val constraints: List<ConstraintDescriptor> = emptyList(),
    /** Who may read the model at all ([ReadAuthorizer]): asked once per query, before anything is read. */
    authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    /**
     * The refusal of a query while the model cannot be queried now, or null while it can: asked of each query once it
     * is admitted, which is then answered `wow.query.dataset-unavailable` ([QueryDatasetUnavailableException]).
     */
    private val unavailable: () -> QueryDatasetUnavailableException? = { null },
    /**
     * The masked fields of a response to the caller of the query under way, asked once it is admitted and only for its
     * audit: the schema's own, and for a dataset under a policy those the policy keeps from the caller too.
     */
    private val maskedPaths: suspend (QueryModelSchema) -> MaskedPaths = { MaskedPaths.of(it) },
    /** Sampled freshness signal for this model; defaults to [FreshnessSignal.UNKNOWN], never silently current. */
    private val freshness: () -> FreshnessSignal = { FreshnessSignal.UNKNOWN },
) : QueryGateway {
    private val admission = QueryAdmission(ref, filters, policies, entryPolicy, authorizer)

    /** Where a read of the model tells what its masks leave out, naming its model and target. */
    private val drops = Drops("the ${ref.model} model of $ref", writer = false)

    override suspend fun single(query: SingleQuery, caller: QueryCaller): ObjectNode? =
        run(QueryOperation.SINGLE, query, caller, rows = { if (it == null) 0 else 1 }) { admitted, _, trail ->
            backend.single(admitted)?.let(admitted.reader(caller, trail))
        }

    override fun list(query: ListQuery, caller: QueryCaller): Flow<ObjectNode> =
        stream(QueryOperation.LIST, query, caller) { admitted, trail ->
            backend.list(admitted).map(admitted.reader(caller, trail))
        }

    override suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult =
        run(QueryOperation.LIST, query, caller, rows = { it.list.size.toLong() }) { admitted, _, trail ->
            val limit = admitted.query.limit
            val reader = admitted.reader(caller, trail)
            if (limit == null) {
                ListResult(backend.list(admitted).map(reader).toList(), limited = false)
            } else {
                val probeLimit = if (limit == Int.MAX_VALUE) limit else limit + 1
                val probe = if (probeLimit == limit) {
                    admitted
                } else {
                    admitted.withQuery(
                        ListQuery(admitted.query.filter, admitted.query.projection, admitted.query.sort, probeLimit),
                    )
                }
                val rows = backend.list(probe).take(probeLimit).toList()
                val limited = rows.size > limit
                ListResult((if (limited) rows.take(limit) else rows).map(reader), limited)
            }
        }

    override suspend fun resumes(query: ListQuery, caller: QueryCaller): Boolean {
        admission.authorizeList(caller)
        return schemaProvider.schema().streamsByKeyset(query.sort)
    }

    override fun stream(
        query: ListQuery,
        caller: QueryCaller,
        after: String?,
        chunkSize: Int,
    ): Flow<PositionedRecord> {
        val chunks = CursorQuery(query.filter, query.projection, query.sort, chunkSize, after)
        // Observed as a list, so its audit's shape is the list's it streams.
        return stream(QueryOperation.STREAM, chunks, caller, audited = query) { admitted, trail ->
            val reader = admitted.reader(caller, trail)
            backend.chunks(admitted, query.limit).map { PositionedRecord(reader(it.record), it.position) }
        }
    }

    override suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode> =
        run(QueryOperation.PAGED, query, caller, rows = { it.list.size.toLong() }) { admitted, observation, trail ->
            val page = page(admitted, caller, observation)
            page.copy(list = page.list.map(admitted.reader(caller, trail)))
        }

    override suspend fun cursor(query: CursorQuery, caller: QueryCaller): CursorPage<ObjectNode> =
        run(QueryOperation.CURSOR, query, caller, rows = { it.list.size.toLong() }) { admitted, _, trail ->
            val page = backend.cursor(admitted)
            page.copy(list = page.list.map(admitted.reader(caller, trail)))
        }

    override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
        run(QueryOperation.COUNT, query, caller, rows = { 1 }) { admitted, observation, _ ->
            val count = admitted.query
            counted(count.filter, count.limit, caller, observation) { backend.countBounded(admitted) }
        }

    override fun aggregate(query: AggregationQuery, caller: QueryCaller): Flow<ObjectNode> =
        stream(QueryOperation.AGGREGATION, query, caller) { admitted, _ ->
            backend.aggregate(admitted, entryPolicy.budget(admitted.entry))
        }

    override suspend fun admitRecord(selection: FilterExpression, record: ObjectNode, caller: QueryCaller): ObjectNode? =
        admission.admitRecord(selection, record, schemaProvider.schema(), caller)

    override suspend fun maskRecord(record: ObjectNode, caller: QueryCaller): ObjectNode =
        schemaProvider.schema().maskRecord(record, caller.revealsDisplay, drops)

    override suspend fun recordSchema(): QueryModelSchema = schemaProvider.schema()

    override fun freshness(): FreshnessSignal {
        val signal = queryFreshness()
        return if (backend.unwrapRebuilding()?.isRebuilding() == true) {
            signal.merge(FreshnessSignal.REBUILDING)
        } else {
            signal
        }
    }

    override suspend fun checkFreshness(): FreshnessSignal {
        val schema = schemaProvider.schema()
        val signal = queryFreshness()
        val aware = backend.unwrapRebuilding()
        val rebuilding = when {
            aware == null -> schema.rebuilding
            schema.provisional -> aware.checkRebuilding()
            else -> false
        }
        return if (rebuilding) signal.merge(FreshnessSignal.REBUILDING) else signal
    }

    /** Host sampled freshness merged with any in-memory signal the backend itself tracks (never suspends). */
    private fun queryFreshness(): FreshnessSignal {
        val base = freshness.invoke()
        return backend.unwrapFreshness()?.freshnessSignal()?.let(base::merge) ?: base
    }

    override suspend fun describe(entry: QueryEntry, caller: QueryCaller, defaultListSize: Int?): QueryModelDescriptor {
        admission.authorizeDescribe(caller)
        return describeUnchecked(entry, defaultListSize)
    }

    /** The descriptor [describe] answers on [entry], with no caller asked about. */
    internal suspend fun describeUnchecked(entry: QueryEntry, defaultListSize: Int?): QueryModelDescriptor =
        schemaProvider.schema().describe(entryPolicy.budget(entry), defaultListSize).withConstraints(constraints)

    override suspend fun allowsDescribe(caller: QueryCaller): Boolean = admission.allowsDescribe(caller)

    /**
     * Reads each backend record by [records], else masks it by the schema's response masks: every caller sees masked
     * values, but for the `DISPLAY` values of a [caller] that reveals them ([QueryCaller.revealsDisplay]). The masker is
     * chosen once per query. What a reader masks beyond the model's schema goes to the query's [trail].
     */
    private fun AdmittedQuery<*>.reader(caller: QueryCaller, trail: QueryAuditTrail?): (ObjectNode) -> ObjectNode {
        val reveals = caller.revealsDisplay
        records?.let { reader ->
            val met: (MaskedPaths) -> Unit = trail?.let { it::met } ?: NOWHERE
            return { reader.read(it, reveals, met) }
        }
        val masker = SchemaMasker.create(schema, reveals, drops) ?: return { it }
        return masker::mask
    }

    /**
     * One page of [admitted] with its total, which [counts] gives while it holds a valid count of the page's filter
     * and bound: the page's rows are then read without counting.
     */
    private suspend fun page(
        admitted: AdmittedQuery<PagedQuery>,
        caller: QueryCaller,
        observation: Observation,
    ): PagedList<ObjectNode> {
        val totalLimit = totalLimit(admitted.entry)
        val mode = admitted.query.total
        if (counts == null || !counts.options.pagedTotals || mode == TotalMode.NONE) {
            return backend.paged(admitted, totalLimit)
        }
        var counted: PagedList<ObjectNode>? = null
        val bound = if (mode == TotalMode.BOUNDED) totalLimit else null
        val total = counted(admitted.query.filter, bound, caller, observation) {
            val page = backend.paged(admitted, totalLimit)
            counted = page
            CountResult(checkNotNull(page.total), page.exact)
        }
        return counted ?: backend.paged(admitted, totalLimit, known = total)
    }

    /**
     * The count of [filter] bounded by [bound]: from [counts] while it holds a valid one and the backend reports no
     * in-memory rewrite freshness signal (so counts taken during a rewrite are never cached past its completion,
     * #10373), else [count]'s.
     */
    private suspend fun counted(
        filter: FilterExpression,
        bound: Int?,
        caller: QueryCaller,
        observation: Observation,
        count: suspend () -> CountResult,
    ): CountResult {
        val cache = counts ?: return count()
        if (backend.unwrapFreshness()?.freshnessSignal() != null) return count()
        val aggregate = ref.aggregate ?: return count()
        val cached = { observation.outcome(ObservedOutcome.CACHED) }
        return cache.count(aggregate, filter, bound, caller, cached, count)
    }

    /**
     * The bound of a [BOUNDED][me.ahoo.wow.api.query.TotalMode.BOUNDED] total on [entry]: its budget's count limit,
     * or the default limit for an entry without a budget.
     */
    private fun totalLimit(entry: QueryEntry): Int? {
        val budget = entryPolicy.budget(entry) ?: return QueryBudget.DEFAULT_COUNT_LIMIT
        return budget.totalLimit
    }

    /** Runs one single-valued query: admitted once, executed, and its outcome observed and audited. */
    @Suppress("TooGenericExceptionCaught") // Every failure is observed, then propagates.
    private suspend fun <Q : RewritableFilter<Q>, T> run(
        operation: QueryOperation<Q>,
        query: Q,
        caller: QueryCaller,
        rows: (T) -> Long,
        execute: suspend (AdmittedQuery<Q>, Observation, QueryAuditTrail?) -> T,
    ): T {
        val observation = observer.started(ref, operation.queryType)
        return observation.observe {
            val trail = trail(operation.queryType, query, caller)
            try {
                val admitted = admission.admit(
                    operation,
                    query,
                    caller,
                    schemaProvider::schema,
                    trail,
                    ::queryFreshness,
                )
                trail?.admitted(admitted.query, maskedPaths(admitted.schema))
                refuseUnavailable()
                execute(admitted, observation, trail).also { result ->
                    currentCoroutineContext()[RebuildingTracker]?.observe(admitted.freshness)
                    trail?.rows(rows(result))
                    finished(operation.queryType, trail, null)
                }
            } catch (error: Throwable) {
                finished(operation.queryType, trail, error)
                throw error
            }
        }
    }

    /**
     * Runs one streaming query: admitted when collected, executed, and its outcome observed and audited. Its audit
     * takes the shape of [audited], the query of the operation's query type ([QueryOperation.queryType]).
     */
    @Suppress("TooGenericExceptionCaught") // Every failure is observed, then propagates.
    private fun <Q : RewritableFilter<Q>, T> stream(
        operation: QueryOperation<Q>,
        query: Q,
        caller: QueryCaller,
        audited: Any = query,
        execute: (AdmittedQuery<Q>, QueryAuditTrail?) -> Flow<T>,
    ): Flow<T> = flow {
        // Its rows are emitted to the collector, so the observation times the stream without running it in its context.
        val observed = observer.started(ref, operation.queryType)
        val trail = trail(operation.queryType, audited, caller)
        try {
            val admitted = admission.admit(operation, query, caller, schemaProvider::schema, trail, ::queryFreshness)
            trail?.admitted(admitted.query, maskedPaths(admitted.schema))
            refuseUnavailable()
            var recordedFreshness = false
            execute(admitted, trail).collect { row ->
                if (!recordedFreshness) {
                    currentCoroutineContext()[RebuildingTracker]?.observe(admitted.freshness)
                    recordedFreshness = true
                }
                trail?.rows(1)
                emit(row)
            }
            if (!recordedFreshness) {
                currentCoroutineContext()[RebuildingTracker]?.observe(admitted.freshness)
            }
            finished(operation.queryType, trail, null)
        } catch (error: Throwable) {
            observed.failed(error)
            finished(operation.queryType, trail, error)
            throw error
        } finally {
            observed.end()
        }
    }

    /** Refuses a query admitted while the model is [unavailable], naming why. */
    private fun refuseUnavailable() {
        unavailable()?.let { throw it }
    }

    private fun trail(queryType: QueryType, query: Any, caller: QueryCaller): QueryAuditTrail? =
        if (observer.audits(caller)) QueryAuditTrail(ref, queryType, query, caller) else null

    private fun finished(queryType: QueryType, trail: QueryAuditTrail?, error: Throwable?) =
        observer.finished(ref, queryType, trail, error)
}

/**
 * How a gateway reads the records its backend returns, in place of the schema's response masks: a model whose records
 * the backend returns as stored and the gateway reads as the model shows them (the `events` model).
 * The record is the backend's own, fresh instance; the reader may change it in place and return it. [revealsDisplay]
 * says whether the query reveals `DISPLAY` values ([QueryCaller.revealsDisplay]), which the reader then returns raw.
 * The masked fields it met that the model's schema does not name (a scheduled command's) go to [met], for the audit.
 */
@InternalWowApi
fun interface QueryRecordReader {
    fun read(record: ObjectNode, revealsDisplay: Boolean, met: (MaskedPaths) -> Unit): ObjectNode
}

/** Where the masked fields a reader meets go when no audit takes them. */
private val NOWHERE: (MaskedPaths) -> Unit = {}

/** [block]'s answer, or `null` when the model's schema or its storage is unavailable now. */
internal inline fun <T> unlessUnavailable(block: () -> T): T? = try {
    block()
} catch (_: QueryDatasetUnavailableException) {
    null
} catch (_: QuerySchemaException) {
    null
} catch (_: QueryStorageUnavailableException) {
    null
} catch (_: StorageUnavailableException) {
    null
}
