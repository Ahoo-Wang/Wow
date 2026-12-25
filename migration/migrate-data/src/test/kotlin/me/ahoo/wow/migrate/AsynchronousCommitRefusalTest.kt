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
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.postgres.AsynchronousCommitException
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource

/**
 * The statements the tool writes to a PostgreSQL target itself, beside the stores, run on no connection whose
 * `synchronous_commit` is `off` (#10377): a crash would lose what a checkpoint says was imported.
 */
class AsynchronousCommitRefusalTest {
    private val lent = mutableListOf<Connection>()
    private val off = mockk<DataSource> {
        every { connection } answers {
            mockk<Connection>(relaxed = true) {
                answersSession(commit = "off", source = "user")
                every { autoCommit } returns true
            }.also { lent += it }
        }
    }

    /** Asserts that [failure] is the refusal and that the connection it is about was ended without a statement. */
    private fun assertRefused(call: String, failure: Throwable) {
        failure.message.assert().describedAs(call).contains("synchronous_commit is off", "Set by the role;")
        val connection = lent.last()
        verify(exactly = 1) { connection.abort(any()) }
        verify(exactly = 1) { connection.close() }
        verify(exactly = 0) { connection.prepareStatement(any<String>()) }
    }

    @Test
    fun `every call of the checkpoint table should refuse it, writing nothing`() {
        val table = PostgresCheckpointTable(off)
        fun refuses(name: String, call: () -> Unit) =
            assertRefused(name, assertThrows<AsynchronousCommitException>(name) { call() })

        refuses("createSchema") { table.createSchema() }
        refuses("load") { table.load("m") }
        refuses("write") { table.write("m", 0, ImportCheckpoints(ImportCheckpoints.FORMAT), emptyMap()) }
        refuses("keys") { table.keys("m", "order_no", after = null, limit = 10) }
        refuses("identity") { table.identity() }
        refuses("addKeys") { table.addKeys("m", emptyList()) {} }
        refuses("removeKeys") { table.removeKeys("m", listOf("1")) {} }
        refuses("removeAllKeys") { table.removeAllKeys("m") {} }
        lent.assert().hasSize(8)
    }

    @Test
    fun `a page of reservations should be neither read nor imported on it`() = runTest {
        val type = AggregateType("shop", "order")
        val scope = ReservationScope.of(type, "t1", "order.no")
        val digest = scope.digestOf("K-1")
        val ops = PostgresReservationBatchOps(off, InMemoryReservationStore())

        assertRefused(
            "findAll",
            assertThrows<AsynchronousCommitException> { ops.findAll(type, listOf(ReservationKeyRef(scope, digest))) },
        )
        assertRefused(
            "importAll",
            assertThrows<AsynchronousCommitException> {
                ops.importAll(type, listOf(ReservationImport(ReservationKeyRef(scope, digest), type.ref("t1", "o-1"))))
            },
        )
        lent.assert().hasSize(2)
    }

    @Test
    fun `a key write should commit in its own transaction on a pool that lends without autocommit, and give it back so`() {
        val steps = mutableListOf<String>()
        var auto = false
        val noFences = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val statement = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns noFences }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } answers { auto }
            every { autoCommit = any() } answers {
                auto = firstArg()
                steps += "autocommit $auto"
            }
            every { commit() } answers { steps += "commit" }
            every { prepareStatement(any<String>()) } returns statement
        }
        val source = mockk<DataSource> { every { this@mockk.connection } returns connection }

        PostgresCheckpointTable(source).removeAllKeys("m") {}

        steps.assert().containsExactly(
            "autocommit true",
            "autocommit false",
            "commit",
            "autocommit true",
            "autocommit false",
        )
        verify(exactly = 1) { connection.close() }
    }

    @Test
    fun `an asynchronous commit refusal is not retryable by migrate-data even as a cause`() {
        val refusal = AsynchronousCommitException("synchronous_commit is off")
        retryable(refusal).assert().isFalse()
        retryable(MigrationException(refusal.message!!).apply { initCause(refusal) }).assert().isFalse()
    }
}
