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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.log.LogEntry
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * [target] whose statements that append streams call [hold] before they run, on the thread that runs them: the
 * statement that bumps a partition's counter and inserts, for one stream or a group. PostgreSQL takes a stream's
 * sequence within that statement, holding the counter's row until it commits, so a hold there slows its writer and
 * leaves no sequence of it open: what the TCK's `holdingLog` asks for where the write takes the sequence.
 */
internal fun holdingWrites(target: DataSource, hold: () -> Unit): DataSource = interceptingWrites(target) { _, _ ->
    hold()
    null
}

/**
 * [target], whose first statement that appends streams runs, and commits with it, and then fails as a statement does
 * whose connection is lost before the server's reply (`08006`), [lost] told: what the TCK's `losingAnswer` asks for.
 */
internal fun losingFirstAnswer(target: DataSource, lost: () -> Unit): DataSource {
    val first = AtomicBoolean(true)
    return interceptingWrites(target) { _, statement ->
        if (!first.compareAndSet(true, false)) return@interceptingWrites null
        statement.execute()
        lost()
        throw PSQLException("An I/O error occurred while sending to the backend.", PSQLState.CONNECTION_FAILURE)
    }
}

/**
 * [target], whose first statement that appends streams runs inside an uncommitted transaction and then aborts the
 * physical connection mid-flight before commit (`08006`), [disconnected] told: PostgreSQL rolls back the counter bump
 * and the inserted stream(s) together, leaving nothing partial. What the TCK's `disconnectingWrite` asks for.
 */
internal fun disconnectingFirstWrite(target: DataSource, disconnected: () -> Unit): DataSource {
    val first = AtomicBoolean(true)
    return interceptingWrites(target) { connection, statement ->
        if (!first.compareAndSet(true, false)) return@interceptingWrites null
        connection.autoCommit = false
        statement.execute()
        disconnected()
        connection.abort(PostgresTimeouts.DIRECT)
        throw PSQLException("An I/O error occurred while sending to the backend.", PSQLState.CONNECTION_FAILURE)
    }
}

/**
 * Deletes the committed [entry] directly from its PostgreSQL aggregate log table in autocommit mode, asserting that
 * exactly one row was removed: what the TCK's `removeEntry` asks for across the PostgreSQL event-log suites.
 */
internal fun deletePostgresEntry(dataSource: DataSource, entry: LogEntry): Boolean {
    val type = entry.stream.ref.type
    val table = PostgresEventLogTables(type.context).aggregate(type.name).log
    PostgresConnections.use(dataSource) { connection ->
        connection.prepareStatement("DELETE FROM $table WHERE partition = ? AND sequence = ?").use { statement ->
            statement.setInt(1, entry.position.partition)
            statement.setLong(2, entry.position.sequence)
            statement.executeUpdate().assert().isEqualTo(1)
        }
    }
    return true
}

/**
 * [target], each of whose statements that append streams is handed with its [Connection] to [write], which answers for
 * it, or null to run it.
 */
private fun interceptingWrites(target: DataSource, write: (Connection, PreparedStatement) -> Any?): DataSource =
    proxied(DataSource::class.java, target) { name, _ ->
        if (name != "getConnection") return@proxied null
        val connection = target.connection
        proxied(Connection::class.java, connection) { method, arguments ->
            val sql = arguments.singleOrNull() as? String
            if (method != "prepareStatement" || sql == null || !sql.contains(APPENDS)) return@proxied null
            val statement = connection.prepareStatement(sql)
            proxied(PreparedStatement::class.java, statement) { call, _ ->
                // An append's statement runs after its bound's (PostgresAppendDeadline.query): `execute`.
                if (call == "executeQuery" || call == "execute") write(connection, statement) else null
            }
        }
    }

/**
 * [target], whose first DML statement touching a table containing [tablePrefix] runs and commits, and then fails as a
 * statement does whose connection is lost before the server's reply (`08006`), [lost] told: what the TCK's
 * `losingAnswer` asks for on row stores (`FailureLedger`, `ReservationStore`, `TimerStore`).
 */
internal fun losingFirstUpdate(target: DataSource, tablePrefix: String, lost: () -> Unit): DataSource {
    val first = AtomicBoolean(true)
    return proxied(DataSource::class.java, target) { name, _ ->
        if (name != "getConnection") return@proxied null
        val connection = target.connection
        proxied(Connection::class.java, connection) { method, arguments ->
            val sql = arguments.singleOrNull() as? String
            val isDml = sql != null &&
                sql.contains(tablePrefix) &&
                (sql.startsWith("INSERT ") || sql.startsWith("UPDATE ") || sql.startsWith("DELETE "))
            if (method != "prepareStatement" || !isDml) return@proxied null
            val statement = connection.prepareStatement(sql)
            proxied(PreparedStatement::class.java, statement) { call, _ ->
                if (call !in DML_EXECUTIONS || !first.compareAndSet(true, false)) return@proxied null
                when (call) {
                    "executeUpdate" -> statement.executeUpdate()
                    "executeBatch" -> statement.executeBatch()
                    "executeQuery" -> statement.executeQuery().close()
                    else -> statement.execute()
                }
                lost()
                throw PSQLException("An I/O error occurred while sending to the backend.", PSQLState.CONNECTION_FAILURE)
            }
        }
    }
}

/** What every statement that appends streams says, and no other: it bumps a partition's counter. */
private const val APPENDS = "SET sequence = "
private val DML_EXECUTIONS = setOf("executeUpdate", "executeBatch", "executeQuery", "execute")

private fun <T : Any> proxied(type: Class<T>, delegate: T, intercept: (String, Array<out Any?>) -> Any?): T = type.cast(
    Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
        val arguments = args.orEmpty()
        intercept(method.name, arguments) ?: try {
            method.invoke(delegate, *arguments)
        } catch (thrown: InvocationTargetException) {
            throw thrown.targetException
        }
    },
)
