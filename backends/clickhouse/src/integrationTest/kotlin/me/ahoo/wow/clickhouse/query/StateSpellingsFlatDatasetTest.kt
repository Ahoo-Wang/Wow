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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkIntegrationTest
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.clickhouse.sink.SinkFixtures
import me.ahoo.wow.clickhouse.sink.StateSpellings
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * The flat columns the Sink writes for a state, on a ClickHouse server, whichever way the state's schema is spelled: the
 * same columns with the same values, and a dataset over them held to what the state marks write-only.
 */
class StateSpellingsFlatDatasetTest {
    private val properties = linkedMapOf<String, Any?>(
        "status" to mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED")),
        "total" to mapOf("type" to listOf("number", "null"), "format" to "decimal"),
        "wow_note" to mapOf("type" to "string"),
        "pin" to mapOf("type" to "integer", "format" to "int32", "writeOnly" to true),
        "code" to mapOf("type" to "string", "writeOnly" to true),
        // A name no query path takes: a column all the same, and as protected.
        "card.pin" to mapOf("type" to "integer", "format" to "int32", "writeOnly" to true),
    )
    private val state =
        """{"status":"OPEN","total":99999999999999999.90,"wow_note":"n","pin":1234,"code":"s3cr3t","card.pin":5678}"""

    private fun dataset(vararg fields: Pair<String, QueryValueType>) = QueryDataset.of(DatasetName.of("shop", "rows")) {
        tenant("tenant_id")
        identity("aggregate_id")
        storage(WowJson.mapper.createObjectNode().put("table", "$DATABASE.shop__wallet__state_flat"))
        (listOf("aggregate_id", "tenant_id").map { it to QueryValueType.STRING } + fields)
            .forEach { (name, type) -> field(name) { types(type) } }
    }

    private fun engine(manifest: Manifest, dataset: QueryDataset): QueryEngine = QueryEngine.Builder(manifest)
        .contexts(setOf("shop"))
        .datasets(
            QueryDatasets(listOf(dataset)),
            ClickHouseDatasetBindings(
                ClickHouseContainers.client,
                sources = ClickHouseDatasetSources(manifest, DATABASE),
            ),
        ).build()

    private fun rowOf(manifest: Manifest, dataset: QueryDataset): ObjectNode = runBlocking {
        checkNotNull(engine(manifest, dataset).datasets[dataset.name])
            .list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList().single()
    }

    @TestFactory
    fun `a flat column should hold its property's value, and no write-only one be answered`(): List<DynamicTest> =
        (mapOf("in place" to StateSpellings.inline(properties)) + StateSpellings.of(properties))
            .map { (spelling, manifest) -> DynamicTest.dynamicTest(spelling) { verify(manifest) } }

    /** Writes one wallet of [state] into new tables, and answers the flat table's columns by their types. */
    private fun write(manifest: Manifest, state: String): Map<String, String> {
        ClickHouseContainers.execute("DROP DATABASE IF EXISTS $DATABASE")
        ClickHouseContainers.execute("CREATE DATABASE $DATABASE")
        val statements = ClientStatements(ClickHouseSinkIntegrationTest.client)
        val sink = ClickHouseSinks(statements, manifest, ClickHouseSinkOptions(database = DATABASE))
            .sinkOf(StateSpellings.WALLET.context, StateSpellings.WALLET.name)
        return runBlocking {
            sink.write(listOf(SinkFixtures.recordOf(id = "w-1", state = state, type = StateSpellings.WALLET)))
            statements.snapshot(DATABASE, listOf("shop__wallet__state_flat"))
                .columns("shop__wallet__state_flat").associate { it.name to it.type }
        }
    }

    private fun row(sql: String) = ClickHouseContainers.client.queryAll(sql).single()

    @Test
    fun `a property the state leaves out should read as its type's empty value, or NULL where it is nullable`() {
        write(StateSpellings.inline(properties), "{}")
        val row = row("SELECT status, total, pin, isNull(total) AS none FROM $DATABASE.shop__wallet__state_flat")
        row.getString("status").assert().isEmpty()
        row.getLong("pin").assert().isEqualTo(0)
        row.getBoolean("none").assert().isTrue()
    }

    private fun verify(manifest: Manifest) {
        write(manifest, state).assert().containsAllEntriesOf(
            mapOf(
                "status" to "String",
                "total" to "Nullable(Decimal(76, 38))",
                "state_wow_note" to "String",
                "pin" to "Int64",
                "code" to "String",
                "card.pin" to "Int64",
            ),
        )
        row("SELECT `card.pin` AS pin FROM $DATABASE.shop__wallet__state_flat").getLong("pin").assert().isEqualTo(5678)
        listOf("state", "state_flat").forEach { role ->
            row(
                "SELECT has(sensitive.path, 'card.pin') AS marked FROM $DATABASE.wow_catalog " +
                    "WHERE `table` = 'shop__wallet__$role'",
            ).getBoolean("marked").assert().describedAs(role).isTrue()
        }
        val row = rowOf(
            manifest,
            dataset(
                "status" to QueryValueType.STRING,
                "total" to QueryValueType.DECIMAL,
                "state_wow_note" to QueryValueType.STRING,
                "code" to QueryValueType.STRING,
            ),
        )
        row.path("status").stringValue().assert().isEqualTo("OPEN")
        row.path("total").asString().assert().isEqualTo("99999999999999999.9")
        row.path("state_wow_note").stringValue().assert().isEqualTo("n")
        // Masked whole, as a string; of another type, refused.
        row.path("code").stringValue().assert().matches("\\*+")
        assertThrows<IllegalArgumentException> { engine(manifest, dataset("pin" to QueryValueType.INTEGER)) }
            .message.assert().contains("[pin]", "state.pin", "holds a write-only value: no read answers it")
    }

    private companion object {
        const val DATABASE = "wow_spellings"
    }
}
