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

package me.ahoo.wow.spring.boot.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.QueryOutcomes
import me.ahoo.wow.spring.boot.assertCountCache
import me.ahoo.wow.spring.boot.assertHandoff
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import javax.sql.DataSource

/**
 * A host on PostgreSQL whose snapshots are queried by the PostgreSQL query backend (6.2a), chosen by the classpath
 * as its stores are (decision D110), and whose `x-wow-index` indexes are created at startup (decision D151).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresQueryHostTest {
    private val postgres = WowContainers.newPostgres().also { it.start() }
    private val host = startHost(
        "wow.log.partitions" to 4,
        "spring.datasource.url" to postgres.jdbcUrl,
        "spring.datasource.username" to postgres.username,
        "spring.datasource.password" to postgres.password,
        "spring.datasource.hikari.maximum-pool-size" to 8,
        sources = listOf(HostTestApp::class.java, QueryOutcomes::class.java),
    )
    private val account = AggregateType(BANK, "account")

    @AfterAll
    fun close() {
        host.close()
        postgres.stop()
    }

    @Test
    fun `the node's own commits should reach its snapshot subscription in memory on PostgreSQL (decision D249)`() {
        host.assertHandoff()
    }

    @Test
    fun `the declared index should be created at startup and kept by a validating start`() {
        val report = host.context.getBean(QueryIndexesLifecycle::class.java).reports.getValue(account)
        // The declared name whole, after as much of the table's name as the stem's length leaves, then the fingerprint.
        val index = report.created.single()
        index.assert().startsWith("wow_snapshot__bank__accou_ix_account_owner" + QueryIndexNames.MARK)
        host.context.getBean(DataSource::class.java).connection.use { connection ->
            connection.prepareStatement(
                "SELECT indexname FROM pg_indexes WHERE tablename = 'wow_snapshot__bank__account'"
            )
                .executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }.assert().contains(index)
        validatingHost().use { validating ->
            val lifecycle = validating.context.getBean(QueryIndexesLifecycle::class.java)
            lifecycle.reports.getValue(account).assert().isEqualTo(QueryIndexReport.NONE)
            // A validating start is refused while a declared index is missing.
            host.context.getBean(DataSource::class.java).connection.use { connection ->
                connection.createStatement().use { it.execute("DROP INDEX \"$index\"") }
            }
            try {
                lifecycle.stop()
                assertThrows<WowConfigurationException> { lifecycle.start() }
                    .also { it.key.assert().isEqualTo("wow.ddl") }
                    .message.assert().contains(index)
            } finally {
                host.context.getBean(QueryIndexesLifecycle::class.java).apply {
                    stop()
                    start()
                }
            }
        }
    }

    @Test
    fun `the access indexes of the log should be created at startup and kept by a validating start`() {
        val log = "wow_log__bank__account"
        val indexes = host.context.getBean(QueryIndexesLifecycle::class.java).eventReports.getValue(account).created
        indexes.map { it.substringBefore(QueryIndexNames.MARK) }.assert()
            .containsExactlyInAnyOrder("${log}_access_owner", "${log}_access_space")
        host.context.getBean(DataSource::class.java).connection.use { connection ->
            connection.prepareStatement("SELECT indexname FROM pg_indexes WHERE tablename = '$log'")
                .executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }.assert().containsAll(indexes)
        validatingHost().use { validating ->
            validating.context.getBean(QueryIndexesLifecycle::class.java).eventReports.getValue(account)
                .assert().isEqualTo(QueryIndexReport.NONE)
        }
    }

    private fun validatingHost() = startHost(
        "wow.log.partitions" to 4,
        "wow.ddl" to "validate",
        "spring.datasource.url" to postgres.jdbcUrl,
        "spring.datasource.username" to postgres.username,
        "spring.datasource.password" to postgres.password,
        "spring.datasource.hikari.maximum-pool-size" to 8,
        sources = listOf(HostTestApp::class.java),
    )

    @Test
    fun `counts should be cached on PostgreSQL until a snapshot is written`() {
        host.assertCountCache()
    }

    @Test
    fun `a state without a snapshot should be read from the log on PostgreSQL (decision D246)`() {
        val opened = host.post("/bank/account/open-account", """{"owner":"log-pat"}""")
        opened.status.assert().isEqualTo(200)
        val id = opened.body!!["ref"]["id"].asString()
        host.post("/bank/account/$id/deposit", """{"amount":4}""").status.assert().isEqualTo(200)
        host.context.getBean(DataSource::class.java).connection.use { connection ->
            connection.prepareStatement("DELETE FROM wow_snapshot__bank__account WHERE aggregate_id = ?").use {
                it.setString(1, id)
                it.executeUpdate().assert().isEqualTo(1)
            }
        }
        val state = host.get("/bank/account/$id/state")
        state.status.assert().isEqualTo(200)
        state.headers.eTag!!.matches(Regex("\"2-[0-9a-f]{16}\"")).assert().isTrue()
        state.body!!["state"]["balance"].asLong().assert().isEqualTo(4)
        host.get("/bank/account/none-$id/state").status.assert().isEqualTo(404)
    }

    @Test
    fun `the snapshots should be queried over HTTP on PostgreSQL`() {
        host.context.getBean(HttpQueries::class.java).snapshots(account).assert().isNotNull()
        val ids = listOf("pia", "ola").map { owner ->
            val opened = host.post("/bank/account/open-account", """{"owner":"$owner"}""")
            opened.status.assert().isEqualTo(200)
            opened.body!!["ref"]["id"].asString()
        }
        host.post("/bank/account/${ids[0]}/deposit", """{"amount":5}""").status.assert().isEqualTo(200)
        val listed = host.post(
            "/bank/account/snapshot/query",
            """{"kind":"list","filter":{"op":"in","field":"aggregateId","values":${ids.map { "\"$it\"" }}},
               "sort":[{"field":"state.owner","direction":"asc"}]}""",
        )
        listed.status.assert().isEqualTo(200)
        listed.body!!["list"].values().map { it["state"]["owner"].asString() }.assert().containsExactly("ola", "pia")
        listed.body!!["list"][1]["state"]["balance"].asLong().assert().isEqualTo(5)
        listed.body!!["list"][1]["version"].asInt().assert().isEqualTo(2)
        val counted = host.post(
            "/bank/account/snapshot/query",
            """{"kind":"count","filter":{"op":"eq","field":"state.owner","value":"pia"}}""",
        )
        counted.body!!["count"].asLong().assert().isEqualTo(1)
        val described = host.get("/bank/account/snapshot/query")
        described.status.assert().isEqualTo(200)
        described.headers.eTag.assert().isEqualTo("\"${described.body!!["version"].asString()}\"")
    }

    @Test
    fun `the events should be queried over HTTP from the log in place (decision D235)`() {
        val opened = host.post("/bank/account/open-account", """{"owner":"events-pg"}""")
        opened.status.assert().isEqualTo(200)
        val id = opened.body!!["ref"]["id"].asString()
        host.post("/bank/account/$id/deposit", """{"amount":7}""").status.assert().isEqualTo(200)
        val listed = host.post("/bank/account/events/query", """{"kind":"list","filter":{"op":"id","value":"$id"}}""")
        listed.status.assert().isEqualTo(200)
        listed.body!!["list"].values().map { it["version"].asInt() }.assert().containsExactly(1, 2)
        // Per-event analytics expand the events; a commit's events are counted one by one.
        val expanded = host.post(
            "/bank/account/events/query",
            """{"kind":"aggregate","filter":{"op":"id","value":"$id"},"elements":[{"path":"events"}],""" +
                """"metrics":[{"type":"count","alias":"n"}]}""",
        )
        expanded.status.assert().isEqualTo(200)
        expanded.body!!["rows"][0]["n"].asLong().assert().isEqualTo(
            listed.body!!["list"].values().sumOf { it["events"].size() }.toLong(),
        )
        val counted = host.post("/bank/account/events/query", """{"kind":"count","filter":{"op":"match-all"}}""")
        counted.body!!["count"].asLong().assert().isGreaterThanOrEqualTo(2)
        host.get("/bank/account/events/query").body!!["model"].asString().assert().isEqualTo("events")
    }
}
