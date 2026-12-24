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
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [autoCommitted], [inTransaction], and [PostgresSchema.boundSessionLockWaits] suppress secondary cleanup
 * [SQLException]s rather than masking the primary failure (#8342).
 */
class PostgresCleanupSuppressionTest {
    @Test
    fun `inTransaction preserves primary failure and attaches rollback and autoCommit failures as suppressed`() {
        val primary = SQLException("connection dropped", "08006")
        val rollbackErr = SQLException("rollback failed", "08003")
        val autoCommitErr = SQLException("reset autoCommit failed", "08003")
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { autoCommit = false } returns Unit
            every { autoCommit = true } throws autoCommitErr
            every { rollback() } throws rollbackErr
            every { networkTimeout } returns 0
        }

        val thrown = assertThrows<SQLException> {
            inTransaction(connection) { throw primary }
        }
        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(rollbackErr, autoCommitErr)

        // When rollback and autoCommit restore both succeed, primary propagates cleanly with no suppressed errors.
        val cleanPrimary = SQLException("statement failed", "08006")
        val cleanRollbackConn = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { networkTimeout } returns 0
        }
        val cleanThrown = assertThrows<SQLException> {
            inTransaction(cleanRollbackConn) { throw cleanPrimary }
        }
        (cleanThrown as Throwable).assert().isSameAs(cleanPrimary)
        cleanThrown.suppressed.assert().isEmpty()
    }

    @Test
    fun `inTransaction throws autoCommit restore failure when transaction itself succeeded`() {
        val autoCommitErr = SQLException("reset autoCommit failed", "08003")
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { autoCommit = false } returns Unit
            every { autoCommit = true } throws autoCommitErr
            every { networkTimeout } returns 0
        }

        val thrown = assertThrows<SQLException> {
            inTransaction(connection) { "ok" }
        }
        (thrown as Throwable).assert().isSameAs(autoCommitErr)

        // Bound transaction with statementMillis exercises BoundConnection and clean commit/restore.
        val boundConnection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { networkTimeout } returns 0
        }
        inTransaction(boundConnection, statementMillis = 500L, readOnly = true, asynchronous = false) {
            "bounded"
        }.assert().isEqualTo("bounded")

        // When rollback throws while primary is null (e.g. direct finishTransaction), rollback error propagates and
        // autoCommit restore failure is suppressed on it.
        val rollbackOnlyErr = SQLException("rollback only", "08003")
        val restoreOnlyErr = SQLException("restore only", "08003")
        val uncommitedConn = mockk<Connection>(relaxed = true) {
            every { rollback() } throws rollbackOnlyErr
            every { autoCommit = true } throws restoreOnlyErr
        }
        val rollbackThrown = assertThrows<SQLException> {
            finishTransaction(uncommitedConn, committed = false, original = true, primary = null)
        }
        (rollbackThrown as Throwable).assert().isSameAs(rollbackOnlyErr)
        rollbackThrown.suppressed.toList().assert().containsExactly(restoreOnlyErr)
    }

    @Test
    fun `autoCommitted preserves primary failure when restoring autoCommit throws`() {
        val primary = SQLException("query failed", "08006")
        val restoreErr = SQLException("restore autoCommit failed", "08003")
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns false
            every { autoCommit = true } returns Unit
            every { autoCommit = false } throws restoreErr
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }

        val thrown = assertThrows<SQLException> {
            dataSource.autoCommitted { throw primary }
        }
        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(restoreErr)

        // When the block succeeds, a restore failure still propagates.
        val restoreOnly = assertThrows<SQLException> {
            dataSource.autoCommitted { "ok" }
        }
        (restoreOnly as Throwable).assert().isSameAs(restoreErr)

        // When original autoCommit is false and restore succeeds, autoCommitted completes normally.
        val okConnection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns false
        }
        val okDataSource = mockk<DataSource> {
            every { this@mockk.connection } returns okConnection
        }
        okDataSource.autoCommitted { "done" }.assert().isEqualTo("done")
    }

    @Test
    fun `autoCommitted pins READ COMMITTED on non-read-committed connections and restores original isolation`() {
        val calls = mutableListOf<Int>()
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            answersSession(isolation = "repeatable read")
            every { transactionIsolation = any() } answers { calls += firstArg<Int>() }
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }

        dataSource.autoCommitted { "ok" }.assert().isEqualTo("ok")
        calls.assert().containsExactly(Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ)

        // readCommitted = false skips isolation switching (used by read-only queries).
        calls.clear()
        dataSource.autoCommitted(readCommitted = false) { "read" }.assert().isEqualTo("read")
        calls.assert().isEmpty()

        // Already READ COMMITTED or TRANSACTION_NONE needs no switch.
        val alreadyRc = mockk<Connection>(relaxed = true) {
            every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
        }
        pinReadCommitted(alreadyRc, commits = null).assert().isNull()
        val none = mockk<Connection>(relaxed = true) {
            every { transactionIsolation } returns Connection.TRANSACTION_NONE
        }
        pinReadCommitted(none, commits = null).assert().isNull()

        // Restoring isolation suppresses secondary failure on primary and propagates when primary is null.
        val primary = SQLException("write failed", "08006")
        val isoErr = SQLException("restore isolation failed", "08003")
        val failingRestore = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            answersSession(isolation = "serializable")
            every { transactionIsolation = Connection.TRANSACTION_READ_COMMITTED } returns Unit
            every { transactionIsolation = Connection.TRANSACTION_SERIALIZABLE } throws isoErr
        }
        val failingSource = mockk<DataSource> { every { this@mockk.connection } returns failingRestore }
        val thrown = assertThrows<SQLException> { failingSource.autoCommitted { throw primary } }
        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(isoErr)

        val restoreOnly = assertThrows<SQLException> { failingSource.autoCommitted { "ok" } }
        (restoreOnly as Throwable).assert().isSameAs(isoErr)
    }

    @Test
    fun `boundSessionLockWaits preserves primary failure when RESET lock_timeout throws`() {
        val primary = SQLException("create index failed", "55P03")
        val resetErr = SQLException("reset lock_timeout failed", "08003")
        val statement = mockk<Statement>(relaxed = true) {
            every { execute(match { it.startsWith("SET lock_timeout") }) } returns false
            every { execute("RESET lock_timeout") } throws resetErr
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { createStatement() } returns statement
        }
        val wait = PostgresSchema.LockWait(1.seconds, 1, 1.seconds)

        val thrown = assertThrows<SQLException> {
            PostgresSchema.boundSessionLockWaits(connection, wait) { throw primary }
        }
        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(resetErr)

        // When the block succeeds, RESET failure still propagates.
        val resetOnly = assertThrows<SQLException> {
            PostgresSchema.boundSessionLockWaits(connection, wait) { "ok" }
        }
        (resetOnly as Throwable).assert().isSameAs(resetErr)
    }
}
