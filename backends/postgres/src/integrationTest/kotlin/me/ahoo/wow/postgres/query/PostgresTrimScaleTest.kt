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
import me.ahoo.wow.postgres.PostgresFixture
import org.junit.jupiter.api.Test

/**
 * [trimScale], which PostgreSQL 12 can run, reads as `trim_scale` (PostgreSQL 13) does on every kind of `numeric`, on
 * the container's later server (#9795).
 */
class PostgresTrimScaleTest {
    @Test
    fun `trimScale reads as trim_scale on every kind of numeric`() {
        val values = listOf(
            "2.500", "3.000", "100", "100.00", "0", "0.000", "-0.000", "-1.50", "10.0100", "7", "-7.0",
            "0.0000000000000000000000000000000001", "123456789012345678901234567890.1230000000000000000000000000000000",
            "1.0000000000000000000000000000000000", "NaN", "Infinity", "-Infinity",
        )
        // A third with 34 fractional digits, as an exact AVG divides, and NULL, besides the literals.
        val array = values.joinToString(", ", postfix = ", NULL, 1 / (3 * 1.0000000000000000000000000000000000)") {
            "'$it'"
        }
        val sql = "SELECT v::text, trim_scale(v)::text, ${trimScale("v")}::text " +
            "FROM unnest(ARRAY[$array]::numeric[]) AS v ORDER BY 1"
        val rows = PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    buildList {
                        while (result.next()) add(Triple(result.getString(1), result.getString(2), result.getString(3)))
                    }
                }
            }
        }
        rows.size.assert().isEqualTo(values.size + 2)
        rows.forEach { (value, expected, actual) ->
            actual.assert().describedAs("trimScale($value)").isEqualTo(expected)
        }
    }
}
