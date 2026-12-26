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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ShardStatistics
import co.elastic.clients.transport.TransportException
import co.elastic.clients.transport.rest5_client.low_level.ResponseException
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import org.apache.hc.core5.http.ContentTooLongException
import java.io.IOException
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Tells a transient failure of Elasticsearch from a defect: the first is a [StorageUnavailableException], so the
 * runtime answers it as a retryable error, the second stays the client's exception.
 *
 * Transient are a request that never got an answer (a connection refused, reset or timed out: a [TransportException]
 * or an [IOException]) and an answer that says the cluster cannot take it now: `429` (rejected, a queue is full),
 * `502`, `503` (no master, shards not ready) and `504`; a `429` is a cluster at its capacity, a
 * [StorageBusyException]. An answer longer than the client holds in memory ([tooLarge]) and a request whose body
 * exceeds Elasticsearch's `http.max_content_length` (`413`, [isContentTooLarge]) are not: retrying the same request
 * fails the same way.
 */
internal object ElasticsearchFailures {
    private val TRANSIENT_STATUSES = setOf(TOO_MANY_REQUESTS, 502, 503, 504)

    /** The status Elasticsearch answers a write whose sequence number guard failed with. */
    const val CONFLICT = 409

    /** The status Elasticsearch (or a proxy) answers a request whose body exceeds `http.max_content_length` with. */
    const val CONTENT_TOO_LARGE = 413

    /** The status of a request the cluster rejected at its capacity (a full queue). */
    const val TOO_MANY_REQUESTS = 429

    /** The status of a request the account is not granted: a privilege it lacks. */
    const val FORBIDDEN = 403

    /** The status of a missing index or document. */
    const val NOT_FOUND = 404

    /** The status of a request Elasticsearch refused as malformed: a document it cannot parse, say. */
    const val BAD_REQUEST = 400

    /** Whether [status] is an answer that the cluster cannot take the request now. */
    fun isTransient(status: Int): Boolean = status in TRANSIENT_STATUSES

    /** Whether [failure] is a transient failure of the cluster or the connection. */
    fun isTransient(failure: Throwable): Boolean = when (failure) {
        is ElasticsearchException -> isTransient(failure.status())
        is TransportException, is IOException -> tooLarge(failure) == null && !isContentTooLarge(failure)
        else -> false
    }

    /**
     * Whether [failure] or a cause of it is HTTP `413` (Content Too Large) — whether Elasticsearch parsed an error
     * body ([ElasticsearchException]), returned an empty or non-JSON body ([TransportException]), or the low-level
     * client threw [ResponseException] (#10754).
     */
    fun isContentTooLarge(failure: Throwable): Boolean = causes(failure).any { cause ->
        when (cause) {
            is ElasticsearchException -> cause.status() == CONTENT_TOO_LARGE
            is TransportException -> cause.statusCode() == CONTENT_TOO_LARGE
            is ResponseException -> cause.response.statusCode == CONTENT_TOO_LARGE
            else -> false
        }
    }

    /**
     * The client's refusal, [failure] or a cause of it, of an answer longer than it holds in memory (100 MiB), its
     * message naming both; null for any other failure.
     */
    fun tooLarge(failure: Throwable): ContentTooLongException? =
        causes(failure).firstNotNullOfOrNull { it as? ContentTooLongException }

    /**
     * Whether [failure], a search's, says that its answer does not fit in memory: the client's ([tooLarge]) or the
     * cluster's, whose circuit breaker refuses it (`429`). A search for fewer hits may pass where the same one does not.
     */
    fun isTooMuchAtOnce(failure: Throwable): Boolean = tooLarge(failure) != null || causes(failure).any { cause ->
        cause is ElasticsearchException &&
            (cause.error().type() == CIRCUIT_BREAKING || cause.error().rootCause().any { it.type() == CIRCUIT_BREAKING })
    }

