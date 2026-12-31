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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * A document the [ElasticsearchEventSink]'s `mget` of the earlier streams could not read (a failure item) fails the
 * write by its type, naming the aggregate and the type, never Elasticsearch's reason: a shard not ready or a node gone
 * as a [StorageUnavailableException] the runtime retries, a full cluster as a [StorageBusyException], the rest as a
 * defect. It was the client's `IllegalStateException` for each, which parks the aggregate once its retries run out
 * (#9828).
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
        appendId = "append-$version",
    )

    private fun failing(type: String) {
        every { client.bulk(any<BulkRequest>()) } answers {
            val items = firstArg<BulkRequest>().operations().map { op ->
                BulkResponseItem.of {
                    it.operationType(OperationType.Create).index(sink.index).id(op.create<ObjectNode>().id()).status(201)
                }
            }
            CompletableFuture.completedFuture(BulkResponse.of { it.errors(false).took(1).items(items) })
        }
        val mget = MgetResponse.of<ObjectNode> { response ->
            response.docs(
                MultiGetResponseItem.of { item ->
                    item.failure { failure ->
                        failure.index(sink.index).id("6:tenant:o1@4").error { error ->
                            error.type(type).reason("value [4111-1111]")
                        }
                    }
                },
            )
        }
        every {
            client.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
        } returns CompletableFuture.completedFuture(mget)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failures")
    fun `a stream the mget could not read fails the write as its type tells, naming no value`(
        type: String,
        expected: Class<out Throwable>,
    ): Unit = runBlocking {
        failing(type)
        // A record past version 1 that the Sink did not write before: its earlier stream is read.
        val failure = runCatching { sink.write(listOf(record(5))) }.exceptionOrNull()
        failure.assert().isExactlyInstanceOf(expected)
        failure?.message.assert().contains("$ref at version 4: $type").doesNotContain("4111")
    }

    companion object {
        /** A shard not ready and a node gone are retried, a full cluster is throttled, the rest is a defect. */
        @JvmStatic
        fun failures(): List<Arguments> = listOf(
            Arguments.of("no_shard_available_action_exception", StorageUnavailableException::class.java),
            Arguments.of("node_disconnected_exception", StorageUnavailableException::class.java),
            Arguments.of("es_rejected_execution_exception", StorageBusyException::class.java),
            Arguments.of("security_exception", IllegalStateException::class.java),
            Arguments.of("illegal_argument_exception", IllegalStateException::class.java),
        )
    }
}
