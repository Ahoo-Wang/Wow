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
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndicesSettingsRequest
import co.elastic.clients.elasticsearch.indices.GetIndicesSettingsResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.IndexState
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import co.elastic.clients.elasticsearch.indices.PutMappingResponse
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.elasticsearch.tasks.ElasticsearchTasksAsyncClient
import co.elastic.clients.elasticsearch.tasks.GetTasksRequest
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import co.elastic.clients.json.JsonData
import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function

private val JSONP_MAPPER = JacksonJsonpMapper()

/** [json] as the client reads a mapping, its `_meta` included. */
internal fun typeMappingOf(json: String): TypeMapping =
    JSONP_MAPPER.jsonProvider().createParser(StringReader(json)).use { parser ->
        TypeMapping._DESERIALIZER.deserialize(parser, JSONP_MAPPER)
    }

/** The mapping [stored] once [body] is put on it: see [FakeMappingStore]. */
internal fun mergeMapping(stored: String, body: JsonNode): String =
    WowJson.mapper.writeValueAsString((WowJson.mapper.readTree(stored) as ObjectNode).also { it.mergeBody(body) })

private fun ObjectNode.mergeBody(body: JsonNode) {
    body["properties"]?.let { incoming -> withObject("properties").merge(incoming as ObjectNode) }
    body["_meta"]?.let { set("_meta", it.deepCopy()) }
}

private fun ObjectNode.merge(incoming: ObjectNode) {
    incoming.properties().forEach { (key, value) ->
        val existing = this[key]
        if (existing is ObjectNode && value is ObjectNode) existing.merge(value) else set(key, value.deepCopy())
    }
}

/** Elasticsearch's answer of [status] to a mapping request, for [reason]. */
internal fun mappingFailure(
    reason: String,
    type: String = "illegal_argument_exception",
    status: Int = 400,
): ElasticsearchException = ElasticsearchException(
    "es/indices.put_mapping",
    ErrorResponse.of { it.status(status).error { error -> error.type(type).reason(reason) } },
)

/**
 * In-memory fake Elasticsearch mapping store faithfully mirroring Elasticsearch `PUT /_mapping` semantics:
 * `properties` are merged recursively, while a `_meta` in the request body replaces the stored `_meta` whole. A request
 * it refuses maps nothing.
 */
