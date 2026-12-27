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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalogProtocol
import me.ahoo.wow.clickhouse.sink.ClickHouseRows
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.clickhouse.sink.FlatLineage
import me.ahoo.wow.clickhouse.sink.RecordingStatements
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.tck.FrozenSamplesSupport
import me.ahoo.wow.tck.FrozenSamplesSupport.UPDATE_PROP
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Golden fail-on-change guard for every shape the ClickHouse Sink stores, one directory per minor
 * (`frozen/<x.Y.0>/`, [FrozenSamplesSupport]):
 *
 * - `clickhouse-ddl.sql`: `wow_catalog`, `_state_events` with its `events` tuple, `_state` with its replacing order,
 *   access and flat columns, `_events`, the two materialized views and `_state_flat`.
 * - `clickhouse-rows.json`: the rows the Sink writes, a commit whose earlier events were retired among them, the
 *   `wow_catalog` row of each table, the settings that table is read with, and the formats.
 *
 * Run with `-Dwow-test.snapshot.update=true` to rewrite the current minor's files after a deliberate format change.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ClickHouseFrozenShapeGuardTest {
    private val sinks = ClickHouseSinks(
        RecordingStatements(),
        ClickHouseFrozenFixture.MANIFEST,
        governed = ClickHouseFrozenFixture.GOVERNED,
    )
    private val schema = sinks.schemaOf(ClickHouseFrozenFixture.ORDER)

    /** First: under the update switch it writes the directory the next test reads. */
    @Test
    @Order(1)
    fun `the tables, views and rows of the Sink should be the current minor's frozen samples`() {
        FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
            GOLDEN_DIR,
            FrozenSamplesSupport.currentProjectRelease(),
            linkedMapOf(DDL_FILE to renderDdl(), ROWS_FILE to renderRows()),
            System.getProperty(UPDATE_PROP) == "true",
            "ClickHouse",
        )
    }

    /** What a released minor created is never made again: a column of it that changes or goes breaks an upgrade. */
    @Test
    @Order(2)
    fun `every column and row a frozen minor wrote should still be of today's format`() {
        val today = columnsOf(renderDdl())
        val major = FrozenSamplesSupport.currentProjectRelease().major
        val directories = FrozenSamplesSupport.versionedDirectories(GOLDEN_DIR, major)
        directories.assert().describedAs("Versioned frozen directories under $GOLDEN_DIR").isNotEmpty()
        directories.forEach { directory ->
            val ddl = directory.resolve(DDL_FILE).readText()
            val frozen = columnsOf(ddl)
            frozen.size.assert().describedAs("${directory.name} tables").isEqualTo(TABLES)
            frozen.forEach { (table, columns) ->
                today[table].orEmpty().assert().describedAs("${directory.name}: $table").containsAll(columns)
            }
            FORMAT.findAll(ddl).map { it.groupValues[1] }.toSet().assert()
                .describedAs("${directory.name} formats").containsExactly(ClickHouseSinkSchema.FORMAT.toString())
            val rows = WowJson.mapper.readTree(directory.resolve(ROWS_FILE).readText()).get("wow_catalog")
            rows.properties().map { (_, row) -> row.get("format").intValue() }.toSet().assert()
                .describedAs("${directory.name} wow_catalog formats").containsExactly(ClickHouseCatalog.FORMAT)
        }
    }

    @Test
    fun `the formats of the Sink's tables and of wow_catalog should be 1`() {
        ClickHouseSinkSchema.FORMAT.assert().isEqualTo(1)
        ClickHouseSinkSchema.FORMAT_COMMENT.assert().isEqualTo("wow-sink-format:1")
        ClickHouseCatalog.FORMAT.assert().isEqualTo(1)
    }

    private fun renderDdl(): String {
        val flatView = schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint))
        return (listOf(ClickHouseCatalog.ddl(schema.database)) + schema.ddl + flatView)
            .joinToString(";\n\n", postfix = ";\n")
    }

    private fun renderRows(): String {
        val placed = ClickHouseFrozenFixture.PLACED
        val payload = linkedMapOf<String, Any?>(
            "state_events" to linkedMapOf(
                "default_events" to ClickHouseRows.rowOf(placed),
                "retired_events" to ClickHouseRows.rowOf(ClickHouseFrozenFixture.NOTED),
                "minimal" to ClickHouseRows.rowOf(ClickHouseFrozenFixture.MINIMAL),
                "client_facts" to ClickHouseRows.rowOf(placed, includeClientFacts = true),
            ),
            "state_without_history" to ClickHouseRows.rowOf(placed, history = false),
            "wow_catalog" to sinks.catalogOf(ClickHouseFrozenFixture.ORDER).associate { entry ->
                val uuid = UUID.nameUUIDFromBytes(entry.table.toByteArray()).toString()
                entry.role to WowJson.mapper.readTree(ClickHouseCatalog.rowOf(schema.database, entry, uuid))
            },
            "wow_catalog_read_settings" to ClickHouseCatalogProtocol.READ_SETTINGS.toSortedMap(),
            "formats" to linkedMapOf(
                "sink" to ClickHouseSinkSchema.FORMAT,
                "sink_comment" to ClickHouseSinkSchema.FORMAT_COMMENT,
                "wow_catalog" to ClickHouseCatalog.FORMAT,
                "wow_catalog_additive_columns" to ClickHouseCatalog.ADDITIVE_COLUMNS.map { "${it.name} ${it.type}" },
            ),
        )
        return WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
    }

    /** The column definitions of each `CREATE TABLE` of [ddl], by its first line. */
    private fun columnsOf(ddl: String): Map<String, List<String>> =
        ddl.split(";\n").map { it.trim() }.filter { it.startsWith("CREATE TABLE") }.associate { statement ->
            val lines = statement.lines()
            lines.first() to lines.dropWhile { it != "(" }.drop(1).takeWhile { it != ")" }
                .map { it.trim().removeSuffix(",") }
        }

    private companion object {
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
        const val DDL_FILE = "clickhouse-ddl.sql"
        const val ROWS_FILE = "clickhouse-rows.json"

        /** `wow_catalog`, `_state_events`, `_state` and `_events`. */
        const val TABLES = 4
        val FORMAT = Regex("wow-sink-format:(\\d+)")
    }
}
