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

import co.elastic.clients.transport.rest5_client.low_level.Request
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/**
 * End-to-end PostgreSQL log + Elasticsearch snapshots restore drill (#10329):
 * 1. Commits v1, takes a consistent PostgreSQL database backup (`CREATE DATABASE ... WITH TEMPLATE`), then commits v2
 *    and v3 so Elasticsearch snapshots hold v3.
 * 2. Restores PostgreSQL to the v1 backup while Elasticsearch keeps v3: the node refuses to start, naming the store,
 *    aggregate type, offending stream, deleting the index, and raising `snapshot.generation`.
 * 3. Raising `snapshot.generation` alone while keeping the concrete index still refuses.
 * 4. Deleting the concrete index and keeping `snapshot.generation = 2` lets the node start, backfill from the restored
 *    PostgreSQL log, and answer the restored v1 state.
 * 5. Aligned, lagging, and empty Elasticsearch snapshot stores start cleanly.
 */
class ElasticsearchRestoredLogHostTest {
    private val suffix = UUID.randomUUID().toString().replace("-", "").take(SUFFIX)
    private val prefix = "rst$suffix"
    private val liveDb = "rst_live_$suffix"
    private val backupDb = "rst_bak_$suffix"

    @Test
    fun `restored postgres log with ahead elasticsearch snapshot index refuses until deleted and generation raised`() {
        createDatabase(liveDb)

        // 1) Commit v1 (balance=0) and wait for Elasticsearch snapshot at v1.
        val accountId = startHost(*properties(liveDb, generation = 1), sources = sources()).use { host ->
            val opened = host.post("/bank/account/open-account", """{"owner":"$prefix"}""")
            opened.status.assert().isEqualTo(OK)
            val id = checkNotNull(opened.body)["ref"]["id"].asString()
            host.eventually { host.queriedBalance(id) == 0L }
            id
        }

        // Take a consistent point-in-time backup of PostgreSQL at v1 (no node running).
        copyDatabase(from = liveDb, to = backupDb)

        // 2) Commit v2 (+50) and v3 (+25 -> balance=75) on liveDb; Elasticsearch snapshot advances to v3.
        startHost(*properties(liveDb, generation = 1), sources = sources()).use { host ->
            host.post("/bank/account/$accountId/deposit", """{"amount":50}""").status.assert().isEqualTo(OK)
            host.post("/bank/account/$accountId/deposit", """{"amount":25}""").status.assert().isEqualTo(OK)
            host.eventually { host.queriedBalance(accountId) == 75L }
        }

        // 3) Start against the restored v1 PostgreSQL backup while Elasticsearch still holds v3 -> must refuse!
        val refusal1 = startRefused(backupDb, generation = 1)
        refusal1.message.assert()
            .contains("es")
            .contains("bank.account")
            .contains("$accountId@3")
            .contains("delete")
            .contains("wow.aggregates.[bank.account].snapshot.generation")
            .contains("from 1 to 2")

        // 4) Raising snapshot.generation to 2 WITHOUT deleting the concrete index still refuses!
        val refusal2 = startRefused(backupDb, generation = 2)
        refusal2.message.assert()
            .contains("es")
            .contains("bank.account")
            .contains("$accountId@3")
            .contains("from 2 to 3")

        // 5) Delete the concrete Elasticsearch snapshot index AND keep generation = 2 -> starts & backfills v1!
        deleteConcreteIndex()
        startHost(*properties(backupDb, generation = 2), sources = sources()).use { host ->
            val status = host.context.getBean(ServiceNode::class.java).snapshotStatus
            host.eventually { !status.rebuilding(ACCOUNT) && host.queriedBalance(accountId) == 0L }
            host.queriedBalance(accountId).assert().isEqualTo(0L)
        }

        // 6) Aligned store (v1 in backupDb and v1 in ES) starts cleanly.
        startHost(*properties(backupDb, generation = 2), sources = sources()).use { host ->
            host.queriedBalance(accountId).assert().isEqualTo(0L)
        }

        // 7) Lagging store (v1 in ES while liveDb has v3) starts cleanly and serves new commits on top of v3.
        startHost(*properties(liveDb, generation = 2), sources = sources()).use { host ->
            host.post("/bank/account/$accountId/deposit", """{"amount":5}""").status.assert().isEqualTo(OK)
            host.eventually { host.queriedBalance(accountId) == 80L }
        }
    }

    private fun startRefused(database: String, generation: Int): IllegalStateException {
        val failure = assertThrows<Exception>("Expected startup refusal when ES snapshots are ahead of restored log") {
            startHost(*properties(database, generation), sources = sources()).close()
        }
        return generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<IllegalStateException>()
            .first { it.message?.contains("snapshot.generation") == true }
    }

    private fun deleteConcreteIndex() {
        val host = HttpHost.create("http://" + WowContainers.elasticsearch.httpHostAddress)
        Rest5Client.builder(host).build().use { es ->
            es.performRequest(Request("DELETE", "/${prefix}_wow_snapshot__bank__account--1"))
                .statusCode.assert().isEqualTo(OK)
        }
    }

    private fun createDatabase(name: String) {
        WowContainers.postgres.createConnection("").use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
    }

    private fun copyDatabase(from: String, to: String) {
        WowContainers.postgres.createConnection("").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity " +
                        "WHERE datname = '$from' AND pid <> pg_backend_pid()",
                )
                statement.execute("CREATE DATABASE $to WITH TEMPLATE $from")
            }
        }
    }

    private fun Host.queriedBalance(id: String): Long? {
        val answer = post(
            "/bank/account/snapshot/query",
            """{"kind":"list","filter":{"op":"eq","field":"aggregateId","value":"$id"}}""",
        )
        if (answer.status != OK) return null
        val row = answer.body?.get("list")?.values()?.firstOrNull() ?: return null
        return row["state"]?.get("balance")?.asLong()
    }

    private fun Host.eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun properties(database: String, generation: Int): Array<Pair<String, Any>> {
        val postgres = WowContainers.postgres
        return arrayOf(
            "wow.log.partitions" to 2,
            "wow.snapshot.maintenance-interval" to "1s",
            "wow.stores.postgres.type" to "postgres",
            "wow.log.store" to "postgres",
            "spring.datasource.url" to postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$database"),
            "spring.datasource.username" to postgres.username,
            "spring.datasource.password" to postgres.password,
            "spring.datasource.hikari.maximum-pool-size" to 4,
            "wow.stores.es.type" to "elasticsearch",
            "wow.stores.es.index-prefix" to prefix,
            "wow.aggregates.[$BANK.account].snapshot.store" to "es",
            "wow.aggregates.[$BANK.account].snapshot.generation" to generation,
        )
    }

    private fun sources(): List<Class<*>> = listOf(
        HostTestApp::class.java,
        ElasticsearchOwnSnapshotsTest.ElasticsearchClientConfiguration::class.java,
    )

    private companion object {
        val ACCOUNT = AggregateType(BANK, "account")
        const val OK = 200
        const val SUFFIX = 8
        const val WAIT_NANOS = 30_000_000_000L
        const val POLL_MILLIS = 200L
    }
}
