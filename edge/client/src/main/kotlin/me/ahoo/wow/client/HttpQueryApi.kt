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

package me.ahoo.wow.client

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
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
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.EventQueries
import me.ahoo.wow.api.read.EventStream
import me.ahoo.wow.api.read.MinVersionNotReachedException
import me.ahoo.wow.api.read.Positioned
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.query.QueryProtocolJson
import me.ahoo.wow.spi.json.query.decode
import me.ahoo.wow.spi.json.query.toEventStream
import me.ahoo.wow.spi.json.query.toSnapshot
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * The [QueryApi] of the peers' HTTP read routes: the same queries as in process, sent
 * as JSON (`{"kind": "list", ...}`) to the query route of each model, `POST /{context}/{aggregate}/{model}/query`,
 * the dataset route `POST /wow/dataset/{context}/{dataset}/query`, and the state read
 * `GET /{context}/{aggregate}/{id}/state`, on the port [transport]'s mode calls, as the caller [of] gives:
 *
 * - in service mode, on the peer's internal read routes, the caller asserted as the root context of `Wow-Call`: the
 *   peer scopes the read to its tenant, owner and space and lets its policies see its subject and application; a read
 *   in a target ([of] a target) asserts the target and the caller's reach beside it ([rootOf]), which the peer's read
 *   side decides as it decides a `Wow-Scope`;
 * - in user mode, on the public routes with the end user's forwarded credential, a target as `Wow-Scope`.
 *
 * A peer's rows are typed by the caller: [Queries.snapshots] of a state class decodes the state as that
 * class, found by its schema in the peer's contract ([models]); [Queries.snapshots] of a type decodes a state as an
 * `ObjectNode`, which the generated field constants of the peer's api read; [Queries.events] decodes an event body as
 * the class the contract names for it, when the class path has it (the peer's api jar), else as an `ObjectNode`, as in
 * process; a dataset's rows and [ModelQueries.dynamic][me.ahoo.wow.api.read.ModelQueries.dynamic] rows as the class
 * given.
 *
 * A streamed list ([RowQueries.stream]) reads the peer's server-sent events and resumes on its own:
 * when the peer ends it resumably (its hold expired, it is stopping, its store reclaimed the permit), sends a problem a
 * retry may get past, or the connection drops, it is asked again with `Last-Event-ID`, the last row's position, for
 * what is left of its limit (the peer reads up to the limit again after the position), so it never answers more rows
 * than the limit. It waits between resumes as the transport's [RetryPolicy] says (at once after a hold expired, else the
 * peer's `Retry-After` or the backoff), and fails after the policy's attempts in a row without a row read. A 2xx
 * response whose `Content-Type` is not `text/event-stream` is not that list's stream: its body is discarded and the
 * stream fails at once with a non-retryable `wow.query.failed` (502) problem (#8146).
 *
 * A query is sent again when its problem says a retry may get past it (its `retry` member); any other problem, and
 * one the retries do not get past, is a [me.ahoo.wow.api.problem.WowProblemException], as is a failure of the
 * transport (`wow.peer.unavailable`, `wow.query.timeout`). A single row or a state that is not found, or that the caller
 * may not see, is null. There are no trusted queries over HTTP: a peer reads for a caller ([of]); trusted code
 * reads its own node ([me.ahoo.wow.api.read.NodeQueryApi]).
 *
 * A service's own read of a peer's `@Sensitive(DISPLAY)` values, [revealing], sends `Wow-Reveal: display` with each of
 * its reads, in service mode alone: the peer answers them raw when the read's root is the service's own and the peer
 * shares them, and refuses it (403) otherwise.
 */
internal class HttpQueryApi(
    private val transport: HttpTransport,
    private val models: PeerModels,
    private val ids: GlobalIdGenerator,
) : QueryApi {
    override fun of(caller: Caller): Queries = Scoped(caller)

    /**
     * The queries of [caller] in the [target] scope it names, which the peer's read side decides as it decides a
     * `Wow-Scope` on its own routes: in the root in service mode, as `Wow-Scope` in user mode.
     */
    override fun of(caller: Caller, target: TargetScope): Queries = Scoped(caller, target = target)

    /** Typed [DatasetQueries] targeting an explicit [peer], [name], and authoritative [path]. */
    internal fun <R : Any> datasetRows(
        peer: String,
        name: DatasetName,
        path: String,
        caller: Caller,
        target: TargetScope?,
        rowType: Class<R>,
    ): DatasetQueries<R> = Datasets(name, Scoped(caller, target = target), peer, path) { decode(it, rowType) }

    /**
     * The queries of [caller], a service's own identity, asking the peer for the raw value of its `DISPLAY` fields
     * (`Wow-Reveal`): a subscription handler's revealing queries of a peer's model. Only in service mode, the peer's
     * internal port; a user-mode client reads for an end user, whose values are masked.
     */
    @InternalWowApi
    fun revealing(caller: Caller): Queries {
        requireUse(caller.service) { "$caller is not a service's own identity: its reads are never revealed." }
        check(transport.mode is ClientMode.Service) {
            "A peer reveals its DISPLAY values to a service on its internal port alone: this client calls its public " +
                "routes for an end user (user mode)."
        }
        return Scoped(caller, revealing = true)
    }

    /** The reads of [caller], [revealing] or not, in the [target] scope it names, null for its own. */
    private inner class Scoped(
        val caller: Caller,
        val revealing: Boolean = false,
        val target: TargetScope? = null,
    ) : Queries {
        override fun <S : Any> snapshots(stateType: Class<S>): TenantSnapshotQueries<S> =
            Snapshots(models.typeOf(stateType), stateType, this)

        override fun snapshots(type: AggregateType): TenantSnapshotQueries<ObjectNode> =
            Snapshots(type, ObjectNode::class.java, this)

        override fun events(type: AggregateType): EventQueries = Events(type, this)

        @ExperimentalWowApi
        override fun <R : Any> datasets(name: DatasetName, rowType: Class<R>): DatasetQueries<R> =
            Datasets(name, this) { decode(it, rowType) }

        /** The root a service-mode read asserts ([rootOf]): [caller]'s request in [target]; none in user mode. */
        fun root(): CallWire? =
            (transport.mode as? ClientMode.Service)?.let { caller.rootOf(ids.next(), target, it.service) }

        /**
         * The headers of each read: `Wow-Reveal` of a revealing one, and in user mode the [target] as `Wow-Scope`, the
         * scope the read acts in ([scopeHeaderOf]); a target that names nothing, or only its caller's own tenant, is
         * none.
         */
        fun headers(): Map<String, String> = buildMap {
            if (revealing) putAll(REVEAL_HEADER)
            if (transport.mode is ClientMode.User) {
                caller.scopeHeaderOf(target)?.let { put(WowHeaders.SCOPE, it) }
            }
        }
    }

    /** The queries of the route [path] of [context] as [scoped] reads, each row read by [row]; refused by [check] first. */
    private open inner class Rows<R : Any>(
        val context: String,
        val path: String,
        val scoped: Scoped,
        private val check: (Any) -> Unit = {},
        private val row: (ObjectNode) -> R,
    ) : RowQueries<R> {
        override suspend fun single(query: SingleQuery): R? {
            check(query)
            return when (val answer = post(KIND_SINGLE, query)) {
                is Answer.Ok -> row(envelopeObject(tree(answer.value), KIND_SINGLE))
                // Only a query that matched nothing is no row; a 404 of another code (a dataset or a route that
                // does not exist, a context this peer does not serve) is a mistake the caller must hear of.
                is Answer.Problem -> if (answer.problem.isNotFound(FrameworkCodes.QUERY_NOT_FOUND)) {
                    null
                } else {
                    throw answer.problem.exception(what())
                }
            }
        }

        override fun list(query: ListQuery): Flow<R> = flow {
            check(query)
            val items = envelopeArray(ok(post(KIND_LIST, query)), LIST, KIND_LIST)
            emitAll(items.elements().map { row(rowObject(it, KIND_LIST)) }.asFlow())
        }

        override fun stream(query: ListQuery, after: String?): Flow<Positioned<R>> = flow {
            check(query)
            val stream = Streamed(query, after)
            while (true) {
                val asked = stream.asked()
                val answer = transport.stream(request(KIND_LIST, asked, stream.headers()), Exchange.QUERY)
                val events = when (answer) {
                    is Answer.Ok -> answer.value
                    is Answer.Problem -> throw answer.problem.exception(what())
                }
                val stop = stream.read(events, this) ?: return@flow
                delay(stream.delayAfter(stop))
            }
        }

        /**
         * A stream's progress over the requests it takes: the [position] of its last row, the rows emitted of its
         * query's limit, and the requests in a row that read none.
         */
        private inner class Streamed(private val query: ListQuery, private var position: String?) {
            private val limit = query.limit
            private var emitted = 0
            private var failures = 0

            /**
             * The query of the next request, for what is left of the limit: the peer reads up to the limit again after
             * the position. [read] ends the stream once the limit is read.
             */
            fun asked(): ListQuery {
                val left = limit?.minus(emitted)
                if (left == null || left == limit) return query
                return ListQuery.of(query.filter, query.projection, query.sort, left)
            }

            fun headers(): Map<String, String> = position?.let { mapOf(LAST_EVENT_ID to it) }.orEmpty()

            /**
             * Emits the rows of one request's [events] to [collector], never past the limit (a request is asked for
             * only while rows are left of it): null once the stream is complete, else why it stopped. It stops reading
             * at the row that reaches the limit, whatever the peer sends after it, and at an end or error event, so a
             * connection lost after either is no loss. A connection lost before is the stream's to resume, as is one
             * that ended without an end event; what [collector] throws is its own, and propagates as it is.
             */
            suspend fun read(events: Flow<String>, collector: FlowCollector<Positioned<R>>): Stop? {
                var complete = false
                var stop: Stop? = null
                events.serverSentEvents(transport.maxResponseBytes)
                    .transformWhile { event ->
                        when (event.event) {
                            ROW -> {
                                emit(event)
                                !full()
                            }
                            END -> {
                                val end = tree(event.data)
                                complete = end[REASON]?.asString() == COMPLETE
                                if (!complete) stop = ended(end)
                                false
                            }
                            ERROR -> {
                                stop = failed(event.data)
                                false
                            }
                            else -> true
                        }
                    }
                    // Upstream of the collector: oversized lines/events fail immediately; connection losses retry.
                    .catch { dropped ->
                        when (dropped) {
                            is ResponseTooLargeException ->
                                throw transport.responseTooLarge(Exchange.QUERY, dropped).exception(what())
                            is IOException ->
                                stop = lost("The connection of the stream of $path was lost ($dropped).", dropped)
                            else -> throw dropped
                        }
                    }
                    .collect { event ->
                        collector.emit(Positioned.of(row(rowObject(tree(event.data), KIND_STREAM)), event.id))
                        event.id?.let { position = it }
                        emitted++
                        failures = 0
                    }
                if (complete || full()) return null
                return stop ?: lost("The stream of $path was cut off.", IOException("No end event."))
            }

            /** Whether the rows emitted reached the query's limit. */
            private fun full(): Boolean = limit != null && emitted >= limit

            /** A stream that lost its connection, [failure], as the transport answers one: `wow.peer.unavailable`. */
            private fun lost(detail: String, failure: IOException): Stop {
                val problem = PeerProblem.of(FrameworkCodes.PEER_UNAVAILABLE, detail, failure)
                return Stop(problem.exception(what()), problem.retryAfter)
            }

            /** A resumable end, which a hold that expired asks to take again at once; another is thrown. */
            private fun ended(end: JsonNode): Stop {
                val reason = end[REASON]?.asString()
                val ended = IllegalStateException("The stream of $path ended: $reason.")
                if (end[RESUMABLE]?.asBoolean() != true) throw ended
                return Stop(ended, Duration.ZERO.takeIf { reason == HOLD_EXPIRED })
            }

            /** A problem a retry may get past, after its `Retry-After`; another is thrown. */
            private fun failed(data: String): Stop {
                val problem = Problems.ofMembers(data)
                val failed = problem.exception(what())
                if (!problem.retriesQuery) throw failed
                return Stop(failed, problem.retryAfter)
            }

            /**
             * How long to wait before asking for the stream again after [stop], as the transport's retry policy says;
             * its cause is thrown once the policy's attempts in a row read no row, or when the stream cannot be asked
             * for again: rows were read that have no position.
             */
            fun delayAfter(stop: Stop): Duration {
                if (position == null && emitted > 0) throw stop.cause
                failures++
                return transport.retry.delayBefore(failures, stop.retryAfter) ?: throw stop.cause
            }
        }

        override suspend fun paged(query: PagedQuery): PagedList<R> {
            check(query)
            val page = envelopeObject(ok(post(KIND_PAGED, query)), KIND_PAGED, LIST)
            val list = arrayField(page, LIST, KIND_PAGED).elements().map { row(rowObject(it, KIND_PAGED)) }
            return PagedList(
                optionalLong(page, TOTAL, KIND_PAGED),
                list,
                optionalBoolean(page, EXACT, KIND_PAGED) ?: false,
            )
        }

        override suspend fun cursor(query: CursorQuery): CursorPage<R> {
            check(query)
            val page = envelopeObject(ok(post(KIND_CURSOR, query)), KIND_CURSOR, LIST)
            val list = arrayField(page, LIST, KIND_CURSOR).elements().map { row(rowObject(it, KIND_CURSOR)) }
            return CursorPage(
                list,
                optionalString(page, NEXT_CURSOR, KIND_CURSOR),
            )
        }

        override suspend fun count(query: CountQuery): CountResult {
            val body = envelopeObject(ok(post(KIND_COUNT, query)), KIND_COUNT)
            return CountResult(
                requireLong(requiredField(body, COUNT, "integer", KIND_COUNT), COUNT, KIND_COUNT),
                requireBoolean(requiredField(body, EXACT, "boolean", KIND_COUNT), EXACT, KIND_COUNT),
            )
        }

        override fun <G : Any> aggregate(query: AggregationQuery, groupType: Class<G>): Flow<G> = flow {
            val rows = envelopeArray(ok(post(KIND_AGGREGATE, query)), ROWS, KIND_AGGREGATE)
            emitAll(rows.elements().map { decode(it, groupType) }.asFlow())
        }

        private suspend fun post(kind: String, query: Any): Answer<ByteArray> =
            transport.exchange(request(kind, query), Exchange.QUERY)

        private fun request(kind: String, query: Any, headers: Map<String, String> = emptyMap()): PeerRequest {
            val body = QueryProtocolJson.mapper.valueToTree<ObjectNode>(query).put(KIND, kind)
            return PeerRequest(
                context,
                path,
                scoped.caller,
                scoped.root(),
                headers + scoped.headers(),
                QueryProtocolJson.mapper.writeValueAsBytes(body)
            )
        }

        fun ok(answer: Answer<ByteArray>): JsonNode = when (answer) {
            is Answer.Ok -> tree(answer.value)
            is Answer.Problem -> throw answer.problem.exception(what())
        }

        fun what(): String = "The query of $path"

        /**
         * The response [node] of a [kind] query as an [ObjectNode], naming only the query path, expected field (if
         * any) and received JSON kind — never any response value — when the payload is another JSON kind.
         */
        private fun envelopeObject(node: JsonNode, kind: String, expectedArrayField: String? = null): ObjectNode =
            node as? ObjectNode ?: throw IllegalStateException(
                if (expectedArrayField == null) {
                    "${what()} ($kind) expected a JSON object, got ${nodeKind(node)}."
                } else {
                    "${what()} ($kind) expected a JSON object with array field '$expectedArrayField', got ${nodeKind(node)}."
                },
            )

        /** One row [node] of a [kind] query as an [ObjectNode], naming only the received JSON kind on mismatch. */
        private fun rowObject(node: JsonNode, kind: String): ObjectNode =
            node as? ObjectNode ?: throw IllegalStateException(
                "${what()} ($kind) expected a JSON object row, got ${nodeKind(node)}.",
            )

        /** The required array [field] of a [kind] query's response [node], validated without echoing payload values. */
        private fun envelopeArray(node: JsonNode, field: String, kind: String): ArrayNode =
            arrayField(envelopeObject(node, kind, field), field, kind)

        private fun arrayField(envelope: ObjectNode, field: String, kind: String): ArrayNode {
            val value = requiredField(envelope, field, "array", kind)
            return value as? ArrayNode ?: throw IllegalStateException(
                "${what()} ($kind) expected array field '$field', got ${nodeKind(value)}.",
            )
        }

        private fun requiredField(envelope: ObjectNode, field: String, expected: String, kind: String): JsonNode =
            envelope.get(field) ?: throw IllegalStateException(
                "${what()} ($kind) expected $expected field '$field', but it is missing.",
            )

        private fun optionalLong(envelope: ObjectNode, field: String, kind: String): Long? {
            val value = envelope.get(field) ?: return null
            if (value.isNull) return null
            return requireLong(value, field, kind)
        }

        private fun requireLong(value: JsonNode, field: String, kind: String): Long {
            if (!value.isIntegralNumber || !value.canConvertToLong()) {
                throw IllegalStateException(
                    "${what()} ($kind) expected integer field '$field', got ${nodeKind(value)}.",
                )
            }
            return value.asLong()
        }

        private fun optionalBoolean(envelope: ObjectNode, field: String, kind: String): Boolean? {
            val value = envelope.get(field) ?: return null
            if (value.isNull) return null
            return requireBoolean(value, field, kind)
        }

        private fun requireBoolean(value: JsonNode, field: String, kind: String): Boolean {
            if (!value.isBoolean) {
                throw IllegalStateException(
                    "${what()} ($kind) expected boolean field '$field', got ${nodeKind(value)}.",
                )
            }
            return value.asBoolean()
        }

        private fun optionalString(envelope: ObjectNode, field: String, kind: String): String? {
            val value = envelope.get(field) ?: return null
            if (value.isNull) return null
            if (!value.isString) {
                throw IllegalStateException(
                    "${what()} ($kind) expected string field '$field', got ${nodeKind(value)}.",
                )
            }
            return value.asString()
        }
    }

    private inner class Snapshots<S : Any>(
        override val type: AggregateType,
        private val stateType: Class<S>,
        scoped: Scoped,
    ) : Rows<Snapshot<S>>(type.context, queryPath(type, QueryRoutes.SNAPSHOT), scoped, ::wholeRecords, {
        it.toSnapshot(type, stateType)
    }),
        TenantSnapshotQueries<S> {
        override fun <T : Any> dynamic(rowType: Class<T>): RowQueries<T> =
            Rows(context, path, scoped) { decode(it, rowType) }

        override suspend fun state(id: String): Snapshot<S>? =
            read(type.ref(scoped.target?.tenantId ?: scoped.caller.tenantId, id), null)

        override suspend fun state(ref: AggregateRef): Snapshot<S>? {
            requireUse(ref.type == type) { "$ref is not an aggregate of $type." }
            return read(ref, ref.tenantId)
        }

        override suspend fun state(id: String, minVersion: Int): Snapshot<S>? =
            read(type.ref(scoped.target?.tenantId ?: scoped.caller.tenantId, id), null, minVersion)

        override suspend fun state(ref: AggregateRef, minVersion: Int): Snapshot<S>? {
            requireUse(ref.type == type) { "$ref is not an aggregate of $type." }
            return read(ref, ref.tenantId, minVersion)
        }

        /**
         * The latest state of [ref], at [minVersion] or later when given: null when there is none, the caller may not
         * see it, or it is in another tenant; a peer's 409 `wow.query.min-version-not-reached` is a
         * [MinVersionNotReachedException] with the version it names.
         */
        private suspend fun read(ref: AggregateRef, tenantId: String?, minVersion: Int? = null): Snapshot<S>? {
            minVersion?.let { requireUse(it >= 1) { "A committed state has a version from 1." } }
            val query = minVersion?.let { "?$MIN_VERSION=$it" }.orEmpty()
            val path = statePath(type, ref.id, query)
            val request = PeerRequest(type.context, path, scoped.caller, scoped.root(), scoped.headers())
            val view = when (val answer = transport.exchange(request, Exchange.QUERY)) {
                is Answer.Ok -> tree(answer.value)
                is Answer.Problem -> when {
                    answer.problem.isNotFound(FrameworkCodes.AGGREGATE_NOT_FOUND) -> return null
                    minVersion != null && answer.problem.code == FrameworkCodes.QUERY_MIN_VERSION_NOT_REACHED ->
                        throw MinVersionNotReachedException(ref, minVersion, answer.problem.version ?: 0)
                    else -> throw answer.problem.exception("The state of $ref")
                }
            }
            // The snapshot record's shape, a snapshot query's row.
            val snapshot = requireObject(view, "The state of $ref").toSnapshot(type, stateType)
            return snapshot.takeUnless { tenantId != null && it.ref.tenantId != tenantId }
        }
    }

    private inner class Events(override val type: AggregateType, scoped: Scoped) :
        Rows<EventStream>(
            type.context,
            queryPath(type, QueryRoutes.EVENTS),
            scoped,
            ::wholeRecords,
            { record -> record.toEventStream(type) { name, revision -> models.eventClassOf(type, name, revision) } },
        ),
        EventQueries {
        override fun <T : Any> dynamic(rowType: Class<T>): RowQueries<T> =
            Rows(context, path, scoped) { decode(it, rowType) }
    }

    @OptIn(ExperimentalWowApi::class)
    private inner class Datasets<R : Any>(
        override val name: DatasetName,
        scoped: Scoped,
        context: String = name.context,
        path: String = datasetPath(name),
        row: (ObjectNode) -> R,
    ) : Rows<R>(context, path, scoped, row = row),
        DatasetQueries<R> {
        override fun <T : Any> dynamic(rowType: Class<T>): DatasetQueries<T> =
            Datasets(name, scoped, context, path) { decode(it, rowType) }
    }

    /** Why a request of a stream stopped short of complete: its [cause], and the wait the peer asked for. */
    private class Stop(val cause: Exception, val retryAfter: Duration? = null)

    /** Whether this problem is the 404 of [code]: an answer of no match, not of a missing dataset or route. */
    private fun PeerProblem.isNotFound(code: String): Boolean = status == NOT_FOUND && this.code == code

    companion object {
        /** The header of a revealing read: `Wow-Reveal: display`. */
        private val REVEAL_HEADER = mapOf(WowHeaders.REVEAL to WowHeaders.REVEAL_DISPLAY)
        private const val NOT_FOUND = 404
        private const val KIND = "kind"
        private const val KIND_SINGLE = "single"
        private const val KIND_LIST = "list"
        private const val KIND_STREAM = "stream"
        private const val KIND_PAGED = "paged"
        private const val KIND_CURSOR = "cursor"
        private const val KIND_COUNT = "count"
        private const val KIND_AGGREGATE = "aggregate"
        private const val LAST_EVENT_ID = "Last-Event-ID"
        private const val ROW = "row"
        private const val END = "end"
        private const val ERROR = "error"
        private const val RESUMABLE = "resumable"
        private const val REASON = "reason"
        private const val COMPLETE = "complete"
        private const val HOLD_EXPIRED = "hold-expired"
        private const val TOTAL = "total"
        private const val COUNT = "count"
        private const val LIST = "list"
        private const val ROWS = "rows"
        private const val EXACT = "exact"
        private const val NEXT_CURSOR = "nextCursor"
        private const val MIN_VERSION = "minVersion"

        private fun encode(segment: String): String = HttpTransport.encode(segment)

        private fun queryPath(type: AggregateType, model: String) =
            "/${encode(type.context)}/${encode(type.name)}/$model/${QueryRoutes.SEGMENT}"

        private fun statePath(type: AggregateType, id: String, query: String) =
            "/${encode(type.context)}/${encode(type.name)}/${encode(id)}/state$query"

        @OptIn(ExperimentalWowApi::class)
        internal fun datasetPath(name: DatasetName): String = datasetPath(name.context, name.name)

        internal fun datasetPath(context: String, dataset: String): String =
            "/wow/dataset/${encode(context)}/${encode(dataset)}/${QueryRoutes.SEGMENT}"

        private fun tree(body: ByteArray): JsonNode = ClientJson.mapper.readTree(body)

        private fun tree(body: String): JsonNode = ClientJson.mapper.readTree(body)

        private fun nodeKind(node: JsonNode): String = node.nodeType.name.lowercase()

        private fun requireObject(node: JsonNode, what: String): ObjectNode =
            node as? ObjectNode ?: throw IllegalStateException("$what expected a JSON object, got ${nodeKind(node)}.")

        private fun JsonNode.elements(): List<JsonNode> = iterator().asSequence().toList()

        /** A typed row reads the whole record: a projection leaves out fields it needs. */
        private fun wholeRecords(query: Any) {
            val projection = (query as? ProjectionCapable<*>)?.projection ?: return
            requireUse(projection.include.isEmpty() && projection.exclude.isEmpty()) {
                "A typed query reads whole records: run a projection through dynamic()."
            }
        }
    }
}

/**
 * The aggregate types of the peers by their state classes, and the classes of their events: a [StateView] names its
 * aggregate, the view a peer's api generates; the contracts on the class path name each aggregate's state schema
 * (`#/$defs/<key>`), whose class (`x-wow-class`) a caller queries the snapshots of, and each event's schema, whose
 * class (`x-wow-class`) an event body is decoded as when [classLoader] has it. An aggregate's events are known
 * by the names a node answers them under ([EventManifest.namesIn][me.ahoo.wow.manifest.EventManifest.namesIn]):
 * `context.aggregate.<name>`, for its name and each former one, as a published stream's consumer knows them.
 */
internal class PeerModels(
    private val types: Map<String, List<AggregateType>>,
    private val events: Map<AggregateType, Map<String, Declared>> = emptyMap(),
    private val classLoader: () -> ClassLoader? = { Thread.currentThread().contextClassLoader },
) {
    private val eventClasses = ConcurrentHashMap<String, Optional<Class<*>>>()

    /**
     * The aggregate type whose state is of [stateType], or that the [StateView] [stateType] names.
     *
     * @throws IllegalArgumentException when no contract, or several, have an aggregate of that state.
     */
    fun typeOf(stateType: Class<*>): AggregateType {
        StateView.typeOf(stateType)?.let { return it }
        val found = types[stateType.name].orEmpty()
        requireUse(found.isNotEmpty()) { "No contract has an aggregate whose state is ${stateType.name}." }
        requireUse(found.size == 1) { "The aggregates $found share the state ${stateType.name}: query them by type." }
        return found.single()
    }

    /** An event as a contract declares it: the [className] its body is read into, at its [revision]. */
    class Declared(val className: String, val revision: Int)

    /**
     * The class of [type]'s event [name] at [revision], as a node answers it (`context.aggregate.<name>`, or a former
     * name), that the contract names at that revision, or null when it names none, declares another revision (a body
     * of another shape, which stays a tree, as a published stream's consumer keeps it), or the class path lacks it.
     */
    fun eventClassOf(type: AggregateType, name: String, revision: Int): Class<*>? {
        val className = events[type]?.get(name)?.takeIf { it.revision == revision }?.className ?: return null
        return eventClasses.computeIfAbsent(className) {
            Optional.ofNullable(
                try {
                    Class.forName(className, false, classLoader() ?: PeerModels::class.java.classLoader)
                } catch (_: ClassNotFoundException) {
                    null
                },
            )
        }.orElse(null)
    }

    companion object {
        /** The aggregates of every context in [manifests], by their state `x-wow-class`, and the classes of their events. */
        fun of(manifests: List<Manifest>): PeerModels = PeerModels(
            manifests.flatMap { manifest ->
                manifest.contexts.flatMap { context ->
                    context.aggregates.mapNotNull { aggregate ->
                        schemaClassName(aggregate.state.schema, manifest.defs)?.let { binary ->
                            binary to AggregateType(context.name, aggregate.name)
                        }
                    }
                }
            }.groupBy({ it.first }, { it.second }).mapValues { (_, types) -> types.distinct() },
            manifests.flatMap { manifest ->
                manifest.contexts.flatMap { context ->
                    context.aggregates.map { aggregate ->
                        AggregateType(context.name, aggregate.name) to aggregate.events
                            .flatMap { event ->
                                val className = schemaClassName(event.schema, manifest.defs)
                                    ?: return@flatMap emptyList()
                                val declared = Declared(className, event.revision)
                                event.namesIn(context.name, aggregate.name).map { it to declared }
                            }.toMap()
                    }
                }
            }.toMap(),
        )
    }
}
