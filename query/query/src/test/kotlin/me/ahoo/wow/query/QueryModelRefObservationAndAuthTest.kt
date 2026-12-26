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

package me.ahoo.wow.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.AccessFixtures
import me.ahoo.wow.query.policy.AccessFixtures.MANIFEST
import me.ahoo.wow.query.policy.AccessFixtures.NOTE
import me.ahoo.wow.query.policy.AccessFixtures.caller
import me.ahoo.wow.query.policy.AccessFixtures.record
import me.ahoo.wow.query.policy.AccessFixtures.state
import me.ahoo.wow.query.policy.AccessFixtures.stream
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.Observation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Verifies the exact [QueryModelRef] delivered to [ReadAuthorizer] and [QueryObserver] (including `start`,
 * `onComplete`, `onError`, and non-null [QueryAudit.ref]) across snapshot, events, dataset, state read, trace,
 * descriptor, and pre-schema refusals in process.
 */
class QueryModelRefObservationAndAuthTest {
    private val salesName = DatasetName.of("analytics", "sales")
    private val snapshotRef = QueryModelRef.Snapshot(NOTE)
    private val eventsRef = QueryModelRef.Events(NOTE)
    private val datasetRef = QueryModelRef.Dataset(salesName)

    private val note = record(NOTE, "n-1", owner = "alice")
    private val snapshotStorage = InMemoryQueryStorage().apply { save(note) }
    private val eventStorage = InMemoryEventQueryStorage({ type ->
        listOf(stream(NOTE, "n-1", emptyMap(), owner = "alice")).filter { it.ref.type == type }
    })
    private val datasetStorage = InMemoryDatasetStorage().apply {
        put(
            "sales",
            listOf(
                WowJson.mapper.createObjectNode()
                    .put("id", "s-1")
                    .put("tenant_id", "acme")
                    .put("owner_id", "alice"),
            ),
        )
    }
    private val salesDataset = QueryDataset.of(salesName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("sales"))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    @Test
    @Suppress("LongMethod")
    fun `authorizer and observer receive exact QueryModelRef across all in-process models and operations`(): Unit =
        runBlocking {
            val authorized = mutableListOf<ReadAction>()
            val started = mutableListOf<Pair<QueryModelRef, QueryType>>()
            val completed = mutableListOf<Pair<QueryModelRef, QueryType>>()
            val errored = mutableListOf<Pair<QueryModelRef, QueryType>>()
            val audited = mutableListOf<QueryAudit>()

            val authorizer = ReadAuthorizer { _, read ->
                authorized += read
                Authorization.Allowed
            }
            val observer = object : QueryObserver {
                override val audits: Boolean = true

                override fun start(ref: QueryModelRef, queryType: QueryType): Observation {
                    started += ref to queryType
                    return Observation.NONE
                }

                override fun onComplete(ref: QueryModelRef, queryType: QueryType) {
                    completed += ref to queryType
                }

                override fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) {
                    errored += ref to queryType
                }

                override fun onAudit(audit: QueryAudit) {
                    audited += audit
                }
            }

            val engine = QueryEngine.Builder(MANIFEST)
                .snapshots(snapshotStorage)
                .events(eventStorage)
                .datasets(QueryDatasets(listOf(salesDataset)), datasetStorage)
                .accessPolicies(listOf(AccessFixtures.documents), AccessFixtures::aggregatesOf)
                .readAuthorizers(listOf(authorizer))
                .observers(listOf(observer))
                .build()

            val reader = caller("alice")
            val httpReader = QueryCaller(reader.caller, entry = QueryEntry.HTTP)
            val list = ListQuery(MatchAllFilter, limit = 10)

            // 1. Snapshot query
            engine.snapshots(NOTE)!!.list(list, reader).toList().assert().hasSize(1)
            // 2. Events query
            engine.events(NOTE)!!.list(list, reader).toList().assert().hasSize(1)
            // 3. Dataset query
            engine.datasets[salesName]!!.list(list, reader).toList().assert().hasSize(1)
            // 4. State read
            engine.reads.observed(NOTE, StateRead.LATEST, reader) {
                engine.reads.read(reader, { state(note) }, { it })
            }
            // 5. Trace: authorizer sees Snapshot(NOTE), observer & audit see Events(NOTE)
            engine.reads.observed(NOTE, StateRead.TRACE, reader) {
                engine.reads.read(reader, { state(note) }, { it })
            }
            // 6. Descriptors: authorizer sees DESCRIBE on each ref; observer never sees DESCRIBE
            engine.snapshots(NOTE)!!.describe(QueryEntry.HTTP, httpReader).fields.assert().isNotEmpty()
            engine.events(NOTE)!!.describe(QueryEntry.HTTP, httpReader).fields.assert().isNotEmpty()
            engine.datasets[salesName]!!.describe(QueryEntry.HTTP, httpReader).fields.assert().isNotEmpty()

            authorized.map { it.ref to it.operation }.assert().containsExactly(
                snapshotRef to QueryType.LIST,
                eventsRef to QueryType.LIST,
                datasetRef to QueryType.LIST,
                snapshotRef to QueryType.STATE,
                snapshotRef to QueryType.TRACE,
                snapshotRef to QueryType.DESCRIBE,
                eventsRef to QueryType.DESCRIBE,
                datasetRef to QueryType.DESCRIBE,
            )

            val expectedObserved = listOf(
                snapshotRef to QueryType.LIST,
                eventsRef to QueryType.LIST,
                datasetRef to QueryType.LIST,
                snapshotRef to QueryType.STATE,
                eventsRef to QueryType.TRACE,
            )
            started.assert().containsExactlyElementsOf(expectedObserved)
            completed.assert().containsExactlyElementsOf(expectedObserved)
            errored.assert().isEmpty()
            audited.map { it.ref to it.queryType }.assert().containsExactlyElementsOf(expectedObserved)

            // 7. Pre-schema budget refusal keeps non-null QueryAudit.ref with null modelVersion
            val tooLarge = ListQuery(MatchAllFilter, limit = QueryBudget.HTTP_DEFAULT.maxListSize + 1)
            assertThrows<QueryRequestException> { engine.snapshots(NOTE)!!.list(tooLarge, httpReader).toList() }
            assertThrows<QueryRequestException> { engine.events(NOTE)!!.list(tooLarge, httpReader).toList() }
            assertThrows<QueryRequestException> { engine.datasets[salesName]!!.list(tooLarge, httpReader).toList() }

            errored.assert().containsExactly(
                snapshotRef to QueryType.LIST,
                eventsRef to QueryType.LIST,
                datasetRef to QueryType.LIST,
            )
            val preSchemaAudits = audited.takeLast(3)
            preSchemaAudits.map { it.ref }.assert().containsExactly(snapshotRef, eventsRef, datasetRef)
            preSchemaAudits.forEach { audit ->
                audit.modelVersion.assert().isNull()
                audit.outcome.assert().isEqualTo(QueryAudit.Outcome.ERROR)
            }
        }
}
