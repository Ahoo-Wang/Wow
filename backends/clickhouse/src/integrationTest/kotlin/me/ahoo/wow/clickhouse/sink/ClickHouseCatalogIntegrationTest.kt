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

package me.ahoo.wow.clickhouse.sink

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest.Companion.client
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest.Companion.execute
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Sink's `wow_catalog` rows on a ClickHouse server (decision D241 ②): one per table, with the table's uuid, the
 * account that wrote it, and a column hash that the table's own columns reproduce.
 */
class ClickHouseCatalogIntegrationTest {
    private val database = "wow_catalog_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private fun sinks(ddl: Ddl = Ddl.AUTO) =
        ClickHouseSinks(
            ClientStatements(client),
            CatalogFixtures.MANIFEST,
            ClickHouseSinkOptions(database = database, ddl = ddl),
        )

    @Test
    fun `each table should get a row that its own metadata confirms`(): Unit = runTest {
        sinks().sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        val rows = client.queryAll(
            "SELECT `table`, toString(table_uuid) AS uuid, role, context, aggregate, writer, columns_hash, " +
                "currentUser() AS me FROM $database.wow_catalog FINAL ORDER BY `table`",
        )
        rows.map { it.getString("table") }.assert().containsExactly(
            "crm__member__events",
            "crm__member__state",
            "crm__member__state_events",
            "crm__member__state_flat",
        )
        val statements = ClientStatements(client)
        rows.forEach { row ->
            val table = row.getString("table")
            row.getString("uuid").assert().isEqualTo(statements.uuid(database, table))
            row.getString("writer").assert().isEqualTo(row.getString("me"))
            row.getString("context").assert().isEqualTo("crm")
            row.getString("aggregate").assert().isEqualTo("member")
            row.getString("columns_hash").assert().describedAs(table)
                .isEqualTo(ClickHouseCatalog.columnsHash(statements.columns(database, table)))
        }
        val sensitive = client.queryAll(
            "SELECT s.path AS path, s.level AS level, s.mask AS mask FROM $database.wow_catalog FINAL " +
                "ARRAY JOIN sensitive AS s WHERE `table` = 'crm__member__state_flat'",
        ).single()
        sensitive.getString("path").assert().isEqualTo("phone")
        sensitive.getString("level").assert().isEqualTo("display")
        sensitive.getString("mask").assert().isEqualTo("""{"keepPrefix":3,"keepSuffix":4}""")
        val stateDeclared = client.queryAll(
            "SELECT path FROM $database.wow_catalog FINAL ARRAY JOIN declared_paths AS path " +
                "WHERE `table` = 'crm__member__state' ORDER BY path",
        ).map { it.getString("path") }
        stateDeclared.assert().contains("state.phone", "state.address.street", "state.cards.{key}")
        client.queryAll(
            "SELECT length(declared_paths) AS n FROM $database.wow_catalog FINAL " +
                "WHERE `table` = 'crm__member__state_flat'",
        ).single().getLong("n").assert().isEqualTo(0)
    }

    @Test
    fun `a fresh wow_catalog should have exactly the declared columns, and a sink should alter none it finds`(): Unit =
        runTest {
            sinks(Ddl.AUTO).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            val statements = ClientStatements(client)
            statements.columns(database, ClickHouseCatalog.TABLE).map { it.name }.assert()
                .isEqualTo(ClickHouseCatalog.COLUMNS.map { it.name })
            // One that lacks a column of the format, which only a pre-release made, is left as it is.
            execute("DROP TABLE $database.wow_catalog")
            val lacking = ClickHouseCatalog.COLUMNS.filter { it.name != ClickHouseCatalog.DECLARED_PATHS }
            execute(
                "CREATE TABLE $database.wow_catalog (" +
                    lacking.joinToString(", ") { "`${it.name}` ${it.type}" } +
                    ") ENGINE = ReplacingMergeTree(written_at) ORDER BY (`database`, `table`, fingerprint)",
            )
            sinks(Ddl.AUTO).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            statements.columns(database, ClickHouseCatalog.TABLE).map { it.name }.assert()
                .isEqualTo(lacking.map { it.name })
        }

    @Test
    fun `another node writing the same content should leave one row per table`(): Unit = runTest {
        sinks().sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        sinks(Ddl.VALIDATE).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 2)))
        sinks(Ddl.NONE).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER, version = 3)))
        client.queryAll("SELECT count() AS n FROM $database.wow_catalog FINAL").single().getLong("n")
            .assert().isEqualTo(4)
    }

    @Test
    fun `without wow_catalog the sink should write its records all the same`(): Unit = runTest {
        sinks().sinkOf("crm", "member").prepare()
        execute("DROP TABLE $database.wow_catalog")
        sinks(Ddl.VALIDATE).sinkOf("crm", "member").write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
        client.queryAll("SELECT count() AS n FROM $database.crm__member__state_events").single().getLong("n")
            .assert().isEqualTo(1)
    }

    private companion object {
        val databases = AtomicInteger()
    }
}
