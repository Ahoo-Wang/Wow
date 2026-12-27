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
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * A property a state marks write-only is never answered (#7711), and the ClickHouse Sink writes records as committed,
 * so its flat column holds a stored value of it. On ClickHouse's own selection of a dataset's columns: a dataset that
 * declares an integer one is refused, saying why; one that does not declare it selects no such column; a string one is
 * masked whole.
 */
class ClickHouseWriteOnlyDatasetTest {
    private val database = ClickHouseContainers.DATABASE
    private val table = "crm__vault__state_flat"
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "crm",
                aggregates = listOf(
                    AggregateManifest("vault", state = StateManifest(Manifest.schemaRef("VaultState"))),
                ),
            ),
        ),
        defs = mapOf(
            "VaultState" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "pin" to mapOf("type" to "integer", "writeOnly" to true),
                    "code" to mapOf("type" to "string", "writeOnly" to true),
                    "note" to mapOf("type" to "string"),
                ),
            ),
        ),
    )

    init {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.$table")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.$table (aggregate_id String, tenant_id String, pin Int64, code String, " +
                "note String) ENGINE = MergeTree ORDER BY aggregate_id",
        )
        ClickHouseContainers.execute("INSERT INTO $database.$table VALUES ('v-1', 't1', 1234, 's3cr3t', 'n')")
    }

    private fun dataset(vararg fields: Pair<String, QueryValueType>): QueryDataset =
        QueryDataset.of(DatasetName.of("crm", "vault_rows")) {
            tenant("tenant_id")
            identity("aggregate_id")
            storage(WowJson.mapper.createObjectNode().put("table", "$database.$table"))
            (listOf("aggregate_id", "tenant_id", "note").map { it to QueryValueType.STRING } + fields)
                .forEach { (name, type) -> field(name) { types(type) } }
        }

    private fun engine(dataset: QueryDataset): QueryEngine = QueryEngine.Builder(manifest)
        .contexts(setOf("crm"))
        .datasets(
            QueryDatasets(listOf(dataset)),
            ClickHouseDatasetBindings(
                ClickHouseContainers.client,
                sources = ClickHouseDatasetSources(manifest, database),
            ),
        ).build()

    private fun records(dataset: QueryDataset): List<ObjectNode> = runBlocking {
        checkNotNull(engine(dataset).datasets[dataset.name])
            .list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList()
    }

    @Test
    fun `a dataset that declares an integer write-only column is refused, saying why`() {
        assertThrows<IllegalArgumentException> { engine(dataset("pin" to QueryValueType.INTEGER)) }.message.assert()
            .contains("[pin]", "state.pin", "holds a write-only value: no read answers it")
    }

    @Test
    fun `a dataset that does not declare it selects no such column`() {
        records(dataset()).single().propertyNames().asSequence().toList().assert()
            .containsExactlyInAnyOrder("aggregate_id", "tenant_id", "note")
    }

    @Test
    fun `a string write-only column is masked whole`() {
        val code = records(dataset("code" to QueryValueType.STRING)).single().path("code").stringValue()
        code.assert().isNotEqualTo("s3cr3t").matches("\\*+")
    }
}
