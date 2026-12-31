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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.search.Hit
import kotlinx.coroutines.delay
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.spi.StorageUnavailableException
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * A document that Elasticsearch refused with HTTP 400 because its value does not fit the new mapping (#8959): its id,
 * the status and the error's type, never Elasticsearch's free-form reason, which quotes a preview of the value
 * ([ElasticsearchFailures]).
 */
internal data class RefusedDocument(
    val id: String?,
    val status: Int,
    val type: String?,
) {
    fun describe(): String = "document [$id] (status $status, $type)"
}

/** The outcome of a rewrite, which skips documents refused with HTTP 400 (#8959). */
internal data class PagedRewriteResult(
    val updated: Long = 0,
    val conflicts: Long = 0,
    val refusedCount: Long = 0,
    val refusedSamples: List<RefusedDocument> = emptyList(),
    val completed: Boolean = true,
) {
    /** Human-readable summary of the refused documents, capped at [refusedSamples]. */
    fun describeRefused(): String {
        val listed = refusedSamples.joinToString("; ") { it.describe() }
        val extra = refusedCount - refusedSamples.size
        return if (extra > 0) "$listed; and $extra more" else listed
    }
}

/**
 * Indexes an index's earlier documents again, each `_source` as it is, in pages over a Point-in-Time (`search_after` on
 * `_shard_doc`) using `_bulk` with optimistic concurrency (`if_seq_no` / `if_primary_term`), skipping documents whose
 * values do not fit the new mapping (HTTP 400) and concurrent updates (HTTP 409) so every other document is indexed
 * (#8959).
 *
 * The node runs it, never the server: every write names the alias and carries `require_alias`, so once the index is
 * deleted the next page fails (`404`). A rewrite the server runs writes each document to the concrete index it read it
 * from, and takes no `require_alias`: Elasticsearch would create that index again, without its alias (#11672).
 */
internal class ElasticsearchPagedRewrite(
    private val client: ElasticsearchAsyncClient,
    private val rewriteRate: Int = ElasticsearchStateMappings.DEFAULT_REWRITE_RATE,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val keepAlive: Duration = DEFAULT_PIT_KEEP_ALIVE,
    private val maxReportedRefused: Int = DEFAULT_MAX_REPORTED_REFUSED,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val maxBulkBytes: Int = ElasticsearchBulk.DEFAULT_MAX_BYTES,
) {
    init {
        require(pageSize in 1..DEFAULT_SEARCH_BATCH_SIZE) {
            "pageSize must be between 1 and $DEFAULT_SEARCH_BATCH_SIZE."
        }
        require(maxReportedRefused >= 1) { "maxReportedRefused must be at least 1." }
        require(maxBulkBytes >= 1) { "maxBulkBytes must be at least 1, was $maxBulkBytes." }
    }

    /**
     * Refreshes [index], an alias, so that the scan sees every document written before it, scans them via PIT +
     * `search_after`, and re-indexes each page with `_bulk`. Once no document was refused it refreshes [index] again,
     * so that a search finds what it indexed. [onPage] is called before each page, before each retry, and at least once
     * each [MAX_PAUSE_MILLIS] while the rate holds the next page back, so its caller can renew a claim on the rewrite;
     * once it returns `false` (another node took the rewrite over, say), this one stops early with
     * [PagedRewriteResult.completed] = `false`. A transient failure of a page, a search that ended incomplete among them
     * (#10646), or of the last refresh is retried in place ([retrying]), so that it does not cost the pages before it.
     * One that outlasts the retries and any other bulk failure (status other than 400 or 409) throw so the caller backs
     * off and runs the rewrite again, and so does the first request or page that finds the index or its alias deleted
     * ([ElasticsearchFailures.isIndexNotFound]).
     */
    suspend fun rewrite(index: String, onPage: suspend () -> Boolean = { true }): PagedRewriteResult {
        refresh(index)
        val pointInTime = ElasticsearchPointInTime(client, index, keepAlive)
        val result = pointInTime.withSession { session ->
            scanPages(index, pointInTime, session, onPage)
        }
        val clean = result.completed && result.refusedCount == 0L
        return if (clean && !retrying(onPage) { refresh(index) }) result.copy(completed = false) else result
    }

    /** Refreshes [index] and fails if any shard copy failed to refresh. */
    private suspend fun refresh(index: String) {
        val refresh = client.indices().refresh { it.index(index) }.awaitElasticsearch()
        val failed = refresh.shards()?.failed()?.toInt() ?: 0
        check(failed == 0) { "its refresh failed on $failed shard copies" }
    }

    private suspend fun scanPages(
        index: String,
        pointInTime: ElasticsearchPointInTime,
        session: ElasticsearchPointInTime.Session,
        onPage: suspend () -> Boolean,
    ): PagedRewriteResult {
        val progress = Progress()
        var maxPageSize = pageSize
        var searchAfter: List<FieldValue> = emptyList()
        while (true) {
            if (!onPage()) return progress.result(completed = false)
            val size = maxPageSize
            val started = timeSource.markNow()
            var page: List<Hit<ObjectNode>>? = null
            // Too much at once asks for a smaller page, not for the same one again: only what else fails is retried.
            val goesOn = retrying(onPage) {
                page = orTooMuch(size) { fetchPage(index, pointInTime, session, searchAfter, size) }
            }
            if (!goesOn) return progress.result(completed = false)
            val hits = page
            if (hits == null) {
                maxPageSize = smallerPage(size)
                continue
            }
            if (hits.isEmpty()) break
            if (!applyBulk(index, hits, progress, onPage)) return progress.result(completed = false)
            if (hits.size < size) break
            searchAfter = hits.last().sort().also {
                check(it.isNotEmpty()) { "Paged rewrite search_after cursor of [$index] must not be empty." }
            }
            if (!throttle(hits.size, started, onPage)) return progress.result(completed = false)
        }
        return progress.result(completed = true)
    }

    private suspend fun fetchPage(
        index: String,
        pointInTime: ElasticsearchPointInTime,
        session: ElasticsearchPointInTime.Session,
        searchAfter: List<FieldValue>,
        size: Int,
    ): List<Hit<ObjectNode>> {
        val request = SearchRequest.of { req ->
            req.query { q -> q.matchAll { it } }
                .size(size)
                .seqNoPrimaryTerm(true)
                .allowPartialSearchResults(false)
                .trackTotalHits { it.enabled(false) }
                .pit { pit -> pit.id(session.id).keepAlive { t -> t.time(pointInTime.keepAliveValue) } }
                .sort(SHARD_DOC_SORT)
            if (searchAfter.isNotEmpty()) req.searchAfter(searchAfter)
            req
        }
        val response = client.search(request, ObjectNode::class.java).awaitElasticsearch()
        session.update(response.pitId())
        val failedShards = response.shards().failed().toInt()
        if (response.timedOut() || failedShards > 0) {
            throw StorageUnavailableException(
                "Paged rewrite search of [$index] was incomplete " +
                    "(timedOut=${response.timedOut()}, failedShards=$failedShards).",
            )
        }
        return response.hits().hits()
    }

    /**
     * Indexes [hits] again, retrying only the documents the cluster could not take: whether to go on. One that landed
     * though its answer was lost is a conflict when it is sent again, by its sequence number, never a second write.
     */
    private suspend fun applyBulk(
        index: String,
        hits: List<Hit<ObjectNode>>,
        progress: Progress,
        onPage: suspend () -> Boolean,
    ): Boolean {
        var goesOn = true
        val operations = hits.mapNotNull(::operationOf)
        ElasticsearchBulk.forEachBatch(operations, maxBulkBytes, ElasticsearchBulk::operationBytes) { chunk ->
            var pending = chunk
            goesOn = goesOn && retrying(onPage) {
                val request = BulkRequest.of { it.index(index).requireAlias(true).operations(pending) }
                val rejected = mutableListOf<BulkOperation>()
                var lastTransient: RuntimeException? = null
                client.bulk(request).awaitElasticsearch().items().forEachIndexed { at, item ->
                    settle(index, item, progress)?.let { failure ->
                        lastTransient = failure
                        rejected += pending[at]
                    }
                }
                pending = rejected
                lastTransient?.let { throw it }
            }
        }
        return goesOn
    }

    /** Counts the outcome of [item], or answers its transient failure, uncounted. Any other failure is thrown. */
    private fun settle(index: String, item: BulkResponseItem, progress: Progress): RuntimeException? {
        val error = item.error()
        when {
            error == null -> progress.updated++
            item.status() == ElasticsearchFailures.CONFLICT -> progress.conflicts++
            item.status() == BAD_REQUEST -> {
                progress.refusedCount++
                if (progress.refusedSamples.size < maxReportedRefused) {
                    progress.refusedSamples += RefusedDocument(item.id(), item.status(), error.type())
                }
            }
            ElasticsearchFailures.isTransient(item.status()) ->
                return ElasticsearchFailures.itemFailure(
                    item.status(),
                    "the document [${item.id()}] of [$index]",
                    error.type(),
                )
            // No alias for one item is none for any: thrown as the answer the whole request would have.
            ElasticsearchFailures.isMissingAlias(item.status(), error.type()) ->
                throw ElasticsearchException(BULK, ErrorResponse.of { it.status(item.status()).error(error) })
            else -> error(
                "Paged rewrite bulk item [${item.id()}] on [$index] failed (status ${item.status()}, ${error.type()}).",
            )
        }
        return null
    }

    /**
     * Runs [request], again after a growing pause while it fails transiently, at most [MAX_TRANSIENT_ATTEMPTS] times in
     * all: the last failure is thrown. Answers whether to go on: `false` once [onPage], asked before each retry, does.
     */
    private suspend fun retrying(onPage: suspend () -> Boolean, request: suspend () -> Unit): Boolean {
        var attempt = 1
        while (true) {
            try {
                request()
                return true
            } catch (failure: StorageUnavailableException) {
                if (attempt == MAX_TRANSIENT_ATTEMPTS) throw failure
                pause(minOf(RETRY_INITIAL_MILLIS shl (attempt - 1), RETRY_MAX_MILLIS))
                if (!onPage()) return false
                attempt++
            }
        }
    }

    /**
     * Holds the next page back until the page of [count] documents [started] keeps the rate, calling [onPage] between
     * the parts of a long pause: whether to go on.
     */
    private suspend fun throttle(count: Int, started: TimeMark, onPage: suspend () -> Boolean): Boolean {
        if (rewriteRate <= 0) return true
        val targetMillis = (count * MILLIS_PER_SECOND) / rewriteRate
        var remaining = targetMillis - started.elapsedNow().inWholeMilliseconds
        while (remaining > MAX_PAUSE_MILLIS) {
            pause(MAX_PAUSE_MILLIS)
            if (!onPage()) return false
            remaining -= MAX_PAUSE_MILLIS
        }
        if (remaining > 0) pause(remaining)
        return true
    }

    private fun operationOf(hit: Hit<ObjectNode>): BulkOperation? {
        val id = hit.id() ?: return null
        val source = hit.source() ?: return null
        return BulkOperation.of { op ->
            op.index<ObjectNode> { idx ->
                idx.id(id).document(source)
                hit.seqNo()?.let { idx.ifSeqNo(it) }
                hit.primaryTerm()?.let { idx.ifPrimaryTerm(it) }
                idx
            }
        }
    }

    private class Progress {
        var updated: Long = 0
        var conflicts: Long = 0
        var refusedCount: Long = 0
        val refusedSamples = mutableListOf<RefusedDocument>()

        fun result(completed: Boolean) = PagedRewriteResult(
            updated = updated,
            conflicts = conflicts,
            refusedCount = refusedCount,
            refusedSamples = refusedSamples.toList(),
            completed = completed,
        )
    }

    internal companion object {
        const val DEFAULT_PAGE_SIZE = 200
        const val DEFAULT_MAX_REPORTED_REFUSED = 10

        /** The longest a low rate pauses a rewrite at once: half as long as a claim on it stands before its renewal. */
        const val MAX_PAUSE_MILLIS = 30_000L

        /** How often a request that fails transiently is sent in all: its pauses add up to about half a minute. */
        const val MAX_TRANSIENT_ATTEMPTS = 10
        private const val RETRY_INITIAL_MILLIS = 100L
        private const val RETRY_MAX_MILLIS = 10_000L
        private const val BAD_REQUEST = 400
        private const val BULK = "es/bulk"
        private const val MILLIS_PER_SECOND = 1_000L

        private val SHARD_DOC_SORT: List<SortOptions> = listOf(
            SortOptions.of { sort -> sort.field { it.field("_shard_doc").order(SortOrder.Asc) } },
        )
    }
}
