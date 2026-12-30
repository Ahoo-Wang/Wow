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

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * An append's statement, and the locks it waits for, are bounded by the store's `append-timeout` (#8522): a statement
 * held on a lock is cancelled by the server at the bound and commits nothing, alone or in a group, so the append is
 * answered within it as not appended, the retryable storage error, never as unknown. The wait for a connection counts
 * against the bound, but only the pool ends it; an append that gets its connection after the bound is not sent. The
 * server's bound ends with the statement: the connection the pool lends again keeps its own settings.
 */
class PostgresAppendTimeoutTest : PostgresLogFixtures() {
    private val table get() = PostgresEventLogTables(context).aggregate(type.name).base

    private fun log(partitions: Int = 1, dataSource: HikariDataSource = PostgresFixture.dataSource) =
        PostgresEventLog(
            PostgresTimeouts.timed(dataSource),
            context,
            partitions,
            options = PostgresEventLogOptions(appendTimeout = BOUND),
        ).also {
            it.createSchema()
            it.createTable(type.name)
        }

    /** Runs [block] while another session holds an exclusive lock on the type's log table, released after it. */
    private fun <T> whileLocked(block: () -> T): T = PostgresFixture.dataSource.connection.use { holder ->
        holder.autoCommit = false
        holder.createStatement().use { it.execute("LOCK TABLE $table IN ACCESS EXCLUSIVE MODE") }
        try {
            block()
        } finally {
            holder.rollback()
            holder.autoCommit = true
        }
    }

    private suspend fun EventLog.committed(vararg streams: EventStreamRecord): List<EventStreamRecord> =
        streams.map { it.ref }.distinct().flatMap { read(it, 1, Int.MAX_VALUE).toList() }

    @Test
    fun `an append held on a lock is cancelled at the bound, answered not appended, and never commits`(): Unit =
        runBlocking {
            val log = log()
            val stream = stream("held", 1)
            val began = TimeSource.Monotonic.markNow()
            whileLocked {
                runBlocking { log.append(stream) }.unwritten<StorageUnavailableException>().assert()
                    .rootCause().hasMessageStartingWith(CANCELLED)
                // Within the bound and the server's margin, not the operation timeout's 30 seconds.
                began.elapsedNow().assert().isLessThan(WITHIN)
            }
            // The lock is gone: nothing of the cancelled statement committed after it.
            log.committed(stream).assert().isEmpty()
            log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `a group across partitions held on a lock is cancelled at the bound, and never commits`(): Unit =
        runBlocking {
            val log = log(partitions = PARTITIONS)
            // Two aggregates of different partitions: the statement across partitions.
            val streams = (1..ACROSS).map { stream("group-$it", 1) }
            streams.map { Partitioner.partitionOf(it.ref, PARTITIONS) }.distinct().size.assert().isGreaterThan(1)
            val began = TimeSource.Monotonic.markNow()
            whileLocked {
                val outcomes = runBlocking { log.appendAll(streams.map { Append.of(it) }) }
                outcomes.size.assert().isEqualTo(ACROSS)
                outcomes.forEach {
                    it.unwritten<StorageUnavailableException>().assert()
                        .rootCause().hasMessageStartingWith(CANCELLED)
                }
                began.elapsedNow().assert().isLessThan(WITHIN)
            }
            log.committed(*streams.toTypedArray()).assert().isEmpty()
        }

    @Test
    fun `an append that waited the bound for a connection is not sent`(): Unit = runBlocking {
        single().use { pool ->
            val log = log(dataSource = pool)
            val stream = stream("waited", 1)
            // The pool's one connection is held past the bound, then given back: the append gets it too late.
            val held = pool.connection
            val release = thread {
                Thread.sleep(BOUND.inWholeMilliseconds + HELD_PAST_MILLIS)
                held.close()
            }
            log.append(stream).unwritten<StorageUnavailableException>().assert()
                .hasRootCauseMessage("The append-timeout of 1000ms passed before the append was sent.")
            release.join()
            log.committed(stream).assert().isEmpty()
        }
    }

    @Test
    fun `the connection an append gives back keeps the session's settings`(): Unit = runBlocking {
        single().use { pool ->
            val log = log(dataSource = pool)
            val before = pool.connection.use(::settingsOf)
            log.append(stream("settled", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // The pool's one connection: the one the append used.
            pool.connection.use(::settingsOf).assert().isEqualTo(before)
        }
    }

    @Test
    fun `an append leaves no warning on its statement, alone or in a group`(): Unit = runBlocking {
        // SET LOCAL outside a transaction block draws a warning a statement, which the server also logs (#8735).
        val warnings = ConcurrentLinkedQueue<String>()
        val log = PostgresEventLog(warning(PostgresFixture.dataSource, warnings), context, 1).also {
            it.createSchema()
            it.createTable(type.name)
        }
        log.append(stream("alone", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.appendAll((1..3).map { Append.of(stream("grouped-$it", 1)) }).forEach {
            it.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        warnings.toList().assert().isEmpty()
    }

    /** [source] whose prepared statements, as each is closed, add the warnings they hold to [warnings]. */
    private fun warning(source: DataSource, warnings: ConcurrentLinkedQueue<String>): DataSource =
        proxy(source) { connection ->
            if (connection !is Connection) return@proxy connection
            proxy(connection) { prepared ->
                if (prepared !is PreparedStatement) return@proxy prepared
                proxy(prepared, before = { method, statement ->
                    if (method == "close") {
                        generateSequence((statement as PreparedStatement).warnings) { it.nextWarning }
                            .forEach { warnings += it.message.orEmpty() }
                    }
                })
            }
        }

    /** [target] behind a proxy of its interfaces: [wrap] each result, [before] each call. */
    private inline fun <reified T : Any> proxy(
        target: T,
        noinline before: (String, T) -> Unit = { _, _ -> },
        noinline wrap: (Any?) -> Any? = { it },
    ): T = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
        before(method.name, target)
        try {
            wrap(method.invoke(target, *(args ?: emptyArray())))
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    } as T

    private fun settingsOf(connection: Connection): List<Any> =
        listOf("statement_timeout", "lock_timeout").map { name ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SHOW $name").use { rows ->
                    rows.next()
                    rows.getString(1)
                }
            }
        } + connection.networkTimeout

    /** A pool of one connection, which waits for it longer than the bound. */
    private fun single() = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = WowContainers.postgres.jdbcUrl
            username = WowContainers.postgres.username
            password = WowContainers.postgres.password
            maximumPoolSize = 1
            connectionTimeout = POOL_WAIT_MILLIS
        },
    )

    private companion object {
        val BOUND = 1.seconds

        /** The server's cancel, by its statement_timeout or its lock_timeout, the same bound: whichever ends first. */
        const val CANCELLED = "ERROR: canceling statement due to"

        /** The bound, the server's margin, and a loaded machine's slack: well below the operation timeout. */
        val WITHIN = 6.seconds
        const val PARTITIONS = 4
        const val ACROSS = 8
        const val HELD_PAST_MILLIS = 500L
        const val POOL_WAIT_MILLIS = 10_000L
    }
}
