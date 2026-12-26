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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * How the Sink's tables keep their rows, checked against what ClickHouse answers (#8546): a table of another engine,
 * order or partition is refused by `auto` and by `validate`, naming the difference, since a read with `FINAL` then
 * counts otherwise; a history table kept for another time than `history.ttl` says has its TTL changed by `auto` and is
 * refused by `validate`, naming the statement that changes it.
 */
class ClickHouseSinkEngineTest {
    private val database = "wow_engine_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private fun sinks(ddl: Ddl = Ddl.AUTO, ttl: Duration? = null) = ClickHouseSinks(
        ClientStatements(client),
        SinkFixtures.MANIFEST,
        ClickHouseSinkOptions(database, ddl = ddl, aggregates = mapOf(ORDER to AggregateSinkOptions(historyTtl = ttl))),
    )

    private fun refusal(ddl: Ddl, ttl: Duration? = null): String? =
        runCatching { kotlinx.coroutines.runBlocking { sinks(ddl, ttl).sinkOf("shop", "order").prepare() } }
            .exceptionOrNull()?.message

    @Test
    fun `the tables the Sink makes should be the Sink's, with and without a history TTL`(): Unit = runTest {
        sinks(ttl = 30.days).sinkOf("shop", "order").write(listOf(recordOf()))
        sinks(Ddl.VALIDATE, 30.days).sinkOf("shop", "order").prepare()
        val schema = sinks().schemaOf(ORDER)
        ClientStatements(client).snapshot(database, listOf(schema.state)).engine(schema.state).assert()
            .isEqualTo(ClickHouseEngine("ReplacingMergeTree", "replacing_order", "tenant_id, aggregate_id", "", null))
    }

    @Test
    fun `a state table of another order should be refused by auto and by validate, naming both orders`(): Unit = runTest {
        val schema = sinks().schemaOf(ORDER)
        (schema.ddl + schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint))).forEach { statement ->
            execute(statement.replace("ORDER BY (tenant_id, aggregate_id)\n", "ORDER BY (tenant_id)\n"))
        }
        listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            refusal(ddl).assert().contains(
                "are not the Sink's",
                "shop__order__state is ordered by (tenant_id), where the Sink orders it by (tenant_id, aggregate_id)",
            )
        }
    }

    /** The tables a pre-release made, whose `_state` kept the highest version alone (#9825), and the stated way out. */
    @Test
    fun `an earlier _state is refused, and filled again once it and its view are dropped`(): Unit = runTest {
        val schema = sinks().schemaOf(ORDER)
        schema.ddl.map { ddl -> ddl.replace("(replacing_order)", "(version)") }.forEach(::execute)
        listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            refusal(ddl).assert().contains(
                "shop__order__state is a ReplacingMergeTree(version), where the Sink makes a " +
                    "ReplacingMergeTree(replacing_order)",
                "raise the Sink's generation",
            )
        }

        execute("DROP VIEW $database.${schema.stateView}")
        execute("DROP TABLE $database.${schema.state}")
        sinks().sinkOf("shop", "order").write(listOf(recordOf()))
        sinks(Ddl.VALIDATE).sinkOf("shop", "order").prepare()
        val statements = ClientStatements(client)
        statements.snapshot(database, listOf(schema.stateEvents))
            .columns(schema.stateEvents).map { it.name }.assert().contains("access_as_of")
        statements.stateRowsOf(database, schema.state, listOf(recordOf().ref)).single()
            .get("access_as_of").intValue().assert().isEqualTo(1)

        // Dropped once more, they are filled by the replay of a commit the history's deduplication window still holds.
        execute("DROP VIEW $database.${schema.stateView}")
        execute("DROP TABLE $database.${schema.state}")
        sinks().sinkOf("shop", "order").write(listOf(recordOf()))
        statements.stateRowsOf(database, schema.state, listOf(recordOf().ref)).assert().hasSize(1)
    }

    @Test
    fun `a history TTL set after the tables were made should be refused by validate and applied by auto`(): Unit =
        runTest {
            sinks().sinkOf("shop", "order").write(listOf(recordOf()))
            val schema = sinks().schemaOf(ORDER)
            val modify = "MODIFY TTL toDateTime(commit_time) + toIntervalSecond(${30.days.inWholeSeconds})"

            refusal(Ddl.VALIDATE, 30.days).assert().contains(
                "${schema.stateEvents} keeps its rows for another time than history.ttl says",
                "ALTER TABLE `$database`.`${schema.stateEvents}` $modify",
                "ALTER TABLE `$database`.`${schema.events}` $modify",
            )
            sinks(ttl = 30.days).sinkOf("shop", "order").prepare()
            sinks(Ddl.VALIDATE, 30.days).sinkOf("shop", "order").prepare()
            ClientStatements(client).snapshot(database, listOf(schema.events)).engine(schema.events)?.ttl.assert()
                .isEqualTo("toDateTime(commit_time) + toIntervalSecond(${30.days.inWholeSeconds})")

            // Unset again, auto removes it.
            refusal(Ddl.VALIDATE).assert().contains("ALTER TABLE `$database`.`${schema.stateEvents}` REMOVE TTL")
            sinks().sinkOf("shop", "order").prepare()
            sinks(Ddl.VALIDATE).sinkOf("shop", "order").prepare()
            ClientStatements(
                client
            ).snapshot(database, listOf(schema.events)).engine(schema.events)?.ttl.assert().isNull()
        }

    @Test
    fun `a Distributed table should have the engine of its local table, whose TTL is changed on its cluster`(): Unit =
        runTest {
            execute(
                "CREATE TABLE $database.history_local (tenant_id String, commit_time DateTime64(3)) " +
                    "ENGINE = ReplacingMergeTree " +
                    "PARTITION BY toYYYYMM(commit_time) ORDER BY tenant_id",
            )
            execute(
                "CREATE TABLE $database.history AS $database.history_local " +
                    "ENGINE = Distributed('default', $database, history_local, sipHash64(tenant_id))",
            )
            val engine = ClientStatements(client).snapshot(database, listOf("history")).engine("history")
            engine.assert().isEqualTo(
                ClickHouseEngine(
                    "ReplacingMergeTree",
                    null,
                    "tenant_id",
                    "toYYYYMM(commit_time)",
                    null,
                    "`$database`.`history_local`",
                    "'default'",
                    "sipHash64(tenant_id)",
                ),
            )
            val expected = checkNotNull(engine).copy(ttl = "toDateTime(commit_time) + toIntervalSecond(60)")
            sinks().schemaOf(ORDER).ttlStatement("history", expected, engine).assert().isEqualTo(
                "ALTER TABLE `$database`.`history_local` ON CLUSTER 'default' MODIFY TTL " +
                    "toDateTime(commit_time) + toIntervalSecond(60)",
            )
            execute(
                "CREATE TABLE $database.elsewhere AS $database.history_local " +
                    "ENGINE = Distributed('default', $database, gone)",
            )
            val missingLocalEngine = ClickHouseEngine("Distributed", null, "", "", null, null, null, null)

            val snap = ClientStatements(client).snapshot(database, listOf("history", "elsewhere"))
            snap.engine("history").assert().isEqualTo(engine)
            snap.engine("elsewhere").assert().isEqualTo(missingLocalEngine)

            val otherDb = "wow_sink_engine_other_${databases.incrementAndGet()}"
            execute("CREATE DATABASE IF NOT EXISTS $otherDb")
            try {
                execute("CREATE TABLE $otherDb.remote_local (id String) ENGINE = ReplacingMergeTree() ORDER BY id")
                execute(
                    "CREATE TABLE $database.cross_db (id String) " +
                        "ENGINE = Distributed('default', $otherDb, remote_local, sipHash64(id))",
                )
                val crossSnap = ClientStatements(client).snapshot(database, listOf("cross_db"))
                val crossEngine = checkNotNull(crossSnap.engine("cross_db"))
                crossEngine.engine.assert().isEqualTo("ReplacingMergeTree")
                crossEngine.table.assert().isEqualTo("`$otherDb`.`remote_local`")
                crossEngine.shardingKey.assert().isEqualTo("sipHash64(id)")
            } finally {
                execute("DROP DATABASE IF EXISTS $otherDb")
            }
        }

    @Test
    fun `a Distributed Sink table with a sharding key outside the sorting key should be refused by auto and validate`(): Unit =
        runTest {
            val schema = sinks().schemaOf(ORDER)
            val localStateEvents = schema.ddl[0].replace("`${schema.stateEvents}`", "`${schema.stateEvents}_local`")
            val localState = schema.ddl[1].replace("`${schema.state}`", "`${schema.state}_local`")
            val localEvents = schema.ddl[2].replace("`${schema.events}`", "`${schema.events}_local`")
            execute(localStateEvents)
            execute(localState)
            execute(localEvents)
            listOf(schema.stateEvents, schema.events).forEach { table ->
                execute(
                    "CREATE TABLE `$database`.`$table` AS `$database`.`${table}_local` " +
                        "ENGINE = Distributed('default', `$database`, `${table}_local`, sipHash64(tenant_id, aggregate_id)) " +
                        "COMMENT '${ClickHouseSinkSchema.FORMAT_COMMENT}'",
                )
            }
            execute(
                "CREATE TABLE `$database`.`${schema.state}` AS `$database`.`${schema.state}_local` " +
                    "ENGINE = Distributed('default', `$database`, `${schema.state}_local`, sipHash64(id)) " +
                    "COMMENT '${ClickHouseSinkSchema.FORMAT_COMMENT}'",
            )
            execute(
                schema.ddl[3]
                    .replace("`${schema.state}`", "`${schema.state}_local`")
                    .replace("`${schema.stateEvents}`", "`${schema.stateEvents}_local`"),
            )
            execute(
                schema.ddl[4]
                    .replace("`${schema.events}`", "`${schema.events}_local`")
                    .replace("`${schema.stateEvents}`", "`${schema.stateEvents}_local`"),
            )
            execute(schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint)))

            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                refusal(ddl).assert().contains(
                    "are not the Sink's",
                    "${schema.state} has sharding key (sipHash64(id)) referencing columns [id] " +
                        "outside the local sorting key (tenant_id, aggregate_id)",
                )
            }
        }

    private companion object {
        val databases = AtomicInteger()
    }
}
