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
 * The tables an earlier 10.0 beta's Sink made name the state's schema fingerprint `state_fingerprint` and an event's
 * place in its commit `_events.sequence`; this version names them `schema_fingerprint` and `event_index`. The Sink
 * refuses such tables before its first write, under `auto` and `validate`, naming each column it lacks and the remedy;
 * dropped, they are made again as this version makes them and written.
 */
class ClickHouseEarlierTablesTest {
    private val database = "wow_earlier_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private fun sinks(ddl: Ddl = Ddl.AUTO) =
        ClickHouseSinks(ClientStatements(client), SinkFixtures.MANIFEST, ClickHouseSinkOptions(database, ddl = ddl))

    @Test
    fun `an earlier beta's tables should be refused naming the renamed columns, and be written once dropped`(): Unit =
        runTest {
            earlierTables()
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val error = runCatching { sinks(ddl).sinkOf("shop", "order").write(listOf(recordOf())) }
                    .exceptionOrNull()
                error?.message.assert()
                    .contains("are not the Sink's")
                    .contains("shop__order__state_events has no schema_fingerprint String")
                    .contains("shop__order__state has no schema_fingerprint String")
                    .contains("shop__order__events has no event_index UInt32")
                    .contains("drop them, and raise the Sink's generation")
            }
            count("shop__order__state_events").assert().isEqualTo(0)

            val schema = sinks().schemaOf(ORDER)
            // The views first, then the tables they read and fill.
            with(schema) { listOf(stateFlat, eventsView, stateView, events, state, stateEvents) }
                .forEach { execute("DROP TABLE $database.`$it`") }
            sinks().sinkOf("shop", "order").write(listOf(recordOf()))
            count("shop__order__state_events").assert().isEqualTo(1)
            sinks(Ddl.VALIDATE).sinkOf("shop", "order").prepare()
        }

    @Test
    fun `a flat column of an earlier candidate's type should be refused, until its table and its view are dropped`(): Unit =
        runTest {
            val schema = sinks().schemaOf(ORDER)
            val total = ComputedColumn.of(schema.flatColumns.single { it.name == "total" })
            // As a candidate made it of a BigDecimal that declares no display scale.
            val double = ComputedColumn("total", "Float64", "JSONExtract(state, 'total', 'Float64')")
            (schema.ddl + schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint)))
                .forEach { execute(it.replace(total.definition, double.definition)) }
            suspend fun refusal() =
                runCatching { sinks().sinkOf("shop", "order").write(listOf(recordOf())) }.exceptionOrNull()?.message
            refusal().assert().contains(
                "shop__order__state has total Float64 (${double.comment}), which this version computes as " +
                    "Decimal(76, 38) (${total.comment})",
                "drop them, and raise the Sink's generation",
            )
            listOf(schema.stateView, schema.state).forEach { execute("DROP TABLE $database.`$it`") }
            refusal().assert().contains("shop__order__state_flat has total Float64, not Decimal(76, 38)")
            execute("DROP TABLE $database.`${schema.stateFlat}`")
            refusal().assert().isNull()
            count("shop__order__state_flat").assert().isEqualTo(1)
        }

    /**
     * The tables and views an earlier 10.0 beta's Sink made for the order: this version's statements, with the two
     * columns under the names that beta gave them.
     */
    private fun earlierTables() {
        val schema = sinks().schemaOf(ORDER)
        (schema.ddl + schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint))).forEach { statement ->
            execute(statement.replace("schema_fingerprint", "state_fingerprint").replace("event_index", "sequence"))
        }
    }

    private fun count(table: String): Long =
        client.queryAll("SELECT count() AS n FROM $database.$table").single().getLong("n")

    private companion object {
        val databases = AtomicInteger()
    }
}
