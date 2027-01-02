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

package me.ahoo.wow.mongo.query

import com.mongodb.MongoException
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.client.AggregateIterable
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.CountOptions
import com.mongodb.client.model.Filters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.mongoRead
import me.ahoo.wow.mongo.query.pipeline.MongoAggregationCompiler
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.tieBreakerDirection
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.StorageTimeoutException
import org.bson.Document
import org.bson.conversions.Bson
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

/**
 * A query backend of one aggregate type on MongoDB: the four primitives over one of the aggregate type's own
 * collections, compiled by the 9.x filter, sort and aggregation compilers ([MongoMatchCompiler],
 * [MongoAggregationCompiler]) on the bindings of [MongoQuerySchemaAdapter], its documents read as [documents] says: its
 * snapshot collection, which `MongoSnapshotStore` writes, records of the shape of
 * `SnapshotRecord.toQueryRecord()` ([MongoSnapshotDocuments]); or its log collection, one record
 * per stream ([MongoEventDocuments]). Records are projected as [MongoProjections] says.
 *
 * Every command carries `maxTimeMS` of the admitted timeout, and MongoDB cancelling it there is a
 * [StorageTimeoutException]; driver reads also run interruptibly ([mongoRead]) on [dispatcher], virtual threads by
 * default, so a lost reply or a caller that leaves ends the read and closes its socket at once. A bounded count is
 * `countDocuments` with `limit = n + 1`. Lists and offset pages end their sort with the documents' tie-breakers (a
 * snapshot's tenant and aggregate ID), so their order is total; a keyset page orders by the cursor's sort alone, which
 * admission ended with the identity.
 * A collection not created yet holds no documents, so every primitive answers as over an empty collection, once
 * [before] let it.
 */
