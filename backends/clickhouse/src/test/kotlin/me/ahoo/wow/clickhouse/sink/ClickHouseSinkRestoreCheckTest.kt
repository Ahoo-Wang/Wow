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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseStreamException
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes

/**
 * Unit coverage of [ClickHouseSinkRestoreCheck], [ClickHouseStateAheadException], [ClientStatements.newestStateRow],
 * and [ClickHouseSink.startupRefusal] / [ClickHouseSink.prepare] / [ClickHouseSink.healthIssues] (#10329).
 */
class ClickHouseSinkRestoreCheckTest {
    private val ref = ORDER.ref("tenant-1", "order-1")

    private fun checkpoints(
        advanced: Boolean = true,
        holds: suspend (AggregateRef, Int, String, Long) -> Boolean?,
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
        ddl: Ddl = Ddl.AUTO,
        history: Boolean = true,
        processor: String = ClickHouseSinks.processorOf(2),
        sinkCheckpoints: SinkCheckpoints? = null,
        clock: () -> Long = System::currentTimeMillis,
    ): ClickHouseSink = ClickHouseSinks(
        statements = statements,
        manifest = SinkFixtures.MANIFEST,
        options = ClickHouseSinkOptions(
            ddl = ddl,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = history)),
        ),
        clock = clock,
        processor = processor,
        sinkCheckpoints = sinkCheckpoints,
    ).sinkOf("shop", "order")

    private fun seedTableAt(
        statements: RecordingStatements,
        schema: ClickHouseSinkSchema,
        table: String,
        version: Int,
        createSchema: Boolean = true,
    ) {
        if (createSchema) statements.create(schema)
        val record = recordOf(version = version)
        statements.seedState(schema.database, table, ClickHouseRows.rowOf(record, history = false))
    }

    @Test
    fun `ahead-of-log _state refuses startup and prepare across all ddl modes without running DDL or writes`(): Unit =
        runTest {
            val restoredToV4 = checkpoints { r, v, cmd, time ->
                r == ref && v in 1..4 && cmd == "command-$v" && time == recordOf(version = v).commitTime
            }
            val commitTimeV7 = recordOf(version = 7).commitTime

            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val statements = RecordingStatements()
                val sink = sinkOf(statements, ddl = ddl, sinkCheckpoints = restoredToV4)
                seedTableAt(statements, sink.schema, sink.schema.state, version = 7)

                val refusal = sink.startupRefusal()
                refusal.assert().isNotNull()
                refusal!!.assert()
                    .contains("default.shop__order__state")
                    .contains("shop.order")
                    .contains("$ref@7")
                    .contains("commitTime=$commitTimeV7")
                    .contains("drop")
                    .contains("sink.generation")

                val thrown = assertThrows<ClickHouseStateAheadException>("ddl=$ddl") { sink.prepare() }
                thrown.assert().isInstanceOf(StorageUnavailableException::class.java)
                thrown.javaClass.name.assert().isNotEqualTo(StorageUnavailableException::class.java.name)
                thrown.message!!.assert().contains("default.shop__order__state").contains("$ref@7")
                statements.executed.assert().isEmpty()

                assertThrows<ClickHouseStateAheadException>("ddl=$ddl write") {
                    sink.write(listOf(recordOf(version = 5)))
                }
                statements.inserts.assert().isEmpty()
            }
        }

    @Test
    fun `partial rebuild dropping only _state still refuses when _state_events holds stale rows`(): Unit = runTest {
        val restoredToV4 = checkpoints(advanced = false) { r, v, _, _ -> r == ref && v <= 4 }
        val statements = RecordingStatements()
        val sink = sinkOf(
            statements,
            ddl = Ddl.AUTO,
            processor = ClickHouseSinks.processorOf(3),
            sinkCheckpoints = restoredToV4,
        )
        statements.create(sink.schema)
        statements.tables.remove("default.${sink.schema.state}")
        statements.tables.remove("default.${sink.schema.stateView}")
        seedTableAt(statements, sink.schema, sink.schema.stateEvents, version = 7, createSchema = false)

        sink.startupRefusal()!!.assert()
            .contains("default.shop__order__state_events")
            .contains("$ref@7")
            .contains("sink.generation")
        assertThrows<ClickHouseStateAheadException> { sink.prepare() }
            .message!!.assert().contains("default.shop__order__state_events")
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `diverged command_id or commit_time at same version refuses startup and prepare`(): Unit = runTest {
        val v7 = recordOf(version = 7)
        val divergedCommand = checkpoints { r, v, cmd, time ->
            r == ref && v == 7 && cmd == "command-7-other" && time == v7.commitTime
        }
        val divergedTime = checkpoints { r, v, cmd, time ->
            r == ref && v == 7 && cmd == v7.commandId && time == v7.commitTime + 1L
        }

        listOf(divergedCommand, divergedTime).forEach { cp ->
            val statements = RecordingStatements()
            val sink = sinkOf(statements, ddl = Ddl.AUTO, history = false, sinkCheckpoints = cp)
            seedTableAt(statements, sink.schema, sink.schema.state, version = 7)

            sink.startupRefusal().assert().isNotNull()
            assertThrows<ClickHouseStateAheadException> { sink.prepare() }
        }
    }

    @Test
    fun `raising generation alone with _state rows still present refuses across all ddl modes`(): Unit = runTest {
        val gen3Restored = checkpoints(advanced = false) { r, v, _, _ -> r == ref && v <= 4 }
        listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val statements = RecordingStatements()
            val sink = sinkOf(
                statements,
                ddl = ddl,
                processor = ClickHouseSinks.processorOf(3),
                sinkCheckpoints = gen3Restored,
            )
            seedTableAt(statements, sink.schema, sink.schema.state, version = 7)

            sink.startupRefusal()!!.assert().contains("$ref@7").contains("sink.generation")
            assertThrows<ClickHouseStateAheadException>("ddl=$ddl") { sink.prepare() }
        }
    }

    @Test
    fun `empty, missing, aligned, lagging, standalone, or unknown holds pass and fresh auto verifies created tables`(): Unit =
        runTest {
            val fullHistory = checkpoints { r, v, cmd, time ->
                r == ref && v in 1..7 && cmd == "command-$v" && time == recordOf(version = v).commitTime
            }

            // 1) Standalone sink skips querying completely.
            run {
                val queries = AtomicInteger()
                val base = RecordingStatements()
                val tracked = object : ClickHouseStatements by base {
                    override suspend fun newestStateRow(
                        database: String,
                        name: String,
                        maxExecutionTimeSeconds: Int?,
                    ): SampledStateRow? {
                        queries.incrementAndGet()
                        return base.newestStateRow(database, name, maxExecutionTimeSeconds)
                    }
                }
                val sink = sinkOf(tracked, ddl = Ddl.AUTO, sinkCheckpoints = null)
                base.create(sink.schema)
                sink.startupRefusal().assert().isNull()
                sink.prepare()
                queries.get().assert().isEqualTo(0)
            }

            // 2) Aligned, lagging, empty, and holds() == null all pass with empty healthIssues().
            listOf(
                7 to fullHistory,
                4 to fullHistory,
                7 to checkpoints { _, _, _, _ -> null },
            ).forEach { (version, cp) ->
                val statements = RecordingStatements()
                val sink = sinkOf(statements, ddl = Ddl.AUTO, sinkCheckpoints = cp)
                seedTableAt(statements, sink.schema, sink.schema.state, version = version)
                sink.startupRefusal().assert().isNull()
                sink.prepare()
                sink.healthIssues().assert().isEmpty()
            }

            // 3) Fresh ddl=auto creates tables when absent, then verifies newly created empty tables once.
            run {
                val base = RecordingStatements()
                val queries = AtomicInteger()
                val statements = object : ClickHouseStatements by base {
                    override suspend fun execute(sql: String) {
                        base.execute(sql)
                        if (sql.contains("CREATE TABLE IF NOT EXISTS `default`.`shop__order__state`")) {
                            base.create(sinkOf(base).schema)
                        }
                    }

                    override suspend fun newestStateRow(
                        database: String,
                        name: String,
                        maxExecutionTimeSeconds: Int?,
                    ): SampledStateRow? {
                        queries.incrementAndGet()
                        return base.newestStateRow(database, name, maxExecutionTimeSeconds)
                    }
                }
                val sink = sinkOf(
                    statements,
                    ddl = Ddl.AUTO,
                    sinkCheckpoints = checkpoints(advanced = false) { _, _, _, _ -> false },
                )
                sink.startupRefusal().assert().isNull()
                queries.get().assert().isEqualTo(0)
                sink.prepare()
                queries.get().assert().isEqualTo(2)
                sink.prepare()
                queries.get().assert().isEqualTo(2)
            }
        }

    @Test
    fun `ddl none throttles missing-table re-probes to recheckEvery and re-probes immediately when table appears`(): Unit =
        runTest {
            val now = AtomicLong(0L)
            val base = RecordingStatements()
            val existsCalls = AtomicInteger()
            val statements = object : ClickHouseStatements by base {
                override suspend fun tableExists(database: String, name: String): ObjectLookup<Unit> {
                    existsCalls.incrementAndGet()
                    return base.tableExists(database, name)
                }
            }
            val ahead = checkpoints(advanced = false) { _, _, _, _ -> false }
            val sink = sinkOf(statements, ddl = Ddl.NONE, sinkCheckpoints = ahead, clock = now::get)

            sink.startupRefusal().assert().isNull()
            val afterStartup = existsCalls.get()
            afterStartup.assert().isEqualTo(2)

            // First write checks once (tables missing -> sets throttle at t=0); second write at t=1m skips probing.
            // Its third probe asks whether the base table, whose views it would watch, is absent or hidden.
            sink.write(listOf(recordOf(version = 1)))
            val afterFirstWrite = existsCalls.get()
            afterFirstWrite.assert().isEqualTo(5)

            now.set(1.minutes.inWholeMilliseconds)
            sink.write(listOf(recordOf(version = 2)))
            existsCalls.get().assert().isEqualTo(afterFirstWrite)

            // Once recheckEvery (15m) elapses and a stale _state has appeared, write catches it before inserting.
            seedTableAt(base, sink.schema, sink.schema.state, version = 7)
            now.set(15.minutes.inWholeMilliseconds)
            assertThrows<ClickHouseStateAheadException> { sink.write(listOf(recordOf(version = 3))) }
        }

    @Test
    fun `ClickHouse unavailable and transient log errors stay pending without refusalBackoff, and aligned caches`(): Unit =
        runTest {
            val base = RecordingStatements()
            val seenTimeouts = mutableListOf<Int?>()
            val failRead = AtomicReference<Throwable?>(StorageUnavailableException("ClickHouse away"))
            val statements = object : ClickHouseStatements by base {
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? {
                    seenTimeouts += maxExecutionTimeSeconds
                    failRead.get()?.let { throw it }
                    return base.newestStateRow(database, name, maxExecutionTimeSeconds)
                }
            }
            val failHolds = AtomicBoolean(false)
            val flaky = checkpoints { _, _, _, _ ->
                if (failHolds.get()) throw IllegalStateException("log unavailable")
                false
            }
            val sink = sinkOf(statements, ddl = Ddl.AUTO, history = false, sinkCheckpoints = flaky)
            seedTableAt(base, sink.schema, sink.schema.state, version = 7)

            assertThrows<StorageUnavailableException> { sink.startupRefusal() }
            seenTimeouts.last().assert().isEqualTo(ClickHouseSinkRestoreCheck.STARTUP_MAX_EXECUTION_TIME_SECONDS)

            failRead.set(null)
            failHolds.set(true)
            assertThrows<IllegalStateException> { sink.prepare() }
            seenTimeouts.last().assert().isNull()

            // Recovers immediately (same clock, no refusalBackoff) -> refuses repeatedly with ClickHouseStateAheadException.
            failHolds.set(false)
            assertThrows<ClickHouseStateAheadException> { sink.prepare() }
            assertThrows<ClickHouseStateAheadException> { sink.prepare() }

            // Once verified aligned at startup, prepare() and write() do not re-query.
            val alignedQueries = AtomicInteger()
            val alignedStatements = object : ClickHouseStatements by base {
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? {
                    alignedQueries.incrementAndGet()
                    return base.newestStateRow(database, name, maxExecutionTimeSeconds)
                }
            }
            val alignedSink = sinkOf(
                alignedStatements,
                ddl = Ddl.AUTO,
                history = false,
                sinkCheckpoints = checkpoints { _, _, _, _ -> true },
            )
            alignedSink.startupRefusal().assert().isNull()
            alignedSink.prepare()
            alignedSink.write(listOf(recordOf(version = 8)))
            alignedQueries.get().assert().isEqualTo(1)
        }

    @Test
    fun `ACCESS_DENIED (497) on probe, tableExists, or snapshot reports restoreCheck health and allows writes`(): Unit =
        runTest {
            listOf(
                ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "ACCESS_DENIED", 403, "q-497"),
                ClickHouseStreamException("Code: 497. DB::Exception: Not enough privileges."),
            ).forEach { denied ->
                val base = RecordingStatements()
                val queries = AtomicInteger()
                val statements = object : ClickHouseStatements by base {
                    override suspend fun newestStateRow(
                        database: String,
                        name: String,
                        maxExecutionTimeSeconds: Int?,
                    ): SampledStateRow? {
                        queries.incrementAndGet()
                        throw denied
                    }
                }
                val sink = sinkOf(
                    statements,
                    ddl = Ddl.NONE,
                    history = false,
                    sinkCheckpoints = checkpoints { _, _, _, _ -> false },
                )
                base.create(sink.schema)

                sink.startupRefusal().assert().isNull()
                queries.get().assert().isEqualTo(1)
                sink.healthIssues().assert().containsKey(ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE)
                @Suppress("UNCHECKED_CAST")
                val issue = sink.healthIssues()[ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE] as Map<String, Any?>
                issue["reason"].assert().isEqualTo(ClickHouseSinkRestoreCheck.REASON_SELECT_DENIED)

                sink.write(listOf(recordOf(version = 1)))
                queries.get().assert().isEqualTo(2)
                sink.write(listOf(recordOf(version = 2)))
                queries.get().assert().isEqualTo(2)
            }

            // Grant-hidden table (absent from system.tables, EXISTS TABLE returns Hidden).
            run {
                val base = RecordingStatements()
                val sink = sinkOf(
                    base,
                    ddl = Ddl.NONE,
                    history = false,
                    sinkCheckpoints = checkpoints { _, _, _, _ -> false },
                )
                base.hidden += "default.${sink.schema.state}"
                sink.startupRefusal().assert().isNull()
                sink.write(listOf(recordOf(version = 1)))
                @Suppress("UNCHECKED_CAST")
                val issue = sink.healthIssues()[ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE] as Map<String, Any?>
                issue["reason"].assert().isEqualTo(ClickHouseSinkRestoreCheck.REASON_SELECT_DENIED)
            }
        }

    @Test
    fun `ACCESS_DENIED (497) on snapshot propagates from startupRefusal while restoreCheck degrades to select-denied`(): Unit =
        runTest {
            val base = RecordingStatements()
            val denied = ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "ACCESS_DENIED", 403, "q-sys")
            val statements = object : ClickHouseStatements by base {
                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot =
                    throw denied
            }
            val sink = sinkOf(
                statements,
                ddl = Ddl.NONE,
                history = false,
                sinkCheckpoints = checkpoints { _, _, _, _ -> false },
            )
            assertThrows<ServerException> { sink.startupRefusal() }.assert().isSameAs(denied)

            val restoreCheck = ClickHouseSinkRestoreCheck(
                sink.schema,
                statements,
                Ddl.NONE,
                checkpoints { _, _, _, _ -> false },
            )
            restoreCheck.refusal().assert().isNull()
            @Suppress("UNCHECKED_CAST")
            val issue = restoreCheck.healthIssues()[ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE]
                as Map<String, Any?>
            issue["reason"].assert().isEqualTo(ClickHouseSinkRestoreCheck.REASON_SELECT_DENIED)
        }

    @Test
    fun `size-limit codes (158, 307, 396) skip startup, settle prepare with health issue, while total-OOM unavailable throws`(): Unit =
        runTest {
            listOf(158, 307, 396).forEach { code ->
                val base = RecordingStatements()
                val queries = AtomicInteger()
                val statements = object : ClickHouseStatements by base {
                    override suspend fun newestStateRow(
                        database: String,
                        name: String,
                        maxExecutionTimeSeconds: Int?,
                    ): SampledStateRow? {
                        queries.incrementAndGet()
                        throw ServerException(code, "RESOURCE_LIMIT_$code", 500, "q-$code")
                    }
                }
                val sink = sinkOf(
                    statements,
                    ddl = Ddl.NONE,
                    history = false,
                    sinkCheckpoints = checkpoints { _, _, _, _ -> false },
                )
                base.create(sink.schema)

                // Startup skips without settling (so prepare retries without the 5s startup cap).
                sink.startupRefusal().assert().isNull()
                queries.get().assert().isEqualTo(1)
                sink.healthIssues().assert().isEmpty()

                // Prepare hits the profile's size limit -> settles with restoreCheck resource-limit health issue and allows writes.
                sink.write(listOf(recordOf(version = 1)))
                queries.get().assert().isEqualTo(2)
                @Suppress("UNCHECKED_CAST")
                val issue = sink.healthIssues()[ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE] as Map<String, Any?>
                issue["reason"].assert().isEqualTo(ClickHouseSinkRestoreCheck.REASON_RESOURCE_LIMIT)

                // Settled -> subsequent write does not re-probe.
                sink.write(listOf(recordOf(version = 2)))
                queries.get().assert().isEqualTo(2)
            }

            // Server total-memory 241 wrapped as StorageUnavailableException must NOT be settled as resource-limit.
            val base = RecordingStatements()
            val totalOom = ClickHouseFailures.translate(
                ServerException(241, "Memory limit (total) exceeded", 500, "q-total-241"),
            )
            val statements = object : ClickHouseStatements by base {
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? = throw totalOom
            }
            val sink = sinkOf(
                statements,
                ddl = Ddl.NONE,
                history = false,
                sinkCheckpoints = checkpoints { _, _, _, _ -> false },
            )
            base.create(sink.schema)
            assertThrows<StorageUnavailableException> { sink.startupRefusal() }
            assertThrows<StorageUnavailableException> { sink.prepare() }
        }

    @Test
    fun `ddl none schema mismatches (DateTime64(0), 47, 43) skip cleanly with health issue`(): Unit = runTest {
        // 1) ddl=none with DateTime64(0) in snapshot -> no false refusal, settles with schema-uncheckable.
        run {
            val base = RecordingStatements()
            val queries = AtomicInteger()
            val statements = object : ClickHouseStatements by base {
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? {
                    queries.incrementAndGet()
                    return base.newestStateRow(database, name, maxExecutionTimeSeconds)
                }
            }
            val sink = sinkOf(
                statements,
                ddl = Ddl.NONE,
                history = false,
                sinkCheckpoints = checkpoints { _, _, _, _ -> false },
            )
            base.create(sink.schema)
            base.tables["default.${sink.schema.state}"] = base.tables.getValue("default.${sink.schema.state}")
                .map { if (it.name == "commit_time") ClickHouseColumn("commit_time", "DateTime64(0, 'UTC')") else it }

            sink.startupRefusal().assert().isNull()
            sink.write(listOf(recordOf(version = 1)))
            queries.get().assert().isEqualTo(0)
            @Suppress("UNCHECKED_CAST")
            val issue = sink.healthIssues()[ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE] as Map<String, Any?>
            issue["reason"].assert().isEqualTo(ClickHouseSinkRestoreCheck.REASON_SCHEMA_UNCHECKABLE)
        }

        // 2) ddl=none hitting raw ClickHouse code 47 or 43 when columns weren't listed in snapshot -> schema-uncheckable.
        listOf(47, 43).forEach { code ->
            val base = RecordingStatements()
            val statements = object : ClickHouseStatements by base {
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? = throw ServerException(code, "SCHEMA_ERR_$code", 400, "q-$code")
            }
            val sink = sinkOf(
                statements,
                ddl = Ddl.NONE,
                history = false,
                sinkCheckpoints = checkpoints { _, _, _, _ -> false },
            )
            base.create(sink.schema)
            base.tables["default.${sink.schema.state}"] = emptyList()

            sink.startupRefusal().assert().isNull()
            sink.write(listOf(recordOf(version = 1)))
            @Suppress("UNCHECKED_CAST")
            val issue = sink.healthIssues()[ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE] as Map<String, Any?>
            issue["reason"].assert().isEqualTo(ClickHouseSinkRestoreCheck.REASON_SCHEMA_UNCHECKABLE)
        }
    }

    @Test
    fun `ddl auto with format-1 _state missing command_id raises named SinkRefusedException`(): Unit = runTest {
        val base = RecordingStatements()
        val queries = AtomicInteger()
        val statements = object : ClickHouseStatements by base {
            override suspend fun newestStateRow(
                database: String,
                name: String,
                maxExecutionTimeSeconds: Int?,
            ): SampledStateRow? {
                queries.incrementAndGet()
                throw ServerException(47, "UNKNOWN_IDENTIFIER", 400, "q-47")
            }
        }
        val sink = sinkOf(
            statements,
            ddl = Ddl.AUTO,
            history = false,
            sinkCheckpoints = checkpoints(advanced = false) { _, _, _, _ -> false },
        )
        base.create(sink.schema)
        base.tables["default.${sink.schema.state}"] = base.tables.getValue("default.${sink.schema.state}")
            .filterNot { it.name == "command_id" }

        sink.startupRefusal()!!.assert().contains("no command_id String")
        assertThrows<SinkRefusedException> { sink.prepare() }
            .message.assert().contains("no command_id String")
        queries.get().assert().isEqualTo(0)
    }

    @Test
    fun `Distributed partial-shard 279 or 60 when front table exists is never treated as Missing`(): Unit = runTest {
        val remoteMissing279 = ClickHouseFailures.translate(
            ServerException(
                279,
                "All connection tries failed. Log: There is no table `default`.`shop__order__state_local` " +
                    "on server: ch2:9000 : While executing Remote.",
                500,
                "q-279",
            ),
        )
        val base = RecordingStatements()
        val statements = object : ClickHouseStatements by base {
            override suspend fun newestStateRow(
                database: String,
                name: String,
                maxExecutionTimeSeconds: Int?,
            ): SampledStateRow? = throw remoteMissing279
        }
        val advanced = AtomicBoolean(false)
        val sink = sinkOf(
            statements,
            ddl = Ddl.NONE,
            history = false,
            sinkCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
                override suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long) = true
            },
        )
        base.create(sink.schema)
        // With checkpoint at 0: neither startup nor prepare treats 279 as Missing or certifies verified!
        assertThrows<StorageUnavailableException> { sink.startupRefusal() }
        assertThrows<StorageUnavailableException> { sink.prepare() }

        // With shard-level 60 when front table exists and checkpoint advanced -> SinkDestinationRemovedException!
        val shard60 = ServerException(
            ClickHouseFailures.UNKNOWN_TABLE_CODE,
            "Table default.shop__order__state does not exist",
            404,
            "q-60",
        )
        val base60 = RecordingStatements()
        val statements60 = object : ClickHouseStatements by base60 {
            override suspend fun newestStateRow(
                database: String,
                name: String,
                maxExecutionTimeSeconds: Int?,
            ): SampledStateRow? = throw shard60
        }
        advanced.set(true)
        val sink60 = sinkOf(
            statements60,
            ddl = Ddl.NONE,
            history = false,
            sinkCheckpoints = object : SinkCheckpoints {
                override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
                override suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long) = true
            },
        )
        base60.create(sink60.schema)
        assertThrows<ServerException> { sink60.startupRefusal() }
        assertThrows<SinkDestinationRemovedException> { sink60.prepare() }
    }

    @Test
    fun `CancellationException propagates without being swallowed`(): Unit = runTest {
        val base = RecordingStatements()
        val cancelled = CancellationException("cancelled")
        val statements = object : ClickHouseStatements by base {
            override suspend fun newestStateRow(
                database: String,
                name: String,
                maxExecutionTimeSeconds: Int?,
            ): SampledStateRow? = throw cancelled
        }
        val sink = sinkOf(
            statements,
            ddl = Ddl.NONE,
            history = false,
            sinkCheckpoints = checkpoints { _, _, _, _ -> true },
        )
        base.create(sink.schema)
        assertThrows<CancellationException> { sink.startupRefusal() }.assert().isSameAs(cancelled)
        assertThrows<CancellationException> { sink.prepare() }.assert().isSameAs(cancelled)
    }

    @Test
    fun `ClientStatements newestStateRow runs two-step probe with hardened settings and propagates errors`(): Unit =
        runTest {
            fun response(body: String): CompletableFuture<QueryResponse> {
                val res = mockk<QueryResponse>(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
                }
                return CompletableFuture.completedFuture(res)
            }

            val client = mockk<Client>()
            val statements = ClientStatements(client, dispatcher = Dispatchers.Unconfined)
            val seenSqls = mutableListOf<String>()
            val seenSettings = mutableListOf<QuerySettings>()

            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                val sql = firstArg<String>()
                seenSqls += sql
                seenSettings += thirdArg<QuerySettings>()
                when {
                    sql.contains("`present`") && sql.contains("count()") -> response(
                        """{"row_count":3,"max_commit_time_ms":1760000000123}""" + "\n",
                    )
                    sql.contains("`present`") -> response(
                        """{"tenant_id":"t1","aggregate_id":"o-1","version":7,"command_id":"cmd-7","commit_time_ms":1760000000123}""" + "\n",
                    )
                    sql.contains("`empty`") -> response("""{"row_count":0,"max_commit_time_ms":0}""" + "\n")
                    sql.contains("`inconsistent`") && sql.contains("count()") -> response(
                        """{"row_count":1,"max_commit_time_ms":1760000000123}""" + "\n",
                    )
                    sql.contains("`inconsistent`") -> response("")
                    sql.contains("`remote_missing`") -> CompletableFuture.failedFuture(
                        ServerException(
                            279,
                            "All connection tries failed. Log: There is no table `db`.`remote_missing_local` " +
                                "on server: ch2:9000 : While executing Remote.",
                            500,
                            "q-279",
                        ),
                    )
                    else -> error("Unexpected SQL: $sql")
                }
            }

            statements.newestStateRow("db", "present", maxExecutionTimeSeconds = 5).assert().isEqualTo(
                SampledStateRow("t1", "o-1", 7, "cmd-7", 1_760_000_000_123L),
            )
            seenSqls.size.assert().isEqualTo(2)
            seenSqls[0].assert().contains("count() AS `row_count`, toUnixTimestamp64Milli(max(`commit_time`))")
            seenSqls[1].assert()
                .contains("WHERE `commit_time` >= fromUnixTimestamp64Milli({maxMs:Int64}, 'UTC')")
                .contains("ORDER BY `commit_time` DESC, `version` DESC LIMIT 1")
            seenSettings[0].allSettings
                .mapKeys { it.key.substringAfterLast("clickhouse_setting_") }
                .assert()
                .containsEntry("final", "0")
                .containsEntry("skip_unavailable_shards", "0")
                .containsEntry("additional_result_filter", "")
                .containsEntry("force_primary_key", "0")
                .containsEntry("force_index_by_date", "0")
                .containsEntry("force_optimize_skip_unused_shards", "0")
                .containsEntry("output_format_json_quote_64bit_integers", "0")
                .containsEntry("cancel_http_readonly_queries_on_client_close", "1")
                .containsEntry("max_execution_time", "5")
                .containsEntry("http_write_exception_in_output_format", "0")

            statements.newestStateRow("db", "empty").assert().isNull()
            // Non-empty step 1 + empty step 2 (e.g. lagging replica) throws StorageUnavailableException instead of certifying empty.
            assertThrows<StorageUnavailableException> { statements.newestStateRow("db", "inconsistent") }
            // 279 must propagate as StorageUnavailableException (never swallowed as Missing!).
            assertThrows<StorageUnavailableException> { statements.newestStateRow("db", "remote_missing") }
        }

    @Test
    fun `non-empty step 1 with empty step 2 keeps restore check unverified so prepare retries`(): Unit = runTest {
        val base = RecordingStatements()
        val inconsistentOnce = AtomicBoolean(true)
        val statements = object : ClickHouseStatements by base {
            override suspend fun newestStateRow(
                database: String,
                name: String,
                maxExecutionTimeSeconds: Int?,
            ): SampledStateRow? {
                if (inconsistentOnce.compareAndSet(true, false)) {
                    throw StorageUnavailableException("inconsistent state")
                }
                return base.newestStateRow(database, name, maxExecutionTimeSeconds)
            }
        }
        val sink = sinkOf(
            statements,
            ddl = Ddl.NONE,
            history = false,
            sinkCheckpoints = checkpoints { _, _, _, _ -> false },
        )
        seedTableAt(base, sink.schema, sink.schema.state, version = 7)

        assertThrows<StorageUnavailableException> { sink.startupRefusal() }
        assertThrows<ClickHouseStateAheadException> { sink.prepare() }
    }

    @Test
    fun `ClickHouseSinkRestoreCheck parsers reject malformed max and row JSON nodes`() {
        fun validRow(): ObjectNode = JsonNodeFactory.instance.objectNode()
            .put("tenant_id", "t1")
            .put("aggregate_id", "o-1")
            .put("version", 7)
            .put("command_id", "cmd-7")
            .put("commit_time_ms", 1_760_000_000_123L)

        ClickHouseSinkRestoreCheck.parseMaxCommitTime(
            JsonNodeFactory.instance.objectNode().put("row_count", 0).put("max_commit_time_ms", 0),
            "db.state",
        ).assert().isNull()
        listOf(
            JsonNodeFactory.instance.objectNode().put("max_commit_time_ms", 123L),
            JsonNodeFactory.instance.objectNode().put("row_count", "1").put("max_commit_time_ms", 123L),
            JsonNodeFactory.instance.objectNode().put("row_count", 1).put("max_commit_time_ms", "123"),
            JsonNodeFactory.instance.objectNode().put("row_count", 1),
        ).forEach { malformed ->
            assertThrows<IllegalStateException> {
                ClickHouseSinkRestoreCheck.parseMaxCommitTime(malformed, "db.state")
            }
        }

        listOf(
            validRow().apply { remove("tenant_id") },
            validRow().apply { put("tenant_id", 1) },
            validRow().apply { remove("aggregate_id") },
            validRow().apply { remove("command_id") },
            validRow().apply { remove("version") },
            validRow().apply { put("version", "7") },
            validRow().apply { put("version", Int.MAX_VALUE.toLong() + 1L) },
            validRow().apply { remove("commit_time_ms") },
            validRow().apply { put("commit_time_ms", "1760000000123") },
        ).forEach { malformed ->
            assertThrows<IllegalStateException> {
                ClickHouseSinkRestoreCheck.parseNewestStateRow(malformed, "db.state")
            }
        }
    }

    @Test
    fun `transient resource-limit codes (159, 160, 241) fail closed during prepare and re-probe next write`(): Unit =
        runTest {
            listOf(159, 160, 241).forEach { code ->
                val base = RecordingStatements()
                val failOnce = AtomicBoolean(true)
                val queries = AtomicInteger()
                val statements = object : ClickHouseStatements by base {
                    override suspend fun newestStateRow(
                        database: String,
                        name: String,
                        maxExecutionTimeSeconds: Int?,
                    ): SampledStateRow? {
                        queries.incrementAndGet()
                        if (failOnce.compareAndSet(true, false)) {
                            throw ServerException(code, "TRANSIENT_LIMIT_$code", 500, "q-$code")
                        }
                        return SampledStateRow("tenant-1", "order-1", 7, "cmd-7", 9999L)
                    }
                }
                val sink = sinkOf(
                    statements,
                    ddl = Ddl.NONE,
                    history = false,
                    sinkCheckpoints = checkpoints { _, _, _, _ -> false },
                )
                base.create(sink.schema)

                val failure = assertThrows<StorageUnavailableException>("code=$code") {
                    sink.write(listOf(recordOf(version = 1)))
                }
                failure.assert().isNotInstanceOf(ClickHouseStateAheadException::class.java)
                failure.message.assert().contains("default.${sink.schema.state}", "code $code", "max_execution_time")
                base.inserts.assert().isEmpty()
                sink.healthIssues().assert().isEmpty()

                // Next write must re-probe and catch the diverged warehouse!
                assertThrows<ClickHouseStateAheadException>("code=$code retry") {
                    sink.write(listOf(recordOf(version = 1)))
                }
                queries.get().assert().isEqualTo(2)
            }
        }

    @Test
    fun `transient resource-limit codes only warn at startup, and an aligned table then verifies once`(): Unit = runTest {
        listOf(159, 160, 241).forEach { code ->
            val base = RecordingStatements()
            val failOnce = AtomicBoolean(true)
            val queries = AtomicInteger()
            val statements = object : ClickHouseStatements by base {
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? {
                    queries.incrementAndGet()
                    if (failOnce.compareAndSet(true, false)) {
                        throw ServerException(code, "TRANSIENT_LIMIT_$code", 500, "q-$code")
                    }
                    return SampledStateRow("tenant-1", "order-1", 1, "command-1", 9999L)
                }
            }
            val sink = sinkOf(
                statements,
                ddl = Ddl.NONE,
                history = false,
                sinkCheckpoints = checkpoints { _, _, _, _ -> true },
            )
            base.create(sink.schema)

            sink.startupRefusal().assert().describedAs("code=$code").isNull()
            sink.healthIssues().assert().isEmpty()
            repeat(2) { sink.write(listOf(recordOf(version = it + 1))) }
            queries.get().assert().describedAs("code=$code").isEqualTo(2)
            base.inserts.assert().hasSize(2)
        }
    }
}
