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
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * [ElasticsearchEventSink]'s memory of an aggregate's last written attributes is invalidated when a walk re-stamps
 * that stream (on this node via `stampAll` or across nodes via `observeWalk` / `forget`) (#7800).
 */
class ElasticsearchEventSinkWalkInvalidationTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant", "o1")
    private val indices = mockk<ElasticsearchIndicesAsyncClient> {
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
        )
    }
    private val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
    private val sink = ElasticsearchEventSink(client, ElasticsearchNames("p"), type, Ddl.NONE, null)

    private fun access(department: String) =
        AccessValues.ofStream(mapOf("department" to department), Scope("alice"))

    private fun record(version: Int, department: String) = StateEventRecord.of(
        ref,
        version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Edit",
        commitTime = 1_000L + version,
        events = listOf(StateEventPayload.of("shop.order.Edited", 1, WowJson.mapper.createObjectNode())),
        scope = Scope("alice"),
        access = access(department),
        accessVersion = version,
    )

    private fun stubBulk(requests: MutableList<BulkRequest>) {
        every { client.bulk(capture(requests)) } answers {
            val req = firstArg<BulkRequest>()
            val items = req.operations().map { op ->
                if (op.isCreate) {
                    BulkResponseItem.of {
                        it.operationType(OperationType.Create)
                            .index(sink.index)
                            .id(op.create<ObjectNode>().id())
                            .status(201)
                    }
                } else {
                    BulkResponseItem.of {
                        it.operationType(OperationType.Update)
                            .index(sink.index)
                            .id(op.update<ObjectNode, ObjectNode>().id())
                            .status(200)
                            .result("updated")
                    }
                }
            }
            CompletableFuture.completedFuture(BulkResponse.of { it.errors(false).took(1).items(items) })
        }
    }

    private fun stubMget(id: String, department: String) {
        val source = WowJson.mapper.createObjectNode().apply {
            set(EventStreamFields.ACCESS, WowJson.mapper.valueToTree(access(department)))
        }
        val mget = MgetResponse.of<ObjectNode> { resp ->
            resp.docs(
                MultiGetResponseItem.of { item ->
                    item.result { res ->
                        res.index(sink.index).id(id).found(true).source(source)
                    }
                },
            )
        }
        every {
            client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
        } returns CompletableFuture.completedFuture(mget)
    }

    @Test
    fun `stampAll over the remembered head evicts memory so the next commit reads ES and stamps history`(): Unit =
        runBlocking {
            val requests = mutableListOf<BulkRequest>()
            stubBulk(requests)
            stubMget("6:tenant:o1@1", "eng")

            // 1. Sink writes o1@1 (sales) and remembers (1, sales).
            sink.write(listOf(record(1, "sales")))
            // 2. Walk re-stamps o1@1 with eng (from=1 until=2 covers version 1).
            sink.stamp(ref, access("eng"), asOf = 1, from = 1, until = 2).assert().isEqualTo(1)
            requests.clear()

            // 3. Commit o1@2 arrives with sales: must read o1@1 (eng) via mget and stamp o1@1 with sales.
            sink.write(listOf(record(2, "sales")))
            verify(exactly = 1) {
                client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            }
            requests.flatMap { it.operations() }.filter { it.isUpdate }
                .map { it.update<ObjectNode, ObjectNode>().id() }
                .assert().containsExactly("6:tenant:o1@1")
        }

    @Test
    fun `follow's own stamp of earlier versions leaves the latest version remembered without extra mget`(): Unit =
        runBlocking {
            val requests = mutableListOf<BulkRequest>()
            stubBulk(requests)

            sink.write(listOf(record(1, "sales")))
            sink.write(listOf(record(2, "eng")))
            requests.clear()

            // o1@3 keeps eng: last[o1]=(2, eng) was not overwritten by follow's stamp of 1 until 2.
            sink.write(listOf(record(3, "eng")))
            verify(exactly = 0) {
                client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            }
            requests.flatMap { it.operations() }.filter { it.isUpdate }.assert().isEmpty()
        }

    @Test
    fun `while a walk is pending, follow bypasses and does not populate memory`(): Unit = runBlocking {
        val requests = mutableListOf<BulkRequest>()
        stubBulk(requests)
        stubMget("6:tenant:o1@1", "eng")

        var pending = true
        sink.write(listOf(record(1, "sales")))
        sink.observeWalk { pending }
        requests.clear()

        // While pending, o1@2 bypasses memory, reads eng via mget, and stamps o1@1 with sales.
        sink.write(listOf(record(2, "sales")))
        verify(exactly = 1) {
            client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
        }
        requests.flatMap { it.operations() }.filter { it.isUpdate }
            .map { it.update<ObjectNode, ObjectNode>().id() }
            .assert().containsExactly("6:tenant:o1@1")

        // Even once pending flips false, o1@2 was not cached while pending, so o1@3 still reads ES once.
        pending = false
        requests.clear()
        stubMget("6:tenant:o1@2", "eng")
        sink.write(listOf(record(3, "sales")))
        verify(exactly = 2) {
            client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
        }
        requests.flatMap { it.operations() }.filter { it.isUpdate }
            .map { it.update<ObjectNode, ObjectNode>().id() }
            .assert().containsExactly("6:tenant:o1@1", "6:tenant:o1@2")
    }

    @Test
    fun `forget clears memory for matching type only so another node's walk invalidates cached head`(): Unit =
        runBlocking {
            val requests = mutableListOf<BulkRequest>()
            stubBulk(requests)
            stubMget("6:tenant:o1@2", "eng")

            var pending = false
            sink.observeWalk { pending }
            sink.write(listOf(record(1, "sales")))
            // Another type's forget leaves this sink's memory intact.
            sink.forget(AggregateType("shop", "cart"))
            sink.write(listOf(record(2, "sales")))
            verify(exactly = 0) {
                client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            }

            // Forgetting this sink's type evicts (2, sales); next commit reads eng via mget and stamps 1..2.
            sink.forget(type)
            requests.clear()
            sink.write(listOf(record(3, "sales")))
            verify(exactly = 1) {
                client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            }
            requests.flatMap { it.operations() }.filter { it.isUpdate }
                .map { it.update<ObjectNode, ObjectNode>().id() }
                .assert().containsExactly("6:tenant:o1@1", "6:tenant:o1@2")
        }
}
