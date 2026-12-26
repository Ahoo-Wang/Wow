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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.query.backend.BackendFreshnessAware
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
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
                val parsed = typeMappingOf(json)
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
            val body = WowJson.mapper.readTree(JsonpUtils.toJsonString(request, jsonpMapper))
            puts.add(body)
            // As Elasticsearch: what the request maps is there when the mapping is read back.
            if (putAcknowledged) currentMappingJson = currentMappingJson?.let { mergeMapping(it, body) }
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
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.old"]}},"properties":{"state":{"type":"object","dynamic":false}}}"""
        val mappings = stateMappings(mockClient())

        mappings.manage(INDEX, schema).created.assert().containsExactly("state.name")
        val putMeta = puts.single { it.has("properties") }["_meta"]
        putMeta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
        putMeta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
        val both = listOf("state.old", "state.name")
        RewriteMeta.read(putMeta[ElasticsearchIndices.META_REWRITE]).assert().isEqualTo(RewriteMeta(both))
        // Its run is recorded for every node: the fields it covers, and its task.
        RewriteMeta.read(puts.last()["_meta"][ElasticsearchIndices.META_REWRITE]).assert()
            .isEqualTo(RewriteMeta(both, covers = both, task = "node:1"))

        // Another node adds state.other to _meta.wow_rewrite while this rewrite finishes: clearing removes only our fields.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.old","state.name","state.other"],"covers":["state.old","state.name"],"task":"node:1"}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        puts.clear()
        time += 10.seconds
        mappings.follow(INDEX)?.join()

        val clearMeta = puts.first()["_meta"]
        clearMeta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
        clearMeta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
        RewriteMeta.read(clearMeta[ElasticsearchIndices.META_REWRITE]).assert()
            .isEqualTo(RewriteMeta(listOf("state.other")))

        // What is left gets a run of its own, and the entry goes with it.
        rewritesStarted.size.assert().isEqualTo(2)
        mappings.owes(INDEX).assert().isTrue()
        time += 10.seconds
        mappings.follow(INDEX)?.join()
        mappings.owes(INDEX).assert().isFalse()
        puts.last()["_meta"].properties().map { it.key }.assert()
            .containsExactlyInAnyOrder(ElasticsearchIndices.META_INDEX, ElasticsearchIndices.META_FORMAT)
    }

    @Test
    fun `validate neither resumes nor caches persisted debt, and a later auto manage resumes and clears it`(): Unit =
        runBlocking {
            currentMappingJson =
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
            val mappings = stateMappings(mockClient())

            // Under validate (create = false): nothing mutated, no rewrite started, and not cached as managed,
            // while freshness reports rebuilding from the observed _meta.wow_rewrite (#10373).
            mappings.manage(INDEX, schema, create = false).created.assert().isEmpty()
            mappings.owes(INDEX).assert().isFalse()
            mappings.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
            listOf(rewritesStarted.size, puts.size).assert().containsExactly(0, 0)

            // Under auto (create = true): resumes the persisted debt and starts the rewrite.
            mappings.manage(INDEX, schema, create = true).created.assert().isEmpty()
            mappings.owes(INDEX).assert().isTrue()
            mappings.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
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
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        val client = mockClient()
        val mappings = stateMappings(client)

        mappings.manage(INDEX, schema)
        puts.clear()
        // Another node already removed wow_rewrite before this task finished: no putMapping is sent.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        time += 10.seconds
        mappings.follow(INDEX)?.join()
        mappings.owes(INDEX).assert().isFalse()
        puts.assert().isEmpty()

        // If the index disappeared meanwhile (provisional), clearing exits cleanly without putMapping.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        val second = stateMappings(client)
        second.manage(INDEX, schema)
        puts.clear()
        currentMappingJson = null
        time += 10.seconds
        second.follow(INDEX)?.join()
        second.owes(INDEX).assert().isFalse()
        puts.assert().isEmpty()
    }

    @Test
    fun `access payload does not write _meta and does not resume state rewrite debt`(): Unit = runBlocking {
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"access":{"type":"object","dynamic":true}}}"""
        val access = stateMappings(mockClient(), ElasticsearchPayload.Access(SnapshotFields.ACCESS))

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
            val mappings = stateMappings(client)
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
            val autoMappings = stateMappings(client)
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
        val access = stateMappings(client, ElasticsearchPayload.Access(SnapshotFields.ACCESS))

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
                            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.other"]}},"properties":{"state":{"properties":{"other":{"type":"keyword"}}}}}""",
                        ),
                    )
                }
            },
        )
        val mappings = stateMappings(client)

        mappings.manage(INDEX, schema).created.assert().containsExactly("state.name")
        // The mapping, then the claim and the task of the run of both: no repair.
        listOf(store.fieldPutCount, store.putCount).assert().containsExactly(1, 3)
        store.owedRewrites().assert().containsExactly("state.other", "state.name")
    }

    @Test
    fun `clearOwed restores rewrite debt of a field mapped while the clear request was in flight (#9416)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.old"]}},"properties":{"state":{"properties":{"old":{"type":"keyword"}}}}}""",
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
        val clearing = launch(Dispatchers.Default) { checkNotNull(nodeOld.follow(INDEX)).join() }
        clearInFlight.await()
        // NodeNew maps state.name and returns before NodeOld's clear put lands and wipes _meta.
        nodeNew.manage(INDEX, schema)
        releaseClear.countDown()
        clearing.join()

        // NodeOld owes what it put back, and runs it.
        nodeOld.owes(INDEX).assert().isTrue()
        store.owedRewrites().assert().containsExactly("state.name")
        time += 10.seconds
        listOf(nodeOld, nodeNew).forEach { node ->
            node.follow(INDEX)?.join()
            node.owes(INDEX).assert().isFalse()
        }
        store.rewrite().assert().isNull()
    }

    @Test
    fun `a mapping that owes a rewrite handles provisional deletion and unacknowledged initial put (#9416)`(): Unit =
        runBlocking {
            val deletedBeforePut = FakeMappingStore(EMPTY_STATE_MAPPING)
            val preReads = AtomicInteger()
            val deletedMappings = stateMappings(
                deletedBeforePut.client(beforeGet = { if (preReads.incrementAndGet() == 2) deletedBeforePut.delete() }),
            )
            // The mapping read back is what is reported: an index deleted before the put gained nothing.
            deletedMappings.manage(INDEX, schema).assert().isEqualTo(ElasticsearchMappingReport())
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
    fun `reconcileOwed handles unacknowledged repair put and stops after bounded contention, for the first look to go on (#9416)`(): Unit =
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
            // 1 initial put + 3 bounded repair puts, each of them wiped by another node.
            val contendedPuts = 4
            val contendedClient = contended.client(
                afterPut = {
                    if (contended.putCount <= contendedPuts) {
                        contended.applyPut(WowJson.mapper.readTree(EMPTY_META_PUT))
                    }
                },
            )
            stateMappings(contendedClient).manage(INDEX, schema)
            // The look that starts the run puts the debt back, claims it, and records its task.
            contended.putCount.assert().isEqualTo(contendedPuts + 3)
            contended.rewrite().assert()
                .isEqualTo(RewriteMeta(listOf("state.name"), covers = listOf("state.name"), task = "node:1"))
        }

    @Test
    fun `clearOwed keeps debt owed when its reconciliation repair put is unacknowledged (#9416)`(): Unit =
        runBlocking {
            val clearUnack = FakeMappingStore(
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
            )
            val clearing = AtomicBoolean(false)
            val clearPuts = AtomicInteger()
            val clearUnackClient = clearUnack.client(
                onPut = { !clearing.get() || clearPuts.incrementAndGet() == 1 },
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
            clearing.set(true)
            time += 10.seconds
            clearUnackMappings.follow(INDEX)?.join()
            clearUnackMappings.owes(INDEX).assert().isTrue()
            clearPuts.get().assert().isEqualTo(2)
        }

    @Test
    fun `validate and none observe _meta wow_rewrite as rebuilding and re-read at most every 10s until cleared (#10373)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
        )
        val reads = AtomicInteger()
        var failNextRead = false
        val client = store.client(
            beforeGet = {
                reads.incrementAndGet()
                if (failNextRead) {
                    failNextRead = false
                    throw java.io.IOException("cluster glitch")
                }
            },
        )
        val validating = stateMappings(client)
        val none = stateMappings(client)

        // validate observes without taking over or writing.
        validating.load(INDEX, schema, create = false)
        validating.owes(INDEX).assert().isFalse()
        validating.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
        // none observes via observe(index) without writing.
        none.observe(INDEX)
        none.owes(INDEX).assert().isFalse()
        none.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
        store.putCount.assert().isEqualTo(0)

        // Within 10s: follow does nothing and issues no mapping read.
        val readsAfterLoad = reads.get()
        validating.follow(INDEX).assert().isNull()
        none.follow(INDEX).assert().isNull()
        reads.get().assert().isEqualTo(readsAfterLoad)

        // At 10s while debt still stands: re-reads once, stays rebuilding.
        time += 10.seconds
        validating.follow(INDEX)?.join()
        validating.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
        reads.get().assert().isEqualTo(readsAfterLoad + 1)

        // Transient read failure logs WARN, keeps rebuilding, and backs off 10s.
        failNextRead = true
        time += 10.seconds
        validating.follow(INDEX)?.join()
        validating.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)

        // Once another node clears _meta.wow_rewrite, both validate and none drop rebuilding after the interval.
        store.record(null)
        time += 10.seconds
        validating.follow(INDEX)?.join()
        none.follow(INDEX)?.join()
        validating.freshness(INDEX).assert().isNull()
        none.freshness(INDEX).assert().isNull()
        // Follow is now a no-op with zero further reads.
        val readsAfterClear = reads.get()
        time += 10.seconds
        validating.follow(INDEX).assert().isNull()
        none.follow(INDEX).assert().isNull()
        reads.get().assert().isEqualTo(readsAfterClear)
    }

    @Test
    fun `observe on a provisional index or an index without debt leaves freshness null (#10373)`(): Unit = runBlocking {
        currentMappingJson = null
        val mappings = stateMappings(mockClient())
        mappings.observe(INDEX).provisional.assert().isTrue()
        mappings.freshness(INDEX).assert().isNull()

        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        mappings.observe(INDEX).provisional.assert().isFalse()
        mappings.freshness(INDEX).assert().isNull()
    }

    @Test
    fun `snapshot and events query bindings expose BackendFreshnessAware across auto, validate and none (#10373)`():
        Unit = runBlocking {
        val type = AggregateType("shop", "order")
        val names = ElasticsearchNames()
        val snapshotStore = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},""" +
                """"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
        )
        val eventsStore = FakeMappingStore(
            """{"_meta":{"wow_index":"events","wow_format":1,"wow_rewrite":{"fields":["events.body.note"]}},""" +
                """"properties":{"events":{"type":"nested","properties":{"body":{"properties":{"note":{"type":"keyword"}}}}}}}""",
        )
        val eventsSchema = eventsBodyNoteSchema()

        for (ddl in listOf(Ddl.VALIDATE, Ddl.NONE, Ddl.AUTO)) {
            val snapBinding = ElasticsearchSnapshotQueries(
                snapshotStore.client(),
                names,
                indexDdl = ddl,
                timeSource = time,
                rewritePause = {},
            ).binding(type)
            val snapAware = snapBinding.backend as BackendFreshnessAware
            snapAware.freshnessSignal().assert().isNull()
            snapBinding.storage.facts(schema)
            snapAware.freshnessSignal().assert().isEqualTo(FreshnessSignal.REBUILDING)

            val eventBinding = ElasticsearchEventQueries(
                eventsStore.client(),
                names,
                indexDdl = ddl,
                timeSource = time,
                rewritePause = {},
            ).binding(type)
            val eventAware = eventBinding.backend as BackendFreshnessAware
            eventAware.freshnessSignal().assert().isNull()
            eventBinding.storage.facts(eventsSchema)
            eventAware.freshnessSignal().assert().isEqualTo(FreshnessSignal.REBUILDING)
        }
    }

    private fun eventsBodyNoteSchema(): LogicalQuerySchema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                EventStreamFields.EVENTS to QueryValueSchema(
                    QueryValueKind.ARRAY,
                    items = QueryValueSchema(
                        QueryValueKind.OBJECT,
                        properties = mapOf(
                            "body" to QueryValueSchema(
                                QueryValueKind.OBJECT,
                                properties = mapOf(
                                    "note" to QueryValueSchema(
                                        QueryValueKind.SCALAR,
                                        valueTypes = setOf(QueryValueType.STRING),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `observed rewrite skips concurrent follow while a check is in flight and clears when empty (#10373)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}""",
        )
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdNext = AtomicBoolean(false)
        val client = store.client(
            beforeGet = {
                if (holdNext.compareAndSet(true, false)) {
                    inFlight.countDown()
                    release.await()
                }
            },
        )
        val asyncMappings = ElasticsearchStateMappings(
            client,
            ElasticsearchIndexMappingResolver(client),
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            timeSource = time,
            rewritePause = {},
            rewriteScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        asyncMappings.observe(INDEX)
        asyncMappings.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)

        holdNext.set(true)
        time += 10.seconds
        val first = checkNotNull(asyncMappings.follow(INDEX))
        inFlight.await()
        // While the first read is in flight, another follow returns null even past the interval.
        time += 10.seconds
        asyncMappings.follow(INDEX).assert().isNull()
        store.record(null)
        release.countDown()
        first.join()
        asyncMappings.freshness(INDEX).assert().isNull()
    }

    /** One node's mappings of [payload]: a rewrite it owes is started, or looked at, before the call returns. */
    private fun stateMappings(
        client: ElasticsearchAsyncClient,
        payload: ElasticsearchPayload = ElasticsearchPayload.Root(SnapshotFields.STATE),
    ): ElasticsearchStateMappings = ElasticsearchStateMappings(
        client,
        ElasticsearchIndexMappingResolver(client),
        payload,
        timeSource = time,
        rewritePause = {},
        rewriteScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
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

    private companion object {
        const val INDEX = "wow_snapshot__shop__order"
        const val CONCRETE = "wow_snapshot__shop__order--1"
        const val EMPTY_STATE_MAPPING =
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}"""
        const val EMPTY_META_PUT = """{"_meta":{"wow_index":"snapshot","wow_format":1}}"""
    }
}
