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
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkOptions
import me.ahoo.wow.clickhouse.sink.ClickHouseSinks
import me.ahoo.wow.clickhouse.sink.ClientStatements
import me.ahoo.wow.clickhouse.sink.SinkFixtures
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end ClickHouse verification that a known Sink table absent on cold start yields a provisional schema and
 * empty query answers until the Sink writes its first record, after which the schema publishes non-provisional.
 */
class ClickHouseColdStartProvisionalIntegrationTest {
    private val database = "wow_cold_start_${databases.incrementAndGet()}"

    init {
        ClickHouseContainers.execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    @Test
    fun `known Sink flat view should be provisional and empty on cold start until the Sink creates it`(): Unit =
        runBlocking {
            val dataset = QueryDataset.of(DatasetName.of("shop", "order_flat")) {
                tenant("tenant_id")
                identity("aggregate_id")
                eventTime("commit_time")
                storage(WowJson.mapper.createObjectNode().put("table", "shop__order__state_flat"))
                listOf("aggregate_id", "tenant_id", "status").forEach {
                    field(it) {
                        types(QueryValueType.STRING)
                        nullable(false)
                    }
                }
                field("commit_time") {
                    types(QueryValueType.STRING)
                    nullable(false)
                    semantic(Temporal.Date)
                }
                field("total") {
                    types(QueryValueType.DECIMAL)
                    nullable(false)
                }
            }
            val bindings = ClickHouseDatasetBindings(
                ClickHouseContainers.client,
                ClickHouseDatasetOptions(database = database, metadataTtl = Duration.ZERO),
                ClickHouseDatasetSources(SinkFixtures.MANIFEST, database),
            )
            val datasets = QueryDatasets(listOf(dataset))
            val binding = checkNotNull(bindings.binding(dataset))
            suspend fun compile() = QueryModelCompiler.of(datasets = datasets)
                .compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), binding.storage)
                .schema()

            val provisional = compile()
            provisional.provisional.assert().isTrue()
            binding.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), provisional)).toList()
                .assert().isEmpty()
            binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional))
                .assert().isEqualTo(CountResult(0, exact = true))

            val sink = ClickHouseSinks(
                ClientStatements(ClickHouseContainers.client),
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(database = database),
            ).sinkOf("shop", "order")
            sink.write(listOf(SinkFixtures.recordOf(id = "order-1", version = 1)))

            val established = compile()
            established.provisional.assert().isFalse()
            binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), established))
                .assert().isEqualTo(CountResult(1, exact = true))
            val row = binding.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), established))
                .toList().single()
            row["aggregate_id"].asString().assert().isEqualTo("order-1")
            row["status"].asString().assert().isEqualTo("CREATED")
        }

    @Test
    fun `known Sink flat view with committed log should mark rebuilding until the Sink creates it`(): Unit =
        runBlocking {
            val dataset = orderFlatDataset()
            val bindings = ClickHouseDatasetBindings(
                ClickHouseContainers.client,
                ClickHouseDatasetOptions(database = database, metadataTtl = Duration.ZERO),
                ClickHouseDatasetSources(SinkFixtures.MANIFEST, database),
                logs = AggregateLogPresence { true },
            )
            val datasets = QueryDatasets(listOf(dataset))
            val binding = checkNotNull(bindings.binding(dataset))
            suspend fun compile() = QueryModelCompiler.of(datasets = datasets)
                .compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), binding.storage)
                .schema()

            val provisional = compile()
            provisional.provisional.assert().isTrue()
            provisional.rebuilding.assert().isTrue()
            val listQuery = QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), provisional)
            binding.backend.list(listQuery).toList().assert().isEmpty()
            listQuery.rebuilding.assert().isTrue()
            val countQuery = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), provisional)
            binding.backend.countBounded(countQuery).assert().isEqualTo(CountResult(0, exact = false))
            countQuery.rebuilding.assert().isTrue()

            val sink = ClickHouseSinks(
                ClientStatements(ClickHouseContainers.client),
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(database = database),
            ).sinkOf("shop", "order")
            sink.write(listOf(SinkFixtures.recordOf(id = "order-1", version = 1)))

            val established = compile()
            established.provisional.assert().isFalse()
            established.rebuilding.assert().isFalse()
            val liveCount = QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 5), established)
            binding.backend.countBounded(liveCount).assert().isEqualTo(CountResult(1, exact = true))
            liveCount.rebuilding.assert().isFalse()
        }

    private fun orderFlatDataset(): QueryDataset = QueryDataset.of(DatasetName.of("shop", "order_flat")) {
        tenant("tenant_id")
        identity("aggregate_id")
        eventTime("commit_time")
        storage(WowJson.mapper.createObjectNode().put("table", "shop__order__state_flat"))
        listOf("aggregate_id", "tenant_id", "status").forEach {
            field(it) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("commit_time") {
            types(QueryValueType.STRING)
            nullable(false)
            semantic(Temporal.Date)
        }
        field("total") {
            types(QueryValueType.DECIMAL)
            nullable(false)
        }
    }

    private companion object {
        val databases = AtomicInteger(0)
    }
}
