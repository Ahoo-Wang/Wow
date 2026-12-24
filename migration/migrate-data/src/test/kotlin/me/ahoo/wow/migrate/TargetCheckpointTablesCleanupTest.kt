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

package me.ahoo.wow.migrate

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Verifies [PostgresCheckpointTable] suppresses secondary rollback/autoCommit [SQLException]s instead of masking the
 * primary failure (#8342), in the transaction a key write runs in ([PostgresCheckpointTable.addKeys]).
 */
class TargetCheckpointTablesCleanupTest {
    @Test
    fun `transaction preserves primary failure and attaches rollback and autoCommit failures as suppressed`() {
        val primary = SQLException("statement failed", "08006")
        val rollbackErr = SQLException("rollback failed", "08003")
        val autoCommitErr = SQLException("autoCommit failed", "08003")
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } throws primary
        }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { autoCommit = false } returns Unit
            every { autoCommit = true } throws autoCommitErr
            every { rollback() } throws rollbackErr
            every { prepareStatement(any()) } returns statement
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }

        val thrown = assertThrows<SQLException> {
            PostgresCheckpointTable(dataSource).addKeys("m", emptyList()) {}
        }
        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(rollbackErr, autoCommitErr)
    }

    @Test
    fun `transaction propagates autoCommit restore failure when commit succeeded`() {
        val autoCommitErr = SQLException("autoCommit failed", "08003")
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { autoCommit = false } returns Unit
            every { autoCommit = true } throws autoCommitErr
            every { prepareStatement(any()) } returns noFences()
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }

        val thrown = assertThrows<SQLException> {
            PostgresCheckpointTable(dataSource).addKeys("m", emptyList()) {}
        }
        (thrown as Throwable).assert().isSameAs(autoCommitErr)
    }

    @Test
    fun `transaction commits and restores autoCommit cleanly and rolls back without suppressed errors on clean cleanup`() {
        val okConnection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any()) } returns noFences()
        }
        val okDataSource = mockk<DataSource> {
            every { this@mockk.connection } returns okConnection
        }
        PostgresCheckpointTable(okDataSource).addKeys("m", emptyList()) {}

        val primary = SQLException("statement failed", "08006")
        val failingStatement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } throws primary
        }
        val rollbackOkConn = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(any()) } returns failingStatement
        }
        val failingDataSource = mockk<DataSource> {
            every { this@mockk.connection } returns rollbackOkConn
        }
        val thrown = assertThrows<SQLException> {
            PostgresCheckpointTable(failingDataSource).addKeys("m", emptyList()) {}
        }
        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.assert().isEmpty()
    }

    /** A statement whose query finds no fences, and whose batch writes nothing. */
    private fun noFences(): PreparedStatement = mockk(relaxed = true) {
        every { executeQuery() } returns mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        every { executeBatch() } returns IntArray(0)
    }
}
