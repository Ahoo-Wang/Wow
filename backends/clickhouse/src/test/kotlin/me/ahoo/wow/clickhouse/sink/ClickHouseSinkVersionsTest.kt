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
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.net.ConnectException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The Sink across versions and names: writers of two state schemas during a rolling upgrade (finding X-15), the tables
 * checked again while it writes, and aggregates whose tables would be the same (finding X-16).
 */
class ClickHouseSinkVersionsTest {
    private val statements = RecordingStatements()
    private var now = 0L

    /** The order's state schema of the next version: one more scalar, so another flat view. */
    private val newer = Manifest(
        contexts = SinkFixtures.MANIFEST.contexts,
        defs = mapOf(
            "OrderState" to SinkFixtures.ORDER_STATE_SCHEMA + (
                "properties" to (SinkFixtures.ORDER_STATE_SCHEMA["properties"] as Map<*, *>) +
                    ("weight" to mapOf("type" to "number"))
                ),
        ),
    )

    private fun sinkOf(manifest: Manifest, ddl: Ddl = Ddl.AUTO): ClickHouseSink {
        val options = ClickHouseSinkOptions(ddl = ddl)
        return ClickHouseSink(
            ClickHouseSinks(statements, manifest, options).schemaOf(ORDER),
            statements,
            ddl,
            recheckEvery = 1.minutes,
            clock = { now },
        )
    }

    private fun lineage(): FlatLineage = FlatLineage.of(statements.comments["default.shop__order__state_flat"])

    @Test
    fun `an older writer restarting during a rolling upgrade should leave the newer writer's flat view`(): Unit =
        runTest {
            val old = sinkOf(SinkFixtures.MANIFEST)
            val new = sinkOf(newer)
            old.schema.flatFingerprint.assert().isNotEqualTo(new.schema.flatFingerprint)
            statements.create(old.schema)
            old.write(listOf(recordOf(version = 1)))
            lineage().fingerprints.assert().containsExactly(old.schema.flatFingerprint)

            // The new version starts: its view replaces the old one.
            statements.create(new.schema)
            new.write(listOf(recordOf(version = 2)))
            lineage().fingerprints.assert().containsExactly(old.schema.flatFingerprint, new.schema.flatFingerprint)

            // An old instance restarts: the view stays the new one, and the old instance writes on.
            val restarted = sinkOf(SinkFixtures.MANIFEST)
            restarted.write(listOf(recordOf(version = 3)))
            // Both check again later: neither replaces the view.
            now += 1.minutes.inWholeMilliseconds
            old.write(listOf(recordOf(version = 4)))
            new.write(listOf(recordOf(version = 5)))
            restarted.write(listOf(recordOf(version = 6)))

            statements.flatViews.size.assert().isEqualTo(2)
            lineage().current.assert().isEqualTo(new.schema.flatFingerprint)
            statements.inserts.size.assert().isEqualTo(6)
        }

    @Test
    fun `a writer of the same definition should not replace the flat view, nor one created without a lineage`():
        Unit = runTest {
        val first = sinkOf(SinkFixtures.MANIFEST)
        statements.create(first.schema)
        // A view an operator created, without the format or a lineage: replaced once, to record both.
        statements.comments["default.shop__order__state_flat"] = ""
        first.write(listOf(recordOf(version = 1)))
        sinkOf(SinkFixtures.MANIFEST).write(listOf(recordOf(version = 2)))
        statements.flatViews.size.assert().isEqualTo(1)
    }

    @Test
    fun `validate should accept a newer writer's flat view by its existence, and check the tables again later`():
        Unit = runTest {
        sinkOf(SinkFixtures.MANIFEST).also { statements.create(it.schema) }.write(listOf(recordOf(version = 1)))
        val new = sinkOf(newer)
        statements.create(new.schema)
        new.write(listOf(recordOf(version = 1)))
        val old = sinkOf(SinkFixtures.MANIFEST, Ddl.VALIDATE)
        old.write(listOf(recordOf(version = 2)))
        statements.flatViews.size.assert().isEqualTo(2)

        // A table dropped meanwhile: seen once the interval has passed, and the writes fail until it is back.
        statements.tables.remove("default.shop__order__events")
        old.write(listOf(recordOf(version = 3)))
        now += 1.minutes.inWholeMilliseconds
        val error = runCatching { old.write(listOf(recordOf(version = 4))) }.exceptionOrNull()
        error!!.message.assert().contains("shop__order__events does not exist")
        statements.create(new.schema)
        now += RefusalBackoff.DEFAULT_INITIAL.inWholeMilliseconds
        old.write(listOf(recordOf(version = 4)))
        statements.inserts.size.assert().isEqualTo(5)
    }