    private fun causes(failure: Throwable): Sequence<Throwable> =
        generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSE_DEPTH)

    /**
     * [failure] as a [StorageBusyException] when it is a `429`, as a [StorageRefusedException] when it is a `413`
     * ([isContentTooLarge], #10754), as a [StorageUnavailableException] when it [isTransient], as a
     * [QueryViolation.StorageUnsupported] rejection when Elasticsearch refused the query for exceeding its
     * `maxClauseCount` ([isTooManyClauses], #8042), else as it is.
     */
    fun translate(failure: Throwable): Throwable = when {
        hasStatus(failure, TOO_MANY_REQUESTS) ->
            StorageBusyException("Elasticsearch is at its capacity; retry later.", failure)
        isContentTooLarge(failure) ->
            StorageRefusedException("Elasticsearch refused the request: it is beyond the HTTP content limit.", failure)
        isTransient(failure) -> StorageUnavailableException("Elasticsearch is unavailable; retry later.", failure)
        isTooManyClauses(failure) -> QueryViolation.StorageUnsupported(TOO_MANY_CLAUSES).rejection()
        else -> failure
    }

    /**
     * Classifies a search or count response whose [shards] reported failed shards:
     * `too_many_clauses` as [QueryViolation.StorageUnsupported]; shard timeouts as [StorageTimeoutException] under a
     * query [timeout] or [StorageUnavailableException] without one; capacity rejections as [StorageBusyException];
     * shard/node unavailability as [StorageUnavailableException]; any other shard failure as [QueryExecutionException].
     */
    fun shardFailure(
        operation: String,
        shards: ShardStatistics,
        timeout: java.time.Duration? = null,
        elapsed: java.time.Duration? = null,
    ): RuntimeException {
        val message = "Elasticsearch $operation failed on [${shards.failed().toLong()}] shard(s)."
        val failures = shards.failures()
        if (failures.isEmpty()) return QueryExecutionException(message)
        val causes = failures.mapNotNull { it.reason() }
        if (causes.any(::hasTooManyClauses)) {
            return QueryViolation.StorageUnsupported(TOO_MANY_CLAUSES).rejection()
        }
        val statuses = failures.mapNotNull { it.status()?.uppercase() }
        val types = causes.flatMapTo(LinkedHashSet(), ::errorCauseTypes)
        return when {
            statuses.any { it in TIMEOUT_SHARD_STATUSES } || types.any { it in TIMEOUT_TYPES } ->
                timeout?.let { StorageTimeoutException(elapsed ?: it) } ?: StorageUnavailableException(message)
            statuses.any { it in BUSY_SHARD_STATUSES } || types.any { it in BUSY } ->
                StorageBusyException(message)
            statuses.any { it in UNAVAILABLE_SHARD_STATUSES } ||
                types.any { it in SHARD_NOT_READY || it in NODE_GONE } ->
                StorageUnavailableException(message)
            else -> QueryExecutionException(message)
        }
    }

    /**
     * Whether [failure] is Elasticsearch refusing a malformed `search_after` cursor (`400` whose cause chain names
     * `search_after`, excluding `too_many_clauses`). Only called on keyset requests carrying a caller-supplied
     * `search_after` array so unrelated 400 filter/window/regex refusals are never misclassified as `InvalidCursor`.
     */
    fun isInvalidSearchAfter(failure: Throwable): Boolean =
        failure is ElasticsearchException &&
            failure.status() == BAD_REQUEST &&
            !isTooManyClauses(failure) &&
            hasSearchAfterMention(failure.error())

    private fun hasSearchAfterMention(root: ErrorCause): Boolean {
        val pending = ArrayDeque<ErrorCause>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty() && visited < MAX_ERROR_CAUSES) {
            visited++
            val current = pending.removeFirst()
            if (current.reason()?.contains(SEARCH_AFTER, ignoreCase = true) == true) return true
            val shards = current.metadata()["failed_shards"]?.toJson()?.toString()
            if (shards != null && shards.contains(SEARCH_AFTER, ignoreCase = true)) return true
            current.causedBy()?.let(pending::addLast)
            current.rootCause().forEach(pending::addLast)
            current.suppressed().forEach(pending::addLast)
        }
        return false
    }

    private fun errorCauseTypes(root: ErrorCause): Set<String> {
        val types = LinkedHashSet<String>()
        val pending = ArrayDeque<ErrorCause>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty() && visited < MAX_ERROR_CAUSES) {
            visited++
            val current = pending.removeFirst()
            current.type()?.let(types::add)
            current.causedBy()?.let(pending::addLast)
            current.rootCause().forEach(pending::addLast)
            current.suppressed().forEach(pending::addLast)
        }
        return types
    }

    /**
     * Whether [failure] is Elasticsearch refusing a query that exceeded the node's `maxClauseCount` (`400` with
     * `too_many_clauses` / `too_many_nested_clauses` or a cause whose reason names `maxClauseCount is set to`, #8042).
     */
    fun isTooManyClauses(failure: Throwable): Boolean =
        failure is ElasticsearchException && failure.status() == BAD_REQUEST && hasTooManyClauses(failure.error())

    /**
     * Whether [failure] is Elasticsearch refusing fields beyond an index's `index.mapping.total_fields.limit` (`400`
     * with `Limit of total fields [n] has been exceeded`, #10757): only its reason tells it from another mapping
     * request refused as an `illegal_argument_exception`.
     */
    fun isFieldLimit(failure: ElasticsearchException): Boolean = failure.status() == BAD_REQUEST &&
        (listOfNotNull(failure.error(), failure.error().causedBy()) + failure.error().rootCause())
            .any { it.reason()?.contains(FIELD_LIMIT) == true }

    private fun hasTooManyClauses(root: ErrorCause): Boolean {
        val pending = ArrayDeque<ErrorCause>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty() && visited < MAX_ERROR_CAUSES) {
            visited++
            val current = pending.removeFirst()
            if (current.type() in TOO_MANY_CLAUSES_TYPES || current.reason()?.contains(MAX_CLAUSE_COUNT) == true) {
                return true
            }
            val shards = current.metadata()["failed_shards"]?.toJson()?.toString()
            if (shards != null &&
                (MAX_CLAUSE_COUNT in shards || TOO_MANY_CLAUSES_TYPES.any { "\"$it\"" in shards })
            ) {
                return true
            }
            current.causedBy()?.let(pending::addLast)
            current.rootCause().forEach(pending::addLast)
            current.suppressed().forEach(pending::addLast)
        }
        return false
    }

    /**
     * The failure of one item of a `_bulk` request, [what] it wrote, answered [status] with error [type] (never
     * Elasticsearch's free-form `reason`, which for mapper errors carries a preview of the field's value): a
     * [StorageUnavailableException] when the cluster cannot take it now ([isTransient]), a
     * [StorageRefusedException] when Elasticsearch refused the document ([BAD_REQUEST] or [CONTENT_TOO_LARGE]), else an
     * [IllegalStateException].
     */
    fun itemFailure(status: Int, what: String, type: String?): RuntimeException {
        val message = "Elasticsearch answered $status for $what: $type"
        return when {
            status == TOO_MANY_REQUESTS -> StorageBusyException(message)
            isTransient(status) -> StorageUnavailableException(message)
            status == BAD_REQUEST || status == CONTENT_TOO_LARGE -> StorageRefusedException(message)
            else -> IllegalStateException(message)
        }
    }

    /**
     * The failure of one document of a multi-document read (an `mget` item), [what] it read, with error [type] alone
     * (never Elasticsearch's `reason`), which carries no status: a [StorageUnavailableException] when its shard cannot
     * serve it yet or its node is gone ([SHARD_NOT_READY], [NODE_GONE]), a [StorageBusyException] when the cluster is at
     * its capacity ([BUSY]), else an [IllegalStateException], which no retry clears (a read the account is not granted,
     * an alias over two indices).
     */
    fun readFailure(what: String, type: String?): RuntimeException {
        val message = "Elasticsearch could not read $what: $type"
        return when (type) {
            in SHARD_NOT_READY, in NODE_GONE -> StorageUnavailableException(message)
            in BUSY -> StorageBusyException(message)
            else -> IllegalStateException(message)
        }
    }

    /** Whether [failure] is Elasticsearch's answer of [status]. */
    fun hasStatus(
        failure: Throwable,
        status: Int
    ): Boolean = failure is ElasticsearchException && failure.status() == status

    /**
     * Whether a bulk item's [status] and error [type] say the alias it was written to does not exist: a write with
     * `require_alias` to a name with no alias, which Elasticsearch refuses instead of creating an index of it.
     */
    fun isMissingAlias(status: Int, type: String?): Boolean = status == NOT_FOUND && isIndexNotFound(type)

    /** Whether an Elasticsearch error [type] says the index does not exist. */
    fun isIndexNotFound(type: String?): Boolean = type == INDEX_NOT_FOUND

    /** Whether [failure] says the index does not exist, or, for a write with `require_alias`, its alias. */
    fun isIndexNotFound(failure: Throwable): Boolean =
        causes(failure).any { it is ElasticsearchException && isIndexNotFound(it.error().type()) }

    /**
     * Whether [failure] says the index's shard cannot serve the request yet (a primary still recovering or not
     * assigned): Elasticsearch answers `503` with one of [SHARD_NOT_READY] while a new index starts. Unwraps the
     * [StorageUnavailableException] [translate] made of it. The answer reaches the client in either of two forms: an
     * [ElasticsearchException] whose error the client parsed, or, for a request whose endpoint takes no error body
     * (a real-time `GET` of a document, say), the low-level client's [ResponseException], whose message carries the
     * body as it came.
     */
    fun isShardNotReady(failure: Throwable): Boolean =
        causes(failure)
            .any { cause ->
                when (cause) {
                    is ElasticsearchException -> cause.status() == UNAVAILABLE && (
                        cause.error().type() in SHARD_NOT_READY ||
                            cause.error().rootCause().any { it.type() in SHARD_NOT_READY }
                        )
                    is ResponseException ->
                        cause.response.statusCode == UNAVAILABLE &&
                            SHARD_NOT_READY.any { type -> "${cause.message}".contains("\"$type\"") }
                    else -> false
                }
            }

    private const val UNAVAILABLE = 503
    private val SHARD_NOT_READY = setOf(
        "no_shard_available_action_exception",
        "illegal_index_shard_state_exception",
        "unavailable_shards_exception",
        "primary_missing_action_exception",
        "shard_not_found_exception",
        "index_shard_closed_exception",
        "index_shard_not_started_exception",
    )

    /** The error types of a node that left or cannot be reached while it served a request. */
    private val NODE_GONE = setOf(
        "node_not_connected_exception",
        "node_disconnected_exception",
        "node_closed_exception",
        "connect_transport_exception",
        "send_request_transport_exception",
    )

    /** The error type of a request the cluster has no memory for. */
    private const val CIRCUIT_BREAKING = "circuit_breaking_exception"

    /** The error types of a cluster at its capacity: a full queue, a circuit breaker. */
    private val BUSY = setOf("es_rejected_execution_exception", CIRCUIT_BREAKING)

    private val TIMEOUT_SHARD_STATUSES = setOf("REQUEST_TIMEOUT", "408", "GATEWAY_TIMEOUT", "504")
    private val TIMEOUT_TYPES = setOf(
        "timeout_exception",
        "search_timeout_exception",
        "task_cancelled_exception",
        "receive_timeout_transport_exception",
    )
    private val BUSY_SHARD_STATUSES = setOf("TOO_MANY_REQUESTS", "429")
    private val UNAVAILABLE_SHARD_STATUSES = setOf(
        "SERVICE_UNAVAILABLE",
        "503",
        "BAD_GATEWAY",
        "502",
    )

    private const val INDEX_NOT_FOUND = "index_not_found_exception"
    private const val MAX_CAUSE_DEPTH = 8
    private const val MAX_ERROR_CAUSES = 64
    private const val MAX_CLAUSE_COUNT = "maxClauseCount is set to"
    private const val FIELD_LIMIT = "Limit of total fields"
    private const val TOO_MANY_CLAUSES = "a query with more clauses than the Elasticsearch node's maxClauseCount"
    private const val SEARCH_AFTER = "search_after"
    private val TOO_MANY_CLAUSES_TYPES = setOf("too_many_clauses", "too_many_nested_clauses")
}

