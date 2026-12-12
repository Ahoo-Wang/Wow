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
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Once a payload field is mapped on an index that holds documents, every document written before the mapping is
 * found by it (#8953), on the container the module's tests use. The index refreshes only when the store or the test
 * asks: a document written just before the mapping is in no refresh until one is made. The looks at the rewrite's task
 * run on a clock the test moves; the rewrite's end is waited for on the index's state, never on a time.
 */
class ElasticsearchMappingRewriteTest {
    private val index = "it_mapped_" + UUID.randomUUID().toString().replace("-", "").take(SUFFIX)
    private val time = TestTimeSource()
    private val schema = LogicalQuerySchema(
        QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf(
                SnapshotFields.STATE to QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf(
                        "name" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)),
                    ),
                ),
            ),
        ),
    )

    private fun mappings(client: ElasticsearchAsyncClient) = ElasticsearchStateMappings(
        client,
        ElasticsearchIndexMappingResolver(client),
        ElasticsearchPayload.Root(SnapshotFields.STATE),
        rewriteRate = -1,
        timeSource = time,
    )

    /** An index whose `state` is not mapped dynamically, refreshed only when asked: A refreshed, B written after. */
    private fun twoDocuments() {
        val client = ElasticsearchFixture.client
        client.indices().create {
            it.index(index).withJson(
                StringReader(
                    """{"settings":{"refresh_interval":"-1","number_of_replicas":0},""" +
                        """"mappings":{"properties":{"state":{"type":"object","dynamic":false}}}}""",
                ),
            )
        }.get()
        write("a", "A")
        client.indices().refresh { it.index(index) }.get()
        write("b", "B")
    }

    private fun write(id: String, name: String) {
        ElasticsearchFixture.client.index<Any> {
            it.index(index).id(id).withJson(StringReader("""{"state":{"name":"$name"}}""")).refresh(Refresh.False)
        }.get()
    }

    /** Looks at the rewrite each interval, as queries do, until the index owes none. */
    private suspend fun ElasticsearchStateMappings.followed() {
        repeat(MAX_LOOKS) {
            if (!owes(index)) return
            time += 10.seconds
            follow(index)?.join()
            delay(LOOK_PAUSE)
        }
        owes(index).assert().describedAs("the rewrite of [$index] ended").isFalse()
    }

    /** The documents a search of `state.name` = [name] finds, once the index is refreshed. */
    private fun found(name: String): Long {
        val client = ElasticsearchFixture.client
        client.indices().refresh { it.index(index) }.get()
        return client.count { it.index(index).query { q -> q.term { t -> t.field("state.name").value(name) } } }
            .get().count()
    }

    @Test
    fun `a document written just before a field is mapped is found by it once the rewrite ends`(): Unit = runBlocking {
        twoDocuments()
        val mappings = mappings(ElasticsearchFixture.client)

        mappings.manage(index, schema).created.assert().containsExactly("state.name")
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    @Test
    fun `a rewrite that did not start runs at a later look, and the documents are found`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        every { client.updateByQuery(any<UpdateByQueryRequest>()) } returns
            CompletableFuture.failedFuture(IOException("no connection")) andThenAnswer { callOriginal() }
        val mappings = mappings(client)

        // The schema's load does not fail with it: the index owes the rewrite.
        mappings.manage(index, schema).created.assert().containsExactly("state.name")
        mappings.owes(index).assert().isTrue()
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    @Test
    fun `a rewrite whose task is gone runs again, and the documents are found`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        val node = ElasticsearchFixture.client.nodes().info().get().nodes().keys.first()
        // Started as a task the cluster never ran: as one lost with its node, nothing indexed again.
        val lost = mockk<UpdateByQueryResponse> { every { task() } returns "$node:$LOST" }
        every { client.updateByQuery(any<UpdateByQueryRequest>()) } returns
            CompletableFuture.completedFuture(lost) andThenAnswer { callOriginal() }
        val mappings = mappings(client)

        mappings.manage(index, schema)
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
        verify(exactly = 2) { client.updateByQuery(any<UpdateByQueryRequest>()) }
    }

    @Test
    fun `a mapping applied whose call failed still rewrites, and the documents are found`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        val indices = spyk(ElasticsearchFixture.client.indices())
        every { client.indices() } returns indices
        // The cluster applies the mapping; its answer is lost, as to a response timeout.
        every { indices.putMapping(any<PutMappingRequest>()) } answers {
            callOriginal().thenCompose { CompletableFuture.failedFuture(IOException("response timeout")) }
        }
        val mappings = mappings(client)

        runCatching { mappings.manage(index, schema) }.exceptionOrNull().assert().isNotNull()
        // The next load finds the field mapped: nothing to map, the rewrite still owed.
        mappings.manage(index, schema).created.assert().isEmpty()
        mappings.owes(index).assert().isTrue()
        mappings.followed()

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    @Test
    fun `an index that maps the field already runs no rewrite, and a clean one runs once`(): Unit = runBlocking {
        twoDocuments()
        val client = spyk(ElasticsearchFixture.client)
        val mappings = mappings(client)
        mappings.manage(index, schema)
        mappings.followed()
        repeat(3) {
            time += 10.seconds
            mappings.follow(index)?.join()
        }

        // A node that finds the field mapped: nothing to map, nothing owed.
        val other = mappings(client)
        other.manage(index, schema).created.assert().isEmpty()
        other.owes(index).assert().isFalse()
        verify(exactly = 1) { client.updateByQuery(any<UpdateByQueryRequest>()) }
    }

    private companion object {
        const val SUFFIX = 12
        const val MAX_LOOKS = 600
        const val LOST = 999_999_999
        val LOOK_PAUSE = 50.milliseconds
    }
}
