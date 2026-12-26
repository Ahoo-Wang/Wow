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
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.search.Hit
import kotlinx.coroutines.delay
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch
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

/** The outcome of a paged rewrite that skips documents refused with HTTP 400 (#8959). */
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
 * Rewrites an index's earlier documents in pages over a Point-in-Time (`search_after` on `_shard_doc`) using `_bulk`
 * with optimistic concurrency (`if_seq_no` / `if_primary_term`), skipping documents whose values do not fit the new
 * mapping (HTTP 400) and concurrent updates (HTTP 409) so every other document is indexed (#8959).
 *
 * Used as the fallback when `_update_by_query` aborts on its first malformed document.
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
     * Refreshes [index], scans every document via PIT + `search_after`, and re-indexes each page with `_bulk`.
     * [onPage] is called before each page, and at least once each [MAX_PAUSE_MILLIS] while the rate holds the next one
     * back, so its caller can renew a claim on the rewrite; once it returns `false` (another node took the rewrite
     * over, say), this one stops early with [PagedRewriteResult.completed] = `false`. Any transient bulk failure
     * (status other than 400 or 409) or incomplete search throws so the caller backs off and retries.
     */
    suspend fun rewrite(index: String, onPage: suspend () -> Boolean = { true }): PagedRewriteResult {
        val refresh = client.indices().refresh { it.index(index) }.awaitElasticsearch()
        val failed = refresh.shards()?.failed()?.toInt() ?: 0
        check(failed == 0) { "its refresh failed on $failed shard copies" }
        val pointInTime = ElasticsearchPointInTime(client, index, keepAlive)
        return pointInTime.withSession { session ->
            scanPages(index, pointInTime, session, onPage)
        }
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
            val hits = orTooMuch(size) { fetchPage(index, pointInTime, session, searchAfter, size) }
            if (hits == null) {
                maxPageSize = smallerPage(size)
                continue
            }
            if (hits.isEmpty()) break
            applyBulk(index, hits, progress)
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
        check(!response.timedOut() && failedShards == 0) {
            "Paged rewrite search of [$index] was incomplete " +
                "(timedOut=${response.timedOut()}, failedShards=$failedShards)."
        }
        return response.hits().hits()
    }

    private suspend fun applyBulk(index: String, hits: List<Hit<ObjectNode>>, progress: Progress) {
        val operations = hits.mapNotNull(::operationOf)
        if (operations.isEmpty()) return
        ElasticsearchBulk.forEachBatch(operations, maxBulkBytes, ElasticsearchBulk::operationBytes) { chunk ->
            val bulk = client.bulk(BulkRequest.of { it.index(index).operations(chunk) }).awaitElasticsearch()
            for (item in bulk.items()) {
                val error = item.error()
                when {
                    error == null -> progress.updated++
                    item.status() == ElasticsearchFailures.CONFLICT -> progress.conflicts++
                    item.status() == BAD_REQUEST -> {
                        progress.refusedCount++
                        if (progress.refusedSamples.size < maxReportedRefused) {
                            progress.refusedSamples += RefusedDocument(
                                item.id(),
                                item.status(),
                                error.type(),
                            )
                        }
                    }
                    else -> error(
                        "Paged rewrite bulk item [${item.id()}] on [$index] failed " +
                            "(status ${item.status()}, ${error.type()}).",
                    )
                }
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
        private const val BAD_REQUEST = 400
        private const val MILLIS_PER_SECOND = 1_000L

        private val SHARD_DOC_SORT: List<SortOptions> = listOf(
            SortOptions.of { sort -> sort.field { it.field("_shard_doc").order(SortOrder.Asc) } },
        )
    }
}
