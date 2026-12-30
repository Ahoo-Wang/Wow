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

import com.clickhouse.client.api.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * Unit coverage of [ClickHouseSink.startupRefusal] across `validate`, `auto`, and `none` (#10436): missing tables,
 * schema/engine/TTL/MV/format mismatches, removed destinations under advanced checkpoints, read-only invariants,
 * single-snapshot reuse with [ClickHouseSinkRestoreCheck], and non-fatal error propagation.
 */
class ClickHouseSinkStartupRefusalTest {
    private val ref = ORDER.ref("tenant-1", "order-1")

    private fun checkpoints(
        advanced: Boolean = false,
        holds: suspend (AggregateRef, Int, String, Long) -> Boolean? = { _, _, _, _ -> true },
    ): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced

        override suspend fun holds(
            ref: AggregateRef,
            version: Int,
            commandId: String,
            commitTime: Long,
        ): Boolean? = holds(ref, version, commandId, commitTime)
    }

    private fun sinkOf(
        statements: ClickHouseStatements,
        ddl: Ddl,
        history: Boolean = true,
        historyTtl: Duration? = null,
        manifest: Manifest = SinkFixtures.MANIFEST,
        sinkCheckpoints: SinkCheckpoints? = null,
        clock: () -> Long = System::currentTimeMillis,
        checkServerVersion: suspend () -> Unit = {},
    ): ClickHouseSink {
        val options = ClickHouseSinkOptions(
            ddl = ddl,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = history, historyTtl = historyTtl)),
        )
        val schema = ClickHouseSinks(statements, manifest, options).schemaOf(ORDER)
        return ClickHouseSink(
            schema = schema,
            statements = statements,
            ddl = ddl,
            clock = clock,
            checkServerVersion = checkServerVersion,
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = sinkCheckpoints,
        )
    }

    @Test
    fun `validate refuses missing tables, naming each one, without running DDL`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = sinkOf(statements, Ddl.VALIDATE, sinkCheckpoints = checkpoints(advanced = false))

        val refusal = sink.startupRefusal()
        refusal.assert().isNotNull()
        refusal!!.assert()
            .contains("shop__order__state_events does not exist")
            .contains("shop__order__state does not exist")
            .contains("shop__order__events does not exist")
            .contains("shop__order__state_mv does not exist")
            .contains("shop__order__events_mv does not exist")
            .contains("shop__order__state_flat does not exist")
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `validate refuses wrong column, engine, TTL, format, and MV without running DDL`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = sinkOf(statements, Ddl.VALIDATE, historyTtl = 7.days)
        statements.create(sink.schema)
        statements.tables["default.shop__order__state"] = statements.tables
            .getValue("default.shop__order__state")
            .map { if (it.name == "tenant_id") ClickHouseColumn("tenant_id", "UInt64") else it }
            .filterNot { it.name == "total" }
        statements.engines["shop__order__events"] = ClickHouseEngine(
            engine = "MergeTree",
            version = null,
            sortingKey = "tenant_id",
            partitionKey = "",
            ttl = null,
        )
        statements.engines["shop__order__state_events"] = ClickHouseEngine(
            engine = "ReplacingMergeTree",
            version = null,
            sortingKey = "tenant_id, aggregate_id, version",
            partitionKey = "toYYYYMM(commit_time)",
            ttl = null,
        )
        statements.comments["default.shop__order__events_mv"] = "wow-sink-format:2"
        statements.views["default.shop__order__state_mv"] = ClickHouseMaterializedView(
            engine = "View",
            target = null,
            select = "",
        )

        val refusal = sink.startupRefusal()
        refusal.assert().isNotNull()
        refusal!!.assert()
            .contains("shop__order__state_events keeps its rows for another time than history.ttl says")
            .contains("shop__order__state has tenant_id UInt64, not String")
            .contains("shop__order__events is a MergeTree")
            .contains("shop__order__state_mv is a View, where the Sink makes a MaterializedView")
            .contains("shop__order__events_mv is not of format 1")
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `validate refuses missing computed column and non-View flat table, and throws on grant-hidden tables`(): Unit =
        runTest {
            // 1) Missing computed column names the ALTER statement.
            run {
                val statements = RecordingStatements()
                val sink = sinkOf(statements, Ddl.VALIDATE)
                statements.create(sink.schema)
                statements.tables["default.shop__order__state"] = statements.tables
                    .getValue("default.shop__order__state")
                    .filterNot { it.name == "total" }

                sink.startupRefusal()!!.assert()
                    .contains("shop__order__state lacks total")
                    .contains("ADD COLUMN IF NOT EXISTS")
            }

            // 2) Non-View table occupying _state_flat with format comment refuses under validate.
            run {
                val statements = RecordingStatements()
                val sink = sinkOf(statements, Ddl.VALIDATE)
                statements.create(sink.schema)
                statements.engines["shop__order__state_flat"] = ClickHouseEngine(
                    engine = "MergeTree",
                    version = null,
                    sortingKey = "id",
                    partitionKey = "",
                    ttl = null,
                )

                sink.startupRefusal()!!.assert()
                    .contains("shop__order__state_flat is a MergeTree, where the Sink makes a View")
            }

            // 3) Grant-hidden table under validate throws so SinkStartupCheck warns and starts (prepare() still refuses).
            run {
                val statements = RecordingStatements()
                val sink = sinkOf(statements, Ddl.VALIDATE)
                statements.create(sink.schema)
                statements.tables.remove("default.shop__order__state")
                statements.hidden += "default.shop__order__state"

                assertThrows<IllegalStateException> { sink.startupRefusal() }
                    .message.assert().contains("shop__order__state")

                // If a visible table ALSO has a real mismatch alongside the hidden table, startup still refuses it.
                statements.comments["default.shop__order__events"] = "wow-sink-format:2"
                sink.startupRefusal()!!.assert().contains("shop__order__events is not of format 1")
            }
        }

    @Test
    fun `validate allows startup when a data table was removed under an advanced checkpoint, but refuses missing _state_flat alone`(): Unit =
        runTest {
            // 1) _state dropped under advanced checkpoint -> startup returns null (sink pauses on prepare).
            val statements = RecordingStatements()
            val sink = sinkOf(statements, Ddl.VALIDATE, sinkCheckpoints = checkpoints(advanced = true))
            statements.create(sink.schema)
            statements.tables.remove("default.shop__order__state")

            sink.startupRefusal().assert().isNull()
            statements.executed.assert().isEmpty()

            // 2) _state dropped under advanced checkpoint, while remaining _state_events is ahead of a restored log -> still refuses!
            val aheadSink = sinkOf(
                statements,
                Ddl.VALIDATE,
                sinkCheckpoints = checkpoints(advanced = true) { _, _, _, _ -> false },
            )
            statements.seedState(
                "default",
                sink.schema.stateEvents,
                ClickHouseRows.rowOf(recordOf(version = 7), history = false),
            )
            aheadSink.startupRefusal()!!.assert().contains("default.shop__order__state_events").contains("$ref@7")

            // 3) Only _state_flat missing under advanced checkpoint -> STILL refuses (holds no log rows).
            val flatOnlyStatements = RecordingStatements()
            val flatOnlySink = sinkOf(flatOnlyStatements, Ddl.VALIDATE, sinkCheckpoints = checkpoints(advanced = true))
            flatOnlyStatements.create(flatOnlySink.schema)
            flatOnlyStatements.tables.remove("default.shop__order__state_flat")
            flatOnlySink.startupRefusal()!!.assert().contains("shop__order__state_flat does not exist")

            // 4) Entire database dropped under advanced checkpoint -> allowed across all ddl modes.
            Ddl.entries.forEach { ddl ->
                sinkOf(RecordingStatements(), ddl, sinkCheckpoints = checkpoints(advanced = true))
                    .startupRefusal().assert().describedAs("ddl=$ddl dropped database").isNull()
            }
        }

    @Test
    fun `removed table alongside incompatible remaining table still refuses across all ddl modes`(): Unit = runTest {
        // 1) _state dropped under advanced checkpoint, while _state_events declares format 2 -> refuses in every mode.
        Ddl.entries.forEach { ddl ->
            val statements = RecordingStatements()
            val sink = sinkOf(statements, ddl, sinkCheckpoints = checkpoints(advanced = true))
            statements.create(sink.schema)
            statements.tables.remove("default.shop__order__state")
            statements.comments["default.shop__order__state_events"] = "wow-sink-format:2"

            sink.startupRefusal().assert().describedAs("ddl=$ddl format-2 alongside removed _state").isNotNull()
        }

        // 2) _state dropped under advanced checkpoint, while _state_events has wrong column type -> refuses in auto & validate.
        listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            val statements = RecordingStatements()
            val sink = sinkOf(statements, ddl, sinkCheckpoints = checkpoints(advanced = true))
            statements.create(sink.schema)
            statements.tables.remove("default.shop__order__state")
            statements.tables["default.shop__order__state_events"] = statements.tables
                .getValue("default.shop__order__state_events")
                .map { if (it.name == "tenant_id") ClickHouseColumn("tenant_id", "UInt64") else it }

            sink.startupRefusal()!!.assert()
                .contains("shop__order__state_events has tenant_id UInt64, not String")
                .doesNotContain("shop__order__state does not exist")
        }
    }

    @Test
    fun `auto allows missing tables, additive computed columns, TTL drift, and replaceable flat view without running DDL`(): Unit =
        runTest {
            // 1) All tables missing.
            val emptyStatements = RecordingStatements()
            val emptySink = sinkOf(emptyStatements, Ddl.AUTO, historyTtl = 7.days)
            emptySink.startupRefusal().assert().isNull()
            emptyStatements.executed.assert().isEmpty()

            // 2) Existing tables lacking computed columns, differing history TTL, and operator-created flat view.
            val statements = RecordingStatements()
            val sink = sinkOf(statements, Ddl.AUTO, historyTtl = 7.days)
            statements.create(sink.schema)
            statements.tables["default.shop__order__state"] = ClickHouseSinkSchema.STATE_COLUMNS
            statements.engines["shop__order__state_events"] = ClickHouseEngine(
                engine = "ReplacingMergeTree",
                version = null,
                sortingKey = "tenant_id, aggregate_id, version",
                partitionKey = "toYYYYMM(commit_time)",
                ttl = null,
            )
            statements.comments["default.shop__order__state_flat"] = ""
            statements.tables["default.shop__order__state_flat"] = ClickHouseSinkSchema.FLAT_SYSTEM_COLUMNS

            sink.startupRefusal().assert().isNull()
            statements.executed.assert().isEmpty()
        }

    @Test
    fun `auto refuses foreign, wrong-format, wrong-computed-type, and wrong-engine tables`(): Unit = runTest {
        val sink = sinkOf(RecordingStatements(), Ddl.AUTO)

        // Wrong format comment on _state_events.
        run {
            val st = RecordingStatements().apply { create(sink.schema) }
            st.comments["default.shop__order__state_events"] = "operator table"
            sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert()
                .contains("shop__order__state_events is not of format 1")
        }

        // Wrong computed column definition (property type changed).
        run {
            val st = RecordingStatements().apply { create(sink.schema) }
            st.tables["default.shop__order__state"] = st.tables.getValue("default.shop__order__state")
                .map { if (it.name == "total") ClickHouseColumn("total", "Float64", "wow:0123456789abcdef") else it }
            sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert()
                .contains("shop__order__state has total Float64 (wow:0123456789abcdef)")
        }

        // Wrong engine on _events.
        run {
            val st = RecordingStatements().apply { create(sink.schema) }
            st.engines["shop__order__events"] = ClickHouseEngine("MergeTree", null, "tenant_id", "", null)
            sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert().contains("shop__order__events is a MergeTree")
        }
    }

    @Test
    fun `auto refuses wrong-MV, non-View flat, format-2 flat, and stale current-fingerprint flat tables`(): Unit =
        runTest {
            val sink = sinkOf(RecordingStatements(), Ddl.AUTO)

            // Wrong MV definition on _state_mv.
            run {
                val st = RecordingStatements().apply { create(sink.schema) }
                st.views["default.shop__order__state_mv"] = ClickHouseMaterializedView("View", null, "")
                sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert()
                    .contains("shop__order__state_mv is a View, where the Sink makes a MaterializedView")
            }

            // Format-2 _state_flat view.
            run {
                val st = RecordingStatements().apply { create(sink.schema) }
                st.comments["default.shop__order__state_flat"] = "wow-sink-format:2 wow-sink-flat:abc"
                sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert().contains("shop__order__state_flat is not of format 1")
            }

            // Non-View table occupying _state_flat.
            run {
                val st = RecordingStatements().apply { create(sink.schema) }
                st.engines["shop__order__state_flat"] = ClickHouseEngine("MergeTree", null, "id", "", null)
                sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert()
                    .contains("shop__order__state_flat is a MergeTree, where the Sink makes a View")
            }

            // Stale _state_flat with matching current fingerprint but mismatched column types.
            run {
                val st = RecordingStatements().apply { create(sink.schema) }
                st.comments["default.shop__order__state_flat"] =
                    "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(sink.schema.flatFingerprint)).comment}"
                st.tables["default.shop__order__state_flat"] = st.tables.getValue("default.shop__order__state_flat")
                    .map { if (it.name == "total") ClickHouseColumn("total", "Float64") else it }
                sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert()
                    .contains("shop__order__state_flat has total Float64, not Decimal(76, 38)")
            }

            // MV with no explicit TO target refuses even when target table is missing.
            run {
                val st = RecordingStatements().apply { create(sink.schema) }
                st.tables.remove("default.shop__order__state")
                st.views["default.shop__order__state_mv"] = ClickHouseMaterializedView(
                    ClickHouseMaterializedView.ENGINE,
                    null,
                    sink.schema.stateViewSelect(),
                )
                sinkOf(st, Ddl.AUTO, sinkCheckpoints = checkpoints(advanced = true)).startupRefusal()!!.assert()
                    .contains("shop__order__state_mv has no target table")
            }
        }

    @Test
    fun `startupRefusal classifies MV target mismatch, hidden source, uninspectable Distributed, and validate missing computed on Distributed`(): Unit =
        runTest {
            val schema = sinkOf(RecordingStatements(), Ddl.AUTO).schema

            // 1) MV writing to a wrong resolved target refuses as definite.
            run {
                val st = RecordingStatements().apply { create(schema) }
                st.views["default.${schema.stateView}"] = ClickHouseMaterializedView(
                    ClickHouseMaterializedView.ENGINE,
                    "`default`.`other_table`",
                    schema.stateViewSelect(),
                )
                sinkOf(st, Ddl.AUTO).startupRefusal()!!.assert()
                    .contains("${schema.stateView} writes to `default`.`other_table`")
            }

            // 2) Hidden front _state_events (497) causes MV select mismatch to classify as hidden and throw.
            run {
                val st = RecordingStatements().apply { create(schema) }
                st.tables.remove("default.${schema.stateEvents}")
                st.hidden += "default.${schema.stateEvents}"
                st.views["default.${schema.stateView}"] = ClickHouseMaterializedView(
                    ClickHouseMaterializedView.ENGINE,
                    schema.qualified(schema.state),
                    schema.stateViewSelect("`default`.`${schema.stateEvents}_local`"),
                )
                assertThrows<IllegalStateException> { sinkOf(st, Ddl.AUTO).startupRefusal() }
                    .message.assert().contains(schema.stateEvents)
            }

            // 3) Unresolved Distributed with no concrete distributedTarget (macro target) refuses as definite under auto.
            run {
                val st = RecordingStatements().apply { create(schema) }
                st.engines[schema.state] = ClickHouseEngine(
                    DistributedFinal.DISTRIBUTED,
                    null,
                    "",
                    "",
                    null,
                    table = null,
                    shardingKey = "sipHash64(tenant_id, aggregate_id)",
                )
                sinkOf(st, Ddl.AUTO, sinkCheckpoints = checkpoints(advanced = true)).startupRefusal()!!.assert()
                    .contains("local table cannot be inspected")

                // Under validate, missing computed column on that Distributed _state is also reported.
                st.tables["default.${schema.state}"] = st.tables.getValue("default.${schema.state}")
                    .filterNot { it.name == "total" }
                sinkOf(st, Ddl.VALIDATE, sinkCheckpoints = checkpoints(advanced = true)).startupRefusal()!!.assert()
                    .contains("shop__order__state lacks total")
            }
        }

    @Test
    fun `auto refuses unresolved Distributed table at checkpoint 0 but allows startup when local table was removed under advanced checkpoint`(): Unit =
        runTest {
            val base = RecordingStatements()
            val schema = sinkOf(base, Ddl.AUTO, history = false).schema
            val distributedStatements = object : ClickHouseStatements by base {
                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                    val raw = base.snapshot(database, names)
                    val stateObj = TableObjectMetadata(
                        name = schema.state,
                        uuid = base.uuidOf(schema.state),
                        comment = ClickHouseSinkSchema.FORMAT_COMMENT,
                        columns = schema.expected.first { it.name == schema.state }.all
                            .map { col ->
                                val computed = schema.computed.firstOrNull { it.name == col.name }?.comment
                                ClickHouseColumn(col.name, col.type, computed)
                            },
                        engine = ClickHouseEngine(
                            engine = DistributedFinal.DISTRIBUTED,
                            version = null,
                            sortingKey = "",
                            partitionKey = "",
                            ttl = null,
                            table = null,
                            shardingKey = "sipHash64(tenant_id, aggregate_id)",
                        ),
                        view = null,
                        distributedTarget = DistributedTarget("cluster", database, "${schema.state}_local"),
                    )
                    return TableMetadataSnapshot(database, mapOf(schema.state to stateObj), raw.queried)
                }
            }

            // Checkpoint 0 -> operator forgot to create local table -> refuses startup.
            sinkOf(
                distributedStatements,
                Ddl.AUTO,
                history = false,
                sinkCheckpoints = checkpoints(advanced = false),
            ).startupRefusal()!!.assert().contains("local table cannot be inspected")

            // Advanced checkpoint -> local table was dropped under the sink -> allows startup so sink pauses.
            sinkOf(
                distributedStatements,
                Ddl.AUTO,
                history = false,
                sinkCheckpoints = checkpoints(advanced = true),
            ).startupRefusal().assert().isNull()
        }

    @Test
    fun `none allows missing tables and differing columns, but refuses wrong format comment on table or view`(): Unit =
        runTest {
            // Missing tables -> null.
            val emptyStatements = RecordingStatements()
            sinkOf(emptyStatements, Ddl.NONE).startupRefusal().assert().isNull()

            // Differing columns and operator comment without format -> null.
            val customStatements = RecordingStatements()
            val sink = sinkOf(customStatements, Ddl.NONE)
            customStatements.create(sink.schema)
            customStatements.tables["default.shop__order__state"] = listOf(ClickHouseColumn("id", "String"))
            customStatements.comments["default.shop__order__events"] = "operator note"
            sink.startupRefusal().assert().isNull()

            // Format 2 comment on table or _state_flat view -> refuses startup.
            customStatements.comments["default.shop__order__state"] = "wow-sink-format:2"
            customStatements.comments["default.shop__order__state_flat"] = "wow-sink-format:2 wow-sink-flat:abc"
            sink.startupRefusal()!!.assert()
                .contains("shop__order__state (format 2)")
                .contains("shop__order__state_flat (format 2)")
                .contains("format 1")
            customStatements.executed.assert().isEmpty()
        }

    @Test
    fun `aligned startup reuses a single snapshot for restoreCheck across all ddl modes`(): Unit = runTest {
        Ddl.entries.forEach { ddl ->
            val base = RecordingStatements()
            val snapshotCalls = AtomicInteger()
            val tracked = object : ClickHouseStatements by base {
                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                    snapshotCalls.incrementAndGet()
                    return base.snapshot(database, names)
                }
            }
            val sink = sinkOf(tracked, ddl, sinkCheckpoints = checkpoints(advanced = true))
            base.create(sink.schema)
            base.seedState(
                "default",
                sink.schema.state,
                ClickHouseRows.rowOf(recordOf(version = 1), history = false),
            )

            sink.startupRefusal().assert().isNull()
            snapshotCalls.get().assert().describedAs("ddl=$ddl single snapshot").isEqualTo(1)
        }
    }

    @Test
    fun `unreachable ClickHouse, auth or access-denied errors, checkpoint failures, and cancellation propagate`(): Unit =
        runTest {
            val failures = listOf<Throwable>(
                StorageUnavailableException("ClickHouse down"),
                ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "ACCESS_DENIED", 403, "q-497"),
                ServerException(516, "AUTHENTICATION_FAILED", 401, "q-401"),
                CancellationException("cancelled"),
            )
            Ddl.entries.forEach { ddl ->
                failures.forEach { error ->
                    val base = RecordingStatements()
                    val failing = object : ClickHouseStatements by base {
                        override suspend fun snapshot(
                            database: String,
                            names: Collection<String>,
                        ): TableMetadataSnapshot = throw error
                    }
                    val sink = sinkOf(failing, ddl, sinkCheckpoints = checkpoints(advanced = false))
                    val caught = runCatching { sink.startupRefusal() }.exceptionOrNull()
                    caught.assert().describedAs("ddl=$ddl error=${error::class.simpleName}").isSameAs(error)
                }
            }

            // Checkpoint-read failure under validate with missing table propagates (does not refuse startup).
            val checkpointFailure = IllegalStateException("checkpoint store unreachable")
            val failingCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean =
                    throw checkpointFailure
            }
            val sink = sinkOf(RecordingStatements(), Ddl.VALIDATE, sinkCheckpoints = failingCheckpoints)
            assertThrows<IllegalStateException> { sink.startupRefusal() }.assert().isSameAs(checkpointFailure)
        }

    @Test
    fun `startupRefusal is strictly read-only and leaves prepared, refusalBackoff, serverVersion, and flatViewIssue untouched`(): Unit =
        runTest {
            val now = AtomicLong(10_000L)
            val versionChecks = AtomicInteger()
            val statements = RecordingStatements()
            val sink = sinkOf(
                statements,
                Ddl.VALIDATE,
                clock = now::get,
                checkServerVersion = { versionChecks.incrementAndGet() },
            )

            // Refused startup does not execute DDL, call serverVersion, or arm refusalBackoff.
            sink.startupRefusal().assert().isNotNull()
            statements.executed.assert().isEmpty()
            versionChecks.get().assert().isEqualTo(0)
            sink.prepared.assert().isFalse()

            // Immediately create valid tables at the SAME clock -> prepare() succeeds without backoff!
            statements.create(sink.schema)
            sink.prepare()
            sink.prepared.assert().isTrue()
            versionChecks.get().assert().isEqualTo(1)

            // Under Ddl.NONE, startupRefusal does not set formatChecked/prepared or execute DDL.
            val noneStatements = RecordingStatements()
            val noneVersionChecks = AtomicInteger()
            val noneSink = sinkOf(
                noneStatements,
                Ddl.NONE,
                checkServerVersion = { noneVersionChecks.incrementAndGet() },
            )
            noneStatements.create(noneSink.schema)
            noneSink.startupRefusal().assert().isNull()
            noneSink.prepared.assert().isFalse()
            noneVersionChecks.get().assert().isEqualTo(0)
            noneStatements.executed.assert().isEmpty()

            // Superseded flat view with missing column under Ddl.VALIDATE does not mutate validator healthIssues at startup.
            @Suppress("UNCHECKED_CAST")
            val properties = SinkFixtures.ORDER_STATE_SCHEMA["properties"] as Map<String, Any?>
            val withoutNote = Manifest(
                contexts = SinkFixtures.MANIFEST.contexts,
                defs = mapOf("OrderState" to SinkFixtures.ORDER_STATE_SCHEMA + ("properties" to (properties - "note"))),
            )
            val rolledBackStatements = RecordingStatements()
            val v1 = sinkOf(rolledBackStatements, Ddl.VALIDATE)
            val v2 = sinkOf(rolledBackStatements, Ddl.VALIDATE, manifest = withoutNote)
            rolledBackStatements.create(v1.schema)
            rolledBackStatements.tables["default.shop__order__state_flat"] =
                v2.schema.expected.single { it.name == v2.schema.stateFlat }.columns.orEmpty()
            val lineage = FlatLineage(listOf(v1.schema.flatFingerprint, v2.schema.flatFingerprint))
            rolledBackStatements.comments["default.shop__order__state_flat"] =
                "${ClickHouseSinkSchema.FORMAT_COMMENT} ${lineage.comment}"

            v1.startupRefusal().assert().isNull()
            v1.healthIssues().assert().isEmpty()
            v1.prepared.assert().isFalse()
            // Subsequent prepare() records the superseded flatView health issue as expected.
            v1.prepare()
            v1.healthIssues().assert().containsKey(ClickHouseSink.FLAT_VIEW_ISSUE)
        }

    @Test
    fun `hidden tables still run restoreCheck before throwing across validate and auto`(): Unit = runTest {
        // 1) _events hidden (497) while _state_events is ahead of a restored log under validate -> refuses with restoreCheck.
        run {
            val st = RecordingStatements()
            val sink = sinkOf(st, Ddl.VALIDATE, sinkCheckpoints = checkpoints(advanced = false) { _, _, _, _ -> false })
            st.create(sink.schema)
            st.tables.remove("default.${sink.schema.events}")
            st.hidden += "default.${sink.schema.events}"
            st.seedState(
                "default",
                sink.schema.stateEvents,
                ClickHouseRows.rowOf(recordOf(version = 7), history = false),
            )

            sink.startupRefusal()!!.assert().contains("default.shop__order__state_events").contains("$ref@7")
        }

        // 2) Hidden Distributed _local target while _state is ahead under auto -> refuses with restoreCheck.
        run {
            val base = RecordingStatements()
            val schema = sinkOf(base, Ddl.AUTO, history = false).schema
            base.create(schema)
            base.hidden += "default.${schema.state}_local"
            base.seedState("default", schema.state, ClickHouseRows.rowOf(recordOf(version = 7), history = false))
            val statements = object : ClickHouseStatements by base {
                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                    val raw = base.snapshot(database, names)
                    val stateObj = TableObjectMetadata(
                        name = schema.state,
                        uuid = base.uuidOf(schema.state),
                        comment = ClickHouseSinkSchema.FORMAT_COMMENT,
                        columns = base.tables.getValue("default.${schema.state}"),
                        engine = ClickHouseEngine(
                            DistributedFinal.DISTRIBUTED,
                            null,
                            "",
                            "",
                            null,
                            table = null,
                            shardingKey = "sipHash64(tenant_id, aggregate_id)",
                        ),
                        view = null,
                        distributedTarget = DistributedTarget("cluster", database, "${schema.state}_local"),
                    )
                    return TableMetadataSnapshot(database, mapOf(schema.state to stateObj), raw.queried)
                }
            }
            sinkOf(
                statements,
                Ddl.AUTO,
                history = false,
                sinkCheckpoints = checkpoints(advanced = false) { _, _, _, _ -> false },
            ).startupRefusal()!!.assert().contains("default.shop__order__state").contains("$ref@7")
        }
    }

    @Test
    fun `SHOW TABLES without SHOW COLUMNS (empty columns) treats table and flat view as hidden across auto and validate`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                // _events with format comment and empty columns -> throws as hidden when aligned.
                val st = RecordingStatements()
                val sink = sinkOf(st, ddl, sinkCheckpoints = checkpoints(advanced = false) { _, _, _, _ -> true })
                st.create(sink.schema)
                st.tables["default.${sink.schema.events}"] = emptyList()
                st.comments["default.${sink.schema.stateFlat}"] =
                    "${ClickHouseSinkSchema.FORMAT_COMMENT} ${FlatLineage(listOf(sink.schema.flatFingerprint)).comment}"
                st.tables["default.${sink.schema.stateFlat}"] = emptyList()

                assertThrows<IllegalStateException>("ddl=$ddl empty columns") { sink.startupRefusal() }
                    .message.assert()
                    .contains("SHOW COLUMNS")
                    .contains(sink.schema.events)
                    .contains(sink.schema.stateFlat)

                // When _state_events is ahead of a restored log, still refuses with restored-log message.
                st.seedState(
                    "default",
                    sink.schema.stateEvents,
                    ClickHouseRows.rowOf(recordOf(version = 7), history = false),
                )
                sinkOf(st, ddl, sinkCheckpoints = checkpoints(advanced = false) { _, _, _, _ -> false })
                    .startupRefusal()!!.assert().contains("default.shop__order__state_events").contains("$ref@7")

                // When another table has a wrong format comment, still refuses with that mismatch.
                st.comments["default.${sink.schema.state}"] = "wow-sink-format:2"
                sinkOf(st, ddl).startupRefusal()!!.assert().contains("shop__order__state is not of format 1")
            }
        }

    @Test
    fun `checkpoint-0 mixed refusal includes both definite and missing tables, falling back to definite if checkpoints fail`(): Unit =
        runTest {
            val st = RecordingStatements()
            val schema = sinkOf(st, Ddl.VALIDATE).schema
            st.create(schema)
            st.tables["default.${schema.state}"] = st.tables.getValue("default.${schema.state}")
                .map { if (it.name == "tenant_id") ClickHouseColumn("tenant_id", "UInt64") else it }
            st.tables.remove("default.${schema.events}")

            // Checkpoint 0: BOTH definite mismatch AND missing _events appear in one refusal.
            sinkOf(st, Ddl.VALIDATE, sinkCheckpoints = checkpoints(advanced = false)).startupRefusal()!!.assert()
                .contains("shop__order__state has tenant_id UInt64, not String")
                .contains("shop__order__events does not exist")

            // Checkpoint lookup fails: falls back to refusing with definite mismatch alone.
            val failingCp = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean =
                    error("checkpoints unavailable")
            }
            sinkOf(st, Ddl.VALIDATE, sinkCheckpoints = failingCp).startupRefusal()!!.assert()
                .contains("shop__order__state has tenant_id UInt64, not String")
                .doesNotContain("shop__order__events does not exist")
        }

    @Test
    fun `unknown shard membership with dropped Distributed _local under advanced checkpoint surfaces as hidden after restoreCheck`(): Unit =
        runTest {
            val base = RecordingStatements()
            val schema = sinkOf(base, Ddl.AUTO, history = false).schema
            base.create(schema)
            val statements = object : ClickHouseStatements by base {
                override suspend fun hasLocalShard(cluster: String): Boolean? = null

                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                    val raw = base.snapshot(database, names)
                    val stateObj = TableObjectMetadata(
                        name = schema.state,
                        uuid = base.uuidOf(schema.state),
                        comment = ClickHouseSinkSchema.FORMAT_COMMENT,
                        columns = base.tables.getValue("default.${schema.state}"),
                        engine = ClickHouseEngine(
                            DistributedFinal.DISTRIBUTED,
                            null,
                            "",
                            "",
                            null,
                            table = null,
                            shardingKey = "sipHash64(tenant_id, aggregate_id)",
                        ),
                        view = null,
                        distributedTarget = DistributedTarget("cluster", database, "${schema.state}_local"),
                    )
                    val flatObj = TableObjectMetadata(
                        name = schema.stateFlat,
                        uuid = base.uuidOf(schema.stateFlat),
                        comment = ClickHouseSinkSchema.FORMAT_COMMENT,
                        columns = base.tables.getValue("default.${schema.stateFlat}"),
                        engine = null,
                        view = null,
                    )
                    return TableMetadataSnapshot(
                        database,
                        mapOf(schema.state to stateObj, schema.stateFlat to flatObj),
                        raw.queried,
                    )
                }
            }

            // Aligned under advanced checkpoint with unknown shard membership -> throws as hidden (warns & starts).
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                assertThrows<IllegalStateException>("ddl=$ddl unknown shard") {
                    sinkOf(
                        statements,
                        ddl,
                        history = false,
                        sinkCheckpoints = checkpoints(advanced = true),
                    ).startupRefusal()
                }.message.assert().contains("${schema.state} -> default.${schema.state}_local")
            }

            // At checkpoint 0 -> still refuses startup!
            sinkOf(
                statements,
                Ddl.AUTO,
                history = false,
                sinkCheckpoints = checkpoints(advanced = false),
            ).startupRefusal()!!.assert().contains("local table cannot be inspected")
        }

    @Test
    fun `none refuses a missing view beside its source table`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = sinkOf(statements, Ddl.NONE, sinkCheckpoints = checkpoints(advanced = false))
        statements.create(sink.schema)
        statements.tables.remove("default.${sink.schema.stateView}")
        statements.views.remove(sink.schema.stateView)

        sink.startupRefusal()!!.assert().contains(sink.schema.stateView)
    }

    @Test
    fun `none starts without a view under an advanced checkpoint, hidden by a grant, or beside no source table`(): Unit =
        runTest {
            fun missingView(prepare: RecordingStatements.(ClickHouseSinkSchema) -> Unit): RecordingStatements =
                RecordingStatements().apply {
                    val schema = sinkOf(this, Ddl.NONE).schema
                    create(schema)
                    tables.remove("default.${schema.eventsView}")
                    prepare(schema)
                }

            // A view removed under the Sink pauses it once it prepares: the node starts.
            val removed = sinkOf(missingView {}, Ddl.NONE, sinkCheckpoints = checkpoints(advanced = true))
            removed.startupRefusal().assert().isNull()
            assertThrows<SinkDestinationRemovedException> { removed.prepare() }
                .message.assert().contains(removed.schema.eventsView)

            val ungranted = missingView { hidden += "default.${it.eventsView}" }
            sinkOf(ungranted, Ddl.NONE, sinkCheckpoints = checkpoints(advanced = false))
                .startupRefusal().assert().isNull()

            // No insert reaches a view without the base table: that one fails by itself.
            val sourceless = missingView { tables.remove("default.${it.stateEvents}") }
            sinkOf(sourceless, Ddl.NONE, sinkCheckpoints = checkpoints(advanced = false))
                .startupRefusal().assert().isNull()

            // Without checkpoints nothing says that the Sink ever wrote.
            sinkOf(missingView {}, Ddl.NONE).startupRefusal()!!.assert().contains("shop__order__events_mv")
        }
}
