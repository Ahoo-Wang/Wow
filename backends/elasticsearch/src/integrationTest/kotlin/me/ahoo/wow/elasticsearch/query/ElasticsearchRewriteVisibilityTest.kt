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

import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import java.io.StringReader
import java.util.UUID

/**
 * What #8953 cites of Elasticsearch, shown on the container the module's tests use: an `_update_by_query` reads the
 * index as last refreshed, so a document indexed before a field was mapped and not refreshed since is not indexed again
 * by a rewrite started then ([ElasticsearchStateMappings.rewrite]), and a search of that field never finds it. The
 * index refreshes only when the test says so (`refresh_interval: -1`): the gate is the refresh, not a time.
 */
class ElasticsearchRewriteVisibilityTest {
    private val client = ElasticsearchFixture.client
    private val index = "it_rewrite_" + UUID.randomUUID().toString().replace("-", "").take(SUFFIX)

    /** An index whose `state` is not mapped dynamically, as a snapshot index's, refreshed only when asked. */
    private fun create() {
        client.indices().create {
            it.index(index).withJson(
                StringReader(
                    """{"settings":{"refresh_interval":"-1","number_of_replicas":0},""" +
                        """"mappings":{"properties":{"state":{"type":"object","dynamic":false}}}}""",
                ),
            )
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

    /** Runs the store's own rewrite of `state.name` and waits for its task: the documents it indexed again. */
    private fun rewrite(): Int = runBlocking {
        val mappings = ElasticsearchStateMappings(
            client,
            ElasticsearchIndexMappingResolver(client),
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            rewriteRate = -1,
        )
        val task = mappings.rewrite(index, listOf("state.name"))
        val done = client.tasks().get { it.taskId(task).waitForCompletion(true) }.get()
        done.completed().assert().isTrue()
        checkNotNull(done.response()).toJson().asJsonObject().getInt("updated")
    }

    /** The documents a search of `state.name` = [name] finds, once the index is refreshed. */
    private fun found(name: String): Long {
        refresh()
        return client.count { it.index(index).query { q -> q.term { t -> t.field("state.name").value(name) } } }
            .get().count()
    }

    @Test
    fun `a document not refreshed before a field is mapped is not indexed again by a rewrite started then`() {
        create()
        write("a", "A")
        refresh()
        // Indexed before the mapping, and not refreshed since: the rewrite's search does not see it.
        write("b", "B")
        mapName()

        val updated = rewrite()

        updated.assert().isEqualTo(1)
        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(0L)
    }

    @Test
    fun `a refresh before the rewrite indexes again every document written before the mapping`() {
        create()
        write("a", "A")
        refresh()
        write("b", "B")
        mapName()
        refresh()

        val updated = rewrite()

        updated.assert().isEqualTo(2)
        found("A").assert().isEqualTo(1L)
        found("B").assert().isEqualTo(1L)
    }

    private companion object {
        const val SUFFIX = 12
        const val NAME_MAPPING = """{"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""
    }
}
