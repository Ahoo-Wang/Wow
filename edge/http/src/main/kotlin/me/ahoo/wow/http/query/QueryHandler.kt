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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.api.wire.WowStreamEvents
import me.ahoo.wow.http.EntityTags
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.WowPaths
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.AcceptPolicy
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.entityTag
import me.ahoo.wow.http.handingOver
import me.ahoo.wow.http.jsonBytesResponse
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.problem.storageBusyRetryAfter
import me.ahoo.wow.http.receiveFirst
import me.ahoo.wow.http.requestContext
import me.ahoo.wow.http.revealedFor
import me.ahoo.wow.http.vouchedFor
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.admission.QueryTargetException
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.admission.withDefaultLimit
import me.ahoo.wow.query.admission.withDefaultSize
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.redacted
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyAndAwait
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Answers the query routes, one path for every model:
 *
 * - `POST /{context}/{aggregate}/{model}/query` runs the body's query on [target]'s model, as the caller the request
 *   authenticates as; with `Accept: text/event-stream`, a `list` streams its records as server-sent events
 *   (`event: row`), and a failure after the first record ends the stream with an `event: error` holding the problem;
 * - `GET` of the same path answers the model's capability descriptor, with its version as the `ETag`, and 304 when
 *   `If-None-Match` names it;
 * - `POST` and `GET /wow/dataset/{context}/{dataset}/query` do the same on a dataset, and
 *   `GET /wow/dataset` lists the datasets the caller sees.
 *
 * The caller is the request's [Caller] in the scope `Wow-Scope` names, if it names one, as [targets]
 * decide: only a caller that may act across scopes names one (403 `wow.auth.forbidden` otherwise); its
 * tenant is decided as for a command, its owner and space are the principal scope, on the HTTP entry. Such a
 * caller may also name several tenants, `tenant=*` or `tenant=("t1" "t2")`, while cross-tenant queries are on
 * (403 `wow.auth.forbidden` while off): a cross-tenant query, audited, of which a type with a fixed
 * tenant reads that tenant alone. The routes pass on what the request names; they decide none of it. A query error is a problem with the query codes: `wow.query.malformed`, `wow.query.invalid` (each
 * violation with its code), `wow.query.failed`, `wow.query.timeout`; any other failure is `wow.query.failed`, its cause
 * logged and not shown.
 */
