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

package me.ahoo.wow.clickhouse

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseFrozenFixture.COMMITS
import me.ahoo.wow.clickhouse.ClickHouseFrozenFixture.GOVERNED
import me.ahoo.wow.clickhouse.ClickHouseFrozenFixture.MANIFEST
import me.ahoo.wow.clickhouse.ClickHouseFrozenFixture.NOTED
import me.ahoo.wow.clickhouse.ClickHouseFrozenFixture.ORDER
import me.ahoo.wow.clickhouse.ClickHouseFrozenFixture.PAID
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.clickhouse.sink.ClickHouseSink
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest.Companion.client
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest.Companion.execute
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.clickhouse.sink.ClickHouseStatements
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.clickhouse.sink.insert
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.tck.FrozenSamplesSupport
import me.ahoo.wow.tck.FrozenSamplesSupport.UPDATE_PROP
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Persisted sample regression tests for ClickHouse, as the event stores have them (#10425):
 *
 * 1. **Writer:** writes fixed commits of a governed order through the Sink, one whose earlier events were retired among
 *    them, and holds the statements it ran and the rows of every table to the current minor's `frozen/<x.Y.0>/`
 *    directory while the version is a pre-release of that minor ([FrozenSamplesSupport]).
 * 2. **Reader:** for every `frozen/<x.Y.0>/` directory of the current major, makes its tables and raw rows in a new
 *    database, has the running version prepare them under `auto` and `validate` as at an upgrade, reads every table
 *    back against that release's own literals ([ClickHouseFrozenExpectations]), and writes on.
 *
 * What differs from run to run is frozen as a placeholder: the database's name, and a `wow_catalog` row's `table_uuid`
 * and `written_at`. Its `writer`, which the server computes, is no part of a stored row's insert and is left out.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ClickHouseFrozenSamplesTest {
    /** First: under the update switch it writes the directory the reader reads. */
    @Test
    @Order(1)
    fun `current minor's frozen directory exists and matches the ClickHouse tables while pre-release`(): Unit =
        runBlocking {
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                GOLDEN_DIR,
                FrozenSamplesSupport.currentProjectRelease(),
                capture(),
                System.getProperty(UPDATE_PROP) == "true",
                "ClickHouse",
            )
        }

    @Test
    @Order(2)
    fun `every frozen release directory upgrades under auto and validate, reads as written and is written on`(): Unit =
        runBlocking {
            val major = FrozenSamplesSupport.currentProjectRelease().major
            val directories = FrozenSamplesSupport.versionedDirectories(GOLDEN_DIR, major)
            directories.assert().describedAs("Versioned frozen sample directories under $GOLDEN_DIR").isNotEmpty()
            directories.forEach { verify(it) }
        }

    private suspend fun capture(): Map<String, String> = withDatabase("write") { database ->
        val statements = RecordingDdl(ClientStatements(client))
        val sink = sinkOf(database, Ddl.AUTO, statements)
        COMMITS.forEach { sink.write(listOf(it)) }
        val schema = statements.executed.joinToString(";\n\n", postfix = ";\n")
            .replace("`$database`", "`$FROZEN_DATABASE`")
        val records = TABLES.associateWith { table ->
            // `FINAL`, so that a merge ClickHouse ran in between changes nothing; the view reads with it already.
            val merged = if (table == STATE_FLAT) "" else " FINAL"
            rowsOf("SELECT * FROM `$database`.`$table`$merged")
                .onEach { if (table == ClickHouseCatalog.TABLE) freeze(it) }
                .sortedBy { WowJson.mapper.writeValueAsString(it) }
        }
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(records) + "\n"
        linkedMapOf(SCHEMA_FILE to schema, RECORDS_FILE to rendered)
    }

    /** Gives the `wow_catalog` [row] a placeholder for each value that differs from run to run. */
    private fun freeze(row: ObjectNode) {
        row.put("database", FROZEN_DATABASE)
        row.put("table_uuid", frozenUuidOf(row.get("table").stringValue()))
        row.put("written_at", FROZEN_WRITTEN_AT)
    }

    private fun frozenUuidOf(table: String): String = UUID.nameUUIDFromBytes(table.toByteArray()).toString()

    private suspend fun verify(directory: Path) {
        val release = directory.name
        val expected = ClickHouseFrozenExpectations.of(release)
        withDatabase("read") { database ->
            restore(
                database,
                directory.resolve(SCHEMA_FILE).readText(),
                WowJson.mapper.readTree(directory.resolve(RECORDS_FILE).readText()),
            )
            verifyCatalog(release, database, expected)
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { sinkOf(database, it).prepare() }
            verifyTables(release, database, expected)
            verifyDescribedAnew(release, database)
            verifyWrittenOn(release, database, expected)
        }
    }

    /**
     * Makes the tables of [schema] in [database] and fills each with its rows of [records]; the views after them, so
     * that a materialized view adds no row of its own to what the release's tables held.
     */
    private suspend fun restore(database: String, schema: String, records: JsonNode) {
        val (views, tables) = schema.replace("`$FROZEN_DATABASE`", "`$database`").split(";\n")
            .map { it.trim() }.filter { it.isNotEmpty() }
            .partition { VIEW.containsMatchIn(it) }
        tables.forEach { execute(it) }
        val statements = ClientStatements(client)
        TABLES.filter { it != STATE_FLAT }.forEach { table ->
            val rows = records.get(table).values().map { it as ObjectNode }
            rows.isEmpty().assert().describedAs("Frozen rows of $table").isFalse()
            if (table == ClickHouseCatalog.TABLE) {
                rows.forEach { it.put("database", database) }
            }
            val body = rows.joinToString("\n", postfix = "\n") { WowJson.mapper.writeValueAsString(it) }
            statements.insert("`$database`.`$table`", body.toByteArray(), "frozen:$table")
        }
        views.forEach { execute(it) }
    }

    /** The `wow_catalog` rows as the release wrote them, read before the running version describes the tables again. */
    private suspend fun verifyCatalog(release: String, database: String, expected: ClickHouseFrozenExpectations) {
        val catalog = "`$database`.`${ClickHouseCatalog.TABLE}` FINAL"
        rowsOf(
            "SELECT `table`, role, " +
                "arrayMap(a -> concat(a.name, ':', a.type, ':', toString(a.multiple)), access_attributes) AS access_columns, " +
                "arraySort(arrayMap((name, revision) -> concat(name, ':', toString(revision)), " +
                "mapKeys(event_revisions), mapValues(event_revisions))) AS revisions, " +
                "declared_paths AS declared FROM $catalog ORDER BY `table`",
        ).assert().describedAs("$release wow_catalog").isEqualTo(expected.catalog.map(::treeOf))
        rowsOf(
            "SELECT format, service, context, aggregate, ownership, tenant_column, owner_column, space_column, " +
                "arraySort(s -> s.path, sensitive) AS sensitive, arraySort(r -> r.path, `references`) AS `references`, " +
                "access, access_policy_mode, access_policy_digest, access_policy_rule FROM $catalog WHERE `table` = '$STATE'",
        ).single().assert().describedAs("$release wow_catalog of $STATE").isEqualTo(treeOf(expected.stateCatalog))

        rowsOf("SELECT * FROM $catalog").forEach { row ->
            val table = row.get("table").stringValue()
            row.get("table_uuid").stringValue().assert().describedAs("$release $table").isEqualTo(frozenUuidOf(table))
            // The hash is of the columns that stand beside it.
            val columns = row.get(ClickHouseCatalog.TABLE_COLUMNS).values().map {
                ClickHouseColumn(it.get("name").stringValue(), it.get("type").stringValue())
            }
            row.get("columns_hash").stringValue().assert().describedAs("$release $table columns_hash")
                .isEqualTo(ClickHouseCatalog.columnsHash(columns))
        }
    }

    private suspend fun verifyTables(release: String, database: String, expected: ClickHouseFrozenExpectations) {
        rowsOf("SELECT * FROM `$database`.`$STATE_EVENTS` FINAL WHERE aggregate_id = 'order-1' AND version = 1")
            .single().assert().describedAs("$release $STATE_EVENTS").isEqualTo(treeOf(expected.placedCommit))
        rowsOf(
            "SELECT id, commit_time, deleted, arrayMap(e -> e.name, events) AS names, " +
                "arrayMap(e -> e.index, events) AS positions, access_as_of, access_as_of_epoch " +
                "FROM `$database`.`$STATE_EVENTS` FINAL ORDER BY aggregate_id, version",
        ).assert().describedAs("$release $STATE_EVENTS commits").isEqualTo(expected.commits.map(::treeOf))
        eventsOf(database).assert().describedAs("$release $EVENTS").isEqualTo(expected.events.map(::treeOf))
        rowsOf(
            "SELECT id, toString(replacing_order) AS replacing_order, schema_fingerprint, access_as_of, " +
                "access_as_of_epoch FROM `$database`.`$STATE` FINAL ORDER BY aggregate_id",
        ).assert().describedAs("$release $STATE").isEqualTo(expected.states.map(::treeOf))
        rowsOf("SELECT * FROM `$database`.`$STATE_FLAT` ORDER BY aggregate_id")
            .assert().describedAs("$release $STATE_FLAT").isEqualTo(expected.flatStates.map(::treeOf))
    }

    /** The Sink prepared the tables, so `wow_catalog` describes each by the uuid it has here, in today's format. */
    private suspend fun verifyDescribedAnew(release: String, database: String) {
        val described = TABLES - ClickHouseCatalog.TABLE
        val live = ClientStatements(client).snapshot(database, described)
        val rows = rowsOf(
            "SELECT `table`, toString(table_uuid) AS uuid, format FROM `$database`.`${ClickHouseCatalog.TABLE}` FINAL",
        )
        described.forEach { table ->
            rows.filter { it.get("table").stringValue() == table }.map { it.get("uuid").stringValue() }.assert()
                .describedAs("$release wow_catalog uuids of $table").contains(checkNotNull(live.uuid(table)))
        }
        rows.map { it.get("format").intValue() }.toSet().assert()
            .describedAs("$release wow_catalog formats").containsExactly(ClickHouseCatalog.FORMAT)
    }

    /**
     * A replay of a commit the release wrote, beside a new commit: the replayed event replaces its own row, at the
     * stored position it had, and the new commit is the aggregate's state.
     */
    private suspend fun verifyWrittenOn(release: String, database: String, expected: ClickHouseFrozenExpectations) {
        val next = PAID.copyWith(
            version = 4,
            commandId = "command-5",
            requestId = "request-5",
            state = PublishedState.ofText(4, "fingerprint-1", """{"status":"PAID","quantity":5}"""),
            accessVersion = 4,
        )
        sinkOf(database, Ddl.AUTO).write(listOf(NOTED, next))
        eventsOf(database).filterNot { it.get("id").stringValue() == next.id }.assert()
            .describedAs("$release $EVENTS replayed").isEqualTo(expected.events.map(::treeOf))
        rowsOf("SELECT version, quantity FROM `$database`.`$STATE_FLAT` WHERE aggregate_id = 'order-1'").assert()
            .describedAs("$release $STATE_FLAT written on")
            .isEqualTo(listOf(treeOf("""{"version":4,"quantity":"5"}""")))
    }

    private suspend fun eventsOf(database: String): List<ObjectNode> = rowsOf(
        "SELECT id, event_index, event_name, event_revision, body, command_id, causation_id " +
            "FROM `$database`.`$EVENTS` FINAL ORDER BY aggregate_id, version, event_index",
    )

    private suspend fun rowsOf(sql: String): List<ObjectNode> =
        ClickHouseJsonRows.list(client = client, sql = sql, settings = READ_SETTINGS)

    private fun treeOf(json: String): JsonNode = WowJson.mapper.readTree(json)

    private fun sinkOf(
        database: String,
        ddl: Ddl,
        statements: ClickHouseStatements = ClientStatements(client),
    ): ClickHouseSink = ClickHouseSinks(
        statements,
        MANIFEST,
        ClickHouseSinkOptions(database = database, ddl = ddl),
        governed = GOVERNED,
    ).sinkOf(ORDER.context, ORDER.name)

    private suspend fun <T> withDatabase(purpose: String, block: suspend (String) -> T): T {
        val database = "wow_frozen_${purpose}_${databases.incrementAndGet()}"
        execute("CREATE DATABASE `$database`")
        return try {
            block(database)
        } finally {
            execute("DROP DATABASE IF EXISTS `$database`")
        }
    }

    /** The statements of a server, keeping the text of the DDL the Sink runs. */
    private class RecordingDdl(private val statements: ClickHouseStatements) : ClickHouseStatements by statements {
        val executed = mutableListOf<String>()

        override suspend fun execute(sql: String) {
            statements.execute(sql)
            executed += sql
        }
    }

    private companion object {
        val databases = AtomicInteger()
        val GOLDEN_DIR: Path = Path.of("src/integrationTest/resources/frozen")
        const val SCHEMA_FILE = "schema.sql"
        const val RECORDS_FILE = "records.json"

        /** What the samples name the database they were written in, and when a `wow_catalog` row was written. */
        const val FROZEN_DATABASE = "frozen"
        const val FROZEN_WRITTEN_AT = "2026-01-01 00:00:00.000"

        const val STATE_EVENTS = "shop__order__state_events"
        const val STATE = "shop__order__state"
        const val EVENTS = "shop__order__events"
        const val STATE_FLAT = "shop__order__state_flat"
        val TABLES = listOf(ClickHouseCatalog.TABLE, STATE_EVENTS, STATE, EVENTS, STATE_FLAT)
        val VIEW = Regex("^CREATE (OR REPLACE |MATERIALIZED )?VIEW ")

        /** Wide numbers as text, whatever the server's version does by default. */
        val READ_SETTINGS = ClickHouseCatalogProtocol.READ_SETTINGS + mapOf(
            "output_format_json_quote_64bit_integers" to "1",
            "output_format_json_quote_decimals" to "1",
        )
    }
}
