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

package me.ahoo.wow.query.read

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An in-process dataset's [RowQueries] resolves its gateway and visibility per query (#8972): a handle kept across a
 * replacement, unavailability, removal, or visibility change reads as the dataset is when each query starts, while a
 * single query reads one version throughout.
 */
@OptIn(ExperimentalWowApi::class)
class InProcessDatasetChangesTest {
    private val datasetType = AggregateType("shop", "sales")
    private val datasetName = DatasetName.of("shop", "sales")
    private val caller = Caller.of(tenantId = "acme", scope = Scope("bob"), subject = "bob")
    private val admin = Caller.of(tenantId = "other", scope = Scope("admin"), subject = "admin", crossScope = true)
    private val target = TargetScope.of("acme", Scope("bob"))

    private class Fixture(
        val rows: InMemoryDatasetStorage,
        val datasets: QueryDatasets,
        val visible: AtomicBoolean,
        val api: InProcessQueryApi,
    ) {
        fun dataset(table: String): QueryDataset = QueryDataset.of(AggregateType("shop", "sales")) {
            tenant("tenant_id")
            owner("owner_id")
            identity("row_id")
            storage(InMemoryDatasetStorage.binding(table))
            listOf("row_id", "tenant_id", "owner_id", "version").forEach { field(it) { types(QueryValueType.STRING) } }
            field("total") { types(QueryValueType.INTEGER) }
        }
    }

    private fun fixture(chunkSize: Int = 100): Fixture {
        val rows = InMemoryDatasetStorage()
        rows.put(
            "t1",
            listOf(
                row("r-1", "t1", 10),
                row("r-2", "t1", 20),
            ),
        )
        rows.put(
            "t2",
            listOf(
                row("r-3", "t2", 99),
            ),
        )
        val initial = QueryDataset.of(datasetType) {
            tenant("tenant_id")
            owner("owner_id")
            identity("row_id")
            storage(InMemoryDatasetStorage.binding("t1"))
            listOf("row_id", "tenant_id", "owner_id", "version").forEach { field(it) { types(QueryValueType.STRING) } }
            field("total") { types(QueryValueType.INTEGER) }
        }
        val datasets = QueryDatasets(listOf(initial))
        val visible = AtomicBoolean(true)
        val engine = QueryEngine.Builder(Manifest())
            .datasets(datasets, rows)
            .datasetVisibility(DatasetVisibility { _, _ -> visible.get() })
            .build()
        val api = InProcessQueryApi(engine, ReadModels(emptyList()), chunkSize = chunkSize)
        return Fixture(rows, datasets, visible, api)
    }

    private fun row(id: String, version: String, total: Int): ObjectNode =
        WowJson.mapper.readTree(
            """{"row_id":"$id","tenant_id":"acme","owner_id":"bob","version":"$version","total":$total}""",
        ) as ObjectNode

    private fun handlesOf(api: InProcessQueryApi): List<Pair<String, RowQueries<ObjectNode>>> = listOf(
        "trusted" to api.trusted().datasets(datasetName, ObjectNode::class.java),
        "caller" to api.of(caller).datasets(datasetName, ObjectNode::class.java),
        "targeted" to api.of(admin, target).datasets(datasetName, ObjectNode::class.java),
    )

