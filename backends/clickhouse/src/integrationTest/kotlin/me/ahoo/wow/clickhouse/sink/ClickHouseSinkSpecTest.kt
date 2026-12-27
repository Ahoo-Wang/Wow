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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.tck.sink.SinkSpec
import java.util.concurrent.atomic.AtomicInteger

/** The [SinkSpec] on the ClickHouse Sink: what a reader of the history table sees, retried inserts included. */
class ClickHouseSinkSpecTest : SinkSpec() {
    private val database = "wow_sink_spec_${databases.incrementAndGet()}"

    init {
        ClickHouseSinkIntegrationTest.execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private val sinks = ClickHouseSinks(
        ClientStatements(ClickHouseSinkIntegrationTest.client),
        MANIFEST,
        ClickHouseSinkOptions(database = database),
    )

    override val aggregateType: AggregateType = SinkFixtures.ORDER

    override val otherAggregateType: AggregateType = SHIPMENT

    override fun createSink(): Sink = createSink(aggregateType)

    override fun createSink(type: AggregateType): Sink = sinks.sinkOf(type.context, type.name)

    override fun provided(): Pair<SinkProvider, SinkConfig> = ClickHouseSinkProvider() to SinkConfig.of(
        "clickhouse",
        "clickhouse",
        mapOf(
            "endpoint" to WowContainers.clickHouse.httpUrl,
            "username" to WowContainers.clickHouse.username,
            "password" to WowContainers.clickHouse.password,
            "database" to database,
            "ddl" to "auto",
            "sink.batch-size" to "10",
            "sink.deduplication-window" to "10",
            "aggregates.shop.order.history.ttl" to "7d",
        ),
        StoreResources.of(mapOf("manifest" to SinkFixtures.MANIFEST)),
    )

    override fun record(ref: AggregateRef, version: Int): StateEventRecord =
        SinkFixtures.recordOf(id = ref.id, version = version, tenantId = ref.tenantId, type = ref.type)

    override suspend fun written(ref: AggregateRef): List<Int> =
        ClickHouseSinkIntegrationTest.client.queryAll(
            "SELECT version FROM $database.${ref.type.context}__${ref.type.name}__state_events " +
                "WHERE tenant_id = '${ref.tenantId}' AND aggregate_id = '${ref.id}' ORDER BY version",
        ).map { it.getInteger("version") }

    private companion object {
        val databases = AtomicInteger()
        val SHIPMENT = AggregateType(SinkFixtures.ORDER.context, "shipment")

        /** The order and a shipment of its context, of the order's state. */
        val MANIFEST = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = SinkFixtures.ORDER.context,
                    aggregates = listOf(SinkFixtures.ORDER, SHIPMENT).map {
                        AggregateManifest(it.name, state = StateManifest("#/\$defs/OrderState"))
                    },
                ),
            ),
            defs = mapOf("OrderState" to SinkFixtures.ORDER_STATE_SCHEMA),
        )
    }
}
