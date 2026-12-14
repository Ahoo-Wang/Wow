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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.io.StringReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Function
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Persisting, resuming and clearing `_meta.wow_rewrite` in [ElasticsearchStateMappings] (#8958):
 * every mapping write preserves `wow_index` and `wow_format`, `create = false` neither mutates nor hides persisted
 * debt, non-rewriting payloads leave `_meta` untouched, and clearing preserves fields added concurrently.
 */
class ElasticsearchStateMappingsMetaTest {
    private val jsonpMapper = JacksonJsonpMapper()
    private val time = TestTimeSource()
    private val puts = CopyOnWriteArrayList<JsonNode>()
    private val rewritesStarted = CopyOnWriteArrayList<Unit>()
    private var currentMappingJson: String? = null
    private var putAcknowledged = true

    private val schema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                SnapshotFields.STATE to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        "name" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    ),
                ),
                SnapshotFields.ACCESS to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        "region" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    ),
                ),
            ),
        ),
    )

    private fun deserializeMapping(json: String): TypeMapping =
        jsonpMapper.jsonProvider().createParser(StringReader(json)).use { parser ->
            TypeMapping._DESERIALIZER.deserialize(parser, jsonpMapper)
        }

    private fun mockClient(): ElasticsearchAsyncClient {
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every { indices.getMapping(any<GetMappingRequest>()) } answers {
            val json = currentMappingJson
            if (json == null) {
                CompletableFuture.failedFuture(
                    ElasticsearchException(
                        "indices.getMapping",
                        ErrorResponse.of {
                            it.status(404).error(
                                ErrorCause.of { c -> c.type("index_not_found_exception").reason("missing") },
                            )
                        },
                    ),
                )
            } else {
                val parsed = deserializeMapping(json)
                val record = mockk<IndexMappingRecord> { every { mappings() } returns parsed }
                CompletableFuture.completedFuture(
                    mockk<GetMappingResponse> { every { mappings() } returns mapOf(CONCRETE to record) },
                )
            }
        }
        every { indices.getSettings(any<GetIndicesSettingsRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetIndicesSettingsResponse> {
                every { settings() } returns mapOf(CONCRETE to mockk<IndexState> { every { settings() } returns null })
            },
        )
        every { indices.putMapping(any<PutMappingRequest>()) } answers {
            val request = firstArg<PutMappingRequest>()
            puts.add(WowJson.mapper.readTree(JsonpUtils.toJsonString(request, jsonpMapper)))
            CompletableFuture.completedFuture(PutMappingResponse.of { it.acknowledged(putAcknowledged) })
        }
        every { indices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
            CompletableFuture.completedFuture(
                RefreshResponse.of { it.shards { s -> s.total(1).successful(1).failed(0) } },
            )
        val tasks = mockk<ElasticsearchTasksAsyncClient>()
        every { tasks.get(any<Function<GetTasksRequest.Builder, ObjectBuilder<GetTasksRequest>>>()) } returns
            CompletableFuture.completedFuture(
                mockk<GetTasksResponse> {
                    every { completed() } returns true
                    every { error() } returns null
                    every { response() } returns JsonData.fromJson("""{"updated":1,"failures":[]}""")
                },
            )
        return mockk {
            every { indices() } returns indices
            every { tasks() } returns tasks
            every { updateByQuery(any<Function<UpdateByQueryRequest.Builder, ObjectBuilder<UpdateByQueryRequest>>>()) } answers {
                rewritesStarted += Unit
                CompletableFuture.completedFuture(UpdateByQueryResponse.of { it.task("node:${rewritesStarted.size}") })
            }
        }
    }

    @Test
    fun `mapping a state field persists wow_rewrite beside wow_index and wow_format, and clearing keeps concurrent fields`():
        Unit = runBlocking {
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.old"]},"properties":{"state":{"type":"object","dynamic":false}}}"""
        val client = mockClient()
        val resolver = ElasticsearchIndexMappingResolver(client)
        val mappings = ElasticsearchStateMappings(
            client,
            resolver,
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            timeSource = time,
        )

        mappings.manage(INDEX, schema).created.assert().containsExactly("state.name")
        val putMeta = puts.single()["_meta"]
        putMeta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
        putMeta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
        putMeta[ElasticsearchIndices.META_REWRITE].toList().map { it.stringValue() }.assert()
            .containsExactly("state.old", "state.name")

        // Another node adds state.other to _meta.wow_rewrite while this rewrite finishes: clearing removes only our fields.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.old","state.name","state.other"]},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        time += 10.seconds
        mappings.follow(INDEX)?.join()
        mappings.owes(INDEX).assert().isFalse()

        val clearMeta = puts.last()["_meta"]
        clearMeta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
        clearMeta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
        clearMeta[ElasticsearchIndices.META_REWRITE].toList().map { it.stringValue() }.assert()
            .containsExactly("state.other")
    }

    @Test
    fun `validate neither resumes nor caches persisted debt, and a later auto manage resumes and clears it`(): Unit =
        runBlocking {
            currentMappingJson =
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.name"]},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
            val client = mockClient()
            val resolver = ElasticsearchIndexMappingResolver(client)
            val mappings = ElasticsearchStateMappings(
                client,
                resolver,
                ElasticsearchPayload.Root(SnapshotFields.STATE),
                timeSource = time,
            )

            // Under validate (create = false): nothing mutated, no rewrite started, and not cached as managed.
            mappings.manage(INDEX, schema, create = false).created.assert().isEmpty()
            mappings.owes(INDEX).assert().isFalse()
            rewritesStarted.assert().isEmpty()

            // Under auto (create = true): resumes the persisted debt and starts the rewrite.
            mappings.manage(INDEX, schema, create = true).created.assert().isEmpty()
            mappings.owes(INDEX).assert().isTrue()
            rewritesStarted.size.assert().isEqualTo(1)

            // Unacknowledged clear fails and stays owed; once acknowledged, wow_rewrite is removed while layout keys stay.
            putAcknowledged = false
            time += 10.seconds
            mappings.follow(INDEX)?.join()
            mappings.owes(INDEX).assert().isTrue()

            putAcknowledged = true
            time += 10.seconds
            mappings.follow(INDEX)?.join()
            mappings.owes(INDEX).assert().isFalse()
            val clearedMeta = puts.last()["_meta"]
            clearedMeta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
            clearedMeta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
            clearedMeta.has(ElasticsearchIndices.META_REWRITE).assert().isFalse()
        }

    @Test
    fun `clearing is a no-op when the index was deleted or another node already cleared the debt`(): Unit = runBlocking {
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.name"]},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        val client = mockClient()
        val resolver = ElasticsearchIndexMappingResolver(client)
        val mappings = ElasticsearchStateMappings(
            client,
            resolver,
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            timeSource = time,
        )

        mappings.manage(INDEX, schema)
        // Another node already removed wow_rewrite before this task finished: no putMapping is sent.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        time += 10.seconds
        mappings.follow(INDEX)?.join()
        mappings.owes(INDEX).assert().isFalse()
        puts.assert().isEmpty()

        // If the index disappeared meanwhile (provisional), clearing exits cleanly without putMapping.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.name"]},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        val second = ElasticsearchStateMappings(
            client,
            ElasticsearchIndexMappingResolver(client),
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            timeSource = time,
        )
        second.manage(INDEX, schema)
        currentMappingJson = null
        time += 10.seconds
        second.follow(INDEX)?.join()
        second.owes(INDEX).assert().isFalse()
        puts.assert().isEmpty()
    }

    @Test
    fun `access payload does not write _meta and does not resume state rewrite debt`(): Unit = runBlocking {
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.name"]},"properties":{"access":{"type":"object","dynamic":true}}}"""
        val client = mockClient()
        val resolver = ElasticsearchIndexMappingResolver(client)
        val access = ElasticsearchStateMappings(
            client,
            resolver,
            ElasticsearchPayload.Access(SnapshotFields.ACCESS),
            timeSource = time,
        )

        access.manage(INDEX, schema).created.assert().containsExactly("access.region")
        puts.single().has("_meta").assert().isFalse()
        access.owes(INDEX).assert().isFalse()
        rewritesStarted.assert().isEmpty()
    }

    @Test
    fun `existing mappings without debt cache when valid and report missing or invalid fields without caching`(): Unit =
        runBlocking {
            // Missing field under validate (create = false): reported as missing, not cached.
            currentMappingJson =
                """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}"""
            val client = mockClient()
            val resolver = ElasticsearchIndexMappingResolver(client)
            val mappings = ElasticsearchStateMappings(
                client,
                resolver,
                ElasticsearchPayload.Root(SnapshotFields.STATE),
                timeSource = time,
            )
            mappings.manage(INDEX, schema, create = false).missing.assert().containsExactly("state.name")
            mappings.owes(INDEX).assert().isFalse()

            // Invalid field type under auto (create = true): reported as invalid, not cached.
            currentMappingJson =
                """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"properties":{"name":{"type":"long"}}}}}"""
            mappings.manage(INDEX, schema, create = true).invalid.assert().containsExactly("state.name")

            // Valid existing mapping with no persisted debt: cached on first validate, no rewrite started.
            currentMappingJson =
                """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
            mappings.manage(INDEX, schema, create = false).assert().isEqualTo(ElasticsearchMappingReport())
            mappings.owes(INDEX).assert().isFalse()
            // Valid existing mapping under auto with no persisted debt: cached without rewriting.
            val autoMappings = ElasticsearchStateMappings(
                client,
                ElasticsearchIndexMappingResolver(client),
                ElasticsearchPayload.Root(SnapshotFields.STATE),
                timeSource = time,
            )
            autoMappings.manage(INDEX, schema, create = true).assert().isEqualTo(ElasticsearchMappingReport())
            autoMappings.owes(INDEX).assert().isFalse()
            rewritesStarted.assert().isEmpty()
        }

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"
        const val CONCRETE = "wow_snapshot__shop__order--1"
    }
}
