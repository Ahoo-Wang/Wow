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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A schedule's event (`wow.schedule.ScheduleSet`) holds the command it will send whole, as the Sink stores it, so a
 * `lineage: source` dataset over the document column that holds it, `_events.body` or `_state_events.events`, is
 * refused, as over any column with a protected value (#7433): any decision may schedule any command, a command of
 * another context's included, so no schema bounds what it holds. Of an aggregate whose state and events hold nothing
 * sensitive, the column was not opaque, and the dataset served a scheduled command's `CONFIDENTIAL` value raw.
 */
class ScheduledCommandLineageTest {
    private val sensitive = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))

    /** An aggregate of nothing sensitive in its state and events, with a command that is. */
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest("#/\$defs/OrderState"),
                        events = listOf(EventManifest("order_placed", schema = "#/\$defs/OrderPlaced")),
                        commands = listOf(CommandManifest("Remind", schema = "#/\$defs/Remind")),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "OrderState" to mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string"))),
            "OrderPlaced" to mapOf("type" to "object", "properties" to mapOf("sku" to mapOf("type" to "string"))),
            "Remind" to mapOf("type" to "object", "properties" to mapOf("card" to sensitive)),
        ),
    )

    /** A `lineage: source` dataset over [table], its document [column] among its fields. */
    private fun over(table: String, column: String): QueryDataset =
        QueryDataset.of(AggregateType("shop", table.removePrefix("shop__").replace("__", "_"))) {
            tenant("tenant_id")
            identity("id")
            storage(InMemoryDatasetStorage.binding(table))
            lineage(QueryDatasetLineage.SOURCE)
            listOf("id", "tenant_id", column).forEach { field(it) { types(QueryValueType.STRING) } }
        }

    /** The engine over [dataset], its table's rows in memory and its source as the Sink describes it. */
    private fun engine(dataset: QueryDataset, column: String): QueryEngine {
        val table = dataset.storage["table"].stringValue()
        val storage = InMemoryDatasetStorage()
        val row = WowJson.mapper.createObjectNode().put("id", "e-1").put("tenant_id", "t1")
            .put(column, """{"commandType":"shop.order.Remind","command":{"card":"4111111111111111"}}""")
        storage.put(table, listOf(row))
        storage.protect(table, checkNotNull(ClickHouseDatasetSources(manifest, DATABASE).sourceOf(dataset)).columns)
        return QueryEngine.Builder(manifest).datasets(QueryDatasets(listOf(dataset)), storage).build()
    }

    @Test
    fun `a source dataset over the events' bodies should be refused, a schedule's command holding any value`() {
        val dataset = over("shop__order__events", "body")
        assertThrows<IllegalArgumentException> { engine(dataset, "body") }.message.assert()
            .contains("Dataset [shop.order_events] reads [body]", "holds the protected values [body.command]")
    }

    @Test
    fun `a source dataset over the state's events should be refused, a schedule's command among them`() {
        val dataset = over("shop__order__state_events", "events")
        assertThrows<IllegalArgumentException> { engine(dataset, "events") }.message.assert()
            .contains("reads [events]", "holds the protected values [events.body.command]")
    }

    private companion object {
        const val DATABASE = "shop_db"
    }
}
