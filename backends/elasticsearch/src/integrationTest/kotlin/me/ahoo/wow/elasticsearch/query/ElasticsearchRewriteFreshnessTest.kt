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
import co.elastic.clients.elasticsearch.core.UpdateByQueryRequest
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.events.EventQueryGateways
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Verifies #10373 end-to-end against live Elasticsearch for both snapshot and events indices:
 * - While a newly mapped field owes a rewrite (held back as in `ElasticsearchMappingRewriteTest`), queries by that
 *   field miss earlier documents and report `rebuilding` (`FreshnessSignal.REBUILDING`), as do queries not naming the
 *   field, from the very first query after schema load.
 * - A second store under `ddl: validate` (and a third under `ddl: none`) never starts a rewrite, reports `rebuilding`
 *   while `_meta.wow_rewrite` stands, and stops reporting `rebuilding` after its background mapping check once the
 *   rewrite has ended.
 */
class ElasticsearchRewriteFreshnessTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")

    @Test
    fun `snapshot index reports rebuilding while a newly mapped field rewrites, under auto, validate and none (#10373)`():
        Unit = runBlocking {
        val index = ElasticsearchFixture.names.snapshots(type.context, type.name)
        seedSnapshot(index)
        verifyRewriteFreshnessLifecycle(
            index = index,
            byNewField = EqualFilter(QueryField("state.title"), "Earlier"),
            openGateway = { client, ddl, time -> snapshotGateway(client, ddl, time) },
        )
    }

    @Test
    fun `events index reports rebuilding while a newly mapped field rewrites, under auto, validate and none (#10373)`():
        Unit = runBlocking {
        val index = ElasticsearchFixture.names.events(type.context, type.name)
        seedEventStream(index)
        verifyRewriteFreshnessLifecycle(
            index = index,
            byNewField = ElementMatchFilter(
                QueryField(EventStreamFields.EVENTS),
                EqualFilter(QueryField("body.note"), "Earlier"),
            ),
            openGateway = { client, ddl, time -> eventsGateway(client, ddl, time) },
        )
    }

    private suspend fun verifyRewriteFreshnessLifecycle(
        index: String,
        byNewField: FilterExpression,
        openGateway: (ElasticsearchAsyncClient, Ddl, TestTimeSource) -> QueryGateway,
    ) {
        val autoTime = TestTimeSource()
        val autoGateway = openGateway(heldBackClient(), Ddl.AUTO, autoTime)

        // Very first query maps the new field, holds back the rewrite, misses "early", and reports rebuilding.
        queryWithFreshness(autoGateway, byNewField).assert().isEqualTo(emptyList<String>() to ReadFreshness.REBUILDING)
        queryWithFreshness(autoGateway, MatchAllFilter).assert().isEqualTo(listOf("early") to ReadFreshness.REBUILDING)

        // Second store under ddl: validate and third under ddl: none observe _meta without rewriting.
        val validateClient = spyk(ElasticsearchFixture.client)
        val validateTime = TestTimeSource()
        val validateGateway = openGateway(validateClient, Ddl.VALIDATE, validateTime)
        val noneClient = spyk(ElasticsearchFixture.client)
        val noneTime = TestTimeSource()
        val noneGateway = openGateway(noneClient, Ddl.NONE, noneTime)

        queryWithFreshness(validateGateway, byNewField).assert()
            .isEqualTo(emptyList<String>() to ReadFreshness.REBUILDING)
        queryWithFreshness(noneGateway, byNewField).assert()
            .isEqualTo(emptyList<String>() to ReadFreshness.REBUILDING)
        verify(exactly = 0) { validateClient.updateByQuery(any<UpdateByQueryRequest>()) }
        verify(exactly = 0) { noneClient.updateByQuery(any<UpdateByQueryRequest>()) }

        // Let the auto store run and finish the rewrite: document is found and rebuilding clears.
        waitUntilCleared(autoGateway, byNewField, autoTime, index).assert()
            .isEqualTo(listOf("early") to ReadFreshness.CURRENT)

        // validate and none still report rebuilding before 10s elapses, then clear after background re-read.
        queryWithFreshness(validateGateway, byNewField).assert()
            .isEqualTo(listOf("early") to ReadFreshness.REBUILDING)
        queryWithFreshness(noneGateway, byNewField).assert()
            .isEqualTo(listOf("early") to ReadFreshness.REBUILDING)

        waitUntilCleared(validateGateway, byNewField, validateTime, index).assert()
            .isEqualTo(listOf("early") to ReadFreshness.CURRENT)
        waitUntilCleared(noneGateway, byNewField, noneTime, index).assert()
            .isEqualTo(listOf("early") to ReadFreshness.CURRENT)
        verify(exactly = 0) { validateClient.updateByQuery(any<UpdateByQueryRequest>()) }
        verify(exactly = 0) { noneClient.updateByQuery(any<UpdateByQueryRequest>()) }
    }

    private suspend fun seedSnapshot(index: String) {
        val snapshotStore = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore
        snapshotStore.prepare(type)
        snapshotStore.save(
            SnapshotRecord.of(
                ref = type.ref("tenant", "early"),
                version = 1,
                schemaFingerprint = "v1",
                state = """{"title":"Earlier"}""",
                firstEventTime = 1,
                lastEventTime = 1,
            ),
        ).written.assert().isTrue()
        ElasticsearchFixture.client.indices().refresh { it.index(index) }.get()
    }

    private suspend fun seedEventStream(index: String) {
        val sink = ElasticsearchEventSinks.of(ElasticsearchFixture.store()).sinkOf(type.context, type.name)
        sink.prepare()
        sink.write(
            listOf(
                StateEventRecord(
                    ref = type.ref("tenant", "early"),
                    version = 1,
                    commandId = "c-1",
                    requestId = "r-1",
                    commandType = "${type.context}.${type.name}.Tag",
                    commitTime = 1,
                    events = listOf(
                        StateEventPayload(
                            "${type.context}.${type.name}.Tagged",
                            1,
                            WowJson.mapper.readTree("""{"note":"Earlier"}"""),
                        ),
                    ),
                ),
            ),
        )
        ElasticsearchFixture.client.indices().refresh { it.index(index) }.get()
    }

    private fun snapshotGateway(client: ElasticsearchAsyncClient, ddl: Ddl, time: TestTimeSource): QueryGateway {
        val queries = ElasticsearchSnapshotQueries(
            client,
            ElasticsearchFixture.names,
            indexDdl = ddl,
            rewriteRate = -1,
            timeSource = time,
            rewritePause = {},
        )
        val declaration = querySchema { field("state.title") { types(QueryValueType.STRING) } }
        val context = QuerySchemaContext(type, QueryModel.SNAPSHOT)
        val binding = queries.binding(type)
        val provider = DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            binding.storage,
        )
        return DefaultQueryGateway(
            aggregateType = type,
            backend = binding.backend,
            schemaProvider = provider,
            freshness = { FreshnessSignal.CURRENT },
        )
    }

    private fun eventsGateway(client: ElasticsearchAsyncClient, ddl: Ddl, time: TestTimeSource): QueryGateway {
        val queries = ElasticsearchEventQueries(
            client,
            ElasticsearchFixture.names,
            indexDdl = ddl,
            rewriteRate = -1,
            timeSource = time,
            rewritePause = {},
        )
        val binding = queries.binding(type)
        val provider = QueryModelCompiler.of(events = EventsQuerySchemas(eventsManifest()))
            .compile(QuerySchemaContext(type, QueryModel.EVENTS), binding.storage)
        return EventQueryGateways.create(
            aggregateType = type,
            backend = binding.backend,
            schemaProvider = provider,
            freshness = { FreshnessSignal.CURRENT },
        )
    }

    private fun eventsManifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest("#/\$defs/t.State"),
                        events = listOf(EventManifest("Tagged", schema = "#/\$defs/t.Tagged")),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "t.State" to mapOf("type" to "object"),
            "t.Tagged" to mapOf(
                "type" to "object",
                "properties" to mapOf("note" to mapOf("type" to "string")),
            ),
        ),
    )

    private fun heldBackClient(): ElasticsearchAsyncClient {
        val spy = spyk(ElasticsearchFixture.client)
        every { spy.updateByQuery(any<UpdateByQueryRequest>()) } returns
            CompletableFuture.failedFuture(IOException("held back")) andThenAnswer { callOriginal() }
        return spy
    }

    private suspend fun queryWithFreshness(
        gateway: QueryGateway,
        filter: FilterExpression,
    ): Pair<List<String>, ReadFreshness> {
        val tracker = RebuildingTracker()
        val result = withContext(tracker) {
            gateway.listResult(ListQuery(filter), QueryCaller.IN_PROCESS)
        }
        val ids = result.list.map { it.path("aggregateId").stringValue() }
        val freshness = checkNotNull(tracker.signal).freshness
        return ids to freshness
    }

    private suspend fun waitUntilCleared(
        gateway: QueryGateway,
        filter: FilterExpression,
        time: TestTimeSource,
        index: String,
    ): Pair<List<String>, ReadFreshness> {
        var last = queryWithFreshness(gateway, filter)
        repeat(MAX_LOOKS) {
            if (last.second == ReadFreshness.CURRENT && last.first.isNotEmpty()) return last
            time += 10.seconds
            ElasticsearchFixture.client.indices().refresh { it.index(index) }.get()
            last = queryWithFreshness(gateway, filter)
            if (last.second == ReadFreshness.CURRENT && last.first.isNotEmpty()) return last
            delay(LOOK_PAUSE)
        }
        return last
    }

    private companion object {
        const val MAX_LOOKS = 200
        val LOOK_PAUSE = 50.milliseconds
    }
}
