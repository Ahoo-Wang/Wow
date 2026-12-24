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
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import java.io.StringReader
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * How [ElasticsearchIndices] reads a name: a failure other than a missing index is the cluster's, as it is. Each layout
 * it creates is its definition whole.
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

    private companion object {
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
    }
}
