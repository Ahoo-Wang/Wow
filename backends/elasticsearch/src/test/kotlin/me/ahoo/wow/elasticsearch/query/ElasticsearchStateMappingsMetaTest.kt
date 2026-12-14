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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

    @Test
    fun `two nodes mapping different fields at once keep both rewrite debts without duplicating multi-fields (#9416)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false},"access":{"type":"object","dynamic":true}}}""",
        )
        val aInFlight = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val heldOnce = AtomicBoolean(false)
        val client = store.client(
            onPut = { body ->
                val rewrites = body["_meta"]?.get(ElasticsearchIndices.META_REWRITE)?.toString().orEmpty()
                if ("state.name" in rewrites && heldOnce.compareAndSet(false, true)) {
                    aInFlight.countDown()
                    releaseA.await()
                }
                true
            },
        )
        val nodeA = stateMappings(client)
        val nodeB = stateMappings(client)
        val access = ElasticsearchStateMappings(
            client,
            ElasticsearchIndexMappingResolver(client),
            ElasticsearchPayload.Access(SnapshotFields.ACCESS),
            timeSource = time,
        )

        val a = launch(Dispatchers.Default) { nodeA.manage(INDEX, schema) }
        aInFlight.await()
        // Node B maps state.other and state.nested.desc (with .text multi-field), plus an access field, before A lands.
        access.manage(INDEX, schema)
        nodeB.manage(INDEX, schemaWithOtherAndProse())
        releaseA.countDown()
        a.join()

        val meta = store.meta()
        meta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
        meta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
        store.owedRewrites().assert().containsExactly("state.name", "state.other", "state.nested.desc")
    }

    @Test
    fun `manage re-reads fresh _meta before writing and skips repair when no concurrent write overlaps (#9416)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}""",
        )
        val reads = AtomicInteger()
        val client = store.client(
            beforeGet = {
                if (reads.incrementAndGet() == 2) {
                    // Another node committed state.other between Node A's plan read and its pre-put refresh.
                    store.applyPut(
                        WowJson.mapper.readTree(
                            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.other"]},"properties":{"state":{"properties":{"other":{"type":"keyword"}}}}}""",
                        ),
                    )
                }
            },
        )
        val mappings = stateMappings(client)

        mappings.manage(INDEX, schema).created.assert().containsExactly("state.name")
        store.putCount.assert().isEqualTo(1)
        store.owedRewrites().assert().containsExactly("state.other", "state.name")
    }

    @Test
    fun `clearOwed restores rewrite debt of a field mapped while the clear request was in flight (#9416)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.old"]},"properties":{"state":{"properties":{"old":{"type":"keyword"}}}}}""",
        )
        val clearInFlight = CountDownLatch(1)
        val releaseClear = CountDownLatch(1)
        val heldOnce = AtomicBoolean(false)
        val client = store.client(
            onPut = { body ->
                val hasRewrite = body["_meta"]?.has(ElasticsearchIndices.META_REWRITE) == true
                if (!hasRewrite && heldOnce.compareAndSet(false, true)) {
                    clearInFlight.countDown()
                    releaseClear.await()
                }
                true
            },
        )
        val nodeOld = stateMappings(client)
        val nodeNew = stateMappings(client)

        nodeOld.manage(INDEX, schemaWithSingleStateField("old"))
        time += 10.seconds
        val clearing = checkNotNull(nodeOld.follow(INDEX))
        clearInFlight.await()
        // NodeNew maps state.name and returns before NodeOld's clear put lands and wipes _meta.
        nodeNew.manage(INDEX, schema)
        releaseClear.countDown()
        clearing.join()

        nodeOld.owes(INDEX).assert().isFalse()
        store.owedRewrites().assert().containsExactly("state.name")
    }

    @Test
    fun `putMappingWithRewrites handles provisional deletion and unacknowledged initial put (#9416)`(): Unit =
        runBlocking {
            val deletedBeforePut = FakeMappingStore(EMPTY_STATE_MAPPING)
            val preReads = AtomicInteger()
            val deletedMappings = stateMappings(
                deletedBeforePut.client(beforeGet = { if (preReads.incrementAndGet() == 2) deletedBeforePut.delete() }),
            )
            deletedMappings.manage(INDEX, schema).created.assert().containsExactly("state.name")
            deletedMappings.owes(INDEX).assert().isTrue()
            deletedBeforePut.putCount.assert().isEqualTo(0)

            val unackInitial = FakeMappingStore(EMPTY_STATE_MAPPING)
            stateMappings(unackInitial.client(onPut = { false })).manage(INDEX, schema)
            unackInitial.putCount.assert().isEqualTo(1)

            val deletedAfterPut = FakeMappingStore(EMPTY_STATE_MAPPING)
            stateMappings(deletedAfterPut.client(afterPut = { deletedAfterPut.delete() })).manage(INDEX, schema)
            deletedAfterPut.putCount.assert().isEqualTo(1)
        }

    @Test
    fun `reconcileOwed handles unacknowledged repair put and stops after bounded contention (#9416)`(): Unit =
        runBlocking {
            val unackRepair = FakeMappingStore(EMPTY_STATE_MAPPING)
            val repairPuts = AtomicInteger()
            val unackRepairClient = unackRepair.client(
                onPut = { repairPuts.incrementAndGet() == 1 },
                afterPut = {
                    if (repairPuts.get() == 1) {
                        unackRepair.applyPut(WowJson.mapper.readTree(EMPTY_META_PUT))
                    }
                },
            )
            stateMappings(unackRepairClient).manage(INDEX, schema)
            unackRepair.putCount.assert().isEqualTo(2)

            val contended = FakeMappingStore(EMPTY_STATE_MAPPING)
            val contendedClient = contended.client(
                afterPut = { contended.applyPut(WowJson.mapper.readTree(EMPTY_META_PUT)) },
            )
            stateMappings(contendedClient).manage(INDEX, schema)
            // 1 initial put + 3 bounded repair puts.
            contended.putCount.assert().isEqualTo(4)
        }

    @Test
    fun `clearOwed keeps debt owed when its reconciliation repair put is unacknowledged (#9416)`(): Unit =
        runBlocking {
            val clearUnack = FakeMappingStore(
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":["state.name"]},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
            )
            val clearPuts = AtomicInteger()
            val clearUnackClient = clearUnack.client(
                onPut = { clearPuts.incrementAndGet() == 1 },
                afterPut = {
                    if (clearPuts.get() == 1) {
                        clearUnack.applyPut(
                            WowJson.mapper.readTree(
                                """{"properties":{"state":{"properties":{"other":{"type":"keyword"}}}}}""",
                            ),
                        )
                    }
                },
            )
            val clearUnackMappings = stateMappings(clearUnackClient)
            clearUnackMappings.manage(INDEX, schema)
            time += 10.seconds
            clearUnackMappings.follow(INDEX)?.join()
            clearUnackMappings.owes(INDEX).assert().isTrue()
            clearUnack.putCount.assert().isEqualTo(2)
        }

    private fun stateMappings(client: ElasticsearchAsyncClient): ElasticsearchStateMappings =
        ElasticsearchStateMappings(
            client,
            ElasticsearchIndexMappingResolver(client),
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            timeSource = time,
        )

    private fun schemaWithSingleStateField(field: String): LogicalQuerySchema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                SnapshotFields.STATE to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        field to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    ),
                ),
            ),
        ),
    )

    private fun schemaWithOtherAndProse(): LogicalQuerySchema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                SnapshotFields.STATE to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        "other" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                        "nested" to QueryValueSchema(
                            QueryValueKind.OBJECT,
                            properties = mapOf(
                                "desc" to QueryValueSchema(
                                    QueryValueKind.SCALAR,
                                    valueTypes = setOf(QueryValueType.STRING),
                                    text = true,
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    /**
     * In-memory fake Elasticsearch mapping store faithfully mirroring Elasticsearch `PUT /_mapping` semantics:
     * `properties` are merged recursively, while a `_meta` in the request body replaces the stored `_meta` whole.
     */
    private inner class FakeMappingStore(initialJson: String) {
        private var stored: ObjectNode? = WowJson.mapper.readTree(initialJson) as ObjectNode
        private val putsCounter = AtomicInteger()
        val putCount: Int get() = putsCounter.get()

        @Synchronized
        fun delete() {
            stored = null
        }

        @Synchronized
        fun snapshotJson(): String? = stored?.let { WowJson.mapper.writeValueAsString(it) }

        @Synchronized
        fun meta(): JsonNode = checkNotNull(stored)["_meta"]

        @Synchronized
        fun owedRewrites(): List<String> =
            meta()[ElasticsearchIndices.META_REWRITE]?.toList()?.map { it.stringValue() }.orEmpty()

        @Synchronized
        fun applyPut(body: JsonNode) {
            val current = stored ?: return
            body["properties"]?.let { incoming ->
                mergeObjects(current.withObject("properties"), incoming as ObjectNode)
            }
            body["_meta"]?.let { current.set("_meta", it.deepCopy()) }
        }

        private fun mergeObjects(target: ObjectNode, incoming: ObjectNode) {
            incoming.properties().forEach { (key, value) ->
                val existing = target[key]
                if (existing is ObjectNode && value is ObjectNode) {
                    mergeObjects(existing, value)
                } else {
                    target.set(key, value.deepCopy())
                }
            }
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
            val parsed = deserializeMapping(json)
            val record = mockk<IndexMappingRecord> { every { mappings() } returns parsed }
            return CompletableFuture.completedFuture(
                mockk<GetMappingResponse> { every { mappings() } returns mapOf(CONCRETE to record) },
            )
        }

        fun client(
            beforeGet: () -> Unit = {},
            onPut: (JsonNode) -> Boolean = { true },
            afterPut: (JsonNode) -> Unit = {},
        ): ElasticsearchAsyncClient {
            val indices = mockk<ElasticsearchIndicesAsyncClient>()
            every { indices.getMapping(any<GetMappingRequest>()) } answers {
                beforeGet()
                getMappingFuture()
            }
            every { indices.getSettings(any<GetIndicesSettingsRequest>()) } returns CompletableFuture.completedFuture(
                mockk<GetIndicesSettingsResponse> {
                    every { settings() } returns mapOf(
                        CONCRETE to mockk<IndexState> { every { settings() } returns null },
                    )
                },
            )
            every { indices.putMapping(any<PutMappingRequest>()) } answers {
                val request = firstArg<PutMappingRequest>()
                val body = WowJson.mapper.readTree(JsonpUtils.toJsonString(request, jsonpMapper))
                putsCounter.incrementAndGet()
                val ack = onPut(body)
                applyPut(body)
                afterPut(body)
                CompletableFuture.completedFuture(PutMappingResponse.of { it.acknowledged(ack) })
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

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"
        const val CONCRETE = "wow_snapshot__shop__order--1"
        const val EMPTY_STATE_MAPPING =
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}"""
        const val EMPTY_META_PUT = """{"_meta":{"wow_index":"snapshot","wow_format":1}}"""
    }
}
