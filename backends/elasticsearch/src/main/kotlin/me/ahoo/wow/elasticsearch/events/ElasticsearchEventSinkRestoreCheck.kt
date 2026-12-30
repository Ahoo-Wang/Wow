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
 * unreachable), [requireAligned] runs the check inside [ElasticsearchEventSink.prepare] before any new write can bury
 * stale rows.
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
        val reason = refusal(ensured, client, index, type, sinkCheckpoints)
        if (reason == null) {
            verified = true
        }
        return reason
    }

    suspend fun requireAligned(ensured: ElasticsearchIndices.Ensured) {
        val reason = refusal(ensured) ?: return
        if (!loggedRefusal) {
            loggedRefusal = true
            log.error { reason }
        }
        throw ElasticsearchEventsIndexAheadException(reason)
    }

    /** Forgets what it found: the index went missing, and the one that comes back may be another, restored by hand. */
    fun forget() {
        verified = false
        loggedRefusal = false
    }

    companion object {
        private val log = KotlinLogging.logger {}
        private val SOURCE_FIELDS: List<String> = listOf(
            ElasticsearchEventDocuments.TENANT_ID,
            ElasticsearchEventDocuments.AGGREGATE_ID,
            ElasticsearchEventDocuments.VERSION,
            ElasticsearchEventDocuments.COMMAND_ID,
            ElasticsearchEventDocuments.COMMIT_TIME,
        )

        suspend fun refusal(
            ensured: ElasticsearchIndices.Ensured,
            client: ElasticsearchAsyncClient,
            index: String,
            type: AggregateType,
            sinkCheckpoints: SinkCheckpoints?,
        ): String? {
            if (ensured != ElasticsearchIndices.Ensured.PRESENT || sinkCheckpoints == null) {
                return null
            }
            val newest = newestStream(client, index, type) ?: return null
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

        private suspend fun newestStream(
            client: ElasticsearchAsyncClient,
            index: String,
            type: AggregateType,
        ): SampledStream? {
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
                if (ElasticsearchFailures.isIndexNotFound(failure)) return null
                throw failure
            }
            val failedShards = response.shards().failed().toInt()
            if (response.timedOut() || failedShards > 0) {
                throw StorageUnavailableException(
                    "The restore check's search of the Elasticsearch events index [$index] was incomplete " +
                        "(timedOut=${response.timedOut()}, failedShards=$failedShards).",
                )
            }
            val source = response.hits().hits().firstOrNull()?.source() ?: return null
            return parseSampledStream(source, index, type)
        }

        private fun parseSampledStream(source: ObjectNode, index: String, type: AggregateType): SampledStream {
            val tenantId = requireText(source, ElasticsearchEventDocuments.TENANT_ID, index)
            val aggregateId = requireText(source, ElasticsearchEventDocuments.AGGREGATE_ID, index)
            val commandId = requireText(source, ElasticsearchEventDocuments.COMMAND_ID, index)
            val versionNode = source.get(ElasticsearchEventDocuments.VERSION)
            check(versionNode != null && versionNode.isIntegralNumber) {
                "The newest stream document in [$index] lacks integer ${ElasticsearchEventDocuments.VERSION}."
            }
            val commitTimeNode = source.get(ElasticsearchEventDocuments.COMMIT_TIME)
            check(commitTimeNode != null && commitTimeNode.isIntegralNumber) {
                "The newest stream document in [$index] lacks integer ${ElasticsearchEventDocuments.COMMIT_TIME}."
            }
            return SampledStream(
                ref = type.ref(tenantId, aggregateId),
                version = versionNode.intValue(),
                commandId = commandId,
                commitTime = commitTimeNode.longValue(),
            )
        }

        private fun requireText(source: ObjectNode, field: String, index: String): String {
            val node = source.get(field)
            check(node != null && node.isString) {
                "The newest stream document in [$index] lacks string $field."
            }
            return node.asString()
        }

        private data class SampledStream(
            val ref: AggregateRef,
            val version: Int,
            val commandId: String,
            val commitTime: Long,
        )
    }
}
