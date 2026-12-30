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
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * Deleting a concrete index (`<alias>--1`) while its earlier documents are indexed again must never have Elasticsearch
 * create `<alias>--1` once more, without its alias (#11672): neither a snapshot index nor an events index.
 */
class ElasticsearchRewriteRemovedIndexTest {
    private val client = ElasticsearchFixture.client
    private val indices = ElasticsearchIndices(client)
    private val alias = "it_rmvd_rw_" + UUID.randomUUID().toString().replace("-", "").take(SUFFIX)
    private val concrete = ElasticsearchIndices.concreteOf(alias)

    /** An index whose documents hold an `owner` it does not map yet, and the query that finds them once it does. */
    private class Layout(
        val kind: String,
        val format: Int,
        val definition: String,
        val payload: ElasticsearchPayload,
        val schema: LogicalQuerySchema,
        val document: String,
        val byOwner: Query,
    )

    private val owned =
        objectOf("owner" to QueryValueSchema(QueryValueKind.SCALAR, valueTypes = setOf(QueryValueType.STRING)))

    private fun objectOf(vararg properties: Pair<String, QueryValueSchema>) =
        QueryValueSchema(QueryValueKind.OBJECT, properties = properties.toMap())

    private fun byOwner(field: String): Query = Query.of { it.term { term -> term.field(field).value("alice") } }

    private suspend fun ensurePair(layout: Layout): ElasticsearchIndices.Ensured =
        indices.ensure(alias, layout.kind, layout.format, layout.definition, Ddl.AUTO)

    private suspend fun writeDocuments(layout: Layout) {
        val document = WowJson.mapper.readTree(layout.document) as ObjectNode
        val operations = (1..DOCUMENTS).map { n ->
            BulkOperation.of { op -> op.index<ObjectNode> { it.id("id-$n").document(document) } }
        }
        val request = BulkRequest.of {
            it.index(alias).requireAlias(true).refresh(Refresh.True).operations(operations)
        }
        client.bulk(request).awaitElasticsearch().errors().assert().isFalse()
    }

    private suspend fun found(layout: Layout): Long {
        client.indices().refresh { it.index(alias) }.awaitElasticsearch()
        return client.count { it.index(alias).query(layout.byOwner) }.awaitElasticsearch().count()
    }

    private suspend fun eventually(what: String, condition: suspend () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        while (!condition()) {
            check(start.elapsedNow() < TIMEOUT) { "[$alias] did not come to this in $TIMEOUT: $what." }
            delay(POLL)
        }
    }

    /** Deletes the index of [layout] while its documents are indexed again: it stays deleted, and is made again. */
    private suspend fun deleteWhileRewritten(layout: Layout) {
        ensurePair(layout).assert().isEqualTo(ElasticsearchIndices.Ensured.PRESENT)
        writeDocuments(layout)
        val time = TestTimeSource()
        val mappings = ElasticsearchStateMappings(
            client,
            ElasticsearchIndexMappingResolver(client),
            layout.payload,
            rewriteRate = REWRITE_RATE,
            timeSource = time,
            rewritePause = {},
        )
        mappings.manage(alias, layout.schema).created.assert().containsExactly("${layout.payload.path}.owner")
        eventually("some documents are indexed again, and not all") {
            found(layout) in 1L until DOCUMENTS.toLong()
        }

        client.indices().delete { it.index(concrete) }.awaitElasticsearch()

        // Longer than the rewrite had left at its rate: whatever wrote on would have made the index again.
        val deleted = TimeSource.Monotonic.markNow()
        while (deleted.elapsedNow() < OBSERVED) {
            indices.exists(concrete).assert().describedAs("[$concrete] is there again").isFalse()
            delay(POLL)
        }
        eventually("the deleted index owes no rewrite") {
            time += 10.seconds
            mappings.follow(alias)?.join()
            !mappings.owes(alias)
        }
        indices.exists(concrete).assert().isFalse()

        // As when its generation is raised, or a node starts again.
        ensurePair(layout).assert().isEqualTo(ElasticsearchIndices.Ensured.PRESENT)
    }

    @Test
    fun `a snapshot index deleted while its documents are indexed again stays deleted, and is made again (#11672)`():
        Unit = runBlocking {
        deleteWhileRewritten(
            Layout(
                ElasticsearchSnapshotIndex.KIND,
                ElasticsearchSnapshotIndex.FORMAT,
                ElasticsearchSnapshotIndex.DEFINITION,
                ElasticsearchPayload.Root(SnapshotFields.STATE),
                LogicalQuerySchema(objectOf(SnapshotFields.STATE to owned)),
                document = """{"aggregate_id":"a","tenant_id":"t","version":1,"state":{"owner":"alice"}}""",
                byOwner = byOwner("state.owner"),
            ),
        )
    }

    @Test
    fun `an events index deleted while its documents are indexed again stays deleted, and is made again (#11672)`():
        Unit = runBlocking {
        val events = QueryValueSchema(QueryValueKind.ARRAY, items = objectOf(EventFields.BODY to owned))
        deleteWhileRewritten(
            Layout(
                ElasticsearchEventIndex.KIND,
                ElasticsearchEventIndex.FORMAT,
                ElasticsearchEventIndex.DEFINITION,
                ElasticsearchPayload.EventBodies,
                LogicalQuerySchema(objectOf(EventStreamFields.EVENTS to events)),
                document = """{"aggregate_id":"a","tenant_id":"t","version":1,""" +
                    """"events":[{"name":"opened","revision":1,"body":{"owner":"alice"}}]}""",
                byOwner = Query.of {
                    it.nested { nested -> nested.path("events").query(byOwner("events.body.owner")) }
                },
            ),
        )
    }

    private companion object {
        const val SUFFIX = 8
        const val DOCUMENTS = 1_001
        const val REWRITE_RATE = 250
        val OBSERVED = 8.seconds
        val TIMEOUT = 30.seconds
        val POLL = 100.milliseconds
    }
}
