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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import javax.sql.DataSource

/**
 * What an append that failed says of its stream (#10880), alone and in a group: [AppendOutcome.Unwritable] when its
 * statement surely wrote nothing, unknown once it may have reached the server; never a throw, which tells its caller
 * nothing.
 */
class PostgresUnsentAppendTest {
    private val context = "shop"
    private val tables = PostgresEventLogTables(context)
    private val logRows = PostgresLogRows(context)
    private val order = AggregateType(context, "order")

    private fun stream(id: String): EventStreamRecord = EventStreamRecord(
        ref = order.ref("t", id),
        version = 1,
        commandId = "cmd-$id",
        requestId = "req-$id",
        commandType = "Create",
        commitTime = 1_000L,
        events = listOf(EventRecord("Created", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id",
    )

    /**
     * Where an append fails: with [lending] its connection, a connection lent with its `synchronous_commit` off
     * ([asynchronous]), [ensuring] its table, [binding], or [running] its statement.
     */
    private class Failing(
        val lending: Exception? = null,
        val asynchronous: Boolean = false,
        val ensuring: Exception? = null,
        val binding: Exception? = null,
        val running: Exception? = null,
    )

    /** [this] thrown when there is one, else [value]. */
    private fun <T> Exception?.orElse(value: T): T = if (this == null) value else throw this

    /** The outcomes of an append alone and of a group's two streams, each on a store that fails as [at] says. */
    private fun outcomes(at: Failing): List<AppendOutcome> {
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            if (at.asynchronous) answersSession(commit = "off", source = "user") else answersSession()
            every { prepareStatement(any()) } answers {
                mockk<PreparedStatement>(relaxed = true) {
                    at.binding?.let { every { setInt(any(), any()) } throws it }
                    answering { at.running.orElse(mockk<ResultSet>()) }
                }
            }
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } answers { at.lending.orElse(connection) }
        }
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(connection, order) } answers { at.ensuring.orElse(tables.aggregate(order.name)) }
        }
        val typeRefusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, mockk(relaxed = true), catalog, typeRefusals)
        val group = PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, typeRefusals)
        return listOf(single.append(0, stream("a"), null, unreachedDeadline())) +
            group.appendAll(IntArray(2), listOf("b", "c").map { Append.of(stream(it)) }, unreachedDeadline())
    }

    private fun List<AppendOutcome>.unwritten(): List<Throwable> {
        size.assert().isEqualTo(3)
        return map {
            it.assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
            (it as AppendOutcome.Unwritable).cause
        }
    }

    @Test
    fun `a store that could not be reached before the statement left is the retryable storage error, answered`() {
        val timedOut = SQLTransientConnectionException("The pool timed out.")
        val closed = PSQLException("This connection has been closed.", PSQLState.CONNECTION_DOES_NOT_EXIST)
        listOf(Failing(lending = timedOut), Failing(ensuring = closed), Failing(binding = closed)).forEach { at ->
            outcomes(at).unwritten().forEach { cause ->
                cause.assert().isInstanceOf(StorageUnavailableException::class.java)
                cause.cause.assert().isIn(timedOut, closed)
            }
        }
    }

    @Test
    fun `a connection whose commits do not wait for the disk is refused before the statement leaves, and answered`() {
        outcomes(Failing(asynchronous = true)).unwritten().forEach { cause ->
            cause.assert().isInstanceOf(AsynchronousCommitException::class.java)
            cause.message.assert().contains("synchronous_commit", "Set by the role;")
        }
    }

    @Test
    fun `a failure of any other class before the statement left is answered as it is`() {
        val defect = RuntimeException("The pool's hook failed.")
        listOf(Failing(lending = defect), Failing(binding = defect)).forEach { at ->
            outcomes(at).unwritten().forEach { it.assert().isSameAs(defect) }
        }
        val refused = SQLException("The registry is refused.", "P0001")
        outcomes(Failing(ensuring = refused)).unwritten().forEach { it.assert().isSameAs(refused) }
    }

    @Test
    fun `the server's cancel of the append's first statement at its bound is a rollback, answered as not appended`() {
        val cancelled = PSQLException("canceling statement due to statement timeout", PSQLState.QUERY_CANCELED)
        outcomes(Failing(running = cancelled)).unwritten().forEach {
            it.assert().isInstanceOf(StorageUnavailableException::class.java).hasRootCause(cancelled)
        }
    }

    @Test
    fun `a failure once the statement was sent leaves every stream of it unknown`() {
        val reset = PSQLException("An I/O error occurred.", PSQLState.CONNECTION_FAILURE)
        listOf(reset, RuntimeException("The driver's hook failed.")).forEach { failure ->
            outcomes(Failing(running = failure)).forEach { outcome ->
                (outcome as AppendOutcome.Unknown).cause.assert().isSameAs(failure)
            }
        }
    }
}
