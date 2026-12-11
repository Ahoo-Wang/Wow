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
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreResources
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture

class ElasticsearchEventSinkTest {
    private val type = AggregateType("shop", "order")
    private val indices = mockk<ElasticsearchIndicesAsyncClient> {
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
        )
    }
    private val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
    private val sink = ElasticsearchEventSink(client, ElasticsearchNames("p"), type, Ddl.NONE, null)

    private fun record(id: String, version: Int, operator: Operator? = null) = StateEventRecord.of(
        type.ref("tenant", id),
        version,
        commandId = "c-$id-$version",
        requestId = "r-$id-$version",
        commandType = "shop.order.Place",
        commitTime = 1_000L + version,
        events = listOf(
            StateEventPayload.of("shop.order.Placed", 1, WowJson.mapper.readTree("""{"amount":1.10}""")),
        ),
        scope = Scope("owner", null),
        operator = operator,
    )

    private fun item(id: String, status: Int, error: String? = null) = BulkResponseItem.of {
        it.operationType(OperationType.Create).index(sink.index).id(id).status(status)
        error?.let { type -> it.error(ErrorCause.of { cause -> cause.type(type).reason("$type reason") }) }
        it
    }

    private fun updated(id: String, status: Int, result: String?, error: String? = null) = BulkResponseItem.of {
        it.operationType(OperationType.Update).index(sink.index).id(id).status(status)
        result?.let(it::result)
        error?.let { type -> it.error(ErrorCause.of { cause -> cause.type(type).reason("$type reason") }) }
        it
    }

    private fun response(vararg items: BulkResponseItem): CompletableFuture<BulkResponse> =
        CompletableFuture.completedFuture(
            BulkResponse.of { it.errors(items.any { item -> item.error() != null }).took(1).items(items.toList()) },
        )

    private fun answer(vararg items: BulkResponseItem) {
        every { client.bulk(any<BulkRequest>()) } returns response(*items)
    }

    @Test
    fun `a batch is one bulk request of creates by the commit's identity`(): Unit = runBlocking {
        val request = slot<BulkRequest>()
        every { client.bulk(capture(request)) } returns CompletableFuture.completedFuture(
            BulkResponse.of { it.errors(false).took(1).items(emptyList()) },
        )
        sink.write(listOf(record("o1", 1), record("o1", 2)))
        sink.index.assert().isEqualTo("p_wow_events__shop__order")
        request.captured.index().assert().isEqualTo("p_wow_events__shop__order")
        request.captured.refresh().assert().isNull()
        request.captured.operations().map { it.create<ObjectNode>().id() }.assert()
            .containsExactly("6:tenant:o1@1", "6:tenant:o1@2")
        sink.toString().assert().contains("p_wow_events__shop__order")
    }

    @Test
    fun `a sink takes batches of a thousand records unless told otherwise`() {
        sink.maxBatch.assert().isEqualTo(ElasticsearchEventSink.DEFAULT_MAX_BATCH).isEqualTo(1_000)
        ElasticsearchEventSink(client, ElasticsearchNames("p"), type, Ddl.NONE, null, maxBatch = 10).maxBatch
            .assert().isEqualTo(10)
        assertThrownBy<IllegalArgumentException> {
            ElasticsearchEventSink(client, ElasticsearchNames("p"), type, Ddl.NONE, null, maxBatch = 0)
        }
    }

    @Test
    fun `an empty batch sends nothing`(): Unit = runBlocking {
        sink.write(emptyList())
        verify(exactly = 0) { client.bulk(any<BulkRequest>()) }
    }

    @Test
    fun `a record of another type is refused`() {
        val other = StateEventRecord.of(
            AggregateType("shop", "cart").ref("tenant", "c1"),
            1,
            commandId = "c",
            requestId = "r",
            commandType = "shop.cart.Add",
            commitTime = 1,
            events = listOf(StateEventPayload.of("shop.cart.Added", 1, WowJson.mapper.createObjectNode())),
        )
        assertThrownBy<IllegalArgumentException> { runBlocking { sink.write(listOf(other)) } }
    }

    @Test
    fun `a record written before counts as written`(): Unit = runBlocking {
        answer(item("6:tenant:o1@1", 409, "version_conflict_engine_exception"), item("6:tenant:o1@2", 201))
        sink.write(listOf(record("o1", 1), record("o1", 2)))
    }

    @Test
    fun `a record the cluster rejects fails the write as busy`() {
        answer(item("6:tenant:o1@1", 201), item("6:tenant:o1@2", 429, "es_rejected_execution_exception"))
        assertThrownBy<StorageBusyException> {
            runBlocking { sink.write(listOf(record("o1", 1), record("o1", 2))) }
        }.hasMessageContaining("1 of 2 streams").hasMessageContaining("es_rejected_execution_exception")
    }

    @Test
    fun `a record the cluster cannot take now fails the write as unavailable, before a rejected one`() {
        answer(
            item("6:tenant:o1@1", 429, "es_rejected_execution_exception"),
            item("6:tenant:o1@2", 503, "unavailable_shards_exception"),
        )
        assertThrownBy<StorageUnavailableException> {
            runBlocking { sink.write(listOf(record("o1", 1), record("o1", 2))) }
        }.isNotInstanceOf(StorageBusyException::class.java)
            .hasMessageContaining("answered 503 for 2 of 2 streams")
            .hasMessageContaining("es_rejected_execution_exception")
    }

    @Test
    fun `a record the cluster refuses fails the write as refused, before an answer of another kind`() {
        answer(item("6:tenant:o1@1", 500, "exception"), item("6:tenant:o1@2", 400, "document_parsing_exception"))
        assertThrownBy<StorageRefusedException> {
            runBlocking { sink.write(listOf(record("o1", 1), record("o1", 2))) }
        }.hasMessageContaining("answered 400").hasMessageContaining("document_parsing_exception")
    }

    @Test
    fun `a bulk error names Elasticsearch's error type, never its free-form reason preview (#8115)`() {
        val secret = "secret-12a4"
        val preview = "failed to parse field [pin] of type [long]. Preview of field's value: '$secret'"
        val refusedItem = BulkResponseItem.of {
            it.operationType(OperationType.Create).index(sink.index).id("6:tenant:o1@1").status(400)
                .error(ErrorCause.of { cause -> cause.type("mapper_parsing_exception").reason(preview) })
        }
        answer(refusedItem)
        val refused = org.junit.jupiter.api.assertThrows<StorageRefusedException> {
            runBlocking { sink.write(listOf(record("o1", 1))) }
        }
        refused.message.assert().contains("mapper_parsing_exception").doesNotContain(secret, "Preview of field's value")

        val conflictItem = BulkResponseItem.of {
            it.operationType(OperationType.Update).index(sink.index).id("6:tenant:o1@1").status(409)
                .error(ErrorCause.of { cause -> cause.type("version_conflict_engine_exception").reason(preview) })
        }
        answer(conflictItem)
        val conflict = org.junit.jupiter.api.assertThrows<StorageUnavailableException> {
            runBlocking { sink.stamp(type.ref("tenant", "o1"), mapOf("owner" to "u"), asOf = 2, from = 1, until = 2) }
        }
        conflict.message.assert().contains("version_conflict_engine_exception").doesNotContain(secret)
    }

    @Test
    fun `a record the cluster fails otherwise fails the write`() {
        answer(item("6:tenant:o1@1", 500, "exception"))
        assertThrownBy<IllegalStateException> { runBlocking { sink.write(listOf(record("o1", 1))) } }
            .hasMessageContaining("answered 500")
    }

    @Test
    fun `a stamp is updates by the streams' ids, in bulk requests of at most a write's batch`(): Unit = runBlocking {
        val small = ElasticsearchEventSink(client, ElasticsearchNames("p"), type, Ddl.NONE, null, maxBatch = 2)
        val requests = mutableListOf<BulkRequest>()
        every { client.bulk(capture(requests)) } returnsMany listOf(
            response(updated("6:tenant:o1@1", 200, "updated"), updated("6:tenant:o1@2", 200, "noop")),
            // A version the index does not hold yet is passed over.
            response(updated("6:tenant:o1@3", 404, null, "document_missing_exception")),
        )
        small.stamp(type.ref("tenant", "o1"), mapOf("owner" to "u"), asOf = 3, from = 1, until = 4)
            .assert().isEqualTo(1)
        requests.map { request -> request.operations().map { it.update<ObjectNode, ObjectNode>().id() } }.assert()
            .containsExactly(listOf("6:tenant:o1@1", "6:tenant:o1@2"), listOf("6:tenant:o1@3"))
        // A document another write changed between its read and its write is read and decided again.
        requests.first().operations().first().update<ObjectNode, ObjectNode>().retryOnConflict().assert().isEqualTo(5)
        requests.first().refresh().assert().isNull()
        requests.first().requireAlias().assert().isEqualTo(true)
    }

    @Test
    fun `an empty stamp sends nothing`(): Unit = runBlocking {
        sink.stamp(type.ref("tenant", "o1"), mapOf("owner" to "u"), asOf = 3, from = 3, until = 3).assert().isEqualTo(0)
        sink.stampAll(emptyList()).assert().isEqualTo(0)
        verify(exactly = 0) { client.bulk(any<BulkRequest>()) }
    }

    @Test
    fun `a document that kept changing under a stamp fails it as retryable`() {
        answer(updated("6:tenant:o1@1", 409, null, "version_conflict_engine_exception"))
        assertThrownBy<StorageUnavailableException> {
            runBlocking { sink.stamp(type.ref("tenant", "o1"), mapOf("owner" to "u"), asOf = 2, from = 1, until = 2) }
        }.hasMessageContaining("1 of 1 access stamps").hasMessageContaining("version_conflict_engine_exception")
    }

    @Test
    fun `a document that kept changing under a stamp fails it as unavailable, before a rejected one`() {
        answer(
            updated("6:tenant:o1@1", 429, null, "es_rejected_execution_exception"),
            updated("6:tenant:o1@2", 409, null, "version_conflict_engine_exception"),
        )
        assertThrownBy<StorageUnavailableException> {
            runBlocking { sink.stamp(type.ref("tenant", "o1"), mapOf("owner" to "u"), asOf = 3, from = 1, until = 3) }
        }.isNotInstanceOf(StorageBusyException::class.java)
            .hasMessageContaining("answered 409 for 2 of 2 access stamps")
    }

    @Test
    fun `a stamp the cluster rejects fails as busy`() {
        answer(updated("6:tenant:o1@1", 429, null, "es_rejected_execution_exception"))
        assertThrownBy<StorageBusyException> {
            runBlocking { sink.stamp(type.ref("tenant", "o1"), mapOf("owner" to "u"), asOf = 2, from = 1, until = 2) }
        }.hasMessageContaining("1 of 1 access stamps")
    }

    @Test
    fun `a stamp through a missing alias fails naming it, its documents not passed over as missing`() {
        answer(updated("6:tenant:o1@1", 404, null, "index_not_found_exception"))
        assertThrownBy<IllegalStateException> {
            runBlocking { sink.stamp(type.ref("tenant", "o1"), mapOf("owner" to "u"), asOf = 2, from = 1, until = 2) }
        }.hasMessageContaining("[p_wow_events__shop__order] does not exist")
    }

    @Test
    fun `a document is the events model's record`() {
        val document = ElasticsearchEventDocuments.document(record("o1", 1, Operator("u", "tenant", true)))
        document.path("aggregate_id").stringValue().assert().isEqualTo("o1")
        document.path("space_id").isNull.assert().isTrue()
        document.path("operator").path("acted_elsewhere").booleanValue().assert().isTrue()
        document.path("events")[0].path("body").path("amount").decimalValue().toPlainString().assert().isEqualTo("1.10")
        val record = ElasticsearchEventDocuments.record(document)
        record.propertyNames().toList().assert().isEqualTo(ElasticsearchEventDocuments.PHYSICAL.keys.toList())
        record.path("operator").path("tenantId").stringValue().assert().isEqualTo("tenant")
        record.path("operator").path("actedElsewhere").booleanValue().assert().isTrue()
        val anonymous = ElasticsearchEventDocuments.document(record("o1", 2))
        anonymous.path("operator").isNull.assert().isTrue()
        anonymous.remove("events")
        ElasticsearchEventDocuments.record(anonymous).has("events").assert().isFalse()
    }

    @Test
    fun `the sinks of a store share its client and names`() {
        val restClient = Rest5Client.builder(HttpHost.create("http://localhost:1")).build()
        val store = ElasticsearchStoreProvider().open(
            StoreConfig.of(
                name = "search",
                type = ElasticsearchStoreProvider.TYPE,
                options = mapOf(ElasticsearchStoreProvider.INDEX_PREFIX.key to "x"),
                resources = StoreResources.of(mapOf("elasticsearch" to restClient)),
            ),
        )
        val sinks = ElasticsearchEventSinks.of(store)
        sinks.sinkOf("shop", "order").assert().isSameAs(sinks.sinkOf("shop", "order"))
        sinks.sinkOf("shop", "order").index.assert().isEqualTo("x_wow_events__shop__order")
        sinks.toString().assert().contains("search")
        assertThrownBy<IllegalArgumentException> { ElasticsearchEventSinks.of(mockk<Store>(relaxed = true)) }
    }

    @Test
    fun `a write waits for no refresh unless the store refreshes at once`() {
        ElasticsearchEventSinks.sinkRefresh(Refresh.WaitFor).assert().isNull()
        ElasticsearchEventSinks.sinkRefresh(Refresh.False).assert().isNull()
        ElasticsearchEventSinks.sinkRefresh(Refresh.True).assert().isEqualTo(Refresh.True)
    }
}
