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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.client.PublicationField
import me.ahoo.wow.analytics.catalog.client.PublicationSemantic
import me.ahoo.wow.api.annotation.InternalWowApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

@OptIn(InternalWowApi::class)
class ClickHouseDatasetColumnsTest {
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "String|string|false",
            "LowCardinality(Nullable(String))|string|true",
            "FixedString(4)|string|false",
            "UUID|string|false",
            "Enum8('a' = 1)|string|false",
            "UInt64|integer|false",
            "Nullable(Int32)|integer|true",
            "Float64|decimal|false",
            "Decimal(18, 2)|decimal|false",
            "Bool|boolean|false",
        ],
    )
    fun `a scalar column should be declared as the backend reads it`(
        type: String,
        value: String,
        nullable: Boolean
    ) {
        ClickHouseDatasetColumns.servable(type).assert().isTrue()
        ClickHouseDatasetColumns.toField(type).assert()
            .isEqualTo(PublicationField(kind = "scalar", types = listOf(value), nullable = nullable))
    }

    @Test
    fun `dates should be text of a date, arrays of text arrays, and other types not served`() {
        val date = PublicationSemantic(type = DatasetColumnSemantic.TEMPORAL_DATE)
        listOf("DateTime64(3, 'UTC')", "Date32").forEach {
            val field = ClickHouseDatasetColumns.toField(it)
            field.types.assert().describedAs(it).containsExactly("string")
            field.semantic.assert().describedAs(it).isEqualTo(date)
        }
        ClickHouseDatasetColumns.toField("Array(LowCardinality(String))").assert().isEqualTo(
            PublicationField(kind = "array", items = PublicationField(kind = "scalar", types = listOf("string"))),
        )
        ClickHouseDatasetColumns.servable("Array(FixedString(2))").assert().isTrue()
        listOf("Map(String, String)", "Array(Int64)", "Tuple(a String)", "JSON").forEach {
            ClickHouseDatasetColumns.servable(it).assert().describedAs(it).isFalse()
            ClickHouseDatasetColumns.toField(it).assert().describedAs(it).isEqualTo(PublicationField())
        }
    }
}
