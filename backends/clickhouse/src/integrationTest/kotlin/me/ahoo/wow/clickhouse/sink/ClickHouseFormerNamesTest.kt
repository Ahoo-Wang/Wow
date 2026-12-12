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
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * A release candidate's Sink named an aggregate's tables `<ctx>_<agg>_<suffix>`; this version names them
 * `<ctx>__<agg>__<suffix>` (#8640). The page's way to keep the rows without a replay, for the tables a Sink created on
 * one node: with every node stopped, drop the two materialized views and the flat view, which hold no rows and name the
 * tables they read and fill, rename the three tables, and resume the generation that wrote them. The Sink creates the
 * views again over the renamed tables, which then read every row written before under the new names, and a commit
 * after the restart lands once.
 */
class ClickHouseFormerNamesTest {
    private val database = "wow_former_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private fun sinks(ddl: Ddl = Ddl.AUTO) =
        ClickHouseSinks(ClientStatements(client), SinkFixtures.MANIFEST, ClickHouseSinkOptions(database, ddl = ddl))

    @Test
    fun `tables renamed by hand, their views dropped, should be read under the new names and written once more`() =
        runTest {
            renamedAfter(upgradedNodeRan = false)
        }

    @Test
    fun `tables renamed by hand after an upgraded node made the new ones should be read and written once more`() =
        runTest {
            renamedAfter(upgradedNodeRan = true)
        }

    /**
     * A release candidate's tables holding commit 1; when [upgradedNodeRan], a node of this version that wrote commit 1
     * again into the new tables it made; then the page's steps, and the next commit written by this version.
     */
    private suspend fun renamedAfter(upgradedNodeRan: Boolean) {
        val schema = sinks().schemaOf(ORDER)
        val former = ClickHouseSinkSchema.formerNamesOf(ORDER).entries.associate { (old, new) -> new to old }
        formerTables(schema, former)
        ClientStatements(client).insert(schema.qualified(former.getValue(schema.stateEvents)), "rc") { output ->
            ClickHouseRows.writeBody(listOf(recordOf(version = 1)), output, history = true)
        }
        count(former.getValue(schema.state)).assert().isEqualTo(1)
        if (upgradedNodeRan) {
            sinks().sinkOf("shop", "order").write(listOf(recordOf(version = 1)))
            count(schema.stateEvents).assert().isEqualTo(1)
        }

        // The page's steps, every node stopped: the old views, then the new views and tables a node made.
        val views = listOf(schema.stateView, schema.eventsView, schema.stateFlat)
        views.forEach { execute("DROP VIEW $database.`${former.getValue(it)}`") }
        val tables = listOf(schema.stateEvents, schema.state, schema.events)
        if (upgradedNodeRan) {
            (views + tables).forEach { execute("DROP TABLE $database.`$it`") }
        }
        execute("RENAME TABLE " + tables.joinToString(", ") { "$database.`${former.getValue(it)}` TO $database.`$it`" })

        sinks().sinkOf("shop", "order").write(listOf(recordOf(version = 2)))

        versions(schema.stateEvents, final = true).assert().containsExactly(1, 2)
        versions(schema.stateEvents, final = false).assert().containsExactly(1, 2)
        versions(schema.state, final = true).assert().containsExactly(2)
        versions(schema.stateFlat, final = false).assert().containsExactly(2)
        count(schema.events).assert().isEqualTo(count(schema.stateEvents) * EVENTS_PER_COMMIT)
        former.values.forEach { exists(it).assert().describedAs(it).isFalse() }
        sinks(Ddl.VALIDATE).sinkOf("shop", "order").prepare()
    }

    /** The tables and views a release candidate's Sink made for the order: this version's, under its names. */
    private fun formerTables(schema: ClickHouseSinkSchema, former: Map<String, String>) {
        (schema.ddl + schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint))).forEach { statement ->
            execute(former.entries.fold(statement) { each, (new, old) -> each.replace("`$new`", "`$old`") })
        }
    }

    private fun versions(table: String, final: Boolean): List<Int> = client.queryAll(
        "SELECT version FROM $database.`$table`${if (final) " FINAL" else ""} ORDER BY version",
    ).map { it.getInteger("version") }

    private fun count(table: String): Long =
        client.queryAll("SELECT count() AS n FROM $database.`$table` FINAL").single().getLong("n")

    private fun exists(table: String): Boolean = client.queryAll(
        "SELECT count() AS n FROM system.tables WHERE database = '$database' AND name = '$table'",
    ).single().getLong("n") > 0

    private companion object {
        val databases = AtomicInteger()

        /** The events of each commit [recordOf] makes. */
        val EVENTS_PER_COMMIT = recordOf().events.size.toLong()
    }
}
