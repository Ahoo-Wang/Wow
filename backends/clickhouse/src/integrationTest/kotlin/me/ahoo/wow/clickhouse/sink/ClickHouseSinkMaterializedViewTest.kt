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
 * The Sink's materialized views validated against ClickHouse's `system.tables` (#8766): engine (`MaterializedView`),
 * `TO` target (resolved to local tables for `Distributed` layouts), and `SELECT` definition.
 */
class ClickHouseSinkMaterializedViewTest {
    private val database = "wow_mv_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS `$database`")
    }

    private fun sinks(ddl: Ddl = Ddl.AUTO, db: String = database) = ClickHouseSinks(
        ClientStatements(client),
        SinkFixtures.MANIFEST,
        ClickHouseSinkOptions(db, ddl = ddl),
    )

    private suspend fun refusal(ddl: Ddl, db: String = database): String? =
        runCatching { sinks(ddl, db).sinkOf("shop", "order").write(listOf(recordOf())) }
            .exceptionOrNull()?.message

    private fun count(table: String, db: String = database): Long =
        client.queryAll("SELECT count() AS n FROM `$db`.`$table`").single().getLong("n")

    @Test
    fun `valid materialized views should pass auto and validate, including databases with special characters`(): Unit =
        runTest {
            val dashed = "wow-mv-${databases.incrementAndGet()}"
            execute("CREATE DATABASE IF NOT EXISTS `$dashed`")
            sinks(Ddl.AUTO, dashed).sinkOf("shop", "order").write(listOf(recordOf()))
            sinks(Ddl.VALIDATE, dashed).sinkOf("shop", "order").prepare()
            sinks(Ddl.AUTO, dashed).sinkOf("shop", "order").prepare()
            count("shop__order__state", dashed).assert().isEqualTo(1)
            count("shop__order__events", dashed).assert().isEqualTo(2)
        }

    @Test
    fun `a state materialized view altered with WHERE 1 = 0 should be refused by validate and auto`(): Unit = runTest {
        sinks(Ddl.AUTO).sinkOf("shop", "order").prepare()
        execute("DROP VIEW `$database`.`shop__order__state_mv`")
        val schema = sinks().schemaOf(ORDER)
        val altered = schema.ddl[3].replace(
            "FROM `$database`.`shop__order__state_events`)",
            "FROM `$database`.`shop__order__state_events` WHERE 1 = 0)",
        )
        execute(altered)
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            refusal(ddl).assert()
                .contains("are not the Sink's")
                .contains("shop__order__state_mv selects (")
                .contains("WHERE 1 = 0")
                .contains("where the Sink selects (")
        }
        count("shop__order__state_events").assert().isEqualTo(0)
    }

    @Test
    fun `an events materialized view altered with WHERE 1 = 0 should be refused by validate and auto`(): Unit = runTest {
        sinks(Ddl.AUTO).sinkOf("shop", "order").prepare()
        execute("DROP VIEW `$database`.`shop__order__events_mv`")
        val schema = sinks().schemaOf(ORDER)
        val altered = schema.ddl[4].replace(
            "ARRAY JOIN events AS event, arrayEnumerate(events) AS event_index)",
            "ARRAY JOIN events AS event, arrayEnumerate(events) AS event_index WHERE 1 = 0)",
        )
        execute(altered)
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            refusal(ddl).assert()
                .contains("are not the Sink's")
                .contains("shop__order__events_mv selects (")
                .contains("WHERE 1 = 0")
                .contains("where the Sink selects (")
        }
        count("shop__order__state_events").assert().isEqualTo(0)
    }

    @Test
    fun `a materialized view pointing to another target table should be refused by validate and auto`(): Unit = runTest {
        sinks(Ddl.AUTO).sinkOf("shop", "order").prepare()
        execute("CREATE TABLE `$database`.`other_state` AS `$database`.`shop__order__state`")
        execute("DROP VIEW `$database`.`shop__order__state_mv`")
        val schema = sinks().schemaOf(ORDER)
        execute(schema.ddl[3].replace("TO `$database`.`shop__order__state`", "TO `$database`.`other_state`"))
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            refusal(ddl).assert()
                .contains("are not the Sink's")
                .contains("shop__order__state_mv writes to `$database`.`other_state`")
                .contains("where the Sink writes to `$database`.`shop__order__state`")
        }
        count("shop__order__state_events").assert().isEqualTo(0)
    }

    @Test
    fun `a materialized view without a TO target should be refused by validate and auto`(): Unit = runTest {
        sinks(Ddl.AUTO).sinkOf("shop", "order").prepare()
        execute("DROP VIEW `$database`.`shop__order__state_mv`")
        val schema = sinks().schemaOf(ORDER)
        execute(schema.ddl[3].replace("TO `$database`.`shop__order__state`", "ENGINE = Memory"))
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            refusal(ddl).assert()
                .contains("are not the Sink's")
                .contains("shop__order__state_mv has no target table")
                .contains("where the Sink writes to `$database`.`shop__order__state`")
        }
        count("shop__order__state_events").assert().isEqualTo(0)
    }

    @Test
    fun `a plain VIEW keeping the format comment should be refused by validate and auto`(): Unit = runTest {
        sinks(Ddl.AUTO).sinkOf("shop", "order").prepare()
        execute("DROP VIEW `$database`.`shop__order__state_mv`")
        val columns = ClickHouseSinkSchema.STATE_COLUMNS.dropLast(1).joinToString(", ") { it.name }
        execute(
            "CREATE VIEW `$database`.`shop__order__state_mv` AS " +
                "(SELECT $columns FROM `$database`.`shop__order__state_events`) " +
                "COMMENT '${ClickHouseSinkSchema.FORMAT_COMMENT}'",
        )
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            refusal(ddl).assert()
                .contains("are not the Sink's")
                .contains("shop__order__state_mv is a View, where the Sink makes a MaterializedView")
        }
        count("shop__order__state_events").assert().isEqualTo(0)
    }

    @Test
    fun `a Distributed layout with local materialized views should pass validate and refuse an altered local view`(): Unit =
        runTest {
            val schema = sinks().schemaOf(ORDER)
            // Create local tables, Distributed tables in front, and materialized views between the local tables.
            val localStateEvents = schema.ddl[0].replace(
                "`shop__order__state_events`",
                "`shop__order__state_events_local`"
            )
            val localState = schema.ddl[1].replace("`shop__order__state`", "`shop__order__state_local`")
            val localEvents = schema.ddl[2].replace("`shop__order__events`", "`shop__order__events_local`")
            execute(localStateEvents)
            execute(localState)
            execute(localEvents)
            listOf("shop__order__state_events", "shop__order__state", "shop__order__events").forEach { table ->
                execute(
                    "CREATE TABLE `$database`.`$table` AS `$database`.`${table}_local` " +
                        "ENGINE = Distributed('default', `$database`, `${table}_local`, sipHash64(tenant_id, aggregate_id)) " +
                        "COMMENT '${ClickHouseSinkSchema.FORMAT_COMMENT}'",
                )
            }
            val localStateMv = schema.ddl[3]
                .replace("`shop__order__state`", "`shop__order__state_local`")
                .replace("`shop__order__state_events`", "`shop__order__state_events_local`")
            val localEventsMv = schema.ddl[4]
                .replace("`shop__order__events`", "`shop__order__events_local`")
                .replace("`shop__order__state_events`", "`shop__order__state_events_local`")
            execute(localStateMv)
            execute(localEventsMv)
            execute(schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint)))

            // Valid Distributed + local MV layout passes validate.
            sinks(Ddl.VALIDATE).sinkOf("shop", "order").prepare()

            // Altering the local MV to filter out rows is refused.
            execute("DROP VIEW `$database`.`shop__order__state_mv`")
            execute(
                localStateMv.replace(
                    "FROM `$database`.`shop__order__state_events_local`)",
                    "FROM `$database`.`shop__order__state_events_local` WHERE 1 = 0)",
                ),
            )
            refusal(Ddl.VALIDATE).assert()
                .contains("shop__order__state_mv selects (")
                .contains("WHERE 1 = 0")
                .contains("shop__order__state_events_local")
        }

    private companion object {
        val databases = AtomicInteger()
    }
}
