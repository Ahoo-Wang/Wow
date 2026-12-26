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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live ClickHouse integration test of [ClickHouseSink.startupRefusal] and [ClickHouseSink.prepare] when the event log
 * is restored to an earlier backup while ClickHouse `_state_events` or `_state` still holds later or diverged commits
 * (#10329).
 */
class ClickHouseSinkRestoreCheckIntegrationTest {
    private val run = UUID.randomUUID().toString().replace("-", "").take(8)
    private val ref = ORDER.ref("tenant-1", "order-1")

    private fun newDatabase(suffix: String): String = "wow_rst_${run}_$suffix".also {
        execute("CREATE DATABASE IF NOT EXISTS $it")
    }

    private fun checkpoints(
        held: Map<Pair<AggregateRef, Int>, Pair<String, Long>>,
        advanced: Boolean = true,
    ): SinkCheckpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced

        override suspend fun holds(ref: AggregateRef, version: Int, commandId: String, commitTime: Long): Boolean =
            held[ref to version] == (commandId to commitTime)
    }

    private fun sinkOf(
        database: String,
        ddl: Ddl,
        held: Map<Pair<AggregateRef, Int>, Pair<String, Long>>,
        advanced: Boolean = true,
        history: Boolean = true,
        processor: String = ClickHouseSinks.processorOf(2),
        sinkCheckpoints: SinkCheckpoints = checkpoints(held, advanced),
        sinkClient: Client = client,
    ): ClickHouseSink = ClickHouseSinks(
        statements = ClientStatements(sinkClient),
        manifest = SinkFixtures.MANIFEST,
        options = ClickHouseSinkOptions(
            database = database,
            ddl = ddl,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = history)),
        ),
        processor = processor,
        sinkCheckpoints = sinkCheckpoints,
    ).sinkOf("shop", "order")

    @Test
    fun `startupRefusal and prepare refuse tables ahead of or diverged from log across all ddl modes`(): Unit =
        runBlocking {
            val db = newDatabase("ahead")
            try {
                val records = (1..7).map { recordOf(version = it) }
                val fullHistory = records.associate { (it.ref to it.version) to (it.commandId to it.commitTime) }
                val writer = sinkOf(db, Ddl.AUTO, fullHistory, advanced = false)
                writer.prepare()
                writer.write(records)

                // Aligned: all ddl modes pass startupRefusal and prepare.
                listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                    val sink = sinkOf(db, ddl, fullHistory)
                    sink.startupRefusal().assert().isNull()
                    sink.prepare()
                    sink.healthIssues().assert().isEmpty()
                }

                // Log restored to v4 while ClickHouse holds v7 -> every ddl mode refuses startup and prepare.
                val restoredToV4 = records.take(4)
                    .associate { (it.ref to it.version) to (it.commandId to it.commitTime) }
                val v7 = records.last()
                listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                    val sink = sinkOf(db, ddl, restoredToV4)
                    val refusal = sink.startupRefusal()
                    refusal.assert().isNotNull()
                    refusal!!.assert()
                        .contains("$db.shop__order__state_events")
                        .contains("shop.order")
                        .contains("$ref@7")
                        .contains("commitTime=${v7.commitTime}")
                        .contains("drop")
                        .contains("sink.generation")
                    assertThrows<ClickHouseStateAheadException>("ddl=$ddl") { sink.prepare() }
                }

                // Diverged command_id and diverged commit_time at v7 both refuse.
                val divergedCommand = fullHistory + ((ref to 7) to ("command-7-diverged" to v7.commitTime))
                sinkOf(db, Ddl.AUTO, divergedCommand).startupRefusal()!!.assert()
                    .contains("$ref@7")
                    .contains("sink.generation")

                val divergedTime = fullHistory + ((ref to 7) to (v7.commandId to v7.commitTime + 1L))
                sinkOf(db, Ddl.AUTO, divergedTime).startupRefusal()!!.assert()
                    .contains("$ref@7")
                    .contains("sink.generation")
            } finally {
                execute("DROP DATABASE IF EXISTS $db SYNC")
            }
        }

    @Test
    fun `partial rebuild leaving stale _state_events refuses, and full drop plus generation raise allows rebuild`(): Unit =
        runBlocking {
            val db = newDatabase("rebuild")
            try {
                val records = (1..7).map { recordOf(version = it) }
                val fullHistory = records.associate { (it.ref to it.version) to (it.commandId to it.commitTime) }
                val writer = sinkOf(db, Ddl.AUTO, fullHistory, advanced = false)
                writer.prepare()
                writer.write(records)

                val restoredToV4 = records.take(4)
                    .associate { (it.ref to it.version) to (it.commandId to it.commitTime) }
                val gen3 = ClickHouseSinks.processorOf(3)

                // Raising generation alone while tables remain STILL refuses across all ddl modes.
                listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                    val sink = sinkOf(db, ddl, restoredToV4, advanced = false, processor = gen3)
                    sink.startupRefusal()!!.assert().contains("$ref@7").contains("sink.generation")
                    assertThrows<ClickHouseStateAheadException>("ddl=$ddl") { sink.prepare() }
                }

                // Partial rebuild: drop only _state + _state_mv while leaving stale _state_events -> STILL refuses!
                execute("DROP VIEW $db.shop__order__state_flat SYNC")
                execute("DROP VIEW $db.shop__order__state_mv SYNC")
                execute("DROP TABLE $db.shop__order__state SYNC")
                val partialSink = sinkOf(db, Ddl.AUTO, restoredToV4, advanced = false, processor = gen3)
                partialSink.startupRefusal()!!.assert()
                    .contains("$db.shop__order__state_events")
                    .contains("$ref@7")
                assertThrows<ClickHouseStateAheadException> { partialSink.prepare() }

                // Transient log failure at startup leaves check pending so prepare() catches ahead-of-log repeatedly.
                val failFirst = AtomicBoolean(true)
                val flakyCheckpoints = object : SinkCheckpoints {
                    override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = false
                    override suspend fun holds(
                        ref: AggregateRef,
                        version: Int,
                        commandId: String,
                        commitTime: Long,
                    ): Boolean {
                        if (failFirst.compareAndSet(true, false)) throw IllegalStateException("log unavailable")
                        return restoredToV4[ref to version] == (commandId to commitTime)
                    }
                }
                val flakySink = sinkOf(db, Ddl.AUTO, restoredToV4, processor = gen3, sinkCheckpoints = flakyCheckpoints)
                assertThrows<IllegalStateException> { flakySink.startupRefusal() }
                assertThrows<ClickHouseStateAheadException> { flakySink.prepare() }
                assertThrows<ClickHouseStateAheadException> { flakySink.prepare() }

                // Drop remaining tables/views + raise generation -> startup passes and prepare rebuilds cleanly.
                listOf(
                    "VIEW $db.shop__order__events_mv",
                    "TABLE $db.shop__order__events",
                    "TABLE $db.shop__order__state_events",
                ).forEach { execute("DROP $it SYNC") }

                val rebuilt = sinkOf(db, Ddl.AUTO, restoredToV4, advanced = false, processor = gen3)
                rebuilt.startupRefusal().assert().isNull()
                rebuilt.prepare()
                rebuilt.write(records.take(4))

                val newest = ClientStatements(client).newestStateRow(db, "shop__order__state")
                newest.assert().isEqualTo(
                    SampledStateRow(ref.tenantId, ref.id, 4, "command-4", records[3].commitTime),
                )
            } finally {
                execute("DROP DATABASE IF EXISTS $db SYNC")
            }
        }

    @Test
    fun `two-step probe prunes older monthly partitions on _state_events and round-trips pre-1970 and UTC timestamps`(): Unit =
        runBlocking {
            val db = newDatabase("prune")
            try {
                val jan = Instant.parse("2025-01-15T10:20:30.456Z").toEpochMilli()
                val feb = Instant.parse("2025-02-15T10:20:30.789Z").toEpochMilli()
                val mar = Instant.parse("2025-03-15T10:20:30.987Z").toEpochMilli()
                val pre1970 = Instant.parse("1969-12-31T23:59:59.500Z").toEpochMilli()
                val sink = sinkOf(db, Ddl.AUTO, emptyMap(), advanced = false)
                sink.prepare()

                // Verify pre-1970 negative epoch millis round-trip accurately via fromUnixTimestamp64Milli.
                sink.write(listOf(recordOf(id = "order-pre", version = 1, commitTime = pre1970)))
                ClientStatements(client).newestStateRow(db, "shop__order__state_events").assert().isEqualTo(
                    SampledStateRow("tenant-1", "order-pre", 1, "command-1", pre1970),
                )

                // Write rows across 3 monthly partitions (50 in Jan, 50 in Feb, 1 in Mar).
                sink.write((1..50).map { recordOf(id = "jan-$it", version = 1, commitTime = jan + it) })
                sink.write((1..50).map { recordOf(id = "feb-$it", version = 1, commitTime = feb + it) })
                sink.write(listOf(recordOf(id = "mar-1", version = 2, commitTime = mar)))

                val sampled = ClientStatements(client).newestStateRow(db, "shop__order__state_events")
                sampled.assert().isEqualTo(SampledStateRow("tenant-1", "mar-1", 2, "command-2", mar))

                // Verify step 1 uses ClickHouse's _minmax_count_projection (reads part metadata, 0 data rows).
                val explainStep1 = client.queryAll(
                    "EXPLAIN " + ClickHouseSinkRestoreCheck.maxCommitTimeSql(db, "shop__order__state_events"),
                ).joinToString("\n") { it.getString(1) }
                explainStep1.assert().contains("_minmax_count_projection")

                // Verify step 2 EXPLAIN indexes=1 prunes all older partitions (1 of 4 parts selected for March).
                val explainStep2 = client.queryAll(
                    "EXPLAIN indexes = 1 " + ClickHouseSinkRestoreCheck.newestRowAtSql(db, "shop__order__state_events"),
                    mapOf("maxMs" to mar),
                ).joinToString("\n") { it.getString(1) }
                explainStep2.assert().contains("Parts: 1/")
            } finally {
                execute("DROP DATABASE IF EXISTS $db SYNC")
            }
        }

    @Test
    fun `restricted ClickHouse accounts without SELECT stop neither startup nor writes and report restoreCheck health`(): Unit =
        runBlocking {
            WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").use { container ->
                container.start()
                val db = "wow_rst_${run}_restricted"
                val insertOnlyUser = "wow_insert_only_$run"
                val historyReaderUser = "wow_hist_only_$run"
                Client.Builder()
                    .addEndpoint(container.httpUrl)
                    .setUsername(container.username)
                    .setPassword(container.password)
                    .build()
                    .use { admin ->
                        fun exec(sql: String) = admin.execute(sql).get(30, TimeUnit.SECONDS).close()
                        exec("CREATE DATABASE IF NOT EXISTS $db")
                        val records = (1..7).map { recordOf(version = it) }
                        val fullHistory = records.associate { (it.ref to it.version) to (it.commandId to it.commitTime) }
                        sinkOf(db, Ddl.AUTO, fullHistory, advanced = false, sinkClient = admin).apply {
                            prepare()
                            write(records)
                        }

                        // Case 1: Insert-only writer on history=false (GRANT INSERT ON _state only; no SELECT on _state).
                        exec("CREATE USER $insertOnlyUser IDENTIFIED BY 'writer_pw'")
                        exec("GRANT INSERT ON $db.shop__order__state TO $insertOnlyUser")
                        val restoredToV4 = records.take(4)
                            .associate { (it.ref to it.version) to (it.commandId to it.commitTime) }
                        verifyRestrictedWriter(
                            container.httpUrl,
                            insertOnlyUser,
                            db,
                            restoredToV4,
                            history = false,
                            nextVersion = 8,
                            expectedTables = listOf("$db.shop__order__state"),
                        )

                        // Case 2: Least-privilege writer on history=true (INSERT+SELECT on _state_events; no SELECT on _state).
                        exec("CREATE USER $historyReaderUser IDENTIFIED BY 'writer_pw'")
                        exec("GRANT INSERT, SELECT ON $db.shop__order__state_events TO $historyReaderUser")
                        val historyWith8 = fullHistory +
                            ((ref to 8) to ("command-8" to recordOf(version = 8).commitTime))
                        verifyRestrictedWriter(
                            container.httpUrl,
                            historyReaderUser,
                            db,
                            historyWith8,
                            history = true,
                            nextVersion = 9,
                            expectedTables = listOf("$db.shop__order__state"),
                        )
                    }
            }
        }

    private suspend fun verifyRestrictedWriter(
        httpUrl: String,
        user: String,
        db: String,
        held: Map<Pair<AggregateRef, Int>, Pair<String, Long>>,
        history: Boolean,
        nextVersion: Int,
        expectedTables: List<String>,
    ) {
        Client.Builder()
            .addEndpoint(httpUrl)
            .setUsername(user)
            .setPassword("writer_pw")
            .build()
            .use { restricted ->
                val denied = assertThrows<ServerException> {
                    ClientStatements(restricted).newestStateRow(db, "shop__order__state")
                }
                ClickHouseFailures.codeOf(denied).assert().isEqualTo(ClickHouseFailures.ACCESS_DENIED_CODE)

                val writerSink = sinkOf(db, Ddl.NONE, held, advanced = true, history = history, sinkClient = restricted)
                writerSink.startupRefusal().assert().isNull()
                writerSink.prepare()
                writerSink.write(listOf(recordOf(version = nextVersion)))
                @Suppress("UNCHECKED_CAST")
                val issue = writerSink.healthIssues()[ClickHouseSinkRestoreCheck.RESTORE_CHECK_ISSUE]
                    as Map<String, Any?>
                issue["reason"].assert().isEqualTo(ClickHouseSinkRestoreCheck.REASON_SELECT_DENIED)
                issue["tables"].assert().isEqualTo(expectedTables)
            }
    }

    private fun execute(sql: String) {
        client.execute(sql).get(30, TimeUnit.SECONDS).close()
    }

    private companion object {
        val client: Client by lazy {
            Client.Builder()
                .addEndpoint(WowContainers.clickHouse.httpUrl)
                .setUsername(WowContainers.clickHouse.username)
                .setPassword(WowContainers.clickHouse.password)
                .build()
        }
    }
}
