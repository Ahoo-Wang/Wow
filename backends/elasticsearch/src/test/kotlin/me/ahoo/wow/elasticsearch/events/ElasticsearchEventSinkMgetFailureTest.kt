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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * A document the [ElasticsearchEventSink]'s `mget` of the earlier streams could not read (a failure item) fails the
 * write as a [StorageUnavailableException], which the runtime retries, naming the aggregate and the failure's type,
 * never Elasticsearch's reason; it was an untranslated `IllegalStateException`, which parks the subscription (#9828).
 */
class ElasticsearchEventSinkMgetFailureTest {
    private val type = AggregateType("shop", "order")
    private val ref = type.ref("tenant", "o1")
    private val indices = mockk<ElasticsearchIndicesAsyncClient> {
        every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
            mockk<GetMappingResponse> { every { mappings() } returns emptyMap() },
        )
    }
    private val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
    private val sink = ElasticsearchEventSink(client, ElasticsearchNames("p"), type, Ddl.NONE, null)

    private fun record(version: Int) = StateEventRecord.of(
        ref,
        version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.order.Edit",
        commitTime = 1_000L + version,
        events = listOf(StateEventPayload.of("shop.order.Edited", 1, WowJson.mapper.createObjectNode())),
        scope = Scope("alice"),
        access = AccessValues.ofStream(mapOf("department" to "sales"), Scope("alice")),
        accessVersion = version,
    )

    @Test
    fun `a stream the mget could not read fails the write as a retryable failure, naming no value`(): Unit =
        runBlocking {
            every { client.bulk(any<BulkRequest>()) } answers {
                val items = firstArg<BulkRequest>().operations().map { op ->
                    BulkResponseItem.of {
                        it.operationType(OperationType.Create).index(sink.index).id(op.create<ObjectNode>().id())
                            .status(201)
                    }
                }
                CompletableFuture.completedFuture(BulkResponse.of { it.errors(false).took(1).items(items) })
            }
            val mget = MgetResponse.of<ObjectNode> { response ->
                response.docs(
                    MultiGetResponseItem.of { item ->
                        item.failure { failure ->
                            failure.index(sink.index).id("6:tenant:o1@4").error { error ->
                                error.type("no_shard_available_action_exception").reason("value [4111-1111]")
                            }
                        }
                    },
                )
            }
            every {
                client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            } returns CompletableFuture.completedFuture(mget)

            // A record past version 1 that the Sink did not write before: its earlier stream is read.
            assertThrownBy<StorageUnavailableException> { runBlocking { sink.write(listOf(record(5))) } }
                .hasMessageContaining("$ref before version 5: no_shard_available_action_exception")
                .hasMessageNotContaining("4111")
        }
}
