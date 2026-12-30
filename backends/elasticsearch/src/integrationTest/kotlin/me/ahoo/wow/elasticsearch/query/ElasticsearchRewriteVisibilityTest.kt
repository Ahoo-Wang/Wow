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
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.util.ObjectBuilder
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import org.junit.jupiter.api.Test
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * What #8953 cites of Elasticsearch, shown on the container the module's tests use: a rewrite reads the index as last
 * refreshed, so a document indexed before a field was mapped and not refreshed since is not indexed again by it, and a
 * search of that field never finds it. So the store's rewrite ([ElasticsearchPagedRewrite]) refreshes the index first.
 * The index refreshes only when the rewrite or the test says so (`refresh_interval: -1`): the gate is the refresh, not
 * a time.
 */
class ElasticsearchRewriteVisibilityTest {
    private val client = ElasticsearchFixture.client
    private val index = "it_rewrite_" + UUID.randomUUID().toString().replace("-", "").take(SUFFIX)

    /** A pair whose `state` is not mapped dynamically, as a snapshot index's, refreshed only when asked. */
    private fun create() {
        client.indices().create {
            it.index(ElasticsearchIndices.concreteOf(index)).withJson(
                StringReader(
                    """{"settings":{"refresh_interval":"-1","number_of_replicas":0},""" +
                        """"mappings":{"properties":{"state":{"type":"object","dynamic":false}}}}""",
                ),
            ).aliases(index) { alias -> alias.isWriteIndex(true) }
        }.get()
    }

    private fun write(id: String, name: String) {
        client.index<Any> {
            it.index(index).id(id).withJson(StringReader("""{"state":{"name":"$name"}}""")).refresh(Refresh.False)
        }.get()
    }

    private fun refresh() {
        client.indices().refresh { it.index(index) }.get()
    }

    private fun mapName() {
        client.indices().putMapping(
            PutMappingRequest.of {
                it.index(index).withJson(StringReader(NAME_MAPPING))
            },
        ).get()
    }

    /** A refreshed, and B written after it, then `state.name` mapped. */
    private fun mapAfterTwoDocuments() {
        create()
        write("a", "A")
        refresh()
        write("b", "B")
        mapName()
    }

    /** Runs the store's own rewrite through [client]: how many documents it indexed again. */
    private fun rewrite(client: ElasticsearchAsyncClient): Long = runBlocking {
        ElasticsearchPagedRewrite(client, rewriteRate = -1).rewrite(index).updated
    }

    /** A client whose refreshes answer as done, and make none. */
    private fun refreshingNothing(): ElasticsearchAsyncClient {
        val answered = RefreshResponse.of { it.shards { shards -> shards.total(1).successful(1).failed(0) } }
        val spiedIndices = spyk(client.indices())
        every {
            spiedIndices.refresh(any<Function<RefreshRequest.Builder, ObjectBuilder<RefreshRequest>>>())
        } returns CompletableFuture.completedFuture(answered)
        val spied = spyk(client)
        every { spied.indices() } returns spiedIndices
        return spied
    }

    /** The documents a search of `state.name` = [name] finds, once the index is refreshed. */
    private fun found(name: String): Long {
        refresh()
        return client.count { it.index(index).query { q -> q.term { t -> t.field("state.name").value(name) } } }
            .get().count()
    }

    @Test
    fun `a document not refreshed before a field is mapped is not indexed again by a rewrite that refreshes nothing`() {
        mapAfterTwoDocuments()

        // Indexed before the mapping, and not refreshed since: the rewrite's scan does not see B.
        rewrite(refreshingNothing()).assert().isEqualTo(1L)

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(0L)
    }

    @Test
    fun `the rewrite refreshes first, so it indexes again every document written before the mapping`() {
        mapAfterTwoDocuments()

        rewrite(client).assert().isEqualTo(2L)

        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    private companion object {
        const val SUFFIX = 12
        const val NAME_MAPPING = """{"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
    }
}
