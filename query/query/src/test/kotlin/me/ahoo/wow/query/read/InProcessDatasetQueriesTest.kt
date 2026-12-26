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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.datasetName
import me.ahoo.wow.query.dataset.get
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

class InProcessDatasetQueriesTest {
    data class SalesRow(
        val id: String = "",
        val tenantId: String = "",
        val region: String = "",
        val total: Long = 0L,
    )

    private val salesName = DatasetName.of("shop", "sales")

    private fun fixture(): Pair<QueryEngine, InProcessQueryApi> {
        val dataset = QueryDataset.of(salesName) {
            tenant("tenantId")
            identity("id")
            title("Sales")
            storage(InMemoryDatasetStorage.binding("shop.sales"))
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
            field("region") { types(QueryValueType.STRING) }
            field("total") { types(QueryValueType.INTEGER) }
        }
        val storage = InMemoryDatasetStorage()
        storage.put(
            "shop.sales",
            listOf(
                WowJson.mapper.valueToTree(SalesRow("s-1", "t-1", "west", 100L)) as ObjectNode,
                WowJson.mapper.valueToTree(SalesRow("s-2", "t-2", "east", 200L)) as ObjectNode,
            ),
        )
        val engine = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), storage)
            .crossTenant(true)
            .build()
        return engine to InProcessQueryApi(engine, ReadModels.NONE)
    }

    @Test
    fun `QueryDataset, profile, and gateways expose and index by DatasetName`() {
        val (engine, _) = fixture()
        val gateway = checkNotNull(engine.datasets[salesName])
        gateway.datasetName.assert().isEqualTo(salesName)
        gateway.dataset.datasetName.assert().isEqualTo(salesName)
        gateway.dataset.profile.datasetName.assert().isEqualTo(salesName)
        engine.datasets[DatasetName.of("shop", "missing")].assert().isNull()

        val parsed = QueryDataset.parse(
            DatasetName.of("shop", "parsed_sales"),
            """
            {
              "scope": { "tenant": "tenantId" },
              "identity": "id",
              "fields": {
                "id": { "types": ["string"] },
                "tenantId": { "types": ["string"] }
              }
            }
            """.trimIndent(),
        )
        parsed.datasetName.assert().isEqualTo(DatasetName.of("shop", "parsed_sales"))
    }

    @Test
    fun `InProcessQueryApi returns DatasetQueries with name and dynamic across scoped, targeted, and trusted entries`(): Unit =
        runTest {
            val (_, api) = fixture()
            val caller = Caller.of(tenantId = "t-1", tenantLevel = true)
            val admin = Caller.of(tenantId = "t-1", crossScope = true)

            val scoped: DatasetQueries<SalesRow> = api.of(caller).datasets(salesName)
            scoped.name.assert().isEqualTo(salesName)
            scoped.list(ListQuery(MatchAllFilter)).toList().map { it.id }.assert().containsExactly("s-1")

            val dynamicScoped: DatasetQueries<ObjectNode> = scoped.dynamic()
            dynamicScoped.name.assert().isEqualTo(salesName)
            val projected = dynamicScoped.list(
                ListQuery(MatchAllFilter, projection = Projection(include = listOf(QueryField("region")))),
            ).toList()
            projected.map { it.get("region").stringValue() }.assert().containsExactly("west")

            val targeted: DatasetQueries<SalesRow> = api.of(admin, TargetScope.of("t-2")).datasets(salesName)
            targeted.name.assert().isEqualTo(salesName)
            targeted.list(ListQuery(MatchAllFilter)).toList().map { it.id }.assert().containsExactly("s-2")
            targeted.dynamic<ObjectNode>().name.assert().isEqualTo(salesName)

            val trusted: DatasetQueries<SalesRow> = api.trusted().datasets(salesName)
            trusted.name.assert().isEqualTo(salesName)
            trusted.list(ListQuery(MatchAllFilter)).toList().map { it.id }.assert()
                .containsExactlyInAnyOrder("s-1", "s-2")
        }
}
