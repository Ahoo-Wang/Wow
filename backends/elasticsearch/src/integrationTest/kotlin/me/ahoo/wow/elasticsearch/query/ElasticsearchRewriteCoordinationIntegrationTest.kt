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
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.io.StringReader
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One rewrite runs on a real cluster however many nodes load a new release's schema (#10755): at a low rate it outlives
 * the loads, and Elasticsearch's own count of the writes of each document (`_version`) says how often it was indexed.
 * The nodes are the snapshot queries as a store opens them, their clocks and their waits the ones they run with.
 */
class ElasticsearchRewriteCoordinationIntegrationTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val index = ElasticsearchFixture.names.snapshots(type.context, type.name)
    private val store get() = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore

    /** The snapshot queries of a node of its own. */
    private fun node() =
        ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names, rewriteRate = RATE)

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

    /** How many documents were written each number of times. */
    private fun writes(): Map<Long, Int> {
        rest("POST", "/$index/_refresh")
        val page = mapOf("version" to "true", "_source" to "false", "size" to "$DOCUMENTS")
        return rest("GET", "/$index/_search", page).path("hits").path("hits")
            .groupingBy { it.path("_version").longValue() }.eachCount()
    }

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

    @Test
    fun `nodes that load a new release's schema one after another run one rewrite, whose end all of them find (#10755)`(): Unit =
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
                        appendId = "append-1",
                    )
                },
            )
            writes().assert().isEqualTo(mapOf(1L to DOCUMENTS))

            // Two nodes load it one right after the other, before either could have rewritten a page.
            first.load()
            second.load()
            val underWay = mapOf(1L to DOCUMENTS - PAGE, 2L to PAGE)
            eventually("the first page is indexed again") { writes() == underWay }
            val running = checkNotNull(rewrite())
            running.properties().map { it.key }.assert().containsExactlyInAnyOrder("fields", "covers", "claim")
            listOf("fields", "covers").forEach { name ->
                running.path(name).toString().assert().isEqualTo("""["state.code"]""")
            }

            // A third finds it running. Past the time a claim is waited for, no node has started another.
            val schema = third.load()
            delay(ElasticsearchRewrites.DEFAULT_CLAIM_WAIT + 1.seconds)
            rewrite().assert().isEqualTo(running)
            writes().assert().isEqualTo(underWay)

            // The node that runs it settles it, and a query of any node finds every document.
            eventually("the rewrite is settled", seconds = 60) { rewrite() == null }
            val coded = QueryAdmission.Trusted.count(
                CountQuery(EqualFilter(QueryField("state.code"), WowJson.mapper.valueToTree("C"))),
                schema,
            )
            listOf(first, second, third).forEach { queries ->
                queries.binding(type).backend.countBounded(coded).count.assert().isEqualTo(DOCUMENTS.toLong())
            }
            // Past the wait of whatever claim those queries could have made: each document was indexed again once.
            delay(ElasticsearchRewrites.DEFAULT_CLAIM_WAIT + 1.seconds)
            rewrite().assert().isNull()
            writes().assert().isEqualTo(mapOf(2L to DOCUMENTS))
        }

    private companion object {
        const val PAGE = ElasticsearchPagedRewrite.DEFAULT_PAGE_SIZE

        /** A page, and part of the next. */
        const val DOCUMENTS = PAGE + 50

        /** How many documents a second: one page holds the next back for 16 seconds. */
        const val RATE = PAGE / 16
        const val POLLS_A_SECOND = 5
        val POLL = 200.milliseconds

        val DECLARATION: QuerySchemaDeclaration = querySchema {
            field("state.name") { types(QueryValueType.STRING) }
            field("state.code") { types(QueryValueType.STRING) }
        }
    }
}
