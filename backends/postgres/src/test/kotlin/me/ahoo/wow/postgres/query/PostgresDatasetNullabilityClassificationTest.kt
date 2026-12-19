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

package me.ahoo.wow.postgres.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * What `pg_catalog` proves about a column's NULLs, by the kind of its relation (`relkind`) and its `attnotnull`: only
 * a table's or a partitioned table's `NOT NULL` is enforced. A view and a materialized view record none, and a
 * foreign table's is not enforced.
 */
class PostgresDatasetNullabilityClassificationTest {
    @ParameterizedTest(name = "relkind {0}, attnotnull {1}: {2}")
    @CsvSource(
        "r, true, NOT_NULL",
        "p, true, NOT_NULL",
        "r, false, NULLABLE",
        "p, false, NULLABLE",
        "f, false, NULLABLE",
        "f, true, UNPROVEN",
        "v, false, UNPROVEN",
        "v, true, UNPROVEN",
        "m, false, UNPROVEN",
        "m, true, UNPROVEN",
    )
    fun `only a table's NOT NULL column is proven never NULL`(
        relkind: Char,
        notNull: Boolean,
        expected: String,
    ) {
        val nullability = PostgresDatasetNullability.of(relkind, notNull)
        nullability.name.assert().isEqualTo(expected)
        PostgresDatasetColumn("c", "text", nullability).mayHoldNull.assert().isEqualTo(nullability != NOT_NULL)
    }
}
