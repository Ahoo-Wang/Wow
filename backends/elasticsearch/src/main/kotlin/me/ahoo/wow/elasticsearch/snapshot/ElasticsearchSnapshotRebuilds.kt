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

package me.ahoo.wow.elasticsearch.snapshot

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch._types.SortOptions
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.json.JsonData
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.query.requireComplete
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.AGGREGATE_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.LAST_EVENT_TIME
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.TENANT_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.VERSION
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildContext
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotRetraction
import me.ahoo.wow.spi.snapshot.SnapshotTag
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration

/**
 * The part of an [ElasticsearchSnapshotStore]'s rebuild control plane that finds the snapshots no longer to be served
 * and moves them back: [retract], [committedAfter], [newest] and [outdated]. The three reads make sure of no index: one
 * that is missing, or whose table is recorded removed, holds nothing.
 */
internal class ElasticsearchSnapshotRebuilds(
    private val client: ElasticsearchAsyncClient,
    private val names: ElasticsearchNames,
    private val context: String,
    /** The store's configured name, which its refusals name. */
    private val store: String,
    private val refresh: Refresh,
    /** Store operation timeout: one longer than [outdated]'s own gives that scan longer too. */
    private val operationTimeout: Duration,
    /** Client used for [outdated]'s background scans. */
    private val outdatedClient: ElasticsearchAsyncClient,
    private val indexes: ElasticsearchSnapshotIndexes,
    private val documents: ElasticsearchGuardedDocuments,
    /** A write's answer, or false when it missed the aggregate's index, removed under its table's record. */
    private val unlessRemoved: suspend (aggregate: String, write: suspend () -> Boolean) -> Boolean,
) {
    /**
     * [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.retract]: the document read in real time, its tag compared, and
     * written over or deleted guarded by that read, so a write that came between refuses it.
     */
    suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
        require(ref.type.context == context) { "$ref is not in context $context." }
        if (!SnapshotRetraction.admits(ref, before, snapshot)) return false
        val index = indexes.of(ref.type.name) ?: return false
        return unlessRemoved(ref.type.name) { retractIn(index, ref, before, snapshot) }
    }

    private suspend fun retractIn(
        index: String,
        ref: AggregateRef,
        before: SnapshotTag,
        snapshot: SnapshotRecord?,
    ): Boolean {
        val id = ElasticsearchNames.documentId(ref)
        val stored = documents.read(index, id) ?: return false
        if (ElasticsearchSnapshotDocuments.tagOf(stored.source) != before) return false
        if (snapshot == null) return documents.delete(index, id, stored, refresh = rebuildRefresh())
        val document = ElasticsearchSnapshotDocuments.document(snapshot, snapshot.version)
        return documents.write(index, id, document, stored, refresh = rebuildRefresh())
    }

    /**
     * The `refresh` of a rewrite or a retract. Background rebuild scans explicitly refresh before scanning pending
     * snapshots, so they skip `wait_for` stalls, but only when called under [SnapshotRebuildContext], so live
     * subscription mismatch rewrites still honor `wait_for`.
     */
    suspend fun rebuildRefresh(): Refresh {
        val inBackgroundRebuild = currentCoroutineContext()[SnapshotRebuildContext.Key] != null
        return if (refresh == Refresh.WaitFor && inBackgroundRebuild) Refresh.False else refresh
    }

    /**
     * [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.committedAfter] as a search. A scan from the first (no [after])
     * refreshes the index before it reads ([refreshed]), so it sees every write that returned before it, and its pages
     * after read what that refresh made searchable at least. Refused the refresh, it fails, as
     * [ElasticsearchSnapshotStore.pending] does: a page that may miss a snapshot would end the scan as if there were
     * none.
     */
    suspend fun committedAfter(
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> {
        require(type.context == context) { "$type is not in context $context." }
        require(limit >= 1) { "A page holds at least one ref." }
        val index = names.snapshots(context, type.name)
        if (isRemovedPersisted(type.name, index)) {
            return emptyList()
        }
        val request = committedSearch(index, commitTime, after, limit)
        val hits = try {
            if (after == null) {
                refreshed(index)
            }
            whenShardReady { client.search(request, ObjectNode::class.java).awaitElasticsearch() }
                .requireComplete(timeout = null).hits().hits()
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) {
                return emptyList()
            }
            throw failure
        }
        return hits.mapNotNull { it.source() }
            .map { type.ref(it.path(TENANT_ID).stringValue(), it.path(AGGREGATE_ID).stringValue()) }
    }

    /** [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.newest] as a search for the first in that order. */
    suspend fun newest(type: AggregateType): SnapshotNewest {
        require(type.context == context) { "$type is not in context $context." }
        val index = names.snapshots(context, type.name)
        if (isRemovedPersisted(type.name, index)) {
            return SnapshotNewest.None
        }
        val request = SearchRequest.of { search ->
            search.index(index)
                .size(1)
                .allowPartialSearchResults(false)
                .trackTotalHits { it.enabled(false) }
                .sort(sort(LAST_EVENT_TIME, SortOrder.Desc), sort(VERSION, SortOrder.Desc))
        }
        val response = try {
            refreshForRead(index)
            whenShardReady { client.search(request, ObjectNode::class.java).awaitElasticsearch() }
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) {
                return SnapshotNewest.None
            }
            throw failure
        }
        val failedShards = response.shards().failed().toInt()
        if (response.timedOut() || failedShards > 0) {
            throw StorageUnavailableException(
                "Newest snapshot search of [$index] was incomplete " +
                    "(timedOut=${response.timedOut()}, failedShards=$failedShards).",
            )
        }
        val source = response.hits().hits().firstOrNull()?.source() ?: return SnapshotNewest.None
        return SnapshotNewest.Found(ElasticsearchSnapshotDocuments.newestSnapshot(type, source))
    }

    /** [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.outdated], a scan that ends at the first document it finds. */
    suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
        require(type.context == context) { "$type is not in context $context." }
        require(fingerprint.isNotBlank() && SnapshotRecord.WITHOUT !in fingerprint) {
            "A schema fingerprint is non-blank and carries no '${SnapshotRecord.WITHOUT}' suffix."
        }
        val index = names.snapshots(context, type.name)
        if (isRemovedPersisted(type.name, index)) {
            return false
        }
        val serverTimeoutMs = maxOf(
            OUTDATED_SERVER_TIMEOUT_MS,
            operationTimeout.inWholeMilliseconds - OUTDATED_TIMEOUT_MARGIN_MS,
        )
        val request = ElasticsearchSnapshotDecisions.outdatedSearch(index, fingerprint, serverTimeoutMs)
        val response = try {
            refreshForRead(index)
            whenShardReady { outdatedClient.search(request, ObjectNode::class.java).awaitElasticsearch() }
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) {
                return false
            }
            throw failure
        }
        val failedShards = response.shards().failed().toInt()
        if (response.timedOut() || failedShards > 0) {
            throw StorageUnavailableException(
                "Outdated snapshot shape search of [$index] was incomplete " +
                    "(timedOut=${response.timedOut()}, failedShards=$failedShards).",
            )
        }
        return response.hits().hits().isNotEmpty()
    }

    /**
     * Whether [aggregate]'s table is recorded removed — in memory or in the persisted `wow_snapshot_table` registry —
     * read-only, without creating the registry index when missing.
     */
    private suspend fun isRemovedPersisted(aggregate: String, index: String): Boolean {
        if (indexes.isRemoved(aggregate)) {
            return true
        }
        val stored = documents.read(names.snapshotTables, index) ?: return false
        val table = ElasticsearchSnapshotTables.tableOf(stored.source, index, names.snapshotTables, store)
        if (table.removed) {
            indexes.removed(aggregate)
            return true
        }
        return false
    }

    /**
     * Refreshes [index] before the first page of a scan that must miss no write that returned
     * ([ElasticsearchSnapshotStore.pending], [committedAfter]); a refusal for want of the privilege says so.
     */
    suspend fun refreshed(index: String) {
        try {
            whenShardReady { client.indices().refresh { it.index(index) }.awaitElasticsearch() }.requireComplete(index)
        } catch (refused: ElasticsearchException) {
            if (!ElasticsearchFailures.hasStatus(refused, ElasticsearchFailures.FORBIDDEN)) throw refused
            throw StorageRefusedException(
                "Elasticsearch refused to refresh the snapshot index $index (${refused.error().type()}): a scan of " +
                    "its snapshots pending a rebuild, or committed after a time, refreshes it before its first page " +
                    "whatever the store's refresh, which needs the index privilege maintenance (or manage) on it. " +
                    "Grant it to the store's account.",
                refused,
            )
        }
    }

    /**
     * Refreshes [index] before [newest] or [outdated] searches it; ignores `403 FORBIDDEN` so read-only accounts still
     * search: these sample the index, and no scan goes on from what they answer.
     */
    private suspend fun refreshForRead(index: String) {
        try {
            whenShardReady { client.indices().refresh { it.index(index) }.awaitElasticsearch() }.requireComplete(index)
        } catch (refused: ElasticsearchException) {
            if (ElasticsearchFailures.hasStatus(refused, ElasticsearchFailures.FORBIDDEN)) return
            throw refused
        }
    }

    internal companion object {
        private const val OUTDATED_SERVER_TIMEOUT_MS = 115_000L
        private const val OUTDATED_TIMEOUT_MARGIN_MS = 2_000L

        /** The key order a scan pages in, its position the tenant and the aggregate id ([keyOf]). */
        val KEY_SORT: List<SortOptions> = listOf(sort(TENANT_ID, SortOrder.Asc), sort(AGGREGATE_ID, SortOrder.Asc))

        /** The position of [ref] in [KEY_SORT], as `search_after` takes it. */
        fun keyOf(ref: AggregateRef): List<FieldValue> = listOf(FieldValue.of(ref.tenantId), FieldValue.of(ref.id))

        /** The next [limit] keys of [index] after [after] whose last commit is after [commitTime], an exact `long`. */
        private fun committedSearch(index: String, commitTime: Long, after: AggregateRef?, limit: Int): SearchRequest =
            SearchRequest.of { search ->
                search.index(index)
                    .query { query ->
                        query.range { range ->
                            range.untyped { it.field(LAST_EVENT_TIME).gt(JsonData.of(commitTime)) }
                        }
                    }
                    .size(limit)
                    .allowPartialSearchResults(false)
                    .trackTotalHits { it.enabled(false) }
                    .source { it.filter { filter -> filter.includes(listOf(TENANT_ID, AGGREGATE_ID)) } }
                    .sort(KEY_SORT)
                after?.let { search.searchAfter(keyOf(it)) }
                search
            }

        private fun sort(field: String, order: SortOrder): SortOptions = SortOptions.of {
            it.field { sort -> sort.field(field).order(order) }
        }
    }
}
