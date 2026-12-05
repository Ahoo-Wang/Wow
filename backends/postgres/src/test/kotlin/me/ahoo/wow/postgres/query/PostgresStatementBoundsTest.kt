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
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** What one statement can carry to PostgreSQL, refused before any request past it. */
class PostgresStatementBoundsTest {
    private fun refusal(block: SqlParameters.() -> Unit): String {
        val refused = assertThrows<QuerySchemaValidationException> { SqlParameters().apply(block).statement("") }
        refused.violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
        return refused.violation!!.message
    }

    @Test
    fun `a statement binds at most 65,535 values`() {
        refusal { repeat(SqlParameters.MAX_BIND_PARAMETERS + 1) { bind(SqlParameter.Int8(1)) } }
            .assert().contains("65535 PostgreSQL binds")
        SqlParameters().apply { repeat(SqlParameters.MAX_BIND_PARAMETERS) { bind(SqlParameter.Int8(1)) } }
            .statement("").parameters.size.assert().isEqualTo(SqlParameters.MAX_BIND_PARAMETERS)
    }

    @Test
    fun `a text holding a NUL is refused, a group's missing key or a cursor's position`() {
        refusal { bind(SqlParameter.Text("a\u0000")) }.assert().contains("NUL")
        refusal { bind(SqlParameter.Array("text", listOf("a", "b\u0000"))) }.assert().contains("NUL")
        SqlParameters().apply {
            bind(SqlParameter.Text("a"))
            bind(SqlParameter.Text(null))
            bind(SqlParameter.Array("text", listOf("a")))
        }.statement("").parameters.size.assert().isEqualTo(3)
    }
}
