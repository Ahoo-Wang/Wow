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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.core.CountRequest
import co.elastic.clients.elasticsearch.core.GetRequest
import co.elastic.clients.elasticsearch.core.GetResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesAsyncClient
import co.elastic.clients.elasticsearch.indices.GetIndexRequest
import co.elastic.clients.elasticsearch.indices.GetIndexResponse
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.GetMappingResponse
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord
import co.elastic.clients.json.JsonData
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotTables
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * What a snapshot query that finds no index asks of the index's record, apart from a cluster: a record it cannot read,
 * or of a registry in another layout, is no answer.
 */
internal class ElasticsearchRemovedIndexRefusalTest {
    private val type = AggregateType("shop", "cart")
    private val names = ElasticsearchNames()

    /** The format of the registry's layout, null while the cluster has no registry. */
    private var format: Int? = ElasticsearchSnapshotTables.TABLE_FORMAT

    /** The index's record, null while it has none. */
    private var record: ObjectNode? = null

    /** What the read of the registry's layout, or of the record, fails with. */
    private var layoutFailure: Throwable? = null
    private var recordFailure: Throwable? = null

    private val missing = failure(404, "index_not_found_exception")
    private val down = failure(503, "cluster_block_exception")

    private fun failure(status: Int, type: String) = ElasticsearchException(
        "request",
        ErrorResponse.of { it.status(status).error { error -> error.type(type).reason("failed") } },
    )

    private fun <T : Any> failed(failure: Throwable): CompletableFuture<T> = CompletableFuture.failedFuture(failure)

    private val indices = mockk<ElasticsearchIndicesAsyncClient> {
        every { getMapping(any<GetMappingRequest>()) } answers {
            layoutFailure?.let { failed(it) } ?: format?.let { CompletableFuture.completedFuture(mapping(it)) }
                ?: failed(missing)
        }
        every { get(any<Function<GetIndexRequest.Builder, ObjectBuilder<GetIndexRequest>>>()) } answers {
            failed<GetIndexResponse>(missing)
        }
    }
    private val client = mockk<ElasticsearchAsyncClient> {
        every { indices() } returns indices
        every { count(any<CountRequest>()) } answers { failed(missing) }
        every { search(any<SearchRequest>(), ObjectNode::class.java) } answers { failed(missing) }
        every { get(any<GetRequest>(), ObjectNode::class.java) } answers {
            recordFailure?.let { failed(it) } ?: CompletableFuture.completedFuture(
                mockk<GetResponse<ObjectNode>> {
                    every { found() } returns (record != null)
                    every { source() } returns record
                },
            )
        }
    }

    private fun mapping(format: Int): GetMappingResponse {
        val layout = TypeMapping.of {
            it.meta(ElasticsearchIndices.META_INDEX, JsonData.of(ElasticsearchSnapshotTables.TABLE_KIND))
                .meta(ElasticsearchIndices.META_FORMAT, JsonData.of(format))
        }
        val held = mockk<IndexMappingRecord> { every { mappings() } returns layout }
        return mockk {
            every { mappings() } returns mapOf(ElasticsearchIndices.concreteOf(names.snapshotTables) to held)
        }
    }

    /** What the count and the list of the missing index answer under [ddl], as how many snapshots. */
    private fun answers(ddl: Ddl): List<Result<Long>> = runBlocking {
        val queries = ElasticsearchSnapshotQueries(client, names, ddl, store = "main", storeDdl = ddl)
        val backend = queries.binding(type).backend
        val admission = QueryAdmission.Trusted
        val schema = nativeSchema()
        listOf(
            runCatching { backend.count(admission.count(CountQuery(), schema)) },
            runCatching { backend.stream(admission.list(ListQuery(limit = 2), schema)).toList().size.toLong() },
        )
    }

    private fun failures(ddl: Ddl): List<Throwable?> = answers(ddl).map(Result<Long>::exceptionOrNull)

    @Test
    fun `an index without a record should be answered as empty, and one missing under it refused`() {
        Ddl.entries.forEach { ddl ->
            record = null
            answers(ddl).map(Result<Long>::getOrThrow).assert().describedAs("$ddl").containsOnly(0L)
            record = JsonNodeFactory.instance.objectNode().put("revision", 1).put("access_schema", "").put("epoch", 1)
                .put("rebuilding", false).put("backfilled", true).put("fill", "subscription").put("removed", false)
                .put("generation", 1).put("marks", 0L)
            failures(ddl).assert().describedAs("$ddl").allMatch { it is QueryDatasetUnavailableException }
        }
    }

    @Test
    fun `a cluster without the registry should be answered as empty, no record asked for`() {
        format = null
        Ddl.entries.forEach { ddl ->
            answers(ddl).map(Result<Long>::getOrThrow).assert().describedAs("$ddl").containsOnly(0L)
        }
        verify(exactly = 0) { client.get(any<GetRequest>(), ObjectNode::class.java) }
    }

    @Test
    fun `a registry deleted once its layout was read should be answered as one that is not there`() {
        recordFailure = missing
        answers(Ddl.NONE).map(Result<Long>::getOrThrow).assert().containsOnly(0L)
    }

    @Test
    fun `a record that cannot be read should fail the query as unavailable, never answer it empty`() {
        Ddl.entries.forEach { ddl ->
            recordFailure = down
            layoutFailure = null
            failures(ddl).assert().describedAs("$ddl").allMatch { it is StorageUnavailableException }
            recordFailure = null
            layoutFailure = down
            failures(ddl).assert().describedAs("$ddl").allMatch { it is StorageUnavailableException }
        }
    }

    @Test
    fun `a registry of another layout should be refused before a record is read from it`() {
        format = ElasticsearchSnapshotTables.TABLE_FORMAT + 1
        Ddl.entries.forEach { ddl ->
            failures(ddl).forEach { failure ->
                failure.assert().describedAs("$ddl").isInstanceOf(IllegalStateException::class.java)
                checkNotNull(failure).message.assert().contains(names.snapshotTables, "this version")
            }
        }
        verify(exactly = 0) { client.get(any<GetRequest>(), ObjectNode::class.java) }
    }
}
