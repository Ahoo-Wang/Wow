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

package me.ahoo.wow.example.eshop.e2e.soak

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * Verifies cursor-backed streaming in [SoakDatabase] (#7188): PostgreSQL JDBC honors `fetchSize` only inside a
 * transaction (`autoCommit = false`), and `forEachAggregateCommits` emits one aggregate at a time.
 */
@Suppress("FunctionNaming") // detekt names test functions so only under src/test; this is src/soakTest.
class SoakDatabaseStreamingTest {
    private val table = "wow_log__eshop_ordering__order"

    private fun existsStatement(present: Boolean = true): PreparedStatement {
        val rs = mockk<ResultSet>(relaxed = true)
        every { rs.next() } returns true
        every { rs.getBoolean(1) } returns present
        val stmt = mockk<PreparedStatement>(relaxed = true)
        every { stmt.executeQuery() } returns rs
        return stmt
    }

    private fun rowsOf(rows: List<Array<Any?>>): ResultSet {
        var idx = -1
        val rs = mockk<ResultSet>(relaxed = true)
        every { rs.next() } answers { ++idx < rows.size }
        every { rs.getString(any<Int>()) } answers { rows[idx][firstArg<Int>() - 1] as String? }
        every { rs.getInt(any<Int>()) } answers { rows[idx][firstArg<Int>() - 1] as Int }
        return rs
    }

    @Test
    fun `forEachAggregateCommits streams with autoCommit disabled and fetchSize set, then restores autoCommit`() {
        val conn = mockk<Connection>()
        var autoCommit = true
        every { conn.autoCommit } answers { autoCommit }
        every { conn.autoCommit = any() } answers { autoCommit = firstArg() }
        every { conn.commit() } just runs

        val exists = existsStatement(true)
        every { conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL") } returns exists

        val rows = rowsOf(
            listOf(
                arrayOf("o-1", 1, "r-1", """[{"name":"eshop.OrderSubmitted","body":{"id":"o-1"}}]"""),
                arrayOf("o-1", 2, "r-2", """[{"name":"wow.schedule.ScheduleSet","body":{"key":"grace"}}]"""),
                arrayOf("o-2", 1, "r-3", """[{"name":"eshop.OrderSubmitted","body":{"id":"o-2"}}]"""),
            ),
        )
        val streamStmt = mockk<PreparedStatement>(relaxed = true)
        var autoCommitAtExecute: Boolean? = null
        every { streamStmt.executeQuery() } answers {
            autoCommitAtExecute = autoCommit
            rows
        }
        every {
            conn.prepareStatement(any(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
        } returns streamStmt

        val seen = mutableListOf<Pair<String, List<Int>>>()
        SoakDatabase(conn, "ordering").forEachAggregateCommits(table) { id, commits ->
            seen += id to commits.map { it.version }
        }

        // PostgreSQL JDBC honors fetchSize only when autoCommit is false at executeQuery time.
        autoCommitAtExecute.assert().isEqualTo(false)
        seen.assert().containsExactly("o-1" to listOf(1, 2), "o-2" to listOf(1))
        autoCommit.assert().isEqualTo(true)
        verify { streamStmt.fetchSize = match { it > 0 } }
        verify { conn.commit() }
    }

    @Test
    fun `forEachAggregateCommits restores autoCommit when consumer throws`() {
        val conn = mockk<Connection>()
        var autoCommit = true
        every { conn.autoCommit } answers { autoCommit }
        every { conn.autoCommit = any() } answers { autoCommit = firstArg() }
        every { conn.commit() } just runs
        every { conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL") } returns existsStatement(true)

        val rows = rowsOf(
            listOf(
                arrayOf("o-1", 1, "r-1", """[{"name":"eshop.OrderSubmitted","body":{}}]"""),
                arrayOf("o-2", 1, "r-2", """[{"name":"eshop.OrderSubmitted","body":{}}]"""),
            ),
        )
        val streamStmt = mockk<PreparedStatement>(relaxed = true)
        every { streamStmt.executeQuery() } returns rows
        every {
            conn.prepareStatement(any(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
        } returns streamStmt

        assertThrows<IllegalStateException> {
            SoakDatabase(conn, "ordering").forEachAggregateCommits(table) { _, _ ->
                error("boom")
            }
        }
        autoCommit.assert().isEqualTo(true)
    }

    @Test
    fun `snapshot and request count queries read lightweight columns and return empty when table is absent`() {
        val conn = mockk<Connection>()
        every { conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL") } returns existsStatement(false)

        val db = SoakDatabase(conn, "ordering")
        db.snapshotStatuses(table).assert().isEmpty()
        db.snapshotIds(table).assert().isEmpty()
        db.snapshotState(table, "o-1").assert().isNull()
        db.requestCounts(table).assert().isEmpty()
        db.commitsOfAggregate(table, "o-1").assert().isEmpty()
        var called = false
        db.forEachCommit(table) { called = true }
        called.assert().isEqualTo(false)
    }
}
