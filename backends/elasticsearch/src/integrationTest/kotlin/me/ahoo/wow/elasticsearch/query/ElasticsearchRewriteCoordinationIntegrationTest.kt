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

import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import co.elastic.clients.transport.rest5_client.low_level.Request
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.io.StringReader
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One rewrite runs on a real cluster however many nodes load a new release's schema (#10755): at a rate of one document
 * a second the task outlives the loads, so the cluster's own list of tasks says how many there are. The nodes are the
 * snapshot queries as a store opens them, their clocks and their waits the ones they run with.
 */
class ElasticsearchRewriteCoordinationIntegrationTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val index = ElasticsearchFixture.names.snapshots(type.context, type.name)
    private val store get() = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore

    /** The snapshot queries of a node of its own. */
    private fun node() =
        ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, rewriteRate = 1)

    /** Loads the schema of the release that adds `state.code`, as the first query of a node does. */
    private suspend fun ElasticsearchSnapshotQueries.load(): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, DECLARATION)))),
            binding(type).storage,
        ).schema()
    }

    private fun rest(method: String, path: String, parameters: Map<String, String> = emptyMap()): JsonNode {
        val request = Request(method, path)
        parameters.forEach { (name, value) -> request.addParameter(name, value) }
        return ElasticsearchFixture.restClient
            .performRequest(request)
            .entity.content.use { WowJson.mapper.readTree(it) }
    }

    /** The tasks that rewrite the index now, as the cluster lists them: a slice of one names its parent. */
    private fun tasks(): List<String> =
        rest("GET", "/_tasks", mapOf("actions" to "indices:data/write/update/byquery", "detailed" to "true"))
            .path("nodes").flatMap { node -> node.path("tasks").properties() }
            .filter { (_, task) -> index in task.path("description").toString() && !task.has("parent_task_id") }
            .map { (id, _) -> id }

    /** What the index's mapping holds as `_meta.wow_rewrite` now; null when it has no such entry. */
    private fun rewrite(): JsonNode? =
        rest("GET", "/$index/_mapping").single().path("mappings").path("_meta").get(ElasticsearchIndices.META_REWRITE)

    /** Waits for [until], at most [seconds] seconds: the looks at a rewrite run apart from what launches them. */
    private suspend fun eventually(what: String, seconds: Int = 30, until: suspend () -> Boolean) {
        repeat(seconds * POLLS_A_SECOND) {
            if (until()) return
            delay(POLL)
        }
        error("[$index] did not come to this in $seconds seconds: $what.")
    }

    private fun unthrottle(task: String) =
        rest("POST", "/_update_by_query/$task/_rethrottle", mapOf("requests_per_second" to "-1"))

    /** No task outlives its row: one left at its rate would hold a scroll for two minutes. */
    @AfterEach
    fun endTasks() = tasks().forEach { unthrottle(it) }

    @Test
    fun `nodes that load a new release's schema one after another run one rewrite, which any of them settles (#10755)`(): Unit =
        runBlocking {
            val (first, second, third) = List(3) { node() }
            first.indexes.prepare(type)
            // The earlier release's field, mapped before any document: it owes nothing.
            ElasticsearchFixture.client.indices().putMapping(
                PutMappingRequest.of {
                    it.index(index).withJson(
                        StringReader("""{"properties":{"state":{"properties":{"name":{"type":"keyword"}}}}}"""),
                    )
                },
            ).awaitElasticsearch()
            store.saveAll(
                (1..DOCUMENTS).map { n ->
                    SnapshotRecord.of(
                        ref = type.ref("tenant", "r$n"),
                        version = 1,
                        schemaFingerprint = "it",
                        state = """{"name":"N$n","code":"C"}""",
                        firstEventTime = 1,
                        lastEventTime = 1,
                    )
                },
            )

            // Two nodes load it one right after the other, before either could have started a task.
            first.load()
            second.load()
            eventually("a task is recorded") { rewrite()?.has("task") == true }
            val task = tasks().single()
            val running = """{"fields":["state.code"],"covers":["state.code"],"task":"$task"}"""
            rewrite().assert().isEqualTo(WowJson.mapper.readTree(running))

            // A third finds the task running. Past the time a claim is waited for, no node has started another.
            val schema = third.load()
            delay(ElasticsearchRewrites.DEFAULT_CLAIM_WAIT + 1.seconds)
            tasks().assert().containsExactly(task)
            rewrite().assert().isEqualTo(WowJson.mapper.readTree(running))

            // It ends, and the queries of the node that did not start it settle it.
            unthrottle(task)
            eventually("the task ended") { tasks().isEmpty() }
            ElasticsearchFixture.client.indices().refresh { it.index(index) }.awaitElasticsearch()
            val coded = QueryAdmission.Trusted.count(
                CountQuery(EqualFilter(QueryField("state.code"), WowJson.mapper.valueToTree("C"))),
                schema,
            )
            val backend = third.binding(type).backend
            eventually("the rewrite is settled", seconds = 60) {
                backend.countBounded(coded).count.assert().isEqualTo(DOCUMENTS.toLong())
                rewrite() == null
            }
            tasks().assert().isEmpty()
        }

    private companion object {
        /** At one a second, a rewrite of so many documents runs for two minutes. */
        const val DOCUMENTS = 120
        const val POLLS_A_SECOND = 5
        val POLL = 200.milliseconds

        val DECLARATION: QuerySchemaDeclaration = querySchema {
            field("state.name") { types(QueryValueType.STRING) }
            field("state.code") { types(QueryValueType.STRING) }
        }
    }
}