@InternalWowApi
class MongoSnapshotQueryBackend internal constructor(
    override val ref: QueryModelRef,
    private val collection: MongoCollection<Document>,
    /** How many documents a streamed list fetches at a time. */
    private val fetchSize: Int = DEFAULT_FETCH_SIZE,
    private val dispatcher: CoroutineDispatcher,
    private val documents: MongoQueryDocuments = MongoSnapshotDocuments,
    /** Asked before each query reads: it throws the refusal of a collection that is not to be answered from. */
    private val before: () -> Unit = {},
) : QueryBackend {
    init {
        requireFetchSize(fetchSize)
    }

    override val cursorPositions: CursorPositionCodec = MongoCursorCodec

    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> {
        val find = collection.find(match(query.query.filter, query))
            .projection(MongoProjections.native(query, unread = documents.unread))
            .sort(totalSort(query))
            .batchSize(fetchSize)
            .maxTime(query.timeout)
        val limited = query.query.limit?.let(find::limit) ?: find
        return rows(query.timeout, limited::cursor) { row(query, it) }
    }

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
        dispatcher.mongoRead {
            timed(query.timeout) {
                before()
                when (window) {
                    is PageWindow.Offset -> offset(query, window)
                    is PageWindow.Keyset -> keyset(query, window)
                }
            }
        }

    private fun offset(query: AdmittedQuery<Queryable<*>>, window: PageWindow.Offset): BackendPage {
        val filter = match(query.query.filter, query)
        val rows = if (window.limit == 0) {
            emptyList()
        } else {
            collection.find(filter)
                .projection(MongoProjections.native(query, unread = documents.unread))
                .sort(totalSort(query))
                .skip(Math.toIntExact(window.offset))
                .limit(window.limit)
                .batchSize(window.limit)
                .maxTime(query.timeout)
                .cursor()
                .use { cursor ->
                    buildList {
                        while (cursor.hasNext()) add(row(query, cursor.next()))
                    }
                }
        }
        val total = if (window.withTotal) count(filter, window.totalLimit?.let { it + 1L }, query.timeout) else null
        return BackendPage(rows, total)
    }

    /**
     * One keyset window after [PageWindow.Keyset.after], ordered by the cursor sort's physical fields as the documents
     * read them best ([MongoQueryDocuments.keyed]). Each row's position is the BSON values at the cursor sort's own
     * fields of the native document, read before the record is projected: the keyed sort never changes a cursor's form.
     */
    private fun keyset(query: AdmittedQuery<Queryable<*>>, window: PageWindow.Keyset): BackendPage {
        val sort = physicalSort(query, query.query.sort)
        val paths = sort.map { it.field.path }
        val keyed = documents.keyed(sort, query.pinnedTenant)
        val match = match(query.query.filter, query)
        val filter = window.after?.let {
            val position = MongoKeyset.checked(sort, it.values)
            val after = keyed.values(position)?.let { values -> MongoKeyset.after(keyed.afterSort, values) }
                ?: MongoKeyset.after(sort, position)
            Filters.and(match, after)
        } ?: match
        val positions = ArrayList<CursorPosition>()
        val rows = collection.find(filter)
            .projection(MongoProjections.native(query, paths, documents.unread))
            .sort(MongoKeyset.sort(keyed.sort))
            .limit(window.limit)
            .batchSize(window.limit)
            .maxTime(query.timeout)
            .cursor()
            .use { cursor ->
                buildList {
                    while (cursor.hasNext()) {
                        val document = cursor.next()
                        positions += CursorPosition(paths.map { MongoKeyset.valueAt(document, it) })
                        add(row(query, document))
                    }
                }
            }
        return BackendPage(rows, positions = positions)
    }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long = dispatcher.mongoRead {
        timed(query.timeout) {
            before()
            count(
                match(query.query.filter, query),
                query.query.limit?.let { it + 1L },
                query.timeout,
            )
        }
    }

    /** [filter], of [query], within the documents' [MongoQueryDocuments.scope]. */
    private fun match(filter: FilterExpression, query: AdmittedQuery<*>): Bson = scoped(
        MongoMatchCompiler.compile(filter, query),
        scopeOf(filter, query.pinnedTenant),
    )

    /**
     * The documents' [MongoQueryDocuments.scope] and, under a [pinned][AdmittedQuery.pinnedTenant] [tenant], that
     * tenant's keys ([MongoQueryDocuments.keysOf]), or those of the aggregates [filter] pins.
     */
    private fun scopeOf(filter: FilterExpression, tenant: String?): Bson? {
        val keys = tenant?.let { tenantId ->
            aggregatesOf(filter)?.let { documents.keysOf(tenantId, it) } ?: documents.keysOf(tenantId)
        }
        return listOfNotNull(documents.scope, keys).let { if (it.size > 1) Filters.and(it) else it.singleOrNull() }
    }

    /** The aggregates [filter] pins, as admission adds them: an aggregate ID filter, alone or among an AND's operands. */
    private fun aggregatesOf(filter: FilterExpression): Collection<String>? = when (filter) {
        is AggregateIdFilter -> listOf(filter.value)
        is AggregateIdsFilter -> filter.values
        is AndFilter -> filter.operands.firstNotNullOfOrNull(::aggregatesOf)
        else -> null
    }

    /**
     * The documents matching [filter]; with a [limit], at most `limit` of them.
     *
     * [CountOptions.limit] only accepts a 32-bit [Int], so when [limit] exceeds [Int.MAX_VALUE] (e.g. a bounded count
     * or total with limit [Int.MAX_VALUE], whose probe limit is `Int.MAX_VALUE + 1L`), run the equivalent count
     * aggregation pipeline with a 64-bit `$limit` rather than clamping to [Int.MAX_VALUE], which would hide matches
     * above the limit and misreport `exact = true`.
     */
    private fun count(filter: Bson, limit: Long?, timeout: Duration?): Long {
        if (limit != null && limit > Int.MAX_VALUE.toLong()) {
            val pipeline = listOf(
                Aggregates.match(filter),
                Document("\$limit", limit),
                Document("\$group", Document("_id", 1).append("n", Document("\$sum", 1))),
            )
            val result = collection.aggregate(pipeline).maxTime(timeout).first()
            return (result?.get("n") as? Number)?.toLong() ?: 0L
        }
        val options = CountOptions()
        limit?.let { options.limit(it.toInt()) }
        timeout?.let { options.maxTime(maxTimeMillis(it), TimeUnit.MILLISECONDS) }
        return collection.countDocuments(filter, options)
    }

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> {
        val limit = (window as? GroupWindow.First)?.limit
        // Without groups, `$group` with a null id emits nothing over no documents: the core emits the empty summary.
        val pipeline = collection.aggregate(
            MongoAggregationCompiler.compile(
                query,
                limit,
                scopeOf(query.query.filter, query.pinnedTenant),
            ),
        )
            .allowDiskUse(true)
            .maxTime(query.timeout)
        return rows(query.timeout, pipeline::cursor) { group(query.query, it) }
    }

    /**
     * Streams rows from a MongoDB cursor opened by [open], interrupting each network read ([mongoRead]) on timeout or
     * cancellation while letting buffered rows (`available() > 0`) flow without per-row interrupt setup. Closing runs
     * under [NonCancellable] with a short bound when the consumer stops between reads (so healthy servers receive
     * `killCursors`), and off the caller's path on a bounded virtual thread when a read itself was interrupted (so a
     * paused server never delays returning the timeout/cancellation or releasing the query permit).
     */
    private fun rows(
        timeout: Duration?,
        open: () -> MongoCursor<Document>,
        map: (Document) -> ObjectNode,
    ): Flow<ObjectNode> = flow {
        var cursor: MongoCursor<Document>? = null
        var readInterrupted = false
        try {
            val opened = try {
                dispatcher.mongoRead {
                    timed(timeout) {
                        before()
                        open().also { cursor = it }
                    }
                }
            } catch (cancelled: CancellationException) {
                readInterrupted = true
                throw cancelled
            }
            while (opened.available() > 0 || hasNext(opened, timeout) { readInterrupted = true }) {
                emit(map(opened.next()))
            }
        } finally {
            cursor?.let { closeCursor(it, readInterrupted) }
        }
    }

    private suspend fun hasNext(
        cursor: MongoCursor<Document>,
        timeout: Duration?,
        onInterrupted: () -> Unit,
    ): Boolean = try {
        dispatcher.mongoRead { timed(timeout) { cursor.hasNext() } }
    } catch (cancelled: CancellationException) {
        onInterrupted()
        throw cancelled
    }

    private suspend fun closeCursor(cursor: MongoCursor<Document>, readInterrupted: Boolean) {
        if (readInterrupted) {
            closeInBackground(cursor)
            return
        }
        withContext(NonCancellable) {
            withTimeoutOrNull(CURSOR_CLOSE_TIMEOUT) {
                try {
                    dispatcher.mongoRead { cursor.close() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
                    // Best-effort server cursor cleanup; the query's own outcome stands.
                }
            }
        }
    }

    /** Closes [cursor] off the caller's path with a bounded wait so a dead server cannot delay returning or leak threads. */
    private fun closeInBackground(cursor: MongoCursor<Document>) {
        if (!closePermits.tryAcquire()) {
            log.debug("Skipped background MongoDB cursor close: {} closes already in flight.", CURSOR_CLOSE_LIMIT)
            return
        }
        val closer = Thread.ofVirtual().name("wow-mongo-cursor-close").start {
            try {
                cursor.close()
            } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
                // Best-effort server cursor cleanup; the caller has already returned.
            } finally {
                closePermits.release()
            }
        }
        Thread.ofVirtual().name("wow-mongo-cursor-close-timer").start {
            try {
                closer.join(CURSOR_CLOSE_TIMEOUT.inWholeMilliseconds)
                if (closer.isAlive) closer.interrupt()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** The query record of [document], projected. */
    private fun row(query: AdmittedQuery<Queryable<*>>, document: Document): ObjectNode =
        MongoProjections.project(query, documents.record(document))

    /**
     * The sort of a list or an offset page: the query's, as the documents read it best ([MongoQueryDocuments.keyed]),
     * then the documents' tie-breakers (the unique key) where it does not name them, in the direction the core ends the
     * query's own sort with its key, so a page boundary never splits tied records nondeterministically.
     */
    private fun totalSort(query: AdmittedQuery<Queryable<*>>): Bson? {
        val sort = documents.keyed(physicalSort(query, query.query.sort), query.pinnedTenant).sort
        val keys = documents.tieBreakers?.let { fixed ->
            val named = sort.map { it.field.path }.toSet()
            val direction = query.query.sort.tieBreakerDirection()
            fixed.filterNot(named::contains).map { Sort(QueryField(it), direction) }
        } ?: query.tieBreakers.map {
            it.copy(field = QueryField(MongoSnapshotDocuments.checked(it.field.path)))
        }
        return MongoKeyset.sort(sort + keys)
    }

    private fun physicalSort(query: AdmittedQuery<*>, sort: List<Sort>): List<Sort> = sort.map {
        it.copy(field = QueryField(MongoSnapshotDocuments.checked(query.physicalPath(it.field))))
    }

    /** One group's row: its keys under their aliases, then each metric, in the query's order. */
    private fun group(query: AggregationQuery, document: Document): ObjectNode = nodes.objectNode().apply {
        query.groupBy.forEach { set(it.alias, ExactBson.node(document[it.alias])) }
        query.metrics.forEach { metric ->
            val value = document[metric.alias]
            set(
                metric.alias,
                when (metric) {
                    is AggregationMetric.Count, is AggregationMetric.DistinctCount ->
                        nodes.numberNode((value as Number).toLong())
                    is AggregationMetric.Numeric if metric.function == AggregationFunction.SUM ->
                        integerWhenWhole(ExactBson.node(value))
                    is AggregationMetric.Numeric if metric.function == AggregationFunction.AVG ->
                        decimalWhenBigInteger(ExactBson.node(value))
                    else -> ExactBson.node(value)
                },
            )
        }
    }

    /**
     * [sum], an integer when it is a decimal of scale 0 within 64 bits: [MongoAggregationCompiler] adds whole numbers
     * as decimals, and a caller in the process reads their sum as a `Long`, which takes no decimal. Whole sums of
     * scale 0 past 64 bits are already `BigIntegerNode`s from [ExactBson.node].
     */
    private fun integerWhenWhole(sum: JsonNode): JsonNode {
        val whole = sum.takeIf(JsonNode::isBigDecimal)?.decimalValue()?.takeIf { it.scale() == 0 }?.unscaledValue()
        return when {
            whole == null -> sum
            whole.bitLength() < Int.SIZE_BITS -> nodes.numberNode(whole.toInt())
            else -> nodes.numberNode(whole.longValueExact())
        }
    }

    /** Keeps a plain-field `AVG` a decimal node even when its exact value is a whole number past 64 bits (#10813). */
    private fun decimalWhenBigInteger(node: JsonNode): JsonNode =
        if (node.isBigInteger) nodes.numberNode(BigDecimal(node.bigIntegerValue())) else node

    private fun <T> FindIterable<T>.maxTime(timeout: Duration?) =
        timeout?.let { maxTime(maxTimeMillis(it), TimeUnit.MILLISECONDS) } ?: this

    private fun <T> AggregateIterable<T>.maxTime(timeout: Duration?) =
        timeout?.let { maxTime(maxTimeMillis(it), TimeUnit.MILLISECONDS) } ?: this

    internal companion object {
        const val DEFAULT_FETCH_SIZE: Int = 256

        /** Refuses a [fetchSize] MongoDB would not take as a batch: by the storages too, before their first binding. */
        fun requireFetchSize(fetchSize: Int) = require(fetchSize >= 1) { "fetchSize must be at least 1." }

        /** MongoDB's error code of an operation that exceeded its `maxTimeMS`. */
        const val MAX_TIME_MS_EXPIRED = 50

        /** MongoDB's error code of a `$toDouble` / `$convert` failure (raised by our stored out-of-range guard). */
        const val CONVERSION_FAILURE = 241

        /** How long a closing cursor waits for `killCursors` before interrupting it on an unresponsive server. */
        private val CURSOR_CLOSE_TIMEOUT = 500.milliseconds

        private const val CURSOR_CLOSE_LIMIT = 16

        /** Bounds concurrent fire-and-forget cursor closes after interrupted reads so dead servers cannot stack threads. */
        private val closePermits = Semaphore(CURSOR_CLOSE_LIMIT)
        private val log = LoggerFactory.getLogger(MongoSnapshotQueryBackend::class.java)

        private val nodes: JsonNodeFactory = JsonNodeFactory.instance

        /** [timeout] in whole milliseconds, rounded up and at least 1, since `0` would disable the limit. */
        fun maxTimeMillis(timeout: Duration): Long {
            val millis = timeout.toMillis()
            val rounded = if (timeout > Duration.ofMillis(millis)) millis + 1 else millis
            return rounded.coerceAtLeast(1)
        }

        /**
         * Runs [block]: MongoDB stopping it at its `maxTimeMS` fails as a [StorageTimeoutException], a transient failure
         * or this node's closed client as a [me.ahoo.wow.spi.StorageUnavailableException] ([MongoFailures.translate]).
         */
        inline fun <T> timed(timeout: Duration?, block: () -> T): T = try {
            block()
        } catch (error: MongoExecutionTimeoutException) {
            throw expired(timeout, error)
        } catch (error: MongoException) {
            throw when (error.code) {
                MAX_TIME_MS_EXPIRED -> expired(timeout, error)
                CONVERSION_FAILURE -> QueryExecutionException("Query expression value must be finite.", error)
                else -> MongoFailures.translate(error)
            }
        } catch (error: IllegalStateException) {
            // This node's client closed, as the node shuts down: unavailable, as for every store.
            throw MongoFailures.translate(error)
        }

        /** [error] as a [StorageTimeoutException] of [timeout]; as it is when the query had no timeout. */
        fun expired(timeout: Duration?, error: MongoException): RuntimeException =
            timeout?.let { StorageTimeoutException(it, error) } ?: error
    }
}
