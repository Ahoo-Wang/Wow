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

package me.ahoo.wow.postgres.reservation

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import javax.sql.DataSource

class PostgresReservationTablesTest {
    private val scope = ReservationScope.of(AggregateType("shop", "user"), "tenant", "user.name")
    private val digest = scope.digestOf("alice")
    private val tables = PostgresReservationTables("shop", "user")

    /** The statements prepared, but those that look the table's format up; each of them fails with [failure], if any. */
    private val prepared = mutableListOf<String>()
    private var failure: SQLException? = null
    private val connection: Connection = mockk(relaxed = true) {
        answersSession()
        every { autoCommit } returns true
        every { prepareStatement(any<String>()) } answers {
            val sql = firstArg<String>()
            val ofFormat = "pg_class" in sql || PostgresFormat.TABLE in sql
            if (!ofFormat) prepared += sql
            mockk<PreparedStatement>(relaxed = true) {
                every { executeQuery() } answers {
                    failure?.takeUnless { ofFormat }?.let { throw it }
                    mockk(relaxed = true) { every { next() } returns false }
                }
                every { executeUpdate() } answers { failure?.let { throw it } ?: 1 }
            }
        }
    }
    private val dataSource: DataSource = mockk {
        every { this@mockk.connection } returns this@PostgresReservationTablesTest.connection
    }
    private val store = PostgresReservationStore(dataSource, Dispatchers.Unconfined, Ddl.NONE)

    private val calls: List<suspend () -> Any?> = listOf(
        { store.read(scope, digest) },
        { store.replace(scope, digest, null, "row") },
        { store.replace(scope, digest, "row", "other") },
        { store.replace(scope, digest, "row", null) },
    )

    @Test
    fun `a row is text the database keeps as it is, compared by code point`() {
        tables.ddl.single().assert().contains("""reservation text COLLATE "C" NOT NULL""").doesNotContain("json")
    }

    @Test
    fun `each call is one statement on its own, whatever it answers`(): Unit = runBlocking {
        calls.forEach { it() }
        prepared.assert().containsExactly(tables.read, tables.insert, tables.update, tables.delete)
        verify(exactly = 0) { connection.commit() }
        verify(exactly = 0) { connection.autoCommit = false }
    }

    @Test
    fun `a table without the column of the rows is refused by its name, and any other failure is as it was`() {
        failure = SQLException("column \"reservation\" does not exist", "42703")
        calls.forEach { call ->
            assertThrows<IllegalStateException> { runBlocking { call() } }.message.assert()
                .contains(tables.name, "release candidate", "start from an empty database")
                .doesNotContain("alice").doesNotContain(digest)
        }
        val other = SQLException("relation does not exist", "42P01").also { failure = it }
        calls.forEach { call ->
            generateSequence<Throwable>(assertThrows<Exception> { runBlocking { call() } }) { it.cause }.toList()
                .assert().contains(other)
        }
    }
}