internal class FakeMappingStore(
    initialJson: String,
    /** The concrete index behind the name the clients read. */
    private val concrete: String = "wow_snapshot__shop__order--1",
) {
    private var stored: ObjectNode? = WowJson.mapper.readTree(initialJson) as ObjectNode
    private val putsCounter = AtomicInteger()
    private val fieldPutsCounter = AtomicInteger()

    /** The index's `index.mapping.total_fields.limit`, or null where it declares none. */
    @Volatile
    var fieldLimit: String? = null

    /** The mapping requests sent, those refused among them. */
    val putCount: Int get() = putsCounter.get()

    /** Those of [putCount] that map fields: the others set `_meta` alone, the record of a rewrite. */
    val fieldPutCount: Int get() = fieldPutsCounter.get()

    @Synchronized
    fun delete() {
        stored = null
    }

    @Synchronized
    fun snapshotJson(): String? = stored?.let { WowJson.mapper.writeValueAsString(it) }

    @Synchronized
    fun meta(): JsonNode = checkNotNull(stored)["_meta"]

    /** What the index records of the rewrite it owes, as a node reads it. */
    fun rewrite(): RewriteMeta? = RewriteMeta.read(meta()[ElasticsearchIndices.META_REWRITE])

    fun owedRewrites(): List<String> = rewrite()?.fields.orEmpty()

    /** Records [rewrite] as another node does, in place of what stands: unseen by the hooks of [client]. */
    @Synchronized
    fun record(rewrite: RewriteMeta?) {
        val root = checkNotNull(stored)
        val existing = root["_meta"]?.properties()?.associate { it.key to it.value }.orEmpty()
        root.set("_meta", ElasticsearchIndexMapping.metaWithRewrite(existing, rewrite))
    }

    /** Puts [body] as another node does: unseen by the hooks of [client]. */
    @Synchronized
    fun applyPut(body: JsonNode) {
        stored?.mergeBody(body)
    }

    fun applyPut(body: String) {
        applyPut(WowJson.mapper.readTree(body))
    }

    private fun getMappingFuture(): CompletableFuture<GetMappingResponse> {
        val json = snapshotJson() ?: return CompletableFuture.failedFuture(
            ElasticsearchException(
                "indices.getMapping",
                ErrorResponse.of {
                    it.status(404).error(
                        ErrorCause.of { c -> c.type("index_not_found_exception").reason("missing") },
                    )
                },
            ),
        )
        val parsed = typeMappingOf(json)
        val record = mockk<IndexMappingRecord> { every { mappings() } returns parsed }
        return CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns mapOf(concrete to record) },
        )
    }

    private fun settings(): GetIndicesSettingsResponse = GetIndicesSettingsResponse.of { response ->
        response.settings(
            concrete,
            IndexState.of { state ->
                state.settings { settings ->
                    settings.index { index ->
                        fieldLimit?.let { limit -> index.mapping { it.totalFields { fields -> fields.limit(limit) } } }
                        index
                    }
                }
            },
        )
    }

    /**
     * A node's client over this store. [beforeGet] runs before each read of the mapping, [onPut] answers whether a
     * mapping request is acknowledged, [refuse] the failure of one Elasticsearch does not take, and [afterPut] runs
     * once it is applied.
     */
    fun client(
        beforeGet: () -> Unit = {},
        onPut: (JsonNode) -> Boolean = { true },
        refuse: (JsonNode) -> ElasticsearchException? = { null },
        afterPut: (JsonNode) -> Unit = {},
    ): ElasticsearchAsyncClient {
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { indices.getMapping(any<GetMappingRequest>()) } answers {
            beforeGet()
            getMappingFuture()
        }
        every { indices.getSettings(any<GetIndicesSettingsRequest>()) } answers {
            CompletableFuture.completedFuture(settings())
        }
        every { indices.putMapping(any<PutMappingRequest>()) } answers {
            val body = WowJson.mapper.readTree(JsonpUtils.toJsonString(firstArg<PutMappingRequest>(), JSONP_MAPPER))
            putsCounter.incrementAndGet()
            if (body.has("properties")) fieldPutsCounter.incrementAndGet()
            val refusal = refuse(body)
            if (refusal != null) {
                CompletableFuture.failedFuture(refusal)
            } else {
                val ack = onPut(body)
                applyPut(body)
                afterPut(body)
                CompletableFuture.completedFuture(PutMappingResponse.of { it.acknowledged(ack) })
            }
        }
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            CompletableFuture.completedFuture(
                RefreshResponse.of { it.shards { s -> s.total(1).successful(1).failed(0) } },
            )
        val tasks = mockk<ElasticsearchTasksAsyncClient> {
            every { get(any<Function<GetTasksRequest.Builder, ObjectBuilder<GetTasksRequest>>>()) } returns
                CompletableFuture.completedFuture(
                    mockk<GetTasksResponse> {
                        every { completed() } returns true
                        every { error() } returns null
                        every { response() } returns JsonData.fromJson("""{"updated":1,"failures":[]}""")
                    },
                )
        }
        val started = AtomicInteger()
        return mockk {
            every { indices() } returns indices
            every { tasks() } returns tasks
            every {
                updateByQuery(any<Function<UpdateByQueryRequest.Builder, ObjectBuilder<UpdateByQueryRequest>>>())
            } answers {
                CompletableFuture.completedFuture(
                    UpdateByQueryResponse.of { it.task("node:${started.incrementAndGet()}") },
                )
            }
        }
    }
}