    @Test
    fun `validate should refuse a flat view of another definition that no newer writer made`(): Unit = runTest {
        val new = sinkOf(newer, Ddl.VALIDATE)
        val old = sinkOf(SinkFixtures.MANIFEST)
        statements.create(old.schema)
        statements.comments["default.shop__order__state_flat"] =
            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(old.schema.flatFingerprint)).comment}"
        val error = runCatching { new.write(listOf(recordOf())) }.exceptionOrNull()
        error!!.message.assert().contains("shop__order__state_flat has no weight Float64")
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `none should not create tables or recheck them after the format check`(): Unit = runTest {
        val sink = sinkOf(SinkFixtures.MANIFEST, Ddl.NONE)
        sink.write(listOf(recordOf()))
        now += 1.minutes.inWholeMilliseconds
        sink.write(listOf(recordOf(version = 2)))
        statements.executed.assert().isEmpty()
        statements.inserts.size.assert().isEqualTo(2)
        assertThrows<IllegalArgumentException> {
            ClickHouseSink(sink.schema, statements, Ddl.AUTO, recheckEvery = 0.milliseconds)
        }
    }

    @Test
    fun `a lineage should keep the last definitions, and know an older one`() {
        FlatLineage.of(null).assert().isEqualTo(FlatLineage.EMPTY)
        FlatLineage.of("").assert().isEqualTo(FlatLineage.EMPTY)
        FlatLineage.of("an operator's note").current.assert().isNull()
        val lineage = FlatLineage.of("wow-sink-flat:a, b,,c")
        lineage.fingerprints.assert().containsExactly("a", "b", "c")
        lineage.supersedes("a").assert().isTrue()
        lineage.supersedes("c").assert().isFalse()
        lineage.supersedes("d").assert().isFalse()
        lineage.then("a").fingerprints.assert().containsExactly("b", "c", "a")
        lineage.then("a").hashCode().assert().isEqualTo(FlatLineage(listOf("b", "c", "a")).hashCode())
        lineage.toString().assert().isEqualTo("FlatLineage([a, b, c])")
        val long = (1..FlatLineage.MAX + 2).fold(FlatLineage.EMPTY) { kept, n -> kept.then("f$n") }
        long.fingerprints.size.assert().isEqualTo(FlatLineage.MAX)
        long.fingerprints.first().assert().isEqualTo("f3")
        FlatLineage.of(long.comment).assert().isEqualTo(long)
        // The flat view's comment says the format first.
        FlatLineage.of("wow-sink-format:1 wow-sink-flat:a,b").fingerprints.assert().containsExactly("a", "b")
        FlatLineage.of("wow-sink-format:1").assert().isEqualTo(FlatLineage.EMPTY)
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

    @Test
    fun `aggregates of distinct tables should keep their names`() {
        val sinks = ClickHouseSinks(
            statements,
            manifestOf(ORDER, AggregateType("shop", "cart"), AggregateType("Billing-EU", "invoice")),
        )
        sinks.schemaOf(
            AggregateType("Billing-EU", "invoice")
        ).target.assert().isEqualTo("billing_eu__invoice__state_events")
        sinks.schemaOf(ORDER).target.assert().isEqualTo("shop__order__state_events")
        ClickHouseSinkSchema.collisionsOf(listOf(ORDER, ORDER)).assert().isEmpty()
        ClickHouseSinkSchema.namesOf(ORDER).assert().containsExactly(
            "shop__order__state_events",
            "shop__order__state",
            "shop__order__events",
            "shop__order__state_flat",
            "shop__order__state_mv",
            "shop__order__events_mv",
        )
    }

    @Test
    fun `default recheck interval should be 15 minutes and non-transient insert failures should trigger immediate recheck`(): Unit =
        runTest {
            ClickHouseSink.DEFAULT_RECHECK.assert().isEqualTo(15.minutes)

            val sink = ClickHouseSink(
                ClickHouseSinks(statements, SinkFixtures.MANIFEST).schemaOf(ORDER),
                statements,
                Ddl.AUTO,
                clock = { now },
            )
            statements.create(sink.schema)
            sink.write(listOf(recordOf(version = 1)))
            val initialDdlCount = statements.executed.size

            // Transient unavailability / busy / raw network error / cancellation do NOT clear checkedAt.
            listOf<Throwable>(
                StorageUnavailableException("unavailable"),
                StorageBusyException("busy"),
                ConnectException("connection refused"),
                CancellationException("cancelled"),
            ).forEach { transientError ->
                statements.failInsert = transientError
                runCatching { sink.write(listOf(recordOf(version = 2))) }.exceptionOrNull().assert()
                    .isSameAs(transientError)
                statements.failInsert = null
                sink.write(listOf(recordOf(version = 2)))
                // No extra DDL recheck ran before DEFAULT_RECHECK elapsed.
                statements.executed.size.assert().isEqualTo(initialDdlCount)
            }

            // A non-transient insert error (e.g. table dropped / UNKNOWN_TABLE) clears checkedAt so the next write
            // immediately runs prepare() without waiting 15 minutes.
            statements.failInsert = IllegalStateException("UNKNOWN_TABLE")
            runCatching { sink.write(listOf(recordOf(version = 3))) }.exceptionOrNull()?.message.assert()
                .isEqualTo("UNKNOWN_TABLE")
            statements.failInsert = null
            sink.write(listOf(recordOf(version = 3)))
            statements.executed.size.assert().isGreaterThan(initialDdlCount)

            // Under Ddl.VALIDATE, a non-transient insert error also forces immediate validation on the next write.
            val validateSink = ClickHouseSink(
                ClickHouseSinks(statements, SinkFixtures.MANIFEST).schemaOf(ORDER),
                statements,
                Ddl.VALIDATE,
                clock = { now },
            )
            validateSink.write(listOf(recordOf(version = 4)))
            statements.tables.remove("default.shop__order__events")
            statements.failInsert = IllegalStateException("UNKNOWN_TABLE")
            runCatching { validateSink.write(listOf(recordOf(version = 5))) }.exceptionOrNull()?.message.assert()
                .isEqualTo("UNKNOWN_TABLE")
            statements.failInsert = null
            runCatching { validateSink.write(listOf(recordOf(version = 5))) }.exceptionOrNull()?.message.assert()
                .contains("shop__order__events does not exist")
        }

    @Test
    fun `rolling back past a view that dropped a column should report degraded health and log CREATE OR REPLACE VIEW`(): Unit =
        runTest {
            @Suppress("UNCHECKED_CAST")
            val properties = SinkFixtures.ORDER_STATE_SCHEMA["properties"] as Map<String, Any?>
            val withoutNote = Manifest(
                contexts = SinkFixtures.MANIFEST.contexts,
                defs = mapOf(
                    "OrderState" to SinkFixtures.ORDER_STATE_SCHEMA + ("properties" to (properties - "note")),
                ),
            )

            // 1. v1 creates the flat view with `note`.
            val v1 = sinkOf(SinkFixtures.MANIFEST)
            statements.create(v1.schema)
            v1.write(listOf(recordOf(version = 1)))
            v1.healthIssues().assert().isEmpty()

            // 2. v2 adds `weight` (still keeps `note`): v1 is superseded, but reports NO health issue.
            val v2AddsWeight = sinkOf(newer)
            statements.create(v2AddsWeight.schema)
            v2AddsWeight.write(listOf(recordOf(version = 2)))
            now += 1.minutes.inWholeMilliseconds
            val benignWarnings = captureWarnings { v1.write(listOf(recordOf(version = 3))) }
            v1.healthIssues().assert().isEmpty()
            benignWarnings.single().assert().contains("left as it is").doesNotContain("CREATE OR REPLACE VIEW")

            // 3. v3 drops `note`: v1 was ALREADY superseded, yet must emit a NEW warning with the repair SQL and report DEGRADED.
            val v3DropsNote = sinkOf(withoutNote)
            statements.tables["default.shop__order__state_flat"] =
                v3DropsNote.schema.expected.single { it.name == v3DropsNote.schema.stateFlat }.columns.orEmpty()
            v3DropsNote.write(listOf(recordOf(version = 4)))
            val expectedRepair = v1.schema.flatView(lineage().then(v1.schema.flatFingerprint))

            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                now += 1.minutes.inWholeMilliseconds
                val rolledBack = if (ddl == Ddl.AUTO) v1 else sinkOf(SinkFixtures.MANIFEST, Ddl.VALIDATE)
                val warnings = captureWarnings { rolledBack.write(listOf(recordOf(version = 5))) }
                rolledBack.prepared.assert().isTrue()
                rolledBack.preparationIssues().assert().isEmpty()
                @Suppress("UNCHECKED_CAST")
                val flatView = rolledBack.healthIssues()[ClickHouseSink.FLAT_VIEW_ISSUE] as Map<String, Any?>
                flatView["view"].assert().isEqualTo("default.shop__order__state_flat")
                @Suppress("UNCHECKED_CAST")
                (flatView["missingColumns"] as List<String>).assert().containsExactly("note")
                // Health details hold no raw SQL statement.
                flatView.values.toString().assert().doesNotContain("CREATE OR REPLACE VIEW")
                warnings.single().assert()
                    .contains("lacks note")
                    .contains("Once no node of the other version runs")
                    .contains(expectedRepair)
                    .doesNotContain("DROP VIEW")
                if (ddl == Ddl.AUTO) {
                    now += 1.minutes.inWholeMilliseconds
                    captureWarnings { rolledBack.write(listOf(recordOf(version = 6))) }.assert().isEmpty()
                }
            }

            // 4. Operator runs the repair SQL: next check clears healthIssues.
            statements.execute(expectedRepair)
            statements.tables["default.shop__order__state_flat"] =
                v1.schema.expected.single { it.name == v1.schema.stateFlat }.columns.orEmpty()
            now += 1.minutes.inWholeMilliseconds
            v1.write(listOf(recordOf(version = 7)))
            v1.healthIssues().assert().isEmpty()
        }

    private suspend fun captureWarnings(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.clickhouse.sink") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }
}
