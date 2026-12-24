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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.sink.SinkConfig
import org.junit.jupiter.api.Test

/**
 * The names of the Sink's tables and views, `<ctx>__<agg>__<suffix>`, joined with `__` as every store joins them
 * (#8640): what they are, that two declarations meet only when their storage parts do, and the default generation.
 */
class ClickHouseSinkNamesTest {
    @Test
    fun `the tables and views of an aggregate should join its context, its name and the suffix with two underscores`() {
        ClickHouseSinkSchema.namesOf(ORDER).assert().containsExactly(
            "shop__order__state_events",
            "shop__order__state",
            "shop__order__events",
            "shop__order__state_flat",
            "shop__order__state_mv",
            "shop__order__events_mv",
        )
        val schema = ClickHouseSinks(RecordingStatements(), SinkFixtures.MANIFEST).schemaOf(ORDER)
        listOf(schema.stateEvents, schema.state, schema.events, schema.stateFlat, schema.stateView, schema.eventsView)
            .assert().isEqualTo(ClickHouseSinkSchema.namesOf(ORDER))
        ClickHouseSinkSchema.stateOf(ORDER).assert().isEqualTo("shop__order__state")
        ClickHouseSinkSchema.prefixOf(
            AggregateType("billing-eu", "Invoice_")
        ).assert().isEqualTo("billing_eu__invoice_")
        ClickHouseSinkSchema.namesOf(AggregateType("billing-eu", "Invoice_")).first()
            .assert().isEqualTo("billing_eu__invoice___state_events")
    }

    @Test
    fun `declarations that one underscore joined into one table should have tables apart`() {
        val pairs = listOf(
            // The prefix: the context and the aggregate split otherwise.
            AggregateType("a-b", "c") to AggregateType("a", "b-c"),
            AggregateType("shop-order", "line") to AggregateType("shop", "order_line"),
            // The suffix: one aggregate's table is another's.
            AggregateType("shop", "order") to AggregateType("shop", "order_state"),
            AggregateType("shop", "order") to AggregateType("shop", "order-events"),
        )
        pairs.forEach { (one, other) ->
            ClickHouseSinkSchema.collisionsOf(listOf(one, other)).assert().isEmpty()
            val sinks = ClickHouseSinks(RecordingStatements(), manifestOf(one, other))
            ClickHouseSinkSchema.namesOf(one).intersect(ClickHouseSinkSchema.namesOf(other).toSet()).assert().isEmpty()
            sinks.schemaOf(one).target.assert().isNotEqualTo(sinks.schemaOf(other).target)
        }
    }

    @Test
    fun `two names should be equal only when the contexts and the aggregates' storage parts are`() {
        val contexts = listOf("a", "a-b", "ab", "a-b-c", "b", "b-c", "shop", "shop-order", "order")
        val aggregates = listOf(
            "a", "b", "c", "a_b", "a-b", "b_c", "b-c", "c_", "b_", "state", "events", "order", "order_state",
            "Order", "order-state", "state_events", "state_flat", "flat", "mv", "events_mv", "order_", "x1", "X1_",
        )
        val types = contexts.flatMap { context -> aggregates.map { AggregateType(context, it) } }
        types.forEach { type ->
            NameRules.aggregateNameProblem(type.name).assert().isNull()
        }
        val byName = types.flatMap { type -> ClickHouseSinkSchema.namesOf(type).map { it to type } }
            .groupBy({ it.first }, { it.second })
        byName.forEach { (name, sharing) ->
            sharing.map { it.context to NameRules.storagePart(it.name) }.distinct()
                .assert().describedAs("$name of $sharing").hasSize(1)
        }
    }

    @Test
    fun `aggregates of one context whose names fold to one part should still fail the sinks with both named`() {
        val failure = runCatching {
            ClickHouseSinks(
                RecordingStatements(),
                manifestOf(AggregateType("shop", "order-item"), AggregateType("shop", "Order_Item")),
            )
        }.exceptionOrNull()
        failure.assert().isInstanceOf(IllegalStateException::class.java)
        failure!!.message.assert()
            .contains("shop__order_item__state of shop.order-item and shop.Order_Item")
            .contains("`<context>__<aggregate>__<table>`")
            .contains("rename one of the aggregates")
    }

    @Test
    fun `the sink's subscriptions should be the second generation by default, and the first only when set`() {
        val endpoint = "endpoint" to "http://127.0.0.1:1"
        ClickHouseSinkProvider.DEFAULT_GENERATION.assert().isEqualTo(2)
        ClickHouseSinkProvider.processorOf(SinkConfig.of("clickhouse", "clickhouse", mapOf(endpoint)))
            .assert().isEqualTo("wow.clickhouse-sink@2")
        ClickHouseSinkProvider.processorOf(
            SinkConfig.of("clickhouse", "clickhouse", mapOf(endpoint, "sink.generation" to "1")),
        ).assert().isEqualTo("wow.clickhouse-sink")
    }

    private fun manifestOf(vararg types: AggregateType) = Manifest(
        contexts = types.groupBy { it.context }.map { (context, aggregates) ->
            ContextManifest(
                context,
                aggregates = aggregates.map {
                    AggregateManifest(
                        it.name,
                        state = StateManifest("#/\$defs/OrderState")
                    )
                },
            )
        },
        defs = SinkFixtures.MANIFEST.defs,
    )
}
