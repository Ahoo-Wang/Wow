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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/** The order of an ANY, FIRST or LAST tie: the dataset's unique key (`id`, then `tenant_id`), or none without one. */
class ClickHouseTieOrderSqlTest {
    @Test
    fun `a tie should be ordered by the identity, the dataset's unique key`() {
        compile(identity = true).assert().contains(
            "argMinIfOrNull(`name`, tuple(`id`, `tenant_id`), isNotNull(`name`)) AS __m0",
            "argMinIfOrNull(`name`, tuple(`rank`, `id`, `tenant_id`), isNotNull(`name`) AND isNotNull(`rank`)) AS __m1",
            "argMaxIfOrNull(`name`, tuple(`rank`, `id`, `tenant_id`), isNotNull(`name`) AND isNotNull(`rank`)) AS __m2",
        )
    }

    @Test
    fun `a dataset without an identity should keep the store's ANY and order by the position alone`() {
        compile(identity = false).assert().contains(
            "anyOrNull(`name`) AS __m0",
            "argMinIfOrNull(`name`, `rank`, isNotNull(`name`) AND isNotNull(`rank`)) AS __m1",
            "argMaxIfOrNull(`name`, `rank`, isNotNull(`name`) AND isNotNull(`rank`)) AS __m2",
        )
    }

    @Test
    fun `a UUID identity should order a tie by its text, as its field compares it`() {
        // ClickHouse orders a UUID by its second half; the field, a STRING, by its characters.
        compile(identity = true, table = table("UUID")).assert().contains(
            "argMinIfOrNull(`name`, tuple(toString(`id`), `tenant_id`), isNotNull(`name`)) AS __m0",
            "argMinIfOrNull(`name`, tuple(`rank`, toString(`id`), `tenant_id`), isNotNull(`name`) AND isNotNull(`rank`)) AS __m1",
            "argMaxIfOrNull(`name`, tuple(`rank`, toString(`id`), `tenant_id`), isNotNull(`name`) AND isNotNull(`rank`)) AS __m2",
        )
    }

    @Test
    fun `an Enum position should order FIRST and LAST by its label, as its field compares it`() {
        // ClickHouse orders an Enum by its number; the field, a STRING, by its label.
        val table = table("String", rankType = "Enum8('Zebra' = 1, 'Alpha' = 2)")
        compile(identity = true, table = table, rankType = QueryValueType.STRING).assert().contains(
            "argMinIfOrNull(`name`, tuple(toString(`rank`), `id`, `tenant_id`), isNotNull(`name`) AND isNotNull(`rank`)) AS __m1",
            "argMaxIfOrNull(`name`, tuple(toString(`rank`), `id`, `tenant_id`), isNotNull(`name`) AND isNotNull(`rank`)) AS __m2",
        )
    }

    private fun compile(
        identity: Boolean,
        table: ClickHouseTable = TABLE,
        rankType: QueryValueType = QueryValueType.INTEGER,
    ): String {
        val dataset = dataset(identity, rankType)
        val schema = ClickHouseQueryFixtures.schema(
            ClickHouseQueryFixtures.adapter(dataset, ClickHouseDatasetStorage("bi", "ranks")) { table },
            dataset,
        )
        val rank = QueryField("rank")
        val query = AggregationQuery(
            metrics = listOf(
                AggregationMetric.Any(NAME, "any"),
                AggregationMetric.First(NAME, "first", orderBy = rank),
                AggregationMetric.Last(NAME, "last", orderBy = rank),
            ),
        )
        val admitted = QueryAdmission.Trusted.aggregate(query, schema)
        return ClickHouseAggregationCompiler(admitted, table, table.qualifiedName).compile(GroupWindow.All).sql
    }

    private companion object {
        val NAME = QueryField("name")

        val TABLE = table("String")

        fun table(idType: String, rankType: String = "Nullable(Int32)") = ClickHouseTable(
            "bi",
            "ranks",
            "MergeTree",
            listOf(
                ClickHouseColumn("id", idType),
                ClickHouseColumn("tenant_id", "String"),
                ClickHouseColumn("name", "Nullable(String)"),
                ClickHouseColumn("rank", rankType),
            ),
        )

        fun dataset(identity: Boolean, rankType: QueryValueType): QueryDataset =
            QueryDataset.of(AggregateType("bi", "ranks")) {
                tenant("tenant_id")
                if (identity) identity("id")
                storage(WowJson.mapper.createObjectNode().put("table", "bi.ranks"))
                listOf("id", "tenant_id").forEach {
                    field(it) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
                field("name") { types(QueryValueType.STRING) }
                field("rank") { types(rankType) }
            }
    }
}
