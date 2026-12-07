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

package me.ahoo.wow.postgres.ledger

import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.PostgresIdentifiers
import org.junit.jupiter.api.Test

/**
 * The failure ledger's derived index names stay within PostgreSQL's 63-byte identifier limit and distinct from each
 * other and from the table name, through [PostgresIdentifiers.limited] (#7928).
 */
class PostgresFailureLedgerTablesTest {
    private fun indexNamesOf(tables: PostgresFailureLedgerTables): List<String> =
        tables.ddls.filter { it.startsWith("CREATE INDEX") }.map { statement ->
            statement.substringAfter('"').substringBefore('"')
        }

    @Test
    fun `62 and 63 character table names derive distinct index names within PostgreSQL's identifier limit`() {
        listOf(PostgresIdentifiers.MAX_LENGTH - 1, PostgresIdentifiers.MAX_LENGTH).forEach { length ->
            val name = "w".repeat(length)
            val indexNames = indexNamesOf(PostgresFailureLedgerTables(name))
            indexNames.assert().hasSize(2)
            indexNames.distinct().assert().hasSize(2)
            indexNames.forEach { index ->
                (index.length <= PostgresIdentifiers.MAX_LENGTH).assert()
                    .describedAs("index \"$index\" length ${index.length}")
                    .isTrue()
                index.assert().isNotEqualTo(name)
                IDENTIFIER.matches(index).assert().describedAs("index \"$index\" identifier").isTrue()
            }
            val truncated = indexNames.map { it.take(PostgresIdentifiers.MAX_LENGTH) }
            truncated.distinct().assert().hasSize(2)
        }
    }

    @Test
    fun `the default table name keeps its exact derived index names`() {
        val indexNames = indexNamesOf(PostgresFailureLedgerTables("wow_failure_ledger"))
        indexNames.assert().containsExactly("wow_failure_ledger_due", "wow_failure_ledger_tenant")
    }

    private companion object {
        val IDENTIFIER = Regex("[a-z_][a-z0-9_]{0,62}")
    }
}
