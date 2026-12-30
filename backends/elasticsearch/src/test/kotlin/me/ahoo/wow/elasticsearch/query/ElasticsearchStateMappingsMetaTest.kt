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
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndicesSettingsRequest
import co.elastic.clients.elasticsearch.indices.GetIndicesSettingsResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.IndexState
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import co.elastic.clients.elasticsearch.indices.PutMappingResponse
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

    /** The rewrites of the index [mockClient] answers for. */
    private val pages = EmptyPages()

    /** The looks at the rewrites, of every node. */
    private val looks = SupervisorJob()

    @Volatile
    private var currentMappingJson: String? = null

    @Volatile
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
        return mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
            .also { client -> pages.answer(client, indices) }
    }

    /** Lets the page the rewrites wait at end, and waits for the looks that run them. */
    private suspend fun endPages(held: EmptyPages) {
        held.held.complete(Unit)
        looks.children.toList().joinAll()
    }

    @Test
    fun `mapping a state field persists wow_rewrite beside wow_index and wow_format, and clearing keeps concurrent fields`():
        Unit = runBlocking {
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.old"]}},"properties":{"state":{"type":"object","dynamic":false}}}"""
        pages.held = CompletableFuture()
        val mappings = stateMappings(mockClient())

        mappings.manage(INDEX, schema).created.assert().containsExactly("state.name")
        val putMeta = puts.single { it.has("properties") }["_meta"]
        putMeta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
        putMeta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
        val both = listOf("state.old", "state.name")
        RewriteMeta.read(putMeta[ElasticsearchIndices.META_REWRITE]).assert().isEqualTo(RewriteMeta(both))
        // Its run is recorded for every node: the fields it covers, and the claim of the node that runs it.
        val run = checkNotNull(RewriteMeta.read(puts.last()["_meta"][ElasticsearchIndices.META_REWRITE]))
        val claim = checkNotNull(run.claim)
        run.assert().isEqualTo(RewriteMeta(both, covers = both, claim = claim))

        // Another node adds state.other to _meta.wow_rewrite while this rewrite finishes: clearing removes only our fields.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.old","state.name","state.other"],"covers":["state.old","state.name"],"claim":"$claim"}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        puts.clear()
        endPages(pages)

        val clearMeta = puts.first()["_meta"]
        clearMeta[ElasticsearchIndices.META_INDEX].stringValue().assert().isEqualTo("snapshot")
        clearMeta[ElasticsearchIndices.META_FORMAT].intValue().assert().isEqualTo(1)
        RewriteMeta.read(clearMeta[ElasticsearchIndices.META_REWRITE]).assert()
            .isEqualTo(RewriteMeta(listOf("state.other")))

        // What is left gets a run of its own, and the entry goes with it.
        pages.passes.assert().isEqualTo(2)
        mappings.owes(INDEX).assert().isFalse()
        puts.last()["_meta"].properties().map { it.key }.assert()
            .containsExactlyInAnyOrder(ElasticsearchIndices.META_INDEX, ElasticsearchIndices.META_FORMAT)
    }

    @Test
    fun `validate neither resumes nor caches persisted debt, and a later auto manage resumes and clears it`(): Unit =
        runBlocking {
            currentMappingJson =
                """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
            pages.held = CompletableFuture()
            val mappings = stateMappings(mockClient())

            // Under validate (create = false): nothing mutated, no rewrite started, and not cached as managed,
            // while freshness reports rebuilding from the observed _meta.wow_rewrite (#10373).
            mappings.manage(INDEX, schema, create = false).created.assert().isEmpty()
            mappings.owes(INDEX).assert().isFalse()
            mappings.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
            listOf(pages.passes, puts.size).assert().containsExactly(0, 0)

            // Under auto (create = true): resumes the persisted debt and starts the rewrite.
            mappings.manage(INDEX, schema, create = true).created.assert().isEmpty()
            mappings.owes(INDEX).assert().isTrue()
            mappings.freshness(INDEX).assert().isEqualTo(FreshnessSignal.REBUILDING)
            pages.passes.assert().isEqualTo(1)

            // Unacknowledged clear fails and stays owed; once acknowledged, wow_rewrite is removed while layout keys stay.
            putAcknowledged = false
            endPages(pages)
            mappings.owes(INDEX).assert().isTrue()

            putAcknowledged = true
            time += 10.seconds
            mappings.follow(INDEX)?.join()
            mappings.owes(INDEX).assert().isFalse()
            pages.passes.assert().isEqualTo(1)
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

        pages.held = CompletableFuture()
        mappings.manage(INDEX, schema)
        puts.clear()
        // Another node already removed wow_rewrite before this rewrite finished: no putMapping is sent.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        endPages(pages)
        mappings.owes(INDEX).assert().isFalse()
        puts.assert().isEmpty()

        // If the index disappeared meanwhile (provisional), clearing exits cleanly without putMapping.
        currentMappingJson =
            """{"_meta":{"wow_index":"snapshot","wow_format":1,"wow_rewrite":{"fields":["state.name"]}},"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
        val second = stateMappings(client)
        pages.held = CompletableFuture()
        second.manage(INDEX, schema)
        puts.clear()
        currentMappingJson = null
        endPages(pages)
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
        pages.passes.assert().isEqualTo(0)
    }

    @Test
    fun `existing mappings without debt cache when valid and report missing or invalid fields without caching`(): Unit =
        runBlocking {
            // Missing field under validate (create = false): reported as missing, not cached, freshness stays null (#10373).
            currentMappingJson =
                """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false}}}"""
            val client = mockClient()
            val mappings = stateMappings(client)
            mappings.manage(INDEX, schema, create = false).missing.assert().containsExactly("state.name")
            mappings.owes(INDEX).assert().isFalse()
            mappings.freshness(INDEX).assert().isNull()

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
            pages.passes.assert().isEqualTo(0)
        }

    @Test
    fun `two nodes mapping different fields at once keep both rewrite debts without duplicating multi-fields (#9416)`():
        Unit = runBlocking {
        val store = FakeMappingStore(
            """{"_meta":{"wow_index":"snapshot","wow_format":1},"properties":{"state":{"type":"object","dynamic":false},"access":{"type":"object","dynamic":true}}}""",
        )
        // No rewrite ends here, so none takes a field off the record.
        store.pages.held = CompletableFuture()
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
        store.pages.held = CompletableFuture()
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
        // The mapping, then the claim of the run of both: no repair.
        listOf(store.fieldPutCount, store.putCount).assert().containsExactly(1, 2)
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

        store.pages.held = CompletableFuture()
        nodeOld.manage(INDEX, schemaWithSingleStateField("old"))
        val clearing = launch(Dispatchers.Default) { endPages(store.pages) }
        clearInFlight.await()
        // NodeNew maps state.name and returns before NodeOld's clear put lands and wipes _meta.
        nodeNew.manage(INDEX, schema)
        releaseClear.countDown()
        clearing.join()

        // NodeOld owes what it put back, and runs it: a second pass, which NodeNew left to it.
        store.pages.passes.assert().isEqualTo(2)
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
            contended.pages.held = CompletableFuture()
            stateMappings(contendedClient).manage(INDEX, schema)
            // The look that starts the run puts the debt back, and claims it.
            contended.putCount.assert().isEqualTo(contendedPuts + 2)
            val run = checkNotNull(contended.rewrite())
            run.fields.assert().containsExactly("state.name")
            run.covers.assert().containsExactly("state.name")
            contended.pages.passes.assert().isEqualTo(1)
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
            clearUnack.pages.held = CompletableFuture()
            clearUnackMappings.manage(INDEX, schema)
            clearing.set(true)
            endPages(clearUnack.pages)
            clearUnackMappings.owes(INDEX).assert().isTrue()
            clearPuts.get().assert().isEqualTo(2)
        }

    /** One node's mappings of [payload]: a rewrite it owes has claimed its run, and is at its page, once a call ends. */
    private fun stateMappings(
        client: ElasticsearchAsyncClient,
        payload: ElasticsearchPayload = ElasticsearchPayload.Root(SnapshotFields.STATE),
    ): ElasticsearchStateMappings = ElasticsearchStateMappings(
        client,
        ElasticsearchIndexMappingResolver(client),
        payload,
        timeSource = time,
        rewritePause = {},
        rewriteScope = CoroutineScope(looks + Dispatchers.Unconfined),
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
