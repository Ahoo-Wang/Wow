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

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch.core.SearchRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.query.refreshForRead
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints
import tools.jackson.databind.node.ObjectNode

/**
 * Thrown by [ElasticsearchEventSinkRestoreCheck.requireAligned] when an existing Elasticsearch events index holds a
 * stream the event log does not hold (the log was restored to an earlier backup while the index kept later commits).
 *
 * Subclasses [StorageUnavailableException] so sink writes classify it as systemic (pausing without parking aggregates),
 * while keeping a distinct class name so `SinkPreparationLifecycle` records it in health and logs the refusal even
 * after a preceding Elasticsearch outage recorded [StorageUnavailableException].
 */
internal class ElasticsearchEventsIndexAheadException(message: String) : StorageUnavailableException(message)

/**
 * Startup and preparation check proving an existing Elasticsearch events index is not ahead of a restored event log
 * (#10329): refreshes the index, whose newest documents a search may not see yet ([refreshForRead]), reads its newest
 * stream document by `commit_time desc, version desc` and verifies the log holds that exact stream (`ref`, `version`,
 * `commandId`, `commitTime`) via [SinkCheckpoints.holds]. It writes nothing. An answer that some shard is missing from,
 * or that timed out, decides nothing and fails as unavailable. An account that may not refresh samples what was last
 * refreshed.
 *
 * Once the check succeeds against an existing index, it remembers that result so [requireAligned] avoids re-running it
 * during preparation, until [forget]; if startup could not decide (for example Elasticsearch or the log was
 * unreachable, or the index vanished before the search), [requireAligned] runs the check inside
 * [ElasticsearchEventSink.prepare] before any new write can bury stale rows.
 */
internal class ElasticsearchEventSinkRestoreCheck(
    private val client: ElasticsearchAsyncClient,
    private val index: String,
    private val type: AggregateType,
    private val sinkCheckpoints: SinkCheckpoints?,
) {
    @Volatile
    private var verified = false

    @Volatile
    private var loggedRefusal = false

    suspend fun refusal(ensured: ElasticsearchIndices.Ensured): String? {
        if (verified || ensured != ElasticsearchIndices.Ensured.PRESENT || sinkCheckpoints == null) {
            return null
        }
        val reason = when (val newest = newestStream()) {
            SampleResult.IndexNotFound -> return null
            SampleResult.Empty -> null
            is SampleResult.Found -> refusal(newest, sinkCheckpoints)
        }
        verified = reason == null
        return reason
    }

    private suspend fun refusal(newest: SampleResult.Found, sinkCheckpoints: SinkCheckpoints): String? {
        val held = sinkCheckpoints.holds(newest.ref, newest.version, newest.commandId, newest.commitTime)
        if (held != false) {
            return null
        }
        return "The Elasticsearch events index [$index] of $type holds stream ${newest.ref}@${newest.version} " +
            "(commitTime=${newest.commitTime}), which the event log does not hold: the log was restored to an " +
            "earlier backup while this index kept later or diverged commits. It holds nothing the log cannot " +
            "rebuild: delete the concrete index behind [$index] and ${ElasticsearchIndices.REBUILD}; ddl auto " +
            "then creates it again from the log."
    }

    /**
     * Fails when the index is ahead of the log ([refusal]), and as unavailable when it vanished before the search,
     * which decides nothing about the one that comes back. Without host checkpoints, or an index, there is nothing to
     * check.
     */
    suspend fun requireAligned(ensured: ElasticsearchIndices.Ensured) {
        val reason = refusal(ensured)
        if (reason != null) {
            if (!loggedRefusal) {
                loggedRefusal = true
                log.error { reason }
            }
            throw ElasticsearchEventsIndexAheadException(reason)
        }
        if (!verified && ensured == ElasticsearchIndices.Ensured.PRESENT && sinkCheckpoints != null) {
            throw StorageUnavailableException(
                "The Elasticsearch events index [$index] of $type vanished before it was compared with the event log.",
            )
        }
    }

    /** Forgets what it found: the index went missing, and the one that comes back may be another, restored by hand. */
    fun forget() {
        verified = false
        loggedRefusal = false
    }

    private suspend fun newestStream(): SampleResult {
        val request = SearchRequest.of { search ->
            search.index(index)
                .size(1)
                .allowPartialSearchResults(false)
                .trackTotalHits { it.enabled(false) }
                .source { source -> source.filter { filter -> filter.includes(SOURCE_FIELDS) } }
                .sort { sort ->
                    sort.field { it.field(ElasticsearchEventDocuments.COMMIT_TIME).order(SortOrder.Desc) }
                }
                .sort { sort -> sort.field { it.field(ElasticsearchEventDocuments.VERSION).order(SortOrder.Desc) } }
        }
        val response = try {
            whenShardReady {
                refreshForRead(client, index)
                client.search(request, ObjectNode::class.java).awaitElasticsearch()
            }
        } catch (failure: ElasticsearchException) {
            // Only a vanished index or alias is absent.
            if (ElasticsearchFailures.isIndexNotFound(failure)) return SampleResult.IndexNotFound
            throw failure
        }
        val failedShards = response.shards().failed().toInt()
        if (response.timedOut() || failedShards > 0) {
            throw StorageUnavailableException(
                "The restore check's search of the Elasticsearch events index [$index] was incomplete " +
                    "(timedOut=${response.timedOut()}, failedShards=$failedShards).",
            )
        }
        val source = response.hits().hits().firstOrNull()?.source() ?: return SampleResult.Empty
        return found(source)
    }

    private fun found(source: ObjectNode): SampleResult.Found {
        val tenantId = requireText(source, ElasticsearchEventDocuments.TENANT_ID)
        val aggregateId = requireText(source, ElasticsearchEventDocuments.AGGREGATE_ID)
        val commandId = requireText(source, ElasticsearchEventDocuments.COMMAND_ID)
        val versionNode = source.get(ElasticsearchEventDocuments.VERSION)
        check(versionNode != null && versionNode.isIntegralNumber) {
            "The newest stream document in [$index] lacks integer ${ElasticsearchEventDocuments.VERSION}."
        }
        val commitTimeNode = source.get(ElasticsearchEventDocuments.COMMIT_TIME)
        check(commitTimeNode != null && commitTimeNode.isIntegralNumber) {
            "The newest stream document in [$index] lacks integer ${ElasticsearchEventDocuments.COMMIT_TIME}."
        }
        return SampleResult.Found(
            ref = type.ref(tenantId, aggregateId),
            version = versionNode.intValue(),
            commandId = commandId,
            commitTime = commitTimeNode.longValue(),
        )
    }

    private fun requireText(source: ObjectNode, field: String): String {
        val node = source.get(field)
        check(node != null && node.isString) {
            "The newest stream document in [$index] lacks string $field."
        }
        return node.asString()
    }

    /** What the search for the newest stream of the index answered. */
    private sealed interface SampleResult {
        /** The index's newest stream. */
        class Found(val ref: AggregateRef, val version: Int, val commandId: String, val commitTime: Long) : SampleResult

        /** The index is there, and holds no stream. */
        data object Empty : SampleResult

        /** The index vanished meanwhile. */
        data object IndexNotFound : SampleResult
    }

    private companion object {
        val log = KotlinLogging.logger {}
        val SOURCE_FIELDS: List<String> = listOf(
            ElasticsearchEventDocuments.TENANT_ID,
            ElasticsearchEventDocuments.AGGREGATE_ID,
            ElasticsearchEventDocuments.VERSION,
            ElasticsearchEventDocuments.COMMAND_ID,
            ElasticsearchEventDocuments.COMMIT_TIME,
        )
    }
}
