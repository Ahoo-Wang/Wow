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
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch.cluster.ElasticsearchClusterAsyncClient
import co.elastic.clients.elasticsearch.cluster.HealthRequest
import co.elastic.clients.elasticsearch.cluster.HealthResponse
import co.elastic.clients.elasticsearch.cluster.health.IndexHealthStats
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.CountRequest
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.IndexState
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.query.ElasticsearchEventQueries
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Function

/**
 * Unit coverage of [ElasticsearchEventSink] and [ElasticsearchEventQueries] refusal when an events index is removed
 * under an advanced checkpoint or missing on a node without the sink (#10433).
 */
class ElasticsearchRemovedDestinationTest {
    private val type = AggregateType("shop", "order")
    private val names = ElasticsearchNames("p")

    private fun indexNotFound(): ElasticsearchException = ElasticsearchException(
        "es",
        ErrorResponse.of { err ->
            err.status(404).error(ErrorCause.of { c -> c.type("index_not_found_exception").reason("no such index") })
        },
    )

    private fun mockMissingClient(): Pair<ElasticsearchAsyncClient, ElasticsearchIndicesAsyncClient> {
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every {
                get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>())
            } returns CompletableFuture.failedFuture(indexNotFound())
            every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.failedFuture(indexNotFound())
        }
        val client = mockk<ElasticsearchAsyncClient> {
            every { indices() } returns indices
            every { count(any<CountRequest>()) } returns CompletableFuture.failedFuture(indexNotFound())
            every {
                search(any<SearchRequest>(), ObjectNode::class.java)
            } returns CompletableFuture.failedFuture(indexNotFound())
        }
        return client to indices
    }

    private fun mockExistingEventsClient(alias: String): ElasticsearchAsyncClient {
        val concrete = "$alias--1"
        val mapper = JacksonJsonpMapper()
        val parser = mapper.jsonProvider().createParser(StringReader(ElasticsearchEventIndex.DEFINITION))
        val definition = CreateIndexRequest.of { it.withJson(parser, mapper).index(concrete) }
        val state = IndexState.of { s ->
            s.aliases(alias) { pair -> pair.isWriteIndex(true) }
                .settings(definition.settings())
        }
        val getResponse = mockk<GetIndexResponse> { every { indices() } returns mapOf(concrete to state) }
        val mappingResponse = mockk<GetMappingResponse> {
            every { mappings() } returns mapOf(
                concrete to IndexMappingRecord.of { record -> record.mappings(definition.mappings()!!) },
            )
        }
        val stats = mockk<IndexHealthStats> {
            every { numberOfShards() } returns 1
            every { activePrimaryShards() } returns 1
        }
        val healthResponse = mockk<HealthResponse> { every { indices() } returns mapOf(concrete to stats) }
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every {
                get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>())
            } returns CompletableFuture.completedFuture(getResponse)
            every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(mappingResponse)
        }
        val cluster = mockk<ElasticsearchClusterAsyncClient> {
            every {
                health(any<Function<HealthRequest.Builder, ObjectBuilder<HealthRequest>>>())
            } returns CompletableFuture.completedFuture(healthResponse)
        }
        return mockk {
            every { indices() } returns indices
            every { cluster() } returns cluster
        }
    }

    private fun record(id: String, version: Int) = StateEventRecord.of(
        type.ref("tenant", id),
        version,
        commandId = "c-$id-$version",
        requestId = "r-$id-$version",
        commandType = "shop.order.Place",
        commitTime = 1_000L + version,
        events = listOf(StateEventPayload.of("shop.order.Placed", 1, WowJson.mapper.readTree("""{"n":1}"""))),
        scope = Scope("owner", null),
    )

    @Test
    fun `prepare refuses missing events index under advanced checkpoint for auto and validate without creating it`(): Unit =
        runBlocking {
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override fun processorOf(
                    type: AggregateType,
                    sinkType: String,
                ): String = ElasticsearchEventSinks.PROCESSOR
            }
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val (client, indices) = mockMissingClient()
                val sink = ElasticsearchEventSink(
                    client,
                    names,
                    type,
                    ddl,
                    null,
                    processor = ElasticsearchEventSinks.PROCESSOR,
                    sinkCheckpoints = checkpoints,
                )
                assertThrows<SinkDestinationRemovedException>("ddl=$ddl") { sink.prepare() }
                    .message.assert().contains(sink.index).contains("sink.generation")
                verify(exactly = 0) {
                    indices.create(any<CreateIndexRequest>())
                }
            }

            // Under ddl=none, prepare() does not refuse a missing index.
            val (noneClient, _) = mockMissingClient()
            val noneSink = ElasticsearchEventSink(
                noneClient,
                names,
                type,
                Ddl.NONE,
                null,
                processor = ElasticsearchEventSinks.PROCESSOR,
                sinkCheckpoints = checkpoints,
            )
            noneSink.prepare()
        }

    @Test
    fun `startupRefusal refuses a missing events index under validate alone, and none a checkpoint says was removed`(): Unit =
        runBlocking {
            Ddl.entries.forEach { ddl ->
                listOf(false, true).forEach { advanced ->
                    val (client, indices) = mockMissingClient()
                    val sink = startupSink(client, ddl) { advanced }
                    val refusal = sink.startupRefusal()
                    if (ddl == Ddl.VALIDATE && !advanced) {
                        refusal.assert().isEqualTo(ElasticsearchIndices.missingAlias(sink.index))
                    } else {
                        refusal.assert().isNull()
                    }
                    verify(exactly = 0) { indices.create(any<CreateIndexRequest>()) }
                }
            }
            // A sink that was given no checkpoints knows of none above 0.
            val (client, _) = mockMissingClient()
            ElasticsearchEventSink(client, names, type, Ddl.VALIDATE, null).startupRefusal().assert().isNotNull()
        }

    @Test
    fun `startupRefusal of the index as declared is null and leaves its preparation whole`(): Unit = runBlocking {
        val client = mockExistingEventsClient(names.events(type.context, type.name))
        val sink = startupSink(client, Ddl.AUTO) { error("not asked") }
        sink.startupRefusal().assert().isNull()
        verify(exactly = 0) { client.cluster() }
        sink.prepare()
        // The check did not stand in for the preparation, which reads the index again and waits for its shards.
        verify(exactly = 1) { client.cluster() }
    }

    @Test
    fun `startupRefusal throws what says nothing of the index`(): Unit = runBlocking {
        mapOf(
            403 to ElasticsearchException::class,
            503 to StorageUnavailableException::class,
        ).forEach { (status, thrown) ->
            val failure = ElasticsearchException(
                "es",
                ErrorResponse.of { err -> err.status(status).error { it.type("refused").reason("refused") } },
            )
            val (client, indices) = mockMissingClient()
            every {
                indices.get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>())
            } returns CompletableFuture.failedFuture(failure)
            val sink = startupSink(client, Ddl.VALIDATE) { false }
            runCatching { sink.startupRefusal() }.exceptionOrNull().assert().isInstanceOf(thrown.java)
        }
        // Checkpoints that cannot be read are no refusal either, though the failure is an IllegalStateException.
        val unread = IllegalStateException("no checkpoints")
        val (client, _) = mockMissingClient()
        val sink = startupSink(client, Ddl.VALIDATE) { throw unread }
        assertThrows<IllegalStateException> { sink.startupRefusal() }.assert().isSameAs(unread)
    }

    private fun startupSink(client: ElasticsearchAsyncClient, ddl: Ddl, advanced: () -> Boolean) =
        ElasticsearchEventSink(
            client,
            names,
            type,
            ddl,
            null,
            processor = ElasticsearchEventSinks.PROCESSOR,
            sinkCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced()
                override fun processorOf(type: AggregateType, sinkType: String) = ElasticsearchEventSinks.PROCESSOR
            },
        )

    @Test
    fun `bulk missing alias throws SinkDestinationRemovedException under ddl checks and advanced checkpoint`(): Unit =
        runBlocking {
            val alias = names.events(type.context, type.name)
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override fun processorOf(
                    type: AggregateType,
                    sinkType: String,
                ): String = ElasticsearchEventSinks.PROCESSOR
            }
            val missingItem = BulkResponseItem.of {
                it.operationType(OperationType.Create)
                    .index(alias)
                    .id("1")
                    .status(ElasticsearchFailures.NOT_FOUND)
                    .error(ErrorCause.of { c -> c.type("index_not_found_exception").reason("missing") })
            }
            val missingResponse = CompletableFuture.completedFuture(
                BulkResponse.of { it.took(1).errors(true).items(listOf(missingItem)) },
            )

            // Under ddl=auto, once prepared, a missing alias on write under an advanced checkpoint throws
            // SinkDestinationRemovedException instead of recreating the index empty.
            val autoClient = mockExistingEventsClient(alias)
            every { autoClient.bulk(any<BulkRequest>()) } returns missingResponse
            val autoSink = ElasticsearchEventSink(
                autoClient,
                names,
                type,
                Ddl.AUTO,
                null,
                processor = ElasticsearchEventSinks.PROCESSOR,
                sinkCheckpoints = checkpoints,
            )
            autoSink.prepare()
            assertThrows<SinkDestinationRemovedException> { autoSink.write(listOf(record("o-1", 1))) }
                .message.assert().contains(autoSink.index).contains("sink.generation")

            // Under ddl=none, missingAlias stays IllegalStateException (not SinkDestinationRemovedException).
            val (noneClient, _) = mockMissingClient()
            every { noneClient.bulk(any<BulkRequest>()) } returns missingResponse
            val noneSink = ElasticsearchEventSink(
                noneClient,
                names,
                type,
                Ddl.NONE,
                null,
                processor = ElasticsearchEventSinks.PROCESSOR,
                sinkCheckpoints = checkpoints,
            )
            val thrown = assertThrows<IllegalStateException> { noneSink.write(listOf(record("o-1", 1))) }
            (thrown is SinkDestinationRemovedException).assert().isFalse()
        }

    @Test
    fun `events queries refuse missing index under advanced checkpoint or missing sink, and answer empty on cold start`(): Unit =
        runBlocking {
            val (client, _) = mockMissingClient()
            val advanced = AtomicBoolean(false)
            val runningProcessor = AtomicReference<String?>(ElasticsearchEventSinks.PROCESSOR)
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
                override fun processorOf(type: AggregateType, sinkType: String): String? = runningProcessor.get()
            }
            val queries = ElasticsearchEventQueries(
                client,
                names,
                indexDdl = Ddl.NONE,
                store = "es",
                sinkCheckpoints = checkpoints,
            )
            val binding = queries.binding(type)
            val schema = QueryModelCompiler.of()
                .compile(QuerySchemaContext(type, QueryModel.EVENTS), binding.storage)
                .schema()
            val admitted = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 10), schema)

            // Cold start (sink running, checkpoint == 0): answers empty 0.
            binding.backend.countBounded(admitted).count.assert().isEqualTo(0L)

            // Advanced checkpoint (under ddl=none too): refuses with 409 QueryDatasetUnavailableException.
            advanced.set(true)
            assertThrows<QueryDatasetUnavailableException> {
                binding.backend.countBounded(admitted)
            }.message.assert().contains("events index was removed")

            // Node without the sink (processorOf == null): refuses with 409 even when hasAdvanced is false.
            advanced.set(false)
            runningProcessor.set(null)
            assertThrows<QueryDatasetUnavailableException> {
                binding.backend.countBounded(admitted)
            }
        }
}
