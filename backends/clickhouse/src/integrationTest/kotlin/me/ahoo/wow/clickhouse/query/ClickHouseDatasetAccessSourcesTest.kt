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

import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.tck.DatasetAccessSourcesSpec
import me.ahoo.wow.query.tck.DatasetTable
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode

/** Multi-source governed dataset access TCK (`__access_*` wide-table plans) on ClickHouse. */
class ClickHouseDatasetAccessSourcesTest : DatasetAccessSourcesSpec() {
    override fun createDatasetBindings(): QueryBindings<QueryDataset> =
        ClickHouseDatasetBindings(ClickHouseContainers.client, ClickHouseDatasetOptions(ClickHouseContainers.DATABASE))

    override suspend fun createTable(table: DatasetTable): ObjectNode {
        ClickHouseContainers.load(table)
        return WowJson.mapper.createObjectNode().put("table", "${ClickHouseContainers.DATABASE}.${table.name}")
    }
}