internal class QueryHandler(
    private val queries: HttpQueries,
    private val authenticator: Authenticator,
    private val headers: RequestHeaders,
    private val statuses: ErrorStatuses,
    private val targets: QueryTargets,
    private val scope: CoroutineScope,
    private val problems: FailureProblems,
) {
    suspend fun query(request: ServerRequest, target: QueryTarget): ServerResponse =
        answering(target.type.context) {
            val caller = caller(request, target.ref)
            val (body, eventStream) = bodyAndStream(request)
            run(
                checkNotNull(queries.gateway(target.type, target.model)),
                body,
                caller,
                eventStream,
                lastEventId(request),
            )
        }

    suspend fun describe(request: ServerRequest, target: QueryTarget): ServerResponse =
        answering(target.type.context) {
            // The caller in its own scope, which the read authorizers are asked about first: a descriptor reads no
            // Wow-Scope, since its content is the same in every scope.
            val caller = targets.of(target.ref, authenticator.authenticate(request)).vouchedFor(request)
            val gateway = checkNotNull(queries.gateway(target.type, target.model))
            val described = gateway.describe(QueryEntry.HTTP, caller, gateway.entryPolicy.http.listDefault())
            val freshness = gateway.checkFreshness().freshness
            tagged(request, described.version, QueryJson.mapper.writeValueAsBytes(described), freshness)
        }

    /** `POST /wow/dataset/{context}/{dataset}/query`: queries [name]; a 404 when not served or hidden ([dataset]). */
    suspend fun queryDataset(request: ServerRequest, name: DatasetName): ServerResponse =
        answering(name.context) {
            val (gateway, caller) = dataset(request, name)
            hidingTargetRefusal(gateway, caller) {
                val (body, eventStream) = bodyAndStream(request)
                run(gateway, body, caller, eventStream, lastEventId(request))
            }
        }

    /** `GET /wow/dataset/{context}/{dataset}/query`: the descriptor of [name] with its version as `ETag`. */
    suspend fun describeDataset(request: ServerRequest, name: DatasetName): ServerResponse =
        answering(name.context) {
            val (gateway, caller) = dataset(request, name)
            hidingTargetRefusal(gateway, caller) {
                Negotiation.checkAcceptable(request, alsoEventStream = false)
                val described = gateway.describe(QueryEntry.HTTP, caller, gateway.entryPolicy.http.listDefault())
                val freshness = gateway.checkFreshness().freshness
                // The engine checks the target again for a query alone, not for a descriptor.
                recheck(gateway, caller)
                tagged(request, described.version, QueryJson.mapper.writeValueAsBytes(described), freshness)
            }
        }

    /**
     * `GET /wow/dataset`: the datasets this node serves that the caller sees ([HttpQueries.datasetVisibility]) and is
     * authorized to describe ([me.ahoo.wow.query.policy.ReadAuthorizer] with [me.ahoo.wow.query.filter.QueryType.DESCRIBE]),
     * optionally filtered by `?tag=<tag>`, with content `ETag` / `If-None-Match` (304) and `Cache-Control: private, no-cache`.
     */
    suspend fun listDatasets(request: ServerRequest): ServerResponse = answering(null) {
        val caller = authenticator.authenticate(request)
        val tagFilter = DatasetListingSupport.tagParameter(request, statuses)
        val named = named(request)
        targets.admit(caller, named?.targetScope, named?.crossTenant)
        val listed = queries.datasets.all.sortedBy { it.dataset.name.toString() }.mapNotNull { gateway ->
            val dataset = gateway.dataset
            if (tagFilter != null && tagFilter !in dataset.tags) return@mapNotNull null
            val queryCaller = queryCaller(dataset.name, caller, named)?.vouchedFor(request)
                ?: return@mapNotNull null
            if (!queries.datasetVisibility.visible(dataset, queryCaller)) return@mapNotNull null
            val effective = gateway.effectiveDataset(queryCaller) ?: return@mapNotNull null
            val version = if (dataset.unavailable == null) {
                gateway.describeVersion(QueryEntry.HTTP, effective, gateway.entryPolicy.http.listDefault())
            } else {
                null
            }
            DatasetEntry(
                name = dataset.name.toString(),
                context = dataset.name.context,
                dataset = dataset.name.name,
                title = dataset.title,
                path = datasetPath(dataset.name),
                description = dataset.description,
                version = version,
                tags = dataset.tags.takeIf { it.isNotEmpty() },
            )
        }
        val bytes = QueryJson.mapper.writeValueAsBytes(DatasetList(listed))
        val version = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        tagged(request, version, bytes)
    }

    /** Gateway and reader of [name]: [QueryTargets.admit] first; absent, unopened, or hidden is [notServed]. */
    private suspend fun dataset(request: ServerRequest, name: DatasetName): Pair<DatasetQueryGateway, QueryCaller> {
        // Deferred: the 404 comes before the response type is negotiated.
        val caller = authenticator.authenticate(request, AcceptPolicy.DEFERRED)
        val named = named(request)
        targets.admit(caller, named?.targetScope, named?.crossTenant)
        var attempts = DATASET_CONSISTENCY_ATTEMPTS
        while (attempts-- > 0) {
            val gateway = queries.datasets[name] ?: throw notServed(name)
            val reader = queryCaller(name, caller, named)
            if (queries.datasets[name] !== gateway) continue
            val resolved = reader?.revealedFor(request)?.vouchedFor(request)
                ?.takeIf { queries.datasetVisibility.visible(gateway.dataset, it) }
                ?: break
            return gateway to resolved
        }
        throw hidden(name)
    }

    /** [block]'s answer, or [hidden] when the target no longer opens the dataset or schema/availability fails on a replacement. */
    private suspend inline fun hidingTargetRefusal(
        gateway: DatasetQueryGateway,
        caller: QueryCaller,
        block: () -> ServerResponse,
    ): ServerResponse = try {
        try {
            block()
        } catch (failure: QuerySchemaException) {
            recheck(gateway, caller)
            throw failure
        } catch (failure: QueryDatasetUnavailableException) {
            recheck(gateway, caller)
            throw failure
        }
    } catch (refused: QueryTargetException) {
        throw if (refused.errorCode == QueryErrors.FORBIDDEN) hidden(gateway.dataset.name) else refused
    }

    /** Refuses [caller] what took the place of [gateway] since [dataset] gave it, by the rules [dataset] holds. */
    private fun recheck(gateway: DatasetQueryGateway, caller: QueryCaller) {
        val name = gateway.dataset.name
        var attempts = DATASET_CONSISTENCY_ATTEMPTS
        while (attempts-- > 0) {
            val current = queries.datasets[name]
            if (current === gateway) return
            if (current == null || !queries.datasetVisibility.visible(current.dataset, caller)) break
            targets.recheck(gateway.ref, caller)
            if (queries.datasets[name] === current) return
        }
        throw hidden(name)
    }

    /** [notServed] for a dataset the caller does not see, which the log alone says. */
    private fun hidden(name: DatasetName): ProblemException =
        notServed(name).also { logger.debug { "Dataset $name is not visible to the caller." } }

    /** The one answer for a dataset that is not there for the caller: 404 `wow.query.dataset-not-found`. */
    private fun notServed(name: DatasetName): ProblemException = ProblemException(
        statuses.problemOf(QueryErrors.DATASET_NOT_FOUND, "No dataset $name is served.", name.context),
    )

    /** A dataset path that names no dataset: 404 `wow.query.dataset-not-found`. */
    suspend fun noDataset(request: ServerRequest): ServerResponse = answering(null) {
        authenticator.authenticate(request, AcceptPolicy.DEFERRED)
        statuses.problemOf(QueryErrors.DATASET_NOT_FOUND, "No dataset at ${request.path()}.").respond()
    }

    /** The query of [request]'s body and whether it streams, once the body and response type are negotiated. */
    private suspend fun bodyAndStream(request: ServerRequest): Pair<QueryBody, Boolean> {
        Negotiation.checkJsonBody(request, "A query")
        val body = QueryBodies.read(request.awaitBytesOrNull())
        val isList = body.kind == QueryKind.LIST
        val eventStream = Negotiation.negotiateEventStream(
            request,
            allowEventStream = isList,
            alsoEventStream = isList,
        )
        return body to eventStream
    }

    /**
     * [descriptor] of [version], with the version as its `ETag` and the `Cache-Control` of a tagged answer
     * ([EntityTags.CACHE_CONTROL]); 304 when `If-None-Match` names it. Model and dataset descriptors carry [freshness]
     * in [WowHeaders.FRESHNESS]; `GET /wow/dataset` omits it (`null`).
     */
    private suspend fun tagged(
        request: ServerRequest,
        version: String,
        descriptor: ByteArray,
        freshness: ReadFreshness? = null,
    ): ServerResponse {
        val tag = "\"$version\""
        if (DatasetListingSupport.matchesIfNoneMatch(request, tag)) {
            return ServerResponse.status(NOT_MODIFIED).entityTag(tag).freshness(freshness).buildAndAwait()
        }
        return ServerResponse.ok().entityTag(tag).freshness(freshness).contentType(MediaType.APPLICATION_JSON)
            .bodyValueAndAwait(descriptor)
    }

    /** Writes `Wow-Freshness` when [freshness] is present. */
    private fun ServerResponse.BodyBuilder.freshness(freshness: ReadFreshness?): ServerResponse.BodyBuilder =
        if (freshness != null) header(WowHeaders.FRESHNESS, freshness.wire) else this

    /** The query caller of [request] for a query of [ref]. */
    private suspend fun caller(request: ServerRequest, ref: QueryModelRef): QueryCaller {
        // Deferred: POST /query negotiates SSE from the body.
        val caller = authenticator.authenticate(request, AcceptPolicy.DEFERRED)
        val named = named(request)
        return targets.of(ref, caller, named?.targetScope, named?.crossTenant).revealedFor(request)
            .vouchedFor(request)
    }

    /** The position a resumed stream continues after: the request's `Last-Event-ID`. */
    private fun lastEventId(request: ServerRequest): String? =
        request.headers().firstHeader(WowHeaders.LAST_EVENT_ID)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * [body]'s query on [gateway], the one path of every model: snapshots, events and datasets alike. A streamed list
     * resumes after [after], the position its `Last-Event-ID` names.
     */
    @Suppress("TooGenericExceptionCaught") // Preserves original exception cause across withContext stacktrace recovery.
    private suspend fun run(
        gateway: QueryGateway,
        body: QueryBody,
        caller: QueryCaller,
        eventStream: Boolean,
        after: String?,
    ): ServerResponse {
        if (body.kind == QueryKind.LIST && eventStream) {
            return stream(gateway, body.query as ListQuery, caller, after)
        }
        val tracker = RebuildingTracker()
        val outcome = withContext(tracker) {
            try {
                Result.success(execute(gateway, body, caller))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
        val result = outcome.getOrThrow()
        val freshness = (tracker.signal ?: gateway.freshness()).freshness
        return if (body.kind == QueryKind.SINGLE) {
            single(result as ObjectNode?, gateway.ref, freshness)
        } else {
            json(checkNotNull(result), freshness)
        }
    }

    private suspend fun execute(gateway: QueryGateway, body: QueryBody, caller: QueryCaller): Any? = when (body.kind) {
        QueryKind.LIST -> gateway.listResult(
            (body.query as ListQuery).withDefaultLimit(gateway.entryPolicy.http.listDefault()),
            caller,
        )
        QueryKind.PAGED -> gateway.paged(body.query as PagedQuery, caller)
        QueryKind.CURSOR -> gateway.cursor(
            (body.query as CursorQuery).withDefaultSize(
                gateway.entryPolicy.http.cursorDefault(queries.defaultListSize),
            ),
            caller,
        )
        QueryKind.SINGLE -> gateway.single(body.query as SingleQuery, caller)
        QueryKind.COUNT -> gateway.count(body.query as CountQuery, caller)
        QueryKind.AGGREGATE -> AggregationResult(gateway.aggregate(body.query as AggregationQuery, caller).toList())
    }

    /** The list default of [queries] under [budget]: what a list naming no limit runs with (null, every match). */
    private fun QueryBudget.listDefault(): Int? = listDefault(queries.defaultListSize)

    private fun json(value: Any, freshness: ReadFreshness): ServerResponse = jsonBytesResponse(
        statusCode = HttpStatus.OK,
        body = QueryJson.mapper.writeValueAsBytes(value),
        extraHeaderName = WowHeaders.FRESHNESS,
        extraHeaderValue = freshness.wire,
    )

    private fun single(record: ObjectNode?, ref: QueryModelRef, freshness: ReadFreshness): ServerResponse =
        if (record != null) {
            json(record, freshness)
        } else {
            statuses.problemOf(QueryErrors.NOT_FOUND, "No record of $ref matches the query.", ref.context)
                .toResponse(WowHeaders.FRESHNESS, freshness.wire)
        }

    /**
     * [query] on [gateway] as server-sent events: a resumable stream when the gateway [resumes] it,
     * from after [after]; else, when the query names a limit, the records of that list without positions, whose `end`
     * events say `"resumable": false` ([after] is then `wow.query.invalid`), and without a limit `wow.query.invalid`
     * (`stream-not-resumable`): it would stop at a default and say nothing. A node that is stopping refuses it.
     */
    private suspend fun stream(
        gateway: QueryGateway,
        query: ListQuery,
        caller: QueryCaller,
        after: String?,
    ): ServerResponse {
        val context = gateway.ref.context
        val streams = queries.streams
        if (streams.closed) {
            throw ProblemException(statuses.problemOf(FrameworkCodes.NODE_CLOSING, NODE_STOPPING, context))
        }
        val tracker = RebuildingTracker()
        val resolveFreshness: () -> ReadFreshness = { (tracker.signal ?: gateway.freshness()).freshness }
        if (gateway.resumes(query, caller)) {
            val records = gateway.stream(query, caller, after, streams.chunkSize)
            return streamed(records.map { Streamed(it.record, it.position) }, true, context, tracker, resolveFreshness)
        }
        return streamed(
            unresumable(gateway, query, caller, after).map { Streamed(it, null) },
            false,
            context,
            tracker,
            resolveFreshness,
        )
    }

    /**
     * The records of a stream [gateway] cannot resume, without positions: the list [query] names a limit of; one from
     * a position ([after]), or without a limit, is refused.
     */
    private fun unresumable(gateway: QueryGateway, query: ListQuery, caller: QueryCaller, after: String?) = when {
        after != null -> throw QueryViolation.InvalidCursor.rejection()
        query.limit == null -> throw QueryViolation.StreamNotResumable.rejection()
        else -> gateway.list(query, caller)
    }

    /** A record of a streamed list and its position, `null` in a stream that cannot be resumed. */
    private class Streamed(val record: ObjectNode, val position: String?)

    /**
     * A streamed list as server-sent events: each record a `row` event whose `id` is its position when
     * the stream is [resumable], the first read before the response starts (so a failure is still a problem, a busy
     * store a 429). It ends with an `end` event: `complete` once every record was sent; `hold-expired` once it ran for
     * [QueryStreams.maxHold]; `node-stopping` when [QueryStreams.close] is called; `permit-reclaimed` when its store had
     * no permit for its next chunk in time. In a [resumable] stream every `end` but `complete` is resumable from the
     * last `id`; in another, none is. Another failure ends it with an `error` event holding the problem.
     */
    @OptIn(ExperimentalCoroutinesApi::class) // produce: the records of one collection, handed to the response.
    private suspend fun streamed(
        records: Flow<Streamed>,
        resumable: Boolean,
        context: String,
        tracker: RebuildingTracker,
        freshness: () -> ReadFreshness,
    ): ServerResponse {
        val rows = scope.produce(requestContext() + tracker) { records.collect { send(it) } }
        val first = rows.receiveFirst()
        val held = TimeSource.Monotonic.markNow()
        val events = flow {
            var record = first
            while (record != null) {
                emit(row(record.record, record.position))
                record = when (val next = next(rows, held)) {
                    is Streamed -> next
                    else -> {
                        emit(end(next as String, resumable))
                        null
                    }
                }
            }
            if (first == null) emit(end(QueryStreams.COMPLETE, resumable))
        }.catch { failure ->
            if (failure is CancellationException) throw failure
            val reclaimed = failure is QueryBusyException
            emit(if (reclaimed) end(QueryStreams.PERMIT_RECLAIMED, resumable) else error(failure, context))
        }
        return respond(rows, events, freshness())
    }

    /**
     * The next record of [rows], or the reason the stream ends before it: `complete` when [rows] has no more,
     * `hold-expired` once [held] passed [QueryStreams.maxHold], `node-stopping` once the streams are closed. A failure
     * of [rows] is thrown.
     */
    @OptIn(ExperimentalCoroutinesApi::class) // onTimeout: the hold time left.
    private suspend fun next(rows: ReceiveChannel<Streamed>, held: TimeMark): Any {
        val streams = queries.streams
        val left = if (streams.maxHold == Duration.ZERO) Duration.INFINITE else streams.maxHold - held.elapsedNow()
        return when {
            left <= Duration.ZERO -> QueryStreams.HOLD_EXPIRED
            streams.closed -> QueryStreams.NODE_STOPPING
            else -> select<Any> {
                rows.onReceiveCatching { result ->
                    result.exceptionOrNull()?.let { throw it }
                    result.getOrNull() ?: QueryStreams.COMPLETE
                }
                streams.stopping.onAwait { QueryStreams.NODE_STOPPING }
                if (left.isFinite()) onTimeout(left) { QueryStreams.HOLD_EXPIRED }
            }
        }
    }

    private suspend fun respond(
        rows: ReceiveChannel<*>,
        events: Flow<ServerSentEvent<String>>,
        freshness: ReadFreshness,
    ): ServerResponse = rows.handingOver(events) {
        ServerResponse.ok().freshness(freshness).contentType(MediaType.TEXT_EVENT_STREAM).bodyAndAwait(it)
    }

    private fun row(record: ObjectNode, position: String?): ServerSentEvent<String> {
        val event = ServerSentEvent.builder(QueryJson.mapper.writeValueAsString(record)).event(WowStreamEvents.ROW)
        return (if (position == null) event else event.id(position)).build()
    }

    private fun end(reason: String, resumable: Boolean): ServerSentEvent<String> = ServerSentEvent.builder(
        HttpJson.writeString(
            mapOf(
                WowStreamEvents.REASON to reason,
                WowStreamEvents.RESUMABLE to (resumable && reason != QueryStreams.COMPLETE),
            ),
        ),
    ).event(QueryStreams.END).build()

    private fun error(failure: Throwable, context: String): ServerSentEvent<String> =
        ServerSentEvent.builder(HttpJson.writeString(problemOf(failure, context).members()))
            .event(WowStreamEvents.ERROR)
            .build()

    /** [block]'s response, or the problem of what it failed with. */
    @Suppress("TooGenericExceptionCaught") // Every failure of a query is answered as a problem.
    private suspend inline fun answering(context: String?, block: () -> ServerResponse): ServerResponse = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        problemOf(failure, context).respond()
    }

    /**
     * The problem a query that failed with [failure] answers: its storage's and its query error's here, any other
     * as the public routes answer it ([FailureProblems]), `wow.query.failed` for one nothing knows.
     */
    private fun problemOf(failure: Throwable, context: String?): Problem {
        // From a backend primitive through the core, or from a read of the log (the events model).
        if (failure is QueryStorageUnavailableException || failure is StorageUnavailableException) {
            logger.warn(failure.redacted()) { "A query failed: its storage is unavailable." }
            val problem = statuses.problemOf(QueryErrors.STORAGE_UNAVAILABLE, QUERY_STORAGE_UNAVAILABLE, context)
            return storageBusyRetryAfter(failure)?.let { problem.copyWith(retryAfter = it) } ?: problem
        }
        if (failure !is QueryError) {
            return problems.problemOf(failure, context) {
                logger.error(failure.redacted()) { "A query failed." }
                statuses.problemOf(FrameworkCodes.QUERY_FAILED, "The query failed.", context)
            }
        }
        if (failure.errorCode == FrameworkCodes.QUERY_FAILED) {
            val cause = failure.cause
            if (cause == null) {
                logger.error { "A query failed (${failure.errorCode})." }
            } else {
                logger.error(cause.redacted()) { "A query failed (${failure.errorCode})." }
            }
        }
        return statuses.problemOf(failure.errorCode, failure.message, context).copyWith(
            violations = failure.violations,
        )
    }

    /** What `Wow-Scope` names for the query of [request], or null without it; [targets] decide whether it may. */
    private fun named(request: ServerRequest): ScopeHeader.QueryTarget? = headers.queryTarget(request)

    /**
     * [caller]'s query caller of [name] in what it [named] after [QueryTargets.admit]: null when the dataset's tenant
     * is fixed elsewhere or the reserved target does not open it (#8499), omitted by [listDatasets] and 404 in [dataset].
     */
    private fun queryCaller(name: DatasetName, caller: Caller, named: ScopeHeader.QueryTarget?): QueryCaller? = try {
        targets.of(QueryModelRef.Dataset(name), caller, named?.targetScope, named?.crossTenant)
    } catch (refused: QueryTargetException) {
        if (refused.errorCode != QueryErrors.MALFORMED && refused.errorCode != QueryErrors.FORBIDDEN) throw refused
        null
    }

    companion object {
        private const val NOT_MODIFIED = 304
        private const val DATASET_CONSISTENCY_ATTEMPTS = 8
        private const val QUERY_STORAGE_UNAVAILABLE = "Query storage is unavailable; retry later."
        private const val NODE_STOPPING = "The node is stopping; stream from another node."
        private val logger = KotlinLogging.logger {}

        /** The path of the query route of the dataset [name]: `/wow/dataset/{context}/{dataset}/query`. */
        fun datasetPath(name: DatasetName): String =
            "${WowPaths.DATASETS}/${name.context}/${name.name}/${QueryRoutes.SEGMENT}"
    }
}
