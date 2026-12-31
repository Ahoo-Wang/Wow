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
import co.elastic.clients.elasticsearch._types.ShardStatistics
import co.elastic.clients.elasticsearch.cluster.ElasticsearchClusterAsyncClient
import co.elastic.clients.elasticsearch.cluster.HealthRequest
import co.elastic.clients.elasticsearch.cluster.HealthResponse
import co.elastic.clients.elasticsearch.cluster.health.IndexHealthStats
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.CountRequest
import co.elastic.clients.elasticsearch.core.MgetRequest
import co.elastic.clients.elasticsearch.core.MgetResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem
import co.elastic.clients.elasticsearch.core.search.HitsMetadata
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.IndexState
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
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
import me.ahoo.wow.elasticsearch.ignoringMalformed
import me.ahoo.wow.elasticsearch.query.ElasticsearchEventQueries
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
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
                .settings(ignoringMalformed())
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
            every { refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>()) } returns
                CompletableFuture.completedFuture(
                    RefreshResponse.of { it.shards { s -> s.total(1).successful(1).failed(0) } },
                )
        }
        val cluster = mockk<ElasticsearchClusterAsyncClient> {
            every {
                health(any<Function<HealthRequest.Builder, ObjectBuilder<HealthRequest>>>())
            } returns CompletableFuture.completedFuture(healthResponse)
        }
        val emptySearch = SearchResponse.of<ObjectNode> { response ->
            response.took(1)
                .timedOut(false)
                .shards(ShardStatistics.of { it.total(1).successful(1).skipped(0).failed(0) })
                .hits(HitsMetadata.of { it.hits(emptyList()) })
        }
        return mockk {
            every { indices() } returns indices
            every { cluster() } returns cluster
            every {
                search(any<SearchRequest>(), ObjectNode::class.java)
            } returns CompletableFuture.completedFuture(emptySearch)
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
        appendId = "append-$version",
    )

    @Test
    fun `prepare refuses missing events index under advanced checkpoint across all ddl modes without creating it`(): Unit =
        runBlocking {
            val advanced = AtomicBoolean(true)
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
                override fun processorOf(
                    type: AggregateType,
                    sinkType: String,
                ): String = ElasticsearchEventSinks.PROCESSOR
            }
            Ddl.entries.forEach { ddl ->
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

            // Under ddl=none, prepare() refuses with SinkDestinationRemovedException and hints how to create the index.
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
            assertThrows<SinkDestinationRemovedException>("ddl=NONE hint") { noneSink.prepare() }
                .message.assert().contains("never created under ddl=none", "create it first", "sink.generation")

            // Under ddl=none before any checkpoint advances, prepare() still allows missing index.
            advanced.set(false)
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
    fun `bulk missing alias throws SinkDestinationRemovedException across all ddl modes under advanced checkpoint`(): Unit =
        runBlocking {
            val alias = names.events(type.context, type.name)
            val advanced = AtomicBoolean(true)
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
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

            // Under every ddl mode (auto, validate, none), once prepared, a missing alias on write under an advanced
            // checkpoint throws SinkDestinationRemovedException instead of recreating empty or parking aggregates.
            Ddl.entries.forEach { ddl ->
                val client = mockExistingEventsClient(alias)
                every { client.bulk(any<BulkRequest>()) } returns missingResponse
                val sink = ElasticsearchEventSink(
                    client,
                    names,
                    type,
                    ddl,
                    null,
                    processor = ElasticsearchEventSinks.PROCESSOR,
                    sinkCheckpoints = checkpoints,
                )
                sink.prepare()
                assertThrows<SinkDestinationRemovedException>("ddl=$ddl") { sink.write(listOf(record("o-1", 1))) }
                    .message.assert().contains(sink.index).contains("sink.generation")
            }

            // Under ddl=none before any checkpoint advances, a missing alias is a refused destination, not a removed one.
            advanced.set(false)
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
            val thrown = assertThrows<SinkRefusedException> { noneSink.write(listOf(record("o-1", 1))) }
            thrown.message.assert().isEqualTo(ElasticsearchIndices.missingAlias(alias))
        }

    @Test
    fun `bulk missing alias under auto and validate has the next write make sure of the index and check it again`(): Unit =
        runBlocking {
            val alias = names.events(type.context, type.name)
            val id = "6:tenant:o-1@1"
            fun response(item: BulkResponseItem) = CompletableFuture.completedFuture(
                BulkResponse.of { it.took(1).errors(item.error() != null).items(listOf(item)) },
            )
            val missing = BulkResponseItem.of {
                it.operationType(OperationType.Create).index(alias).id(id).status(ElasticsearchFailures.NOT_FOUND)
                    .error(ErrorCause.of { c -> c.type("index_not_found_exception").reason("missing") })
            }
            val created = BulkResponseItem.of {
                it.operationType(OperationType.Create).index(alias).id(id).status(201)
            }
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val client = mockExistingEventsClient(alias)
                every { client.bulk(any<BulkRequest>()) } returnsMany listOf(response(missing), response(created))
                val sink = startupSink(client, ddl) { false }
                assertThrows<SinkRefusedException>("ddl=$ddl") { sink.write(listOf(record("o-1", 1))) }
                    .message.assert().isEqualTo(ElasticsearchIndices.missingAlias(alias))
                // No backoff: the index may be there again, made by the next write itself under auto.
                sink.write(listOf(record("o-1", 1)))
                verify(exactly = 2) { client.cluster() }
                // One restored by hand may be ahead of the log, so its newest stream is looked at again.
                verify(exactly = 2) { client.search(any<SearchRequest>(), ObjectNode::class.java) }
            }
        }

    @Test
    fun `top-level 404 index_not_found_exception on bulk under ddl none pauses with SinkDestinationRemovedException when advanced`(): Unit =
        runBlocking {
            val alias = names.events(type.context, type.name)
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override fun processorOf(
                    type: AggregateType,
                    sinkType: String,
                ): String = ElasticsearchEventSinks.PROCESSOR
            }
            val topLevelClient = mockExistingEventsClient(alias)
            val topLevel404 = indexNotFound()
            every { topLevelClient.bulk(any<BulkRequest>()) } returns CompletableFuture.failedFuture(topLevel404)
            val topLevelSink = ElasticsearchEventSink(
                topLevelClient,
                names,
                type,
                Ddl.NONE,
                null,
                processor = ElasticsearchEventSinks.PROCESSOR,
                sinkCheckpoints = checkpoints,
            )
            topLevelSink.prepare()
            val topLevelThrown = assertThrows<SinkDestinationRemovedException> {
                topLevelSink.write(listOf(record("o-1", 1)))
            }
            topLevelThrown.cause.assert().isSameAs(topLevel404)

            // A non-404 ElasticsearchException (e.g. 403 security_exception) rethrows unchanged rather than pausing.
            val forbidden = ElasticsearchException(
                "es",
                ErrorResponse.of { err ->
                    err.status(403).error(ErrorCause.of { c -> c.type("security_exception").reason("denied") })
                },
            )
            val forbiddenClient = mockExistingEventsClient(alias)
            every { forbiddenClient.bulk(any<BulkRequest>()) } returns CompletableFuture.failedFuture(forbidden)
            val forbiddenSink = ElasticsearchEventSink(
                forbiddenClient,
                names,
                type,
                Ddl.NONE,
                null,
                processor = ElasticsearchEventSinks.PROCESSOR,
                sinkCheckpoints = checkpoints,
            )
            forbiddenSink.prepare()
            assertThrows<ElasticsearchException> {
                forbiddenSink.write(listOf(record("o-1", 1)))
            }.assert().isSameAs(forbidden)
        }

    @Test
    fun `ddl none mget missing index on stampAll and follow heldOf throws SinkDestinationRemovedException when advanced`(): Unit =
        runBlocking {
            val alias = names.events(type.context, type.name)
            val checkpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = true
                override fun processorOf(
                    type: AggregateType,
                    sinkType: String,
                ): String = ElasticsearchEventSinks.PROCESSOR
            }
            val missingMget = MgetResponse.of<ObjectNode> { response ->
                response.docs(
                    MultiGetResponseItem.of { item ->
                        item.failure { failure ->
                            failure.index(alias).id("6:tenant:o-1@1").error { error ->
                                error.type("index_not_found_exception").reason("no such index")
                            }
                        }
                    },
                )
            }

            // 1. stampAll -> writesOf -> mget item failure 404 under ddl=none pauses with SinkDestinationRemovedException.
            val stampClient = mockExistingEventsClient(alias)
            every {
                stampClient.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            } returns CompletableFuture.completedFuture(missingMget)
            val stampSink = ElasticsearchEventSink(
                stampClient,
                names,
                type,
                Ddl.NONE,
                null,
                processor = ElasticsearchEventSinks.PROCESSOR,
                sinkCheckpoints = checkpoints,
            )
            stampSink.prepare()
            assertThrows<SinkDestinationRemovedException> {
                stampSink.stampAll(listOf(AccessStamp(type.ref("tenant", "o-1"), mapOf("owner" to "u1"), 2, 0, 1, 2)))
            }.message.assert().contains(alias).contains("sink.generation")

            // 2. write(version=2) -> bulk succeeds, then follow -> heldOf -> mget item failure 404 pauses too.
            val followClient = mockExistingEventsClient(alias)
            val okItem = BulkResponseItem.of {
                it.operationType(OperationType.Create).index(alias).id("6:tenant:o-1@2").status(201)
            }
            every { followClient.bulk(any<BulkRequest>()) } returns CompletableFuture.completedFuture(
                BulkResponse.of { it.took(1).errors(false).items(listOf(okItem)) },
            )
            every {
                followClient.mget(any<Function<MgetRequest.Builder, ObjectBuilder<MgetRequest>>>(), ObjectNode::class.java)
            } returns CompletableFuture.completedFuture(missingMget)
            val followSink = ElasticsearchEventSink(
                followClient,
                names,
                type,
                Ddl.NONE,
                null,
                processor = ElasticsearchEventSinks.PROCESSOR,
                sinkCheckpoints = checkpoints,
            )
            followSink.prepare()
            assertThrows<SinkDestinationRemovedException> {
                followSink.write(listOf(record("o-1", 2)))
            }.message.assert().contains(alias).contains("sink.generation")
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
                .compile(QuerySchemaContext(QueryModelRef.Events(type)), binding.storage)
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
