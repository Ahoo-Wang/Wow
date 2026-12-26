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

import co.elastic.clients.transport.rest5_client.Rest5ClientOptions
import co.elastic.clients.transport.rest5_client.low_level.HttpAsyncResponseConsumerFactory.BasicAsyncResponseConsumerFactory
import co.elastic.clients.transport.rest5_client.low_level.RequestOptions
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * Queries whose answer is longer than the client takes, here [BUFFER] bytes in place of its 100 MiB: a list and a cursor
 * page read it in parts, and what cannot be split fails naming the limit.
 */
class ElasticsearchLargeAnswerTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val ids = (0 until SNAPSHOTS).map { "o%02d".format(it) }
    private val names = Projection(include = listOf(QueryField("aggregateId"), QueryField("state.name")))
    private val byId = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))

    @Test
    fun `a list whose first page is too large comes whole and in order`(): Unit = withSnapshots { backend, schema ->
        // The largest page asks for every match, and none of them fits: projected, whole, and bounded within one page.
        listOf(names to null, Projection() to null, names to SNAPSHOTS - 1).forEach { (projection, limit) ->
            val query = ListQuery(projection = projection, sort = byId, limit = limit)
            val rows = backend.list(QueryAdmission.Trusted.list(query, schema)).toList()
            rows.ids().assert().describedAs("$projection, $limit").isEqualTo(ids.take(limit ?: SNAPSHOTS))
            rows.map { it.path("state").path("name").stringValue() }.assert().isEqualTo(rows.ids())
        }
    }

    @Test
    fun `a cursor page that is too large comes whole, and the next one goes on after it`(): Unit =
        withSnapshots { backend, schema ->
            val first = backend.cursor(QueryAdmission.Trusted.cursor(cursor(size = 40), schema))
            first.list.ids().assert().isEqualTo(ids.take(40))
            val last = backend.cursor(QueryAdmission.Trusted.cursor(cursor(size = 40, first.nextCursor), schema))
            last.list.ids().assert().isEqualTo(ids.drop(40))
            last.nextCursor.assert().isNull()
        }

    @Test
    fun `an offset page or a record that is too large fails naming the limit, and not as an outage`(): Unit =
        withSnapshots { backend, schema ->
            val paged = PagedQuery(projection = names, sort = byId, pagination = Pagination(1, 40))
            assertThrows<QueryExecutionException> { backend.paged(QueryAdmission.Trusted.paged(paged, schema)) }
                .assertNames(BUFFER)
            val tiny = queries(SNAPSHOT_BYTES).binding(type).backend
            val few = QueryAdmission.Trusted.cursor(cursor(size = 3), schema)
            assertThrows<QueryExecutionException> { tiny.cursor(few) }.assertNames(SNAPSHOT_BYTES)
        }

    private fun cursor(size: Int, after: String? = null) =
        CursorQuery(projection = names, sort = byId, size = size, cursor = after)

    private fun List<ObjectNode>.ids(): List<String> = map { it.path("aggregateId").stringValue() }

    private fun QueryExecutionException.assertNames(limit: Int) {
        errorCode.assert().isEqualTo(QueryErrors.FAILED)
        message.assert().contains("ask for fewer records at a time", "buffer limit [$limit]")
    }

    /** The snapshot queries over a client that takes no answer of more than [buffer] bytes. */
    private fun queries(buffer: Int): ElasticsearchSnapshotQueries {
        val options = RequestOptions.DEFAULT.toBuilder()
            .setHttpAsyncResponseConsumerFactory(BasicAsyncResponseConsumerFactory(buffer)).build()
        val client = ElasticsearchFixture.client.withTransportOptions(Rest5ClientOptions(options, false))
        return ElasticsearchSnapshotQueries(client, ElasticsearchFixture.names)
    }

    private fun withSnapshots(test: suspend (QueryBackend, QueryModelSchema) -> Unit) = runBlocking {
        val store = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore
        store.createIndex(type.name)
        val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        val schema = DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
            queries.binding(type).storage,
        ).schema()
        store.saveAll(
            ids.map { id ->
                SnapshotRecord.of(
                    ref = type.ref("tenant", id),
                    version = 1,
                    schemaFingerprint = "it",
                    state = """{"name":"$id","note":"${"x".repeat(SNAPSHOT_BYTES)}"}""",
                    firstEventTime = 1,
                    lastEventTime = 1,
                )
            },
        )
        test(queries(BUFFER).binding(type).backend, schema)
    }

    private companion object {
        const val SNAPSHOTS = 60
        const val SNAPSHOT_BYTES = 4_096

        /** Room for 15 of the snapshots: neither for all of them nor for a cursor page of 40. */
        const val BUFFER = 64 * 1_024
    }
}
