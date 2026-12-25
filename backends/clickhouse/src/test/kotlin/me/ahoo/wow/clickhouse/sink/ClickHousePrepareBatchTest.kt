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
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkRefusedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds

/** Verifies batched metadata snapshotting and steady-state zero-DDL preparation (#10718). */
class ClickHousePrepareBatchTest {
    private class BatchedRecordingStatements(
        val delegate: RecordingStatements = RecordingStatements(),
    ) : BatchedClickHouseStatements {
        var snapshotCalls = 0
        var individualProbeCalls = 0

        fun seedCatalog(database: String = "default", columns: List<ClickHouseColumn> = ClickHouseCatalog.COLUMNS) {
            delegate.tables["$database.${ClickHouseCatalog.TABLE}"] = columns
            delegate.comments["$database.${ClickHouseCatalog.TABLE}"] = ""
            delegate.engines[ClickHouseCatalog.TABLE] =
                ClickHouseEngine("ReplacingMergeTree", "written_at", "database, `table`, fingerprint, writer", "", null)
        }

        fun seedSteadyState(schema: ClickHouseSinkSchema) {
            delegate.create(schema)
            val lineage = FlatLineage.EMPTY.then(schema.flatFingerprint)
            delegate.comments["${schema.database}.${schema.stateFlat}"] =
                "${ClickHouseSinkSchema.FORMAT_COMMENT} ${lineage.comment}"
            seedCatalog(schema.database)
        }

        override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
            snapshotCalls++
            val queried = names.toSet()
            val objects = LinkedHashMap<String, TableObjectMetadata>(queried.size)
            for (name in queried) {
                val comment = delegate.comment(database, name)
                val columns = delegate.columns(database, name)
                val engine = delegate.engine(database, name)
                val view = delegate.view(database, name)
                val uuid = delegate.uuid(database, name)
                val entry = TableObjectMetadata(
                    name = name,
                    uuid = uuid,
                    comment = comment,
                    columns = columns,
                    engine = engine,
                    view = view,
                )
                if (entry.isPresent()) {
                    objects[name] = entry
                }
            }
            return TableMetadataSnapshot(database, objects, queried)
        }

        override suspend fun execute(sql: String) = delegate.execute(sql)

