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

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.postgres.PostgresIdentifiers
import org.junit.jupiter.api.Test
import java.sql.ResultSet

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
    fun `62 and 63 character table names derive distinct index and primary key names keeping each suffix whole`() {
        listOf(PostgresIdentifiers.MAX_LENGTH - 1, PostgresIdentifiers.MAX_LENGTH).forEach { length ->
            val name = "w".repeat(length)
            val tables = PostgresFailureLedgerTables(name)
            val indexNames = indexNamesOf(tables)
            indexNames.assert().hasSize(2)
            indexNames.distinct().assert().hasSize(2)
            tables.primaryKey.assert().endsWith("__pkey")
            tables.dueIndex.assert().endsWith("__due")
            tables.tenantIndex.assert().endsWith("__tenant")
            (indexNames + tables.primaryKey).forEach { derived ->
                (derived.length <= PostgresIdentifiers.MAX_LENGTH).assert()
                    .describedAs("derived \"$derived\" length ${derived.length}")
                    .isTrue()
                derived.assert().isNotEqualTo(name)
                IDENTIFIER.matches(derived).assert().describedAs("derived \"$derived\" identifier").isTrue()
            }
            val truncated = (indexNames + tables.primaryKey).map { it.take(PostgresIdentifiers.MAX_LENGTH) }
            truncated.distinct().assert().hasSize(3)
        }
    }

    @Test
    fun `the default table name keeps its exact derived index and primary key names`() {
        val tables = PostgresFailureLedgerTables("wow_failure_ledger")
        tables.primaryKey.assert().isEqualTo("wow_failure_ledger__pkey")
        indexNamesOf(tables).assert().containsExactly("wow_failure_ledger__due", "wow_failure_ledger__tenant")
    }

    @Test
    fun `entryOf keeps an unrecognized request apart from no request`() {
        fun rowWith(request: String?): ResultSet = mockk {
            every { getString("subscription_context") } returns "shop"
            every { getString("subscription") } returns "projection"
            every { getString("context") } returns "shop"
            every { getString("aggregate") } returns "order"
            every { getString("tenant_id") } returns "t"
            every { getString("aggregate_id") } returns "o-1"
            every { getInt("partition") } returns 0
            every { getInt("from_version") } returns 2
            every { getString("reason") } returns "boom"
            every { getLong("failed_at") } returns 100L
            every { getLong("from_position") } returns 0L
            every { wasNull() } returns true
            every { getBoolean("skip_only") } returns false
            every { getInt("retries") } returns 0
            every { getLong("last_retry_at") } returns 0L
            every { getInt("retry_max_retries") } returns 0
            every { getString("recoverable") } returns "unknown"
            every { getString("request") } returns request
            every { getLong("next_attempt_at") } returns 0L
            every { getLong("revision") } returns 1L
            every { getString("from_incarnation") } returns null
        }

        val unknown = PostgresFailureLedger.entryOf(rowWith("later-request"))
        unknown.request.assert().isNull()
        unknown.unknownRequest.assert().isEqualTo("later-request")
        unknown.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)

        val known = PostgresFailureLedger.entryOf(rowWith("retry"))
        known.request.assert().isEqualTo(LedgerRequest.RETRY)
        known.unknownRequest.assert().isNull()

        val absent = PostgresFailureLedger.entryOf(rowWith(null))
        absent.request.assert().isNull()
        absent.unknownRequest.assert().isNull()
    }

    private companion object {
        val IDENTIFIER = Regex("[a-z_][a-z0-9_]{0,62}")
    }
}
