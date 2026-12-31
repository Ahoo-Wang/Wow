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

package me.ahoo.wow.query.memory

import me.ahoo.wow.query.tck.DatasetBoundarySpec
import me.ahoo.wow.query.tck.DatasetTable
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant

/** The reference answers every boundary of the shared table, none skipped; it keeps a date as the text a row holds. */
class InMemoryDatasetBoundaryTest : DatasetBoundarySpec() {
    private val storage = InMemoryDatasetStorage()

    override fun createDatasetBindings(): InMemoryDatasetStorage = storage

    override suspend fun createTable(table: DatasetTable): ObjectNode = storage.put(table.name, table.rows.map(::row))

    override fun dateValue(text: String): Any = text

    private fun row(values: Map<String, Any?>): ObjectNode = WowJson.mapper.createObjectNode().also { row ->
        values.forEach { (column, value) ->
            when (value) {
                null -> row.putNull(column)
                is String -> row.put(column, value)
                is Boolean -> row.put(column, value)
                is Long -> row.put(column, value)
                is Double -> row.put(column, value)
                is BigDecimal -> row.put(column, value)
                is Instant -> row.put(column, value.toString())
                is List<*> -> row.putArray(column).also { array -> value.forEach { array.add(it as String) } }
                else -> error("Unsupported TCK value [$value].")
            }
        }
    }
}
