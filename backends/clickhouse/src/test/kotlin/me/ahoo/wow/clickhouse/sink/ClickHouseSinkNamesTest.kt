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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.sink.SinkConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory

/**
 * The names of the Sink's tables and views, `<ctx>__<agg>__<suffix>`, joined with `__` as every store joins them
 * (#8640): what they are, that two declarations meet only when their storage parts do, and what a release candidate's
 * deployment, whose tables have the names joined with one `_`, finds after the upgrade.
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
        // A name now holds two runs of `__`, a former one at most one: no former name is any name now.
        val formers = types.flatMap { ClickHouseSinkSchema.formerNamesOf(it).keys }
        formers.filter { it in byName }.assert().isEmpty()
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
    fun `the former names should be a release candidate's, each beside the name it has now`() {
        ClickHouseSinkSchema.formerNamesOf(AggregateType("shop-eu", "Order")).assert().isEqualTo(
            linkedMapOf(
                "shop_eu_order_state_events" to "shop_eu__order__state_events",
                "shop_eu_order_state" to "shop_eu__order__state",
                "shop_eu_order_events" to "shop_eu__order__events",
                "shop_eu_order_state_flat" to "shop_eu__order__state_flat",
                "shop_eu_order_state_mv" to "shop_eu__order__state_mv",
                "shop_eu_order_events_mv" to "shop_eu__order__events_mv",
            ),
        )
    }

    @Test
    fun `tables left under the former names should be warned of once, naming both ways out, and nothing refused`() =
        runTest {
            val statements = RecordingStatements()
            ClickHouseSinkSchema.formerNamesOf(ORDER).keys.forEach { former ->
                statements.tables["default.$former"] = emptyList()
                statements.comments["default.$former"] = ClickHouseSinkSchema.FORMAT_COMMENT
            }
            val warnings = warningsOf {
                val sink = sinkOf(statements, Ddl.AUTO)
                sink.write(listOf(recordOf(version = 1)))
                sink.write(listOf(recordOf(version = 2)))
            }
            statements.inserts.map { it.first }.distinct().assert().containsExactly(
                "`default`.`shop__order__state_events`"
            )
            warnings.assert().hasSize(1)
            warnings.single().assert()
                .contains("shop_order_state_events, shop_order_state, shop_order_events, shop_order_state_flat")
                .contains("This Sink writes shop__order__state_events, shop__order__state")
                .contains("a Sink generation above the one that wrote them")
                .contains("2 by default")
                .contains("then drop them")
                .contains(
                    "stop every node, drop the views `default`.`shop_order_state_flat`, " +
                        "`default`.`shop_order_state_mv`, `default`.`shop_order_events_mv`, drop the new views and " +
                        "then the new tables if a node created them",
                )
                .contains(
                    "RENAME TABLE `default`.`shop_order_state_events` TO `default`.`shop__order__state_events`, " +
                        "`default`.`shop_order_state` TO `default`.`shop__order__state`, " +
                        "`default`.`shop_order_events` TO `default`.`shop__order__events`,",
                )
                .contains("Under ddl validate or none, the Sink creates nothing: create the new tables and views")
                .contains("raises the generation above every one that ran, 3 if this version ran with its default")
                .contains("set the generation to the one that wrote them (1 unless it was raised)")
        }

    @Test
    fun `no warning should come of former names absent, not the Sink's, or under ddl none`() = runTest {
        warningsOf { sinkOf(RecordingStatements(), Ddl.AUTO).write(listOf(recordOf())) }.assert().isEmpty()
        val foreign = RecordingStatements().apply {
            tables["default.shop_order_state"] = emptyList()
            comments["default.shop_order_state"] = "an operator's own"
        }
        warningsOf { sinkOf(foreign, Ddl.AUTO).write(listOf(recordOf())) }.assert().isEmpty()
        val left = RecordingStatements().apply {
            tables["default.shop_order_state"] = emptyList()
            comments["default.shop_order_state"] = ClickHouseSinkSchema.FORMAT_COMMENT
        }
        warningsOf { sinkOf(left, Ddl.NONE).write(listOf(recordOf())) }.assert().isEmpty()
        left.inserts.assert().hasSize(1)
    }

    @Test
    fun `tables left under the former names should be warned of under validate too, before its refusal`() = runTest {
        val statements = RecordingStatements().apply {
            tables["default.shop_order_state"] = emptyList()
            comments["default.shop_order_state"] = ClickHouseSinkSchema.FORMAT_COMMENT
        }
        val sink = ClickHouseSinks(statements, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
            .sinkOf("shop", "order")
        val warnings = warningsOf {
            runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()?.message.assert()
                .contains("shop__order__state does not exist")
        }
        warnings.single().assert().contains("shop_order_state").contains("create the new tables and views first")
        statements.inserts.assert().isEmpty()
    }

    @Test
    fun `views alone left under the former names should only be dropped`() = runTest {
        val statements = RecordingStatements().apply {
            tables["default.shop_order_state_mv"] = emptyList()
            comments["default.shop_order_state_mv"] = ClickHouseSinkSchema.FORMAT_COMMENT
        }
        val schema = ClickHouseSinks(statements, SinkFixtures.MANIFEST).schemaOf(ORDER)
        FormerTables.warningOf(schema, statements).assert()
            .endsWith(
                "gave them: shop_order_state_mv. This Sink writes shop__order__state_mv instead, and no longer " +
                    "writes the old ones: drop them."
            )
    }

    @Test
    fun `a failure to look for the former names should not fail the write, and be looked again at the next check`() =
        runTest {
            var failing = true
            var now = 0L
            val recording = RecordingStatements().apply {
                tables["default.shop_order_state"] = emptyList()
                comments["default.shop_order_state"] = ClickHouseSinkSchema.FORMAT_COMMENT
            }
            val statements = object : ClickHouseStatements by recording {
                override suspend fun comment(database: String, name: String): String? {
                    check(!(failing && name.startsWith("shop_order_"))) { "system.tables cannot be read" }
                    return recording.comment(database, name)
                }
            }
            val sink = ClickHouseSink(
                ClickHouseSinks(statements, SinkFixtures.MANIFEST).schemaOf(ORDER),
                statements,
                Ddl.AUTO,
                clock = { now },
            )
            recording.create(sink.schema)
            warningsOf { sink.write(listOf(recordOf())) }.assert().isEmpty()
            recording.inserts.assert().hasSize(1)
            failing = false
            warningsOf { sink.write(listOf(recordOf(version = 2))) }.assert().isEmpty()
            now += ClickHouseSink.DEFAULT_RECHECK.inWholeMilliseconds
            warningsOf { sink.write(listOf(recordOf(version = 3))) }.single().assert().contains("shop_order_state")
            now += ClickHouseSink.DEFAULT_RECHECK.inWholeMilliseconds
            warningsOf { sink.write(listOf(recordOf(version = 4))) }.assert().isEmpty()
            recording.inserts.assert().hasSize(4)
        }

    @Test
    fun `a look for the former names that is cancelled should cancel the write, not be taken as a failure`() = runTest {
        val recording = RecordingStatements()
        val statements = object : ClickHouseStatements by recording {
            override suspend fun comment(database: String, name: String): String? {
                if (name.startsWith("shop_order_")) {
                    throw CancellationException("the subscription stopped")
                }
                return recording.comment(database, name)
            }
        }
        val sink = ClickHouseSink(ClickHouseSinks(statements, SinkFixtures.MANIFEST).schemaOf(ORDER), statements)
        recording.create(sink.schema)
        assertThrows<CancellationException> { sink.write(listOf(recordOf())) }
        recording.inserts.assert().isEmpty()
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

    /** The order's Sink over [statements], its tables there already, as `auto` leaves them. */
    private fun sinkOf(statements: RecordingStatements, ddl: Ddl): ClickHouseSink =
        ClickHouseSinks(statements, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = ddl)).sinkOf("shop", "order")
            .also { statements.create(it.schema) }

    /** The warnings the Sink's package logs while [block] runs. */
    private suspend fun warningsOf(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.clickhouse.sink") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN && "release candidate" in it.formattedMessage }
            .map { it.formattedMessage }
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
