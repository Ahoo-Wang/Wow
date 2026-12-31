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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.HealthStatus
import co.elastic.clients.elasticsearch._types.Level
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.cluster.ElasticsearchClusterAsyncClient
import co.elastic.clients.elasticsearch.cluster.HealthRequest
import co.elastic.clients.elasticsearch.cluster.HealthResponse
import co.elastic.clients.elasticsearch.cluster.health.IndexHealthStats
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
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.StringReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function

/**
 * How [ElasticsearchIndices] reads a name: a failure other than a missing index is the cluster's, as it is, and an
 * index that stands without its alias is no missing one. Each layout it creates is its definition whole.
 */
class ElasticsearchIndicesTest {
    @Test
    fun `a read of the name the cluster refuses should fail as its answer, never as a missing index`() {
        val refused = ElasticsearchException(
            "indices.get",
            ErrorResponse.of {
                it.status(FORBIDDEN).error { error -> error.type("security_exception").reason("no read of the index") }
            },
        )
        val indices = mockk<ElasticsearchIndicesAsyncClient>()
        every {
            indices.get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>())
        } returns CompletableFuture.failedFuture<GetIndexResponse>(refused)
        val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
        val failure = runCatching {
            runBlocking {
                ElasticsearchIndices(client).ensure(
                    "wow_snapshot__shop__order",
                    ElasticsearchSnapshotIndex.KIND,
                    ElasticsearchSnapshotIndex.FORMAT,
                    ElasticsearchSnapshotIndex.DEFINITION,
                    Ddl.VALIDATE,
                )
            }
        }.exceptionOrNull()
        failure.assert().isSameAs(refused)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class, names = ["AUTO", "VALIDATE"])
    fun `ensure refuses the pair's index without its alias, unless its owner's record says removed (#11672)`(
        ddl: Ddl,
    ): Unit = runBlocking {
        val alias = "wow_snapshot__shop__order"
        val concrete = ElasticsearchIndices.concreteOf(alias)
        fun <T> failed(status: Int, type: String): CompletableFuture<T> = CompletableFuture.failedFuture(
            ElasticsearchException(
                "indices",
                ErrorResponse.of { it.status(status).error { error -> error.type(type).reason(type) } },
            ),
        )
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>()) } answers {
                val request = firstArg<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>()
                if (request.apply(GetIndexRequest.Builder()).build().index() == listOf(concrete)) {
                    val detached = IndexState.of { it }
                    CompletableFuture.completedFuture(GetIndexResponse.of { it.indices(concrete, detached) })
                } else {
                    failed(NOT_FOUND, "index_not_found_exception")
                }
            }
            // The index is in the way of the pair, as Elasticsearch answers a request that would create it.
            every { create(any<CreateIndexRequest>()) } returns failed(400, "resource_already_exists_exception")
        }
        val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
        suspend fun ensure(removed: Boolean) = ElasticsearchIndices(client).ensure(
            alias,
            ElasticsearchSnapshotIndex.KIND,
            ElasticsearchSnapshotIndex.FORMAT,
            ElasticsearchSnapshotIndex.DEFINITION,
            ddl,
        ) { removed }

        runCatching { ensure(removed = false) }.exceptionOrNull().assert()
            .isInstanceOf(ElasticsearchIndexRefusedException::class.java)
            .hasMessage(ElasticsearchIndices.detachedIndex(alias))
        ensure(removed = true).assert().isEqualTo(ElasticsearchIndices.Ensured.REMOVED)
    }

    @Test
    fun `each layout's definition should map every property, none added within its format after`() {
        ElasticsearchEventIndex.ADDED.assert().isEmpty()
        ElasticsearchSnapshotIndex.ADDED.assert().isEmpty()
        ElasticsearchEventIndex.typeMapping().properties().assert().containsKey(ElasticsearchAccessPresence.NULL_FIELD)
        ElasticsearchSnapshotIndex.typeMapping().properties().assert()
            .containsKey(ElasticsearchAccessPresence.NULL_FIELD)
    }

    private fun jacksonMapping(json: String): TypeMapping {
        val mapper = JacksonJsonpMapper()
        return mapper.jsonProvider().createParser(StringReader(json)).use { parser ->
            TypeMapping._DESERIALIZER.deserialize(parser, mapper)
        }
    }

    @Test
    fun `ensure under ddl none refuses an existing index with higher wow_format and allows matching or missing`(): Unit =
        runBlocking {
            val higher = jacksonMapping(
                """{ "_meta": { "wow_index": "snapshot", "wow_format": 2 }, "properties": {} }""",
            )
            val matching = jacksonMapping(
                """{ "_meta": { "wow_index": "snapshot", "wow_format": 1 }, "properties": {} }""",
            )
            fun clientWith(future: CompletableFuture<GetMappingResponse>): ElasticsearchAsyncClient {
                val indices = mockk<ElasticsearchIndicesAsyncClient>()
                every { indices.getMapping(any<GetMappingRequest>()) } returns future
                return mockk { every { indices() } returns indices }
            }
            fun mappingResponse(index: String, typeMapping: TypeMapping): CompletableFuture<GetMappingResponse> {
                val record = mockk<IndexMappingRecord> { every { mappings() } returns typeMapping }
                return CompletableFuture.completedFuture(
                    mockk { every { mappings() } returns mapOf(index to record) },
                )
            }

            val refusedClient = clientWith(mappingResponse("wow_snapshot__shop__order--2", higher))
            assertThrownBy<IllegalStateException> {
                runBlocking {
                    ElasticsearchIndices(refusedClient).ensure(
                        "wow_snapshot__shop__order",
                        ElasticsearchSnapshotIndex.KIND,
                        ElasticsearchSnapshotIndex.FORMAT,
                        ElasticsearchSnapshotIndex.DEFINITION,
                        Ddl.NONE,
                    )
                }
            }.hasMessageContaining("snapshot/2").hasMessageContaining("reads snapshot/1")

            val okClient = clientWith(mappingResponse("wow_snapshot__shop__order--1", matching))
            ElasticsearchIndices(okClient).ensure(
                "wow_snapshot__shop__order",
                ElasticsearchSnapshotIndex.KIND,
                ElasticsearchSnapshotIndex.FORMAT,
                ElasticsearchSnapshotIndex.DEFINITION,
                Ddl.NONE,
            ).assert().isEqualTo(ElasticsearchIndices.Ensured.PRESENT)

            val notFound = ElasticsearchException(
                "indices.get_mapping",
                ErrorResponse.of {
                    it.status(NOT_FOUND).error { error ->
                        error.type("index_not_found_exception").reason("no such index")
                    }
                },
            )
            val missingClient = clientWith(CompletableFuture.failedFuture(notFound))
            ElasticsearchIndices(missingClient).ensure(
                "wow_snapshot__shop__order",
                ElasticsearchSnapshotIndex.KIND,
                ElasticsearchSnapshotIndex.FORMAT,
                ElasticsearchSnapshotIndex.DEFINITION,
                Ddl.NONE,
            ).assert().isEqualTo(ElasticsearchIndices.Ensured.MISSING)
        }

    @Test
    fun `ensure under ddl none rethrows non-404 ElasticsearchException from getMapping`(): Unit = runBlocking {
        val refused = ElasticsearchException(
            "indices.get_mapping",
            ErrorResponse.of {
                it.status(FORBIDDEN).error { error ->
                    error.type("security_exception").reason("no read of the mapping")
                }
            },
        )
        val indices = mockk<ElasticsearchIndicesAsyncClient> {
            every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.failedFuture(refused)
        }
        val client = mockk<ElasticsearchAsyncClient> { every { indices() } returns indices }
        val failure = runCatching {
            ElasticsearchIndices(client).ensure(
                "wow_snapshot__shop__order",
                ElasticsearchSnapshotIndex.KIND,
                ElasticsearchSnapshotIndex.FORMAT,
                ElasticsearchSnapshotIndex.DEFINITION,
                Ddl.NONE,
            )
        }.exceptionOrNull()
        failure.assert().isSameAs(refused)
    }

    @Test
    fun `ensure returns at once when primaries are active even while a replica is initializing (#10751)`(): Unit =
        runBlocking {
            val alias = "wow_snapshot__shop__order"
            val concrete = ElasticsearchIndices.concreteOf(alias)
            val mapper = JacksonJsonpMapper()
            val defined = mapper.jsonProvider().createParser(StringReader(ElasticsearchSnapshotIndex.DEFINITION))
                .use { parser -> CreateIndexRequest.of { it.withJson(parser, mapper).index(concrete) } }
            val state = IndexState.of { s ->
                s.aliases(alias) { it.isWriteIndex(true) }.settings(ignoringMalformed())
            }
            val indices = mockk<ElasticsearchIndicesAsyncClient> {
                every {
                    get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>())
                } returns CompletableFuture.completedFuture(GetIndexResponse.of { it.indices(concrete, state) })
                every { getMapping(any<GetMappingRequest>()) } returns CompletableFuture.completedFuture(
                    GetMappingResponse.of { answer ->
                        answer.mappings(concrete, IndexMappingRecord.of { it.mappings(defined.mappings()!!) })
                    },
                )
            }
            val captured = mutableListOf<HealthRequest>()
            val stats = mockk<IndexHealthStats> {
                every { numberOfShards() } returns 1
                every { activePrimaryShards() } returns 1
                every { initializingShards() } returns 1
                every { unassignedShards() } returns 0
            }
            val response = mockk<HealthResponse> {
                every { indices() } returns mapOf(concrete to stats)
            }
            val fnSlot = slot<Function<HealthRequest.Builder, ObjectBuilder<HealthRequest>>>()
            val cluster = mockk<ElasticsearchClusterAsyncClient> {
                every { health(capture(fnSlot)) } answers {
                    captured += fnSlot.captured.apply(HealthRequest.Builder()).build()
                    CompletableFuture.completedFuture(response)
                }
            }
            val client = mockk<ElasticsearchAsyncClient> {
                every { indices() } returns indices
                every { cluster() } returns cluster
            }

            ElasticsearchIndices(client).ensure(
                alias,
                ElasticsearchSnapshotIndex.KIND,
                ElasticsearchSnapshotIndex.FORMAT,
                ElasticsearchSnapshotIndex.DEFINITION,
                Ddl.VALIDATE,
            ).assert().isEqualTo(ElasticsearchIndices.Ensured.PRESENT)

            captured.assert().hasSize(1)
            val request = captured.single()
            request.index().assert().containsExactly(alias)
            request.level().assert().isEqualTo(Level.Indices)
            request.waitForStatus().assert().isEqualTo(HealthStatus.Yellow)
            request.waitForNoInitializingShards().assert().isNull()
        }

    @Test
    fun `awaitActive retries while a primary shard is initializing and returns once active (#10751)`(): Unit =
        runBlocking {
            val calls = AtomicInteger(0)
            val captured = mutableListOf<HealthRequest>()
            val initializing = mockk<IndexHealthStats> {
                every { numberOfShards() } returns 1
                every { activePrimaryShards() } returns 0
                every { initializingShards() } returns 1
            }
            val active = mockk<IndexHealthStats> {
                every { numberOfShards() } returns 1
                every { activePrimaryShards() } returns 1
                every { initializingShards() } returns 0
            }
            val fnSlot = slot<Function<HealthRequest.Builder, ObjectBuilder<HealthRequest>>>()
            val cluster = mockk<ElasticsearchClusterAsyncClient> {
                every { health(capture(fnSlot)) } answers {
                    captured += fnSlot.captured.apply(HealthRequest.Builder()).build()
                    val stats = if (calls.incrementAndGet() == 1) initializing else active
                    CompletableFuture.completedFuture(
                        mockk<HealthResponse> {
                            every { indices() } returns mapOf("wow_snapshot__shop__order--1" to stats)
                        },
                    )
                }
            }
            val client = mockk<ElasticsearchAsyncClient> { every { cluster() } returns cluster }

            ElasticsearchIndices(client).awaitActive("wow_snapshot__shop__order")

            calls.get().assert().isEqualTo(2)
            captured.forEach { it.waitForNoInitializingShards().assert().isNull() }
        }

    private companion object {
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
    }
}
