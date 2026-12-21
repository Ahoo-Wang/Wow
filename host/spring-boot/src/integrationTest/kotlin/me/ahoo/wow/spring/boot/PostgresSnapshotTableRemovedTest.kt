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

package me.ahoo.wow.spring.boot

import com.zaxxer.hikari.HikariDataSource
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import javax.sql.DataSource

/** The one pool of the test's PostgreSQL, which the host takes as its store. */
@Configuration(proxyBeanMethods = false)
class RemovedTableDataSource {
    @Bean(destroyMethod = "close")
    fun dataSource(environment: Environment): HikariDataSource = pool(environment, POOL_SIZE)

    private companion object {
        const val POOL_SIZE = 8
    }
}

/**
 * An aggregate type's own snapshot table on PostgreSQL, beside its log in one database, dropped while its record in
 * `wow_snapshot_table` is kept (#7251): the table was removed, and holds nothing the log committed before. Under a
 * running node the first statement that misses it finds it so: its queries are refused by name
 * (`wow.query.dataset-unavailable`), never answered as of an empty table, the type's commands still run from the log,
 * and no aggregate is parked for a snapshot that cannot be written. A node that starts again finds the same, until the
 * table's generation is raised (`snapshot.generation`), which fills it again from the log.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresSnapshotTableRemovedTest {
    private val postgres = WowContainers.newPostgres().also { it.start() }
    private val properties = arrayOf<Pair<String, Any>>(
        "wow.log.partitions" to 2,
        "wow.snapshot.maintenance-interval" to "1s",
        "test.postgres.url" to postgres.jdbcUrl,
        "test.postgres.username" to postgres.username,
        "test.postgres.password" to postgres.password,
    )
    private val sources = listOf(HostTestApp::class.java, RemovedTableDataSource::class.java)

    @AfterAll
    fun stop() {
        postgres.stop()
    }

    @Test
    fun `a snapshot table dropped under a running node should be refused by name, park nothing and fail no command`() {
        val id = startHost(*properties, sources = sources).use { host ->
            val id = host.open()
            host.eventually { host.query().status == OK && host.listed() == listOf(id) }
            host.drop()
            // The query that misses the table finds its record: refused at once, never answered as of an empty table.
            host.refused()
            // The load that misses it reads the log, and the write that misses it writes nothing and fails nothing.
            repeat(DEPOSITS) {
                host.post("/bank/account/$id/deposit", """{"amount":1}""").status.assert().isEqualTo(OK)
            }
            host.eventually { host.node.snapshotStatus.removedFrom(ACCOUNT) != null }
            host.refused()
            host.count("SELECT count(*) FROM wow_failure_ledger").assert().isZero()
            host.count(TABLE_EXISTS).assert().isZero()
            id
        }
        // A node that starts again finds the record: the table is not created again, and the commands still run.
        startHost(*properties, sources = sources).use { host ->
            host.refused()
            host.post("/bank/account/$id/deposit", """{"amount":1}""").status.assert().isEqualTo(OK)
            host.refused()
            host.count("SELECT count(*) FROM wow_failure_ledger").assert().isZero()
            host.count(TABLE_EXISTS).assert().isZero()
        }
        // The table's generation raised: made again and filled from the log's beginning, its queries answer.
        startHost(*properties, GENERATION to 2, sources = sources).use { host ->
            host.eventually { host.query().status == OK && host.listed() == listOf(id) }
            host.node.snapshotStatus.removedFrom(ACCOUNT).assert().isNull()
            host.count(TABLE_EXISTS).assert().isEqualTo(1L)
        }
    }

    private fun Host.open(): String {
        val opened = post("/bank/account/open-account", """{"owner":"removed"}""")
        opened.status.assert().isEqualTo(OK)
        return checkNotNull(opened.body)["ref"]["id"].asString()
    }

    private fun Host.drop() {
        context.getBean(DataSource::class.java).connection.use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE \"$TABLE\"") }
        }
    }

    private fun Host.count(sql: String): Long = context.getBean(DataSource::class.java).connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }
    }

    private fun Host.query(): Answer = post(
        "/bank/account/snapshot/query",
        """{"kind":"list","filter":{"op":"eq","field":"state.owner","value":"removed"}}""",
    )

    private fun Host.listed(): List<String> =
        query().body?.get("list")?.values()?.map { it["aggregateId"].asString() }.orEmpty()

    /** The type's snapshot query is refused, naming the type and the store, and lists nothing. */
    private fun Host.refused() {
        val answer = query()
        answer.status.assert().describedAs(answer.body.toString()).isEqualTo(CONFLICT)
        checkNotNull(answer.body)["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
        checkNotNull(
            answer.body
        )["detail"].asString().assert().contains("[bank.account]").contains("removed from their store")
            .doesNotContain("generation")
    }

    private fun Host.eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        val ACCOUNT = AggregateType(BANK, "account")
        const val TABLE = "wow_snapshot__bank__account"
        const val GENERATION = "wow.aggregates.[$BANK.account].snapshot.generation"
        const val TABLE_EXISTS =
            "SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = '$TABLE'"
        const val OK = 200
        const val CONFLICT = 409
        const val DEPOSITS = 2
        const val WAIT_NANOS = 30_000_000_000L
        const val POLL_MILLIS = 250L
    }
}