        override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) =
            delegate.insert(table, token, write)

        override suspend fun columns(database: String, name: String): List<ClickHouseColumn> {
            individualProbeCalls++
            return delegate.columns(database, name)
        }

        override suspend fun uuid(database: String, name: String): String? {
            individualProbeCalls++
            return delegate.uuid(database, name)
        }

        override suspend fun comment(database: String, name: String): String? {
            individualProbeCalls++
            return delegate.comment(database, name)
        }

        override suspend fun engine(database: String, name: String): ClickHouseEngine? {
            individualProbeCalls++
            return delegate.engine(database, name)
        }

        override suspend fun view(database: String, name: String): ClickHouseMaterializedView? {
            individualProbeCalls++
            return delegate.view(database, name)
        }
    }

    @Test
    fun `steady-state auto and validate prepare use one batched snapshot, zero individual probes, and zero DDLs`() =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val batched = BatchedRecordingStatements()
                var now = 0L
                val sinks = ClickHouseSinks(
                    batched,
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(ddl = ddl),
                )
                val schema = sinks.schemaOf(ORDER)
                batched.seedSteadyState(schema)
                val aggregate = SinkFixtures.MANIFEST.contexts.single().aggregates.single()
                val sink = ClickHouseSink(
                    schema = schema,
                    statements = batched,
                    ddl = ddl,
                    catalog = { CatalogEntries.of(SinkFixtures.MANIFEST, aggregate, schema) },
                    recheckEvery = 1.milliseconds,
                    clock = { now },
                )

                sink.prepare()
                batched.snapshotCalls.assert().isEqualTo(1)
                batched.individualProbeCalls.assert().isEqualTo(0)
                batched.delegate.executed.assert().isEmpty()

                // Recheck after recheckEvery elapses: 1 snapshot, 0 individual probes, 0 DDLs, 0 catalog re-inserts.
                now += 10L
                sink.prepare()
                batched.snapshotCalls.assert().isEqualTo(2)
                batched.individualProbeCalls.assert().isEqualTo(0)
                batched.delegate.executed.assert().isEmpty()
                batched.delegate.catalog.size.assert().isEqualTo(1)
            }
        }

    @Test
    fun `older writer seeing a superseded flat view takes the steady-state fast path with zero DDLs`() = runTest {
        val batched = BatchedRecordingStatements()
        val schema = ClickHouseSinks(batched, SinkFixtures.MANIFEST).schemaOf(ORDER)
        batched.seedSteadyState(schema)
        val supersededLineage = FlatLineage.EMPTY.then(schema.flatFingerprint).then("newer-writer-fingerprint")
        batched.delegate.comments["default.${schema.stateFlat}"] =
            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${supersededLineage.comment}"
        val sink = ClickHouseSink(schema, batched, Ddl.AUTO)

        sink.prepare()
        batched.snapshotCalls.assert().isEqualTo(1)
        batched.delegate.executed.assert().isEmpty()
    }

    @Test
    fun `auto prepare falls back to slow path when catalog, computed column, TTL, or flat view needs DDL`() = runTest {
        // 1. Missing wow_catalog triggers DDL + 2 snapshots (before/after).
        run {
            val batched = BatchedRecordingStatements()
            val schema = ClickHouseSinks(batched, SinkFixtures.MANIFEST).schemaOf(ORDER)
            batched.seedSteadyState(schema)
            batched.delegate.tables.remove("default.${ClickHouseCatalog.TABLE}")
            batched.delegate.comments.remove("default.${ClickHouseCatalog.TABLE}")
            ClickHouseSink(schema, batched, Ddl.AUTO).prepare()
            batched.snapshotCalls.assert().isEqualTo(2)
            batched.delegate.executed.assert().contains(ClickHouseCatalog.ddl("default"))
        }

        // 2. History TTL differs triggers MODIFY TTL.
        run {
            val batched = BatchedRecordingStatements()
            val options = ClickHouseSinkOptions(
                aggregates = mapOf(ORDER to AggregateSinkOptions(historyTtl = 30.days)),
            )
            val schema = ClickHouseSinks(batched, SinkFixtures.MANIFEST, options).schemaOf(ORDER)
            batched.seedSteadyState(schema)
            val expectedEngine = schema.expected.first { it.name == schema.stateEvents }.engine!!
            val staleEngine = expectedEngine.copy(
                ttl = "toDateTime(commit_time) + toIntervalSecond(${7.days.inWholeSeconds})",
            )
            batched.delegate.engines[schema.stateEvents] = staleEngine
            // Refused after create() because fake execute() does not mutate engine TTL, proving slow path ran MODIFY TTL.
            assertThrows<SinkRefusedException> { ClickHouseSink(schema, batched, Ddl.AUTO).prepare() }
            batched.snapshotCalls.assert().isEqualTo(2)
            batched.delegate.executed.any { "MODIFY TTL" in it }.assert().isTrue()
        }

        // 4. Outdated flat view lineage triggers CREATE OR REPLACE VIEW.
        run {
            val batched = BatchedRecordingStatements()
            val schema = ClickHouseSinks(batched, SinkFixtures.MANIFEST).schemaOf(ORDER)
            batched.seedSteadyState(schema)
            batched.delegate.comments["default.${schema.stateFlat}"] = ClickHouseSinkSchema.FORMAT_COMMENT
            ClickHouseSink(schema, batched, Ddl.AUTO).prepare()
            batched.snapshotCalls.assert().isEqualTo(2)
            batched.delegate.flatViews.size.assert().isEqualTo(1)
        }
    }

    @Test
    fun `prepare refusal throws SinkRefusedException which is an IllegalStateException`() = runTest {
        val batched = BatchedRecordingStatements()
        val sink = ClickHouseSinks(batched, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
            .sinkOf("shop", "order")
        val refusal = assertThrows<SinkRefusedException> { sink.write(listOf(recordOf())) }
        refusal.assert().isInstanceOf(IllegalStateException::class.java)
        refusal.message.assert().contains("shop__order__state_events does not exist")
    }

    @Test
    fun `prepare backs off exponentially on refusals up to 30s across writes and resets on recovery`() = runTest {
        val batched = BatchedRecordingStatements()
        var now = 0L
        val schema = ClickHouseSinks(batched, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
            .schemaOf(ORDER)
        val sink = ClickHouseSink(schema, batched, Ddl.VALIDATE, clock = { now })

        // Probe 1 at t=0 -> refused, backoff = 1s (until t=1000).
        assertThrows<SinkRefusedException> { sink.write(listOf(recordOf())) }
        batched.snapshotCalls.assert().isEqualTo(1)

        // Repeated retries within [0, 1000) (write or direct prepare) short-circuit without probing.
        now = 500L
        assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 2))) }
        assertThrows<SinkRefusedException> { sink.prepare() }
        batched.snapshotCalls.assert().isEqualTo(1)

        // Probes at t=1000 (2s), t=3000 (4s), t=7000 (8s), t=15000 (16s), t=31000 (30s cap -> until 61000).
        listOf(1_000L, 3_000L, 7_000L, 15_000L, 31_000L).forEachIndexed { idx, time ->
            now = time - 1L
            assertThrows<SinkRefusedException> { sink.prepare() }
            batched.snapshotCalls.assert().isEqualTo(idx + 1)
            now = time
            assertThrows<SinkRefusedException> { sink.prepare() }
            batched.snapshotCalls.assert().isEqualTo(idx + 2)
        }
        // Still suppressed at 60_999 (30s cap from 31_000).
        now = 60_999L
        assertThrows<SinkRefusedException> { sink.prepare() }
        batched.snapshotCalls.assert().isEqualTo(6)

        // Operator repairs tables; at t=61_000 prepare succeeds and resets backoff.
        batched.seedSteadyState(schema)
        now = 61_000L
        sink.write(listOf(recordOf()))
        batched.snapshotCalls.assert().isEqualTo(7)
        batched.delegate.inserts.size.assert().isEqualTo(1)

        // Subsequent refusal after recheck starts back at initial 1s backoff (not 30s).
        batched.delegate.tables.remove("default.${schema.events}")
        now += ClickHouseSink.DEFAULT_RECHECK.inWholeMilliseconds
        assertThrows<SinkRefusedException> { sink.prepare() }
        batched.snapshotCalls.assert().isEqualTo(8)
        now += 1_000L
        assertThrows<SinkRefusedException> { sink.prepare() }
        batched.snapshotCalls.assert().isEqualTo(9)
    }

    @Test
    fun `non-transient prepare errors wrap as SinkRefusedException with backoff while unavailability passes through`() =
        runTest {
            var now = 0L
            var execCalls = 0
            var failure: Exception = IllegalStateException("ACCESS_DENIED: Not enough privileges to CREATE TABLE")
            val delegate = RecordingStatements()
            val failing = object : ClickHouseStatements by delegate {
                override suspend fun execute(sql: String) {
                    execCalls++
                    throw failure
                }
            }
            val schema = ClickHouseSinks(failing, SinkFixtures.MANIFEST).schemaOf(ORDER)
            val sink = ClickHouseSink(schema, failing, Ddl.AUTO, clock = { now })

            val refused = assertThrows<SinkRefusedException> { sink.prepare() }
            refused.message.assert().contains("ACCESS_DENIED")
            execCalls.assert().isEqualTo(1)

            // Suppressed during 1s backoff window.
            now = 500L
            assertThrows<SinkRefusedException> { sink.prepare() }
            execCalls.assert().isEqualTo(1)

            // Transient StorageUnavailableException passes through unwrapped and clears refusal backoff.
            now = 1_000L
            failure = StorageUnavailableException("ClickHouse temporarily unreachable")
            assertThrows<StorageUnavailableException> { sink.prepare() }
            execCalls.assert().isEqualTo(2)
            assertThrows<StorageUnavailableException> { sink.prepare() }
            execCalls.assert().isEqualTo(3)
        }

    @Test
    fun `create re-reads flat view comment right before replacing it so a concurrent newer writer is not overwritten`() =
        runTest {
            val delegate = RecordingStatements()
            val schema = ClickHouseSinks(delegate, SinkFixtures.MANIFEST).schemaOf(ORDER)
            delegate.create(schema)
            // Initial state_flat has only FORMAT_COMMENT (no lineage yet), triggering slow path.
            val newerLineage = FlatLineage.EMPTY.then(schema.flatFingerprint).then("concurrent-newer-writer")
            val concurrent = object : ClickHouseStatements by delegate {
                override suspend fun execute(sql: String) {
                    delegate.execute(sql)
                    // Simulate a concurrent newer writer replacing state_flat while this writer runs DDL.
                    if (sql == schema.ddl.last()) {
                        delegate.comments["default.${schema.stateFlat}"] =
                            "${ClickHouseSinkSchema.FORMAT_COMMENT} ${newerLineage.comment}"
                    }
                }
            }
            ClickHouseSink(schema, concurrent, Ddl.AUTO).prepare()
            // Because create() re-read state_flat's comment right before flatView, it saw the newer writer and did not replace it.
            delegate.flatViews.assert().isEmpty()
        }
}
