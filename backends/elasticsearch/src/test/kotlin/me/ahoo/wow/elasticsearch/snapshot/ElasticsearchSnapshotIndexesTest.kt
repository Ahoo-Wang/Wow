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

package me.ahoo.wow.elasticsearch.snapshot

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.JsonData
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture

/**
 * A store under `ddl: none` uses an index nobody made yet, which another node then makes (#10880): it checks the
 * layout at each use until the index exists, and asks no more once it found it readable.
 */
class ElasticsearchSnapshotIndexesTest {
    /** The layout format of the index the cluster holds, null while it holds none. */
    private var format: Int? = null
    private var asked = 0

    private val indices = ElasticsearchSnapshotIndexes(
        ElasticsearchIndices(
            mockk<ElasticsearchAsyncClient> {
                every { indices() } returns mockk<ElasticsearchIndicesAsyncClient> {
                    every { getMapping(any<GetMappingRequest>()) } answers {
                        asked++
                        mapping(firstArg<GetMappingRequest>().index().single())
                    }
                }
            },
        ),
        ElasticsearchNames(),
        "shop",
        Ddl.NONE,
        "default",
    ) { error("a store under none asks for no record of a missing index") }

    private fun mapping(index: String): CompletableFuture<GetMappingResponse> {
        val made = format ?: return CompletableFuture.failedFuture(
            ElasticsearchException(
                "indices.get_mapping",
                ErrorResponse.of {
                    it.status(NOT_FOUND).error { error ->
                        error.type("index_not_found_exception").reason("no such index")
                    }
                },
            ),
        )
        val kind = if (index == TABLES) ElasticsearchSnapshotTables.TABLE_KIND else ElasticsearchSnapshotIndex.KIND
        val layout = TypeMapping.of {
            it.meta(ElasticsearchIndices.META_INDEX, JsonData.of(kind))
                .meta(ElasticsearchIndices.META_FORMAT, JsonData.of(made))
        }
        val record = mockk<IndexMappingRecord> { every { mappings() } returns layout }
        return CompletableFuture.completedFuture(
            mockk { every { mappings() } returns mapOf(ElasticsearchIndices.concreteOf(index) to record) },
        )
    }

    private val uses: Map<String, suspend () -> String?> =
        mapOf("a type's index" to { indices.of("order") }, "the tables' registry" to { indices.tables() })

    @Test
    fun `an index made in a later layout after its first use is refused at the next`(): Unit = runBlocking {
        uses.forEach { (name, use) ->
            format = null
            use().assert().describedAs(name).isNotNull()
            format = 2
            assertThrownBy<IllegalStateException> { runBlocking { use() } }.message().contains("/2; this version reads")
        }
    }

    @Test
    fun `an index is asked for at each use until it exists, and no more after`(): Unit = runBlocking {
        uses.forEach { (name, use) ->
            format = null
            asked = 0
            repeat(2) { use().assert().describedAs(name).isNotNull() }
            asked.assert().describedAs(name).isEqualTo(2)
            format = 1
            repeat(3) { use().assert().describedAs(name).isNotNull() }
            asked.assert().describedAs(name).isEqualTo(3)
        }
    }

    private companion object {
        const val TABLES = "wow_snapshot_table"
        const val NOT_FOUND = 404
    }
}