/**
 * Runs [block], again after a pause while it fails because the index's shard is not ready yet
 * ([ElasticsearchFailures.isShardNotReady]), for at most [timeout]: the window right after an index is created or
 * fails over, which a loaded cluster may take seconds to close. The pauses start at [SHARD_READY_FIRST_PAUSE] and
 * double up to [SHARD_READY_MAX_PAUSE]. Any other failure, or the last one, is thrown.
 */
internal suspend fun <T> whenShardReady(timeout: Duration = SHARD_READY_TIMEOUT, block: suspend () -> T): T {
    val start = TimeSource.Monotonic.markNow()
    var pause = SHARD_READY_FIRST_PAUSE
    while (true) {
        try {
            return block()
        } catch (failure: StorageUnavailableException) {
            if (start.elapsedNow() + pause > timeout || !ElasticsearchFailures.isShardNotReady(failure)) throw failure
        }
        delay(pause)
        pause = minOf(pause * 2, SHARD_READY_MAX_PAUSE)
    }
}

/** How long [whenShardReady] retries a call, as long as [ElasticsearchIndices.awaitActive] waits for a primary. */
internal val SHARD_READY_TIMEOUT: Duration = 30.seconds
internal val SHARD_READY_FIRST_PAUSE: Duration = 100.milliseconds
internal val SHARD_READY_MAX_PAUSE: Duration = 1.seconds

/** Awaits this request: a transient failure thrown as a [StorageUnavailableException] ([ElasticsearchFailures]). */
internal suspend fun <T> CompletableFuture<T>.awaitElasticsearch(): T = try {
    await()
} catch (failure: ElasticsearchException) {
    throw ElasticsearchFailures.translate(failure)
} catch (failure: IOException) {
    // A TransportException too: the request got no answer Elasticsearch gave.
    throw ElasticsearchFailures.translate(failure)
}
