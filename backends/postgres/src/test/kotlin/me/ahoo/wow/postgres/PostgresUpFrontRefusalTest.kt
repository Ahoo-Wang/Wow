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

package me.ahoo.wow.postgres

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Up-front check refusals on PostgreSQL (#8182): a lock timeout while creating a type's table is a transient
 * [StorageUnavailableException] rather than an [IllegalStateException] refusal of the type, and
 * [PostgresFormat.tableExists] queries `pg_class` rather than `information_schema.tables` so an ungranted table is
 * not reported as missing.
 */
class PostgresUpFrontRefusalTest {
    @Test
    fun `lock timeout exhausting retries throws StorageUnavailableException and is not caught as a type refusal`() {
        val connection = mockk<Connection> {
            every { prepareStatement(any()) } throws SQLException("holders unavailable")
        }
        val lockTimeout = SQLException("canceling statement due to lock timeout", PostgresSchema.LOCK_NOT_AVAILABLE)
        val wait = PostgresSchema.LockWait(timeout = 10.milliseconds, attempts = 1, backoff = 1.milliseconds)

        val failure = assertThrows<StorageUnavailableException> {
            PostgresSchema.retrying(connection, "wow_log__shop__order", wait) { throw lockTimeout }
        }
        failure.message.assert().contains("wow_log__shop__order")
        failure.cause.assert().isSameAs(lockTimeout)

        val type = AggregateType("shop", "order")
        val tables = PostgresEventLogTables("shop")
        val catalog = mockk<PostgresLogCatalog> {
            every { tableOf(connection, type) } throws failure
        }
        val refusals = PostgresTypeRefusals(tables, catalog)

        assertThrows<StorageUnavailableException> {
            refusals.refusalOf(connection, type)
        }.assert().isSameAs(failure)
    }

    @Test
    fun `tableExists reads pg_class in current_schema rather than information_schema tables`() {
        val sql = slot<String>()
        var kind = "r"
        val resultSet = mockk<ResultSet>(relaxed = true) {
            every { next() } returns true
            every { getString(1) } answers { kind }
        }
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns resultSet
        }
        val connection = mockk<Connection> {
            every { prepareStatement(capture(sql)) } returns statement
        }

        PostgresFormat.tableExists(connection, "wow_log__shop__order").assert().isTrue()

        sql.captured.assert()
            .contains("pg_class")
            .contains("pg_namespace")
            .contains("current_schema()")
            .doesNotContain("information_schema.tables")

        // A partitioned table is one, a view of the name is not.
        kind = "p"
        PostgresFormat.tableExists(connection, "wow_log__shop__order").assert().isTrue()
        kind = "v"
        PostgresFormat.tableExists(connection, "wow_log__shop__order").assert().isFalse()
    }
}
