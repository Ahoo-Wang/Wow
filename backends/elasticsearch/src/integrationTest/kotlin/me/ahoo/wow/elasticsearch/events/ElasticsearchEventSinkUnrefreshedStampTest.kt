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

import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * #7546: at the store's default refresh (`none`) a stream the Sink wrote is searchable only after the index's next
 * refresh, and a stamp writes every stream of its range whose write returned, searchable or not. The index here
 * refreshes only when asked (`refresh_interval: -1`), so no refresh on a timer makes a write visible to a stamp, and the
 * documents are read back in real time, by id, so the reads refresh nothing either.
 */
class ElasticsearchEventSinkUnrefreshedStampTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "unrefreshed")
    private val ref = type.ref("tenant", "a-1")
    private val other = type.ref("tenant", "a-2")
    private val index = ElasticsearchFixture.names.events(type.context, type.name)

    /** The Sink of a store at its default refresh, `none`, over an events index that refreshes only when asked. */
    private suspend fun sink(): ElasticsearchEventSink {
        val store = ElasticsearchStoreProvider().open(ElasticsearchFixture.config(options = emptyMap()))
        val sink = ElasticsearchEventSinks.of(store as ElasticsearchStore).sinkOf(type.context, type.name)
        sink.prepare()
        ElasticsearchFixture.client.indices().putSettings { request ->
            request.index(index).settings { settings -> settings.refreshInterval { it.time(NEVER) } }
        }.await()
        return sink
    }

    private fun access(region: String) = mapOf("owner" to "alice", "space" to null, "region" to region)

    private fun record(version: Int, access: Map<String, Any?>, ref: AggregateRef = this.ref) = StateEventRecord(
        ref = ref,
        version = version,
        commandId = "c-${ref.id}-$version",
        requestId = "r-${ref.id}-$version",
        commandType = "${type.context}.${type.name}.Act",
        commitTime = version.toLong(),
        events = listOf(StateEventPayload("${type.context}.${type.name}.Acted", 1, WowJson.mapper.readTree("{}"))),
        access = access,
        accessVersion = version,
    )

    /** How many documents of [ref] a search finds now: those a refresh has made searchable. */
    private suspend fun searchable(ref: AggregateRef = this.ref): Long = ElasticsearchFixture.client.count { count ->
        count.index(index).query { query -> query.term { it.field("aggregateId").value(ref.id) } }
    }.await().count()

    /** The attributes of the documents of [ref] of [versions] and the version they are of, read in real time by id. */
    private suspend fun documents(
        versions: IntRange,
        ref: AggregateRef = this.ref,
    ): List<Pair<Map<String, Any?>?, Int?>> {
        val ids = versions.map { ElasticsearchNames.streamId(ref, it) }
        val response = ElasticsearchFixture.client.mget({ it.index(index).ids(ids) }, ObjectNode::class.java).await()
        return response.docs().map { doc ->
            val source = checkNotNull(doc.result().source())
            AccessValues.of(source.get("access")) to source.get("accessVersion")?.intValue()
        }
    }

    @Test
    fun `a stamp writes the streams whose write returned before it, searchable or not`(): Unit = runBlocking {
        val sink = sink()
        sink.write(listOf(record(1, access("east")), record(2, access("east"))))
        // Written, and not searchable yet.
        searchable().assert().isEqualTo(0L)
        // The walk read the log's head at 4, the Sink has written up to 2: 3 and 4 are not held, and passed over.
        sink.stamp(ref, access("west"), asOf = 4, from = 1, until = 5).assert().isEqualTo(2)
        documents(1..2).assert().containsExactly(access("west") to 4, access("west") to 4)
        // The stamp refreshed nothing.
        searchable().assert().isEqualTo(0L)
    }

    @Test
    fun `a walk's page of stamps writes the streams whose write returned before it, searchable or not`(): Unit =
        runBlocking {
            val sink = sink()
            sink.write((1..2).map { record(it, access("east")) } + (1..3).map { record(it, access("east"), other) })
            (searchable() + searchable(other)).assert().isEqualTo(0L)
            sink.stampAll(
                listOf(
                    AccessStamp(ref, access("west"), asOf = 2, from = 1, until = 3),
                    AccessStamp(other, access("north"), asOf = 3, from = 1, until = 4),
                ),
            ).assert().isEqualTo(5)
            documents(1..2).assert().containsExactly(access("west") to 2, access("west") to 2)
            documents(1..3, other).assert().containsExactly(*Array(3) { access("north") to 3 })
            (searchable() + searchable(other)).assert().isEqualTo(0L)
        }

    @Test
    fun `a record that changed the attributes stamps the streams written just before it, and refreshes nothing`(): Unit =
        runBlocking {
            val sink = sink()
            sink.write(listOf(record(1, access("east")), record(2, access("east"))))
            sink.write(listOf(record(3, access("west"))))
            documents(1..3).assert().containsExactly(*Array(3) { access("west") to 3 })
            searchable().assert().isEqualTo(0L)
        }

    private companion object {
        /** A refresh interval that never refreshes on its own. */
        const val NEVER = "-1"
    }
}
