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

import com.fasterxml.jackson.annotation.JsonInclude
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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.WowHeaders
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
import me.ahoo.wow.http.receiveFirst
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
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.StorageUnavailableException
import org.springframework.http.HttpHeaders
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

/** A query model of an aggregate type: the `{model}` of its route. */
internal data class QueryTarget(val type: AggregateType, val model: String)

/**
 * One dataset of `GET /wow/dataset`: its name (`{context}.{dataset}`), title, optional description/version/tags,
 * authoritative query route [path], and optional [actionsPath] (omitted when no row actions are configured).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class DatasetEntry(
    val name: String,
    val context: String,
    val dataset: String,
    val title: String?,
    val path: String,
    val description: String? = null,
    val version: String? = null,
    val tags: List<String>? = null,
    val actionsPath: String? = null,
)

/** What `GET /wow/dataset` answers: the datasets the caller sees. */
internal data class DatasetList(val datasets: List<DatasetEntry>)

/** What a `kind: "aggregate"` query answers: its rows, one per group. */
internal data class AggregationResult(val rows: List<ObjectNode>)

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
            val caller = caller(request, target.type)
            val (body, eventStream) = bodyAndStream(request)
            run(
                checkNotNull(queries.gateway(target.type, target.model)),
                body,
                caller,
                eventStream,
                lastEventId(request),
                target.rebuilding()
            )
        }

    suspend fun describe(request: ServerRequest, target: QueryTarget): ServerResponse =
        answering(target.type.context) {
            // The caller in its own scope, which the read authorizers are asked about first: a descriptor reads no
            // Wow-Scope, since its content is the same in every scope.
            val caller = targets.of(target.type, authenticator.authenticate(request)).vouchedFor(request)
            val gateway = checkNotNull(queries.gateway(target.type, target.model))
            val described = gateway.describe(QueryEntry.HTTP, caller, gateway.entryPolicy.http.listDefault())
            tagged(request, described.version, QueryJson.mapper.writeValueAsBytes(described), target.rebuilding())
        }

    /** Whether [this] is a snapshot model whose snapshots are being rebuilt or backfilled. */
    private fun QueryTarget.rebuilding(): Boolean =
        model == QueryRoutes.SNAPSHOT && queries.snapshotStatus.rebuilding(type)

    /**
     * `POST /wow/dataset/{context}/{dataset}/query`: the body's query on the dataset [name], as on a
     * snapshot model, every `kind` included; a dataset this node does not serve, or the caller does not see, is a 404.
     */
    suspend fun queryDataset(request: ServerRequest, name: AggregateType): ServerResponse =
        answering(name.context) {
            val caller = caller(request, name)
            val gateway = dataset(name, caller)
            val (body, eventStream) = bodyAndStream(request)
            run(gateway, body, caller, eventStream, lastEventId(request))
        }

    /** `GET /wow/dataset/{context}/{dataset}/query`: the dataset's descriptor, with its version as the `ETag`. */
    suspend fun describeDataset(request: ServerRequest, name: AggregateType): ServerResponse =
        answering(name.context) {
            val caller = caller(request, name)
            val gateway = dataset(name, caller)
            Negotiation.checkAcceptable(request, alsoEventStream = false)
            val described = gateway.describe(QueryEntry.HTTP, caller, gateway.entryPolicy.http.listDefault())
            tagged(request, described.version, QueryJson.mapper.writeValueAsBytes(described))
        }

    /**
     * `GET /wow/dataset`: the datasets this node serves that the caller sees ([HttpQueries.datasetVisibility]) and is
     * authorized to describe ([me.ahoo.wow.query.policy.ReadAuthorizer] with [me.ahoo.wow.query.filter.QueryType.DESCRIBE]),
     * optionally filtered by `?tag=<tag>`, with content `ETag` / `If-None-Match` (304) and `Cache-Control: private, no-cache`.
     */
    suspend fun listDatasets(request: ServerRequest): ServerResponse = answering(null) {
        val caller = authenticator.authenticate(request)
        val tagFilter = datasetTagParameter(request)
        val named = named(request)
        targets.admit(caller, named?.targetScope, named?.crossTenant)
        val actions = queries.datasetActions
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
                actionsPath = if (actions?.hasActions(dataset) == true) datasetActionsPath(dataset.name) else null,
            )
        }
        val bytes = QueryJson.mapper.writeValueAsBytes(DatasetList(listed))
        val version = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        tagged(request, version, bytes)
    }

    /** Validates query parameters of `GET /wow/dataset`: only an optional single non-blank `tag` is permitted. */
    private fun datasetTagParameter(request: ServerRequest): String? {
        val params = request.queryParams()
        val unknown = params.keys.firstOrNull { it != TAG_PARAMETER }
        if (unknown != null) {
            val detail = "'$unknown' is a query parameter, which this route does not take: only '$TAG_PARAMETER' is accepted."
            throw ProblemException(
                statuses.problemOf(QueryErrors.INVALID, detail)
                    .copyWith(violations = listOf(Violation(unknown, QueryErrors.INVALID, detail))),
            )
        }
        val values = params[TAG_PARAMETER] ?: return null
        if (values.size != 1 || values.single().isBlank()) {
            val detail = "Query parameter '$TAG_PARAMETER' must be a single non-blank value."
            throw ProblemException(
                statuses.problemOf(QueryErrors.INVALID, detail)
                    .copyWith(violations = listOf(Violation(TAG_PARAMETER, QueryErrors.INVALID, detail))),
            )
        }
        return values.single().trim()
    }

    /** The gateway of the dataset [name] when [caller] sees it; 404 `wow.query.dataset-not-found` otherwise. */
    private fun dataset(name: AggregateType, caller: QueryCaller): DatasetQueryGateway =
        queries.datasets[name]?.takeIf { queries.datasetVisibility.visible(it.dataset, caller) }
            ?: throw ProblemException(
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
     * ([EntityTags.CACHE_CONTROL]); 304 when `If-None-Match` names it. A descriptor of snapshots being [rebuilding]
     * says so ([WowHeaders.REBUILDING]).
     */
    private suspend fun tagged(
        request: ServerRequest,
        version: String,
        descriptor: ByteArray,
        rebuilding: Boolean = false,
    ): ServerResponse {
        val tag = "\"$version\""
        if (request.headers().header(HttpHeaders.IF_NONE_MATCH).any { matches(it, tag) }) {
            return ServerResponse.status(NOT_MODIFIED).entityTag(tag).rebuilding(rebuilding).buildAndAwait()
        }
        return ServerResponse.ok().entityTag(tag).rebuilding(rebuilding).contentType(MediaType.APPLICATION_JSON)
            .bodyValueAndAwait(descriptor)
    }

    /** Marks an answer from snapshots that are being rebuilt or backfilled. */
    private fun ServerResponse.BodyBuilder.rebuilding(rebuilding: Boolean): ServerResponse.BodyBuilder =
        if (rebuilding) header(WowHeaders.REBUILDING, "true") else this

    /** The query caller of [request] for a query of [type]. */
    private suspend fun caller(request: ServerRequest, type: AggregateType): QueryCaller {
        // Deferred: POST /query negotiates SSE from the body; GET /query hides invisible datasets behind 404 first.
        val caller = authenticator.authenticate(request, AcceptPolicy.DEFERRED)
        val named = named(request)
        return targets.of(type, caller, named?.targetScope, named?.crossTenant).revealedFor(request)
            .vouchedFor(request)
    }

    /** The position a resumed stream continues after: the request's `Last-Event-ID`. */
    private fun lastEventId(request: ServerRequest): String? =
        request.headers().firstHeader(LAST_EVENT_ID)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * [body]'s query on [gateway], the one path of every model: snapshots, events and datasets alike. A streamed list
     * resumes after [after], the position its `Last-Event-ID` names.
     */
    private suspend fun run(
        gateway: QueryGateway,
        body: QueryBody,
        caller: QueryCaller,
        eventStream: Boolean,
        after: String?,
        rebuilding: Boolean = false,
    ): ServerResponse = when (body.kind) {
        QueryKind.LIST -> if (eventStream) {
            stream(gateway, body.query as ListQuery, caller, after, rebuilding)
        } else {
            val query = (body.query as ListQuery).withDefaultLimit(gateway.entryPolicy.http.listDefault())
            json(gateway.listResult(query, caller), rebuilding)
        }
        QueryKind.PAGED -> json(gateway.paged(body.query as PagedQuery, caller), rebuilding)
        QueryKind.CURSOR -> {
            val default = gateway.entryPolicy.http.cursorDefault(queries.defaultListSize)
            val query = (body.query as CursorQuery).withDefaultSize(default)
            json(gateway.cursor(query, caller), rebuilding)
        }
        QueryKind.SINGLE ->
            single(gateway.single(body.query as SingleQuery, caller), gateway.aggregateType, rebuilding)
        QueryKind.COUNT -> json(gateway.count(body.query as CountQuery, caller), rebuilding)
        QueryKind.AGGREGATE ->
            json(AggregationResult(gateway.aggregate(body.query as AggregationQuery, caller).toList()), rebuilding)
    }

    /** The list default of [queries] under [budget]: what a list naming no limit runs with (null, every match). */
    private fun QueryBudget.listDefault(): Int? = listDefault(queries.defaultListSize)

    private fun json(value: Any, rebuilding: Boolean = false): ServerResponse = jsonBytesResponse(
        statusCode = HttpStatus.OK,
        body = QueryJson.mapper.writeValueAsBytes(value),
        extraHeaderName = if (rebuilding) WowHeaders.REBUILDING else null,
        extraHeaderValue = if (rebuilding) "true" else null,
    )

    private suspend fun single(record: ObjectNode?, type: AggregateType, rebuilding: Boolean = false): ServerResponse =
        json(
            record ?: throw problem(QueryErrors.NOT_FOUND, "No record of $type matches the query.", type),
            rebuilding,
        )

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
        rebuilding: Boolean,
    ): ServerResponse {
        val context = gateway.aggregateType.context
        val streams = queries.streams
        if (streams.closed) {
            throw ProblemException(statuses.problemOf(FrameworkCodes.NODE_CLOSING, NODE_STOPPING, context))
        }
        if (gateway.resumes(query, caller)) {
            val records = gateway.stream(query, caller, after, streams.chunkSize)
            return streamed(records.map { Streamed(it.record, it.position) }, true, context, rebuilding)
        }
        return streamed(
            unresumable(gateway, query, caller, after).map { Streamed(it, null) },
            false,
            context,
            rebuilding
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
        rebuilding: Boolean,
    ): ServerResponse {
        val rows = scope.produce { records.collect { send(it) } }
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
        return respond(rows, events, rebuilding)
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
        rebuilding: Boolean,
    ): ServerResponse = rows.handingOver(events) {
        ServerResponse.ok().rebuilding(rebuilding).contentType(MediaType.TEXT_EVENT_STREAM).bodyAndAwait(it)
    }

    private fun row(record: ObjectNode, position: String?): ServerSentEvent<String> {
        val event = ServerSentEvent.builder(QueryJson.mapper.writeValueAsString(record)).event(ROW)
        return (if (position == null) event else event.id(position)).build()
    }

    private fun end(reason: String, resumable: Boolean): ServerSentEvent<String> = ServerSentEvent.builder(
        HttpJson.writeString(mapOf(REASON to reason, RESUMABLE to (resumable && reason != QueryStreams.COMPLETE)))
    ).event(QueryStreams.END).build()

    private fun error(failure: Throwable, context: String): ServerSentEvent<String> =
        ServerSentEvent.builder(HttpJson.writeString(problemOf(failure, context).members())).event(ERROR).build()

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
            return statuses.problemOf(QueryErrors.STORAGE_UNAVAILABLE, QUERY_STORAGE_UNAVAILABLE, context)
        }
        if (failure !is QueryError) {
            return problems.problemOf(failure, context) {
                logger.error(failure) { "A query failed." }
                statuses.problemOf(FrameworkCodes.QUERY_FAILED, "The query failed.", context)
            }
        }
        if (failure.errorCode == FrameworkCodes.QUERY_FAILED) {
            val cause = failure.cause
            if (cause == null) {
                logger.error { "A query failed: ${failure.message}" }
            } else {
                logger.error(cause.redacted()) { "A query failed: ${failure.message}" }
            }
        }
        return statuses.problemOf(failure.errorCode, failure.message, context).copyWith(
            violations = failure.violations,
        )
    }

    /** What `Wow-Scope` names for the query of [request], or null without it; [targets] decide whether it may. */
    private fun named(request: ServerRequest): ScopeHeader.QueryTarget? =
        headers.queryTarget(request)

    /**
     * [caller]'s query caller of the dataset [type] in what it [named], once [listDatasets] admitted the caller to name
     * it: null when the dataset's tenant is fixed to another, or when the reserved target it names does not open the
     * dataset to a caller of another tenant (#8499), which are left out of the listing as a query of them is refused.
     */
    private fun queryCaller(type: AggregateType, caller: Caller, named: ScopeHeader.QueryTarget?): QueryCaller? = try {
        targets.of(type, caller, named?.targetScope, named?.crossTenant)
    } catch (refused: QueryTargetException) {
        if (refused.errorCode != QueryErrors.MALFORMED && refused.errorCode != QueryErrors.FORBIDDEN) throw refused
        null
    }

    private fun problem(code: String, detail: String, type: AggregateType) =
        ProblemException(statuses.problemOf(code, detail, type.context))

    companion object {
        /** The event of each record of a streamed list. */
        const val ROW: String = "row"

        /** The event that ends a streamed list that failed: the problem. */
        const val ERROR: String = "error"

        /** The request header naming the position a stream resumes after. */
        const val LAST_EVENT_ID: String = "Last-Event-ID"

        /** The members of an `end` event's data: why the stream ended, and whether it can be resumed. */
        const val REASON: String = "reason"
        const val RESUMABLE: String = "resumable"

        private const val NOT_MODIFIED = 304
        private const val TAG_PARAMETER = "tag"
        private const val ACTIONS_SEGMENT = "actions"
        private const val MAX_REDACTED_CAUSES = 16
        private const val QUERY_STORAGE_UNAVAILABLE = "Query storage is unavailable; retry later."
        private const val NODE_STOPPING = "The node is stopping; stream from another node."
        private val logger = KotlinLogging.logger {}

        /**
         * A message-free copy of a backend failure's cause chain: keeps class names and stack traces while stripping
         * driver text that may echo query filter operands (#8131).
         */
        private fun Throwable.redacted(depth: Int = 0): Throwable {
            val next = cause?.takeIf { it !== this && depth < MAX_REDACTED_CAUSES }
            return RedactedCause(javaClass.name, next?.redacted(depth + 1)).also { copy ->
                copy.stackTrace = stackTrace
            }
        }

        private class RedactedCause(type: String, cause: Throwable?) : RuntimeException(type, cause, false, true)

        /** The path of the query route of the dataset [name]: `/wow/dataset/{context}/{dataset}/query`. */
        fun datasetPath(name: AggregateType): String =
            "${WowPaths.DATASETS}/${name.context}/${name.name}/${QueryRoutes.SEGMENT}"

        /** The path of the row-actions route of the dataset [name]: `/wow/dataset/{context}/{dataset}/actions`. */
        fun datasetActionsPath(name: AggregateType): String =
            "${WowPaths.DATASETS}/${name.context}/${name.name}/$ACTIONS_SEGMENT"

        internal fun matches(ifNoneMatch: String, tag: String): Boolean =
            ifNoneMatch.split(',').map { it.trim().removePrefix("W/") }.any { it == "*" || it == tag }
    }
}
