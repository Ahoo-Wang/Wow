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
import co.elastic.clients.elasticsearch.core.OpenPointInTimeRequest
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

/**
 * Verifies that an unbounded Elasticsearch stream keeps its point in time alive when the consumer takes longer than
 * the PIT keep-alive over a page (both suspending and blocking consumers), on a server configured with
 * `search.keep_alive_interval=1s` (#10758).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ElasticsearchPointInTimeRenewalIntegrationTest {
    private val container = WowContainers.newElasticsearch()
        .withEnv("search.keep_alive_interval", "1s")
    private lateinit var restClient: Rest5Client
    private lateinit var client: ElasticsearchAsyncClient
    private lateinit var store: ElasticsearchStore
    private val names = ElasticsearchNames()
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val indexName = names.snapshots(type.context, type.name)
    private lateinit var schema: QueryModelSchema
    private val expectedIds = (1..DOCUMENTS).map { "o$it" }

    @BeforeAll
    fun setup(): Unit = runBlocking {
        container.start()
        restClient = Rest5Client.builder(HttpHost.create("http://" + container.httpHostAddress)).build()
        client = ElasticsearchStore.client(restClient)
        val config = StoreConfig.of(
            name = "search",
            type = ElasticsearchStoreProvider.TYPE,
            ddl = Ddl.AUTO,
            options = mapOf(ElasticsearchStoreProvider.REFRESH.key to "immediate"),
            resources = StoreResources.of(mapOf("elasticsearch" to restClient)),
        )
        store = ElasticsearchStoreProvider().open(config) as ElasticsearchStore
        val snapshots = store.snapshots(type.context) as ElasticsearchSnapshotStore
        snapshots.createIndex(type.name)
        val queries = ElasticsearchSnapshotQueries(client, names)
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        schema = DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
            queries.binding(type).storage,
        ).schema()
        expectedIds.forEachIndexed { index, id ->
            snapshots.save(
                SnapshotRecord.of(
                    ref = type.ref("t1", id),
                    version = 1,
                    state = """{"name":"$id","amount":${index + 1}}""",
                    schemaFingerprint = "v1",
                    firstEventTime = 1_000L + index,
                    lastEventTime = 1_000L + index,
                ),
            )
        }
    }

    @AfterAll
    fun tearDown() {
        runCatching { restClient.close() }
        runCatching { container.stop() }
    }

    @Test
    fun `unbounded stream survives a consumer pause longer than PIT keep-alive while unrenewed control PIT expires`():
        Unit = runBlocking {
        // Control: an unrenewed 3s PIT opened before the stream must expire during the 6s pause,
        // proving search.keep_alive_interval=1s is active on the server.
        val controlPit = client.openPointInTime(
            OpenPointInTimeRequest.of { it.index(indexName).keepAlive { t -> t.time("3s") } },
        ).awaitElasticsearch().id()

        val backend = ElasticsearchQueryBackend(
            QueryModelRef.Snapshot(type),
            client,
            indexName,
            SnapshotDocuments,
            batchSize = 2,
            keepAlive = Duration.ofSeconds(3),
        )
        val admitted = QueryAdmission.Trusted.list(
            ListQuery(sort = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))),
            schema,
        )

        val received = mutableListOf<String>()
        backend.list(admitted).collect { record ->
            if (received.isEmpty()) delay(6_000L)
            received += record.path("aggregateId").stringValue()
        }
        received.assert().isEqualTo(expectedIds)

        // Confirm the unrenewed control PIT really expired on this server.
        val failure = assertThrows<ElasticsearchException> {
            client.search(
                SearchRequest.of {
                    it.size(0).pit { pit -> pit.id(controlPit).keepAlive { t -> t.time("3s") } }
                },
                ObjectNode::class.java,
            ).awaitElasticsearch()
        }
        val message = failure.error().rootCause().joinToString { "${it.type()}:${it.reason()}" } +
            " ${failure.message}"
        message.assert().contains("search_context_missing_exception")
    }

    @Test
    fun `unbounded stream survives a blocking consumer on a single-threaded runBlocking collector`(): Unit =
        runBlocking {
            val backend = ElasticsearchQueryBackend(
                QueryModelRef.Snapshot(type),
                client,
                indexName,
                SnapshotDocuments,
                batchSize = 2,
                keepAlive = Duration.ofSeconds(3),
            )
            val admitted = QueryAdmission.Trusted.list(
                ListQuery(sort = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))),
                schema,
            )

            val received = mutableListOf<String>()
            backend.list(admitted).collect { record ->
                if (received.isEmpty()) Thread.sleep(5_000L)
                received += record.path("aggregateId").stringValue()
            }
            received.assert().isEqualTo(expectedIds)
        }

    private companion object {
        const val DOCUMENTS = 5
        val SnapshotDocuments = object : ElasticsearchQueryDocuments {
            override val payload: String = ElasticsearchSnapshotDocuments.STATE
            override fun record(source: ObjectNode): ObjectNode = ElasticsearchSnapshotDocuments.record(source)
        }
    }
}
