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

import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

class ElasticsearchBulkTest {
    private val nodes = JsonNodeFactory.instance

    @Test
    fun `default ceiling is 16 MiB`() {
        ElasticsearchBulk.DEFAULT_MAX_BYTES.assert().isEqualTo(16 * 1024 * 1024)
    }

    @Test
    fun `entryBytes and operationBytes measure exact UTF-8 JSON bytes plus action overhead`() {
        val doc = nodes.objectNode().put("note", "你好😀")
        val id = "id-\"quoted\"-购"
        val expectedDocBytes = WowJson.mapper.writeValueAsBytes(doc).size.toLong()
        val expectedIdBytes = WowJson.mapper.writeValueAsBytes(id).size.toLong()

        ElasticsearchBulk.entryBytes(doc, id).assert()
            .isEqualTo(ElasticsearchBulk.ACTION_OVERHEAD + expectedIdBytes + expectedDocBytes)
        ElasticsearchBulk.entryBytes(doc).assert()
            .isEqualTo(ElasticsearchBulk.ACTION_OVERHEAD + expectedDocBytes)
        ElasticsearchBulk.entryBytes(null, null).assert()
            .isEqualTo(ElasticsearchBulk.ACTION_OVERHEAD)

        val createOp = BulkOperation.of { op -> op.create<ObjectNode> { it.id(id).document(doc) } }
        val indexOp = BulkOperation.of { op -> op.index<ObjectNode> { it.id(id).document(doc) } }
        val updateOp = BulkOperation.of { op ->
            op.update<ObjectNode, Map<String, Any?>> { u -> u.id(id).action { it.doc(mapOf("a" to 1)) } }
        }
        val deleteOp = BulkOperation.of { op -> op.delete { it.id(id) } }

        ElasticsearchBulk.operationBytes(createOp).assert()
            .isEqualTo(ElasticsearchBulk.ACTION_OVERHEAD + expectedIdBytes + expectedDocBytes)
        ElasticsearchBulk.operationBytes(indexOp).assert()
            .isEqualTo(ElasticsearchBulk.ACTION_OVERHEAD + expectedIdBytes + expectedDocBytes)
        ElasticsearchBulk.operationBytes(updateOp).assert()
            .isEqualTo(
                ElasticsearchBulk.ACTION_OVERHEAD +
                    expectedIdBytes +
                    WowJson.mapper.writeValueAsBytes(mapOf("a" to 1)).size.toLong(),
            )
        ElasticsearchBulk.operationBytes(deleteOp).assert()
            .isEqualTo(ElasticsearchBulk.ACTION_OVERHEAD + expectedIdBytes)
    }

    @Test
    fun `forEachBatch handles empty input, single item fast path, exact boundaries, and oversized single items`():
        Unit = runBlocking {
        val emptyChunks = mutableListOf<List<Int>>()
        ElasticsearchBulk.forEachBatch(emptyList<Int>(), maxBulkBytes = 100, sizeOf = { 10L }) { emptyChunks += it }
        emptyChunks.assert().isEmpty()

        // Single-item fast path invokes action directly without measuring sizeOf.
        var measured = 0
        val singleChunks = mutableListOf<List<String>>()
        ElasticsearchBulk.forEachBatch(
            listOf("only"),
            maxBulkBytes = 1,
            sizeOf = {
                measured++
                1_000L
            },
        ) { singleChunks += it }
        measured.assert().isEqualTo(0)
        singleChunks.assert().containsExactly(listOf("only"))

        // Exact fit stays together; overflow starts a new chunk; oversized single item flushes buffer and runs alone.
        val items = listOf("a" to 40L, "b" to 60L, "c" to 10L, "huge" to 250L, "d" to 50L, "e" to 60L)
        val chunks = mutableListOf<List<String>>()
        ElasticsearchBulk.forEachBatch(items, maxBulkBytes = 100, sizeOf = { it.second }) { chunk ->
            chunks += chunk.map { it.first }
        }
        chunks.assert().containsExactly(
            listOf("a", "b"),
            listOf("c"),
            listOf("huge"),
            listOf("d"),
            listOf("e"),
        )

        // First item oversized runs alone before following items.
        val firstHugeChunks = mutableListOf<List<String>>()
        ElasticsearchBulk.forEachBatch(
            listOf("huge" to 200L, "small1" to 30L, "small2" to 40L),
            maxBulkBytes = 100,
            sizeOf = { it.second },
        ) { chunk -> firstHugeChunks += chunk.map { it.first } }
        firstHugeChunks.assert().containsExactly(listOf("huge"), listOf("small1", "small2"))

        // Delivered chunk references are not mutated by subsequent chunks.
        val rawChunks = mutableListOf<List<Pair<String, Long>>>()
        ElasticsearchBulk.forEachBatch(items, maxBulkBytes = 100, sizeOf = { it.second }) { chunk ->
            rawChunks += chunk
        }
        rawChunks.map { chunk -> chunk.map { it.first } }.assert().containsExactly(
            listOf("a", "b"),
            listOf("c"),
            listOf("huge"),
            listOf("d"),
            listOf("e"),
        )
    }

    @Test
    fun `forEachBatch rejects non-positive maxBulkBytes`() {
        assertThrownBy<IllegalArgumentException> {
            runBlocking { ElasticsearchBulk.forEachBatch(listOf("a"), maxBulkBytes = 0, sizeOf = { 1L }) {} }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { ElasticsearchBulk.forEachBatch(listOf("a"), maxBulkBytes = -1, sizeOf = { 1L }) {} }
        }
    }
}
