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

package me.ahoo.wow.postgres.subscription

import com.github.dockerjava.api.model.ExposedPort
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import me.ahoo.test.asserts.assert
import me.ahoo.wow.tck.containers.WowContainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import kotlin.time.Duration.Companion.milliseconds

/**
 * A PostgreSQL of a test's own, to restart and to crash. Its WAL writer is slowed (10 s), so that it flushes nothing of
 * its own in between, and autovacuum is off, so that no other commit does.
 */
class CrashedPostgres : AutoCloseable {
    private val container = PostgreSQLContainer(WowContainers.POSTGRES_IMAGE)
        .withCommand("postgres", "-c", "wal_writer_delay=10s", "-c", "autovacuum=off")
        .also { it.start() }

    /** Where it listens now: Docker gives its port another host port as it starts again. */
    private val url: String
        get() {
            val port = container.dockerClient.inspectContainerCmd(container.containerId).exec()
                .networkSettings.ports.bindings.getValue(ExposedPort.tcp(PostgreSQLContainer.POSTGRESQL_PORT))
                .first().hostPortSpec
            return "jdbc:postgresql://${container.host}:$port/${container.databaseName}"
        }

    /** Runs [block] with a small pool of it, once it answers: it may be recovering still. */
    inline fun <T> pooled(block: (HikariDataSource) -> T): T = pool().use(block)

    fun pool(): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = url
            username = container.username
            password = container.password
            maximumPoolSize = 2
            initializationFailTimeout = READY_MILLIS
        },
    )

    /** Shuts it down as an operator does, and starts it again. */
    fun restart() {
        container.dockerClient.stopContainerCmd(container.containerId).withTimeout(STOP_SECONDS).exec()
        container.dockerClient.startContainerCmd(container.containerId).exec()
        // Shut down, not recovered from its WAL: only then did nothing crash.
        pooled { }
        recoveries().assert().isZero()
    }

    /** Kills one of its backends (SIGKILL): the server stops every other, and recovers. */
    fun killBackend() {
        val before = recoveries()
        DriverManager.getConnection(url, container.username, container.password).use { victim ->
            val pid = victim.createStatement().use { statement ->
                statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
                    rows.next()
                    rows.getInt(1)
                }
            }
            container.execInContainer("kill", "-9", "$pid").exitCode.assert().isZero()
        }
        recoveredAfter(before)
    }

    /** Kills the server, its WAL buffers lost (SIGKILL of the container), and starts it again on the data it left. */
    fun killServer() {
        val before = recoveries()
        container.dockerClient.killContainerCmd(container.containerId).exec()
        container.dockerClient.startContainerCmd(container.containerId).exec()
        recoveredAfter(before)
    }

    /** Waits until it recovered once more than [before], and answers again. */
    private fun recoveredAfter(before: Int) {
        val deadline = System.nanoTime() + READY_MILLIS.milliseconds.inWholeNanoseconds
        while (recoveries() == before) {
            check(System.nanoTime() < deadline) { "PostgreSQL did not recover: it did not crash." }
            Thread.sleep(POLL_MILLIS)
        }
        pooled { }
        recoveries().assert().isEqualTo(before + 1)
    }

    /** How many times it has recovered from its WAL since it was made. */
    private fun recoveries(): Int = RECOVERY.findAll(container.logs).count()

    override fun close() = container.close()

    private companion object {
        const val READY_MILLIS = 60_000L
        const val STOP_SECONDS = 30
        const val POLL_MILLIS = 50L
        val RECOVERY = Regex("database system was not properly shut down; automatic recovery in progress")
    }
}
