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

package me.ahoo.wow.query.tck
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi

/** A column of a TCK dataset table, in storage-neutral terms; each backend maps it to a native type. */
@WowSpi
@Poko
class DatasetColumn @InternalWowApi constructor(val name: String, val type: Type, val nullable: Boolean = false) {
    /**
     * A date column stores instants and is declared with the `TEMPORAL_DATE` semantic (a string at the query
     * interface). A backend whose arrays cannot be null stores a null string array as an empty array.
     *
     * A `FLOAT` column holds 64-bit floats and a `FLOAT32` one 32-bit floats, each a `Double` in the rows; a storage
     * without a 32-bit float stores both alike.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Type { STRING, INTEGER, FLOAT, FLOAT32, DECIMAL, BOOLEAN, DATE, STRING_ARRAY }

    companion object {
        /** A [DatasetColumn] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(name: String, type: Type, nullable: Boolean = false): DatasetColumn = DatasetColumn(name, type, nullable)
    }
}

/**
 * A table the spec loads: its columns and rows, each value a `String`, `Long`, `Double` (a `NaN` and the infinities
 * included), `BigDecimal`, `Boolean`, `Instant` (`Instant.MAX` and `Instant.MIN` standing for positive and negative
 * infinity when the backend sets [DatasetQueryFixtures.storesInfiniteTimes]), a `List` of strings or `null` as its
 * column's type says. A row without a column's key leaves the value missing; a table stores it as its storage stores
 * a missing value (NULL, or an empty array).
 */
@WowSpi
@Poko
class DatasetTable @InternalWowApi constructor(
    val name: String,
    val columns: List<DatasetColumn>,
    val rows: List<Map<String, Any?>>
) {
    companion object {
        /** A [DatasetTable] of the given values. */
        @JvmStatic
        fun of(
            name: String,
            columns: List<DatasetColumn>,
            rows: List<Map<String, Any?>>,
        ): DatasetTable = DatasetTable(name, columns, rows)
    }
}
