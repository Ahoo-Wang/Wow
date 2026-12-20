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
    @ParameterizedTest(name = "relkind {0}, attnotnull {1}, unenforced {2}: {3}")
    @CsvSource(
        "r, true, false, NOT_NULL",
        "p, true, false, NOT_NULL",
        "r, true, true, UNPROVEN",
        "p, true, true, UNPROVEN",
        "r, false, false, NULLABLE",
        "p, false, false, NULLABLE",
        "f, false, false, NULLABLE",
        "f, true, false, UNPROVEN",
        "f, true, true, UNPROVEN",
        "v, false, false, UNPROVEN",
        "v, true, false, UNPROVEN",
        "m, false, false, UNPROVEN",
        "m, true, false, UNPROVEN",
    )
    fun `only a table's NOT NULL column that holds for every row it reads is proven never NULL`(
        relkind: Char,
        notNull: Boolean,
        unenforced: Boolean,
        expected: String,
    ) {
        val nullability = PostgresDatasetNullability.of(relkind, notNull, unenforced)
        nullability.name.assert().isEqualTo(expected)
        PostgresDatasetColumn("c", "text", nullability).mayHoldNull.assert().isEqualTo(nullability != NOT_NULL)
    }
}