    @Test
    fun `kept dataset RowQueries follows replace across trusted, caller and targeted queries`(): Unit = runBlocking {
        val fixture = fixture()
        val kept = handlesOf(fixture.api)

        // Flows created before the replacement also resolve when collected.
        val deferredLists = kept.map { (label, queries) -> label to queries.list(ListQuery(MatchAllFilter)) }
        val deferredStreams = kept.map { (label, queries) -> label to queries.stream(ListQuery(MatchAllFilter)) }
        val deferredAggs = kept.map { (label, queries) ->
            label to queries.aggregate(
                AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))),
                Map::class.java,
            )
        }

        kept.forEach { (_, queries) ->
            queries.count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(2L)
        }

        fixture.datasets.replace(fixture.dataset("t2"))

        kept.forEach { (_, queries) ->
            queries.single(SingleQuery(MatchAllFilter))!!["version"].asString().assert().isEqualTo("t2")
            queries.list(ListQuery(MatchAllFilter)).toList().map { it["version"].asString() }
                .assert().containsExactly("t2")
            queries.stream(ListQuery(MatchAllFilter)).toList().map { it.row["version"].asString() }
                .assert().containsExactly("t2")
            queries.paged(PagedQuery(MatchAllFilter)).list.map { it["version"].asString() }
                .assert().containsExactly("t2")
            queries.cursor(CursorQuery(MatchAllFilter)).list.map { it["version"].asString() }
                .assert().containsExactly("t2")
            queries.count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(1L)
            queries.aggregate(
                AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))),
                Map::class.java,
            ).toList().single()["n"].assert().isEqualTo(1L)
        }
        deferredLists.forEach { (_, flow) ->
            flow.toList().map { it["version"].asString() }.assert().containsExactly("t2")
        }
        deferredStreams.forEach { (_, flow) ->
            flow.toList().map { it.row["version"].asString() }.assert().containsExactly("t2")
        }
        deferredAggs.forEach { (_, flow) ->
            flow.toList().single()["n"].assert().isEqualTo(1L)
        }
    }

    @Test
    fun `kept dataset RowQueries refuses queries once the dataset becomes unavailable`(): Unit = runBlocking {
        val fixture = fixture()
        val kept = handlesOf(fixture.api)

        fixture.datasets.replace(fixture.dataset("t1").withUnavailable("needs revision"))

        kept.forEach { (_, queries) ->
            listOf<suspend () -> Unit>(
                { queries.single(SingleQuery(MatchAllFilter)) },
                { queries.list(ListQuery(MatchAllFilter)).toList() },
                { queries.paged(PagedQuery(MatchAllFilter)) },
                { queries.cursor(CursorQuery(MatchAllFilter)) },
                { queries.count(CountQuery(MatchAllFilter)) },
                {
                    queries.aggregate(
                        AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))),
                        Map::class.java,
                    ).toList()
                },
            ).forEach { run ->
                val refused = assertThrows<WowProblemException> { run() }
                refused.code.assert().isEqualTo(QueryErrors.DATASET_UNAVAILABLE)
                refused.message.assert().contains("needs revision")
            }
        }
    }

    @Test
    fun `kept dataset RowQueries refuses queries once the dataset is removed`(): Unit = runBlocking {
        val fixture = fixture()
        val kept = handlesOf(fixture.api)

        fixture.datasets.remove(datasetType).assert().isTrue()

        kept.forEach { (_, queries) ->
            listOf<suspend () -> Unit>(
                { queries.single(SingleQuery(MatchAllFilter)) },
                { queries.list(ListQuery(MatchAllFilter)).toList() },
                { queries.stream(ListQuery(MatchAllFilter)).toList() },
                { queries.paged(PagedQuery(MatchAllFilter)) },
                { queries.cursor(CursorQuery(MatchAllFilter)) },
                { queries.count(CountQuery(MatchAllFilter)) },
                {
                    queries.aggregate(
                        AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))),
                        Map::class.java,
                    ).toList()
                },
            ).forEach { run ->
                assertThrows<IllegalArgumentException> { run() }.message.assert().contains("No dataset")
            }
        }
    }

    @Test
    fun `kept dataset RowQueries rechecks datasetVisibility per query`(): Unit = runBlocking {
        val fixture = fixture()
        val kept = handlesOf(fixture.api)

        fixture.visible.set(false)

        kept.forEach { (_, queries) ->
            assertThrows<IllegalArgumentException> { queries.count(CountQuery(MatchAllFilter)) }
                .message.assert().contains("No dataset")
            assertThrows<IllegalArgumentException> { queries.list(ListQuery(MatchAllFilter)).toList() }
                .message.assert().contains("No dataset")
        }

        // Restoring visibility allows subsequent queries on the same handle again.
        fixture.visible.set(true)
        kept.forEach { (_, queries) ->
            queries.count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(2L)
        }
    }

    @Test
    fun `a single stream reads one dataset version throughout a concurrent replacement`(): Unit = runBlocking {
        val fixture = fixture(chunkSize = 1)
        val queries = fixture.api.trusted().datasets(datasetName, ObjectNode::class.java)
        val seen = mutableListOf<String>()
        queries.stream(ListQuery(MatchAllFilter)).collect { positioned ->
            seen += "${positioned.row["version"].asString()}:${positioned.row["row_id"].asString()}"
            if (seen.size == 1) {
                fixture.datasets.replace(fixture.dataset("t2"))
            }
        }
        seen.assert().containsExactly("t1:r-1", "t1:r-2")
        queries.list(ListQuery(MatchAllFilter)).toList().map { it["version"].asString() }
            .assert().containsExactly("t2")
    }
}
