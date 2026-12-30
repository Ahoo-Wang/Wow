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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * ClickHouse removed-table and removed-database behavior under `ddl = none` against a real ClickHouse server (#11258):
 * - each destination table (`_state_events`, `_state`, `_events`) dropped alone after checkpoints advanced past 0
 *   turns code `60` (`UNKNOWN_TABLE`) into [SinkDestinationRemovedException] (pausing the partition without parking
 *   aggregates), never recreates the table, and resumes cleanly once the table is restored by hand while re-checking
 *   its format, writing its new UUID to `wow_catalog`, and delivering version 2 through the materialized views;
 * - a materialized view (`_state_mv`, `_events_mv`) dropped alone, which ClickHouse says nothing of, fails the write
 *   whose records it missed, and the retry after it is restored delivers them;
 * - dropping the database under `ddl = none` turns code `81` (`UNKNOWN_DATABASE`) on both `write` and `stampAll` into
 *   [SinkDestinationRemovedException] and resumes cleanly once database and tables are restored;
 * - a least-privilege Sink account granted only `_state_events` counts grant-hidden Sink tables as present via
 *   `EXISTS TABLE` (`497 ACCESS_DENIED`), so an unrelated code `60` from an operator view rethrows raw instead of
 *   falsely throwing [SinkDestinationRemovedException];
 * - `stampAll` reading `_state` via `stateRows` pauses with [SinkDestinationRemovedException] when `_state` is dropped
 *   and resumes once restored;
 * - with checkpoint at 0, code `60` still rethrows the raw [ServerException].
 */
class ClickHouseRemovedTableNoDdlTest {
    private val run = UUID.randomUUID().toString().replace("-", "").take(8)

    private fun newDatabase(suffix: String): String = "wow_noddl_${run}_$suffix".also {
        execute("CREATE DATABASE IF NOT EXISTS $it")
    }

    private class FakeCheckpoints(
        val advancedProcessors: MutableSet<String> = HashSet(),
    ) : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean =
            processor in advancedProcessors

        override fun processorOf(type: AggregateType, sinkType: String): String =
            ClickHouseSinks.processorOf(2)
    }

    private suspend fun createTablesAsOperator(database: String) {
        // Simulate an operator applying the Sink's published DDL beforehand.
        ClickHouseSinks(
            ClientStatements(client),
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(database = database, ddl = Ddl.AUTO),
        ).sinkOf("shop", "order").prepare()
    }

    private fun noDdlSink(database: String, processor: String, checkpoints: SinkCheckpoints): ClickHouseSink =
        ClickHouseSinks(
            ClientStatements(client),
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(database = database, ddl = Ddl.NONE),
            processor = processor,
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")

    @Test
    fun `each destination table dropped alone under ddl none pauses and resumes cleanly once restored`(): Unit =
        runBlocking {
            val cases = listOf(
                Triple("shop__order__state_events", 1L, 4L),
                Triple("shop__order__state", 2L, 4L),
                Triple("shop__order__events", 2L, 2L),
            )
            cases.forEachIndexed { idx, (dropped, expectedStateEvents, expectedEvents) ->
                verifyDroppedAndRestored(idx, dropped, expectedStateEvents, expectedEvents)
            }
        }

    private suspend fun verifyDroppedAndRestored(
        idx: Int,
        dropped: String,
        expectedStateEvents: Long,
        expectedEvents: Long,
    ) {
        val db = newDatabase("drop_$idx")
        try {
            createTablesAsOperator(db)
            val checkpoints = FakeCheckpoints()
            val processor = ClickHouseSinks.processorOf(2)
            val sink = noDdlSink(db, processor, checkpoints)

            sink.write(listOf(recordOf(version = 1)))
            sink.prepared.assert().isTrue()
            checkpoints.advancedProcessors += processor
            val originalUuid = tableUuid(db, dropped)

            execute("DROP TABLE $db.$dropped SYNC")
            exists(db, dropped).assert().describedAs("$dropped dropped").isFalse()

            // Next write hits ClickHouse code 60 -> SinkDestinationRemovedException (pauses without parking).
            val thrown = assertThrows<SinkDestinationRemovedException>("dropped=$dropped") {
                sink.write(listOf(recordOf(version = 2)))
            }
            thrown.message.assert().contains(dropped).contains("sink.generation")
            ClickHouseFailures.codeOf(thrown).assert().isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)
            exists(db, dropped).assert().describedAs("$dropped must not be recreated").isFalse()
            sink.prepared.assert().isFalse()

            // Restore the dropped table by hand using the Sink's DDL; same sink resumes and updates wow_catalog UUID.
            sink.schema.ddl.forEach(::execute)
            exists(db, dropped).assert().describedAs("$dropped restored").isTrue()
            val restoredUuid = tableUuid(db, dropped)
            restoredUuid.assert().isNotEqualTo(originalUuid)

            sink.write(listOf(recordOf(version = 2)))
            sink.prepared.assert().isTrue()
            count(db, "shop__order__state_events").assert().isEqualTo(expectedStateEvents)
            count(db, "shop__order__state FINAL").assert().isEqualTo(1L)
            stateVersion(db, "order-1").assert().isEqualTo(2L)
            count(db, "shop__order__events").assert().isEqualTo(expectedEvents)
            catalogUuids(db, dropped).assert().contains(restoredUuid)
        } finally {
            execute("DROP DATABASE IF EXISTS $db SYNC")
        }
    }

    @Test
    fun `a dropped view fails the write that missed it, and restored has its records from the retry`(): Unit =
        runBlocking {
            listOf("shop__order__state_mv", "shop__order__events_mv").forEachIndexed { idx, view ->
                val db = newDatabase("view_$idx")
                try {
                    createTablesAsOperator(db)
                    val checkpoints = FakeCheckpoints()
                    val processor = ClickHouseSinks.processorOf(2)
                    val sink = noDdlSink(db, processor, checkpoints)
                    sink.write(listOf(recordOf(version = 1)))

                    // ClickHouse takes the insert into _state_events: nothing but the view's absence says it went nowhere.
                    execute("DROP TABLE $db.$view SYNC")
                    assertThrows<SinkRefusedException>(view) { sink.write(listOf(recordOf(version = 2))) }
                        .message.assert().contains(view)
                    count(db, "shop__order__state_events").assert().describedAs(view).isEqualTo(2L)
                    assertThrows<SinkRefusedException>(view) { sink.prepare() }.message.assert().contains(view)
                    noDdlSink(db, processor, checkpoints).startupRefusal()!!.assert().contains(view)

                    // Under an advanced checkpoint the partition pauses instead, and a restarted node starts.
                    checkpoints.advancedProcessors += processor
                    assertThrows<SinkDestinationRemovedException>(view) { sink.write(listOf(recordOf(version = 2))) }
                        .message.assert().contains(view).contains("sink.generation")
                    noDdlSink(db, processor, checkpoints).startupRefusal().assert().describedAs(view).isNull()

                    // Restored by hand, the retry's records reach the table the view fills, and the others keep theirs once.
                    sink.schema.ddl.forEach(::execute)
                    sink.write(listOf(recordOf(version = 2)))
                    sink.prepared.assert().isTrue()
                    stateVersion(db, "order-1").assert().describedAs(view).isEqualTo(2L)
                    count(db, "shop__order__events FINAL").assert().describedAs(view).isEqualTo(4L)
                    count(db, "shop__order__state_events FINAL").assert().describedAs(view).isEqualTo(2L)
                } finally {
                    execute("DROP DATABASE IF EXISTS $db SYNC")
                }
            }
        }

    @Test
    fun `dropping the database under ddl none pauses on write and stampAll and resumes once restored`(): Unit =
        runBlocking {
            val db = newDatabase("drop_db")
            try {
                createTablesAsOperator(db)
                val checkpoints = FakeCheckpoints()
                val processor = ClickHouseSinks.processorOf(2)
                val sink = noDdlSink(db, processor, checkpoints)

                sink.write(listOf(recordOf(version = 1)))
                checkpoints.advancedProcessors += processor

                execute("DROP DATABASE $db SYNC")

                val fromWrite = assertThrows<SinkDestinationRemovedException> {
                    sink.write(listOf(recordOf(version = 2)))
                }
                ClickHouseFailures.codeOf(fromWrite).assert().isEqualTo(ClickHouseFailures.UNKNOWN_DATABASE_CODE)
                fromWrite.message.assert().contains("shop__order__state_events").contains("sink.generation")
                sink.prepared.assert().isFalse()

                val stamp = AccessStamp(
                    ORDER.ref("tenant-1", "order-1"),
                    mapOf("owner" to "owner-2", "space" to null),
                    asOf = 1,
                    epoch = 1,
                    from = 1,
                    until = 2,
                )
                val fromStamp = assertThrows<SinkDestinationRemovedException> { sink.stampAll(listOf(stamp)) }
                ClickHouseFailures.codeOf(fromStamp).assert().isEqualTo(ClickHouseFailures.UNKNOWN_DATABASE_CODE)

                // Restore database and tables by hand -> same sink resumes cleanly and writes version 2.
                execute("CREATE DATABASE $db")
                createTablesAsOperator(db)
                sink.write(listOf(recordOf(version = 2)))
                sink.prepared.assert().isTrue()
                count(db, "shop__order__state_events").assert().isEqualTo(1L)
                count(db, "shop__order__state FINAL").assert().isEqualTo(1L)
                stateVersion(db, "order-1").assert().isEqualTo(2L)
                count(db, "shop__order__events").assert().isEqualTo(2L)
            } finally {
                execute("DROP DATABASE IF EXISTS $db SYNC")
            }
        }

    @Test
    fun `least-privilege ddl none account treats grant-hidden Sink tables as present on unrelated code 60`(): Unit =
        runBlocking {
            WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").use { container ->
                container.start()
                val db = "wow_noddl_${run}_restricted"
                val user = "wow_sink_writer_$run"
                Client.Builder()
                    .addEndpoint(container.httpUrl)
                    .setUsername(container.username)
                    .setPassword(container.password)
                    .build()
                    .use { admin ->
                        fun exec(sql: String) = admin.execute(sql).get(30, TimeUnit.SECONDS).close()
                        exec("CREATE DATABASE IF NOT EXISTS $db")
                        ClickHouseSinks(
                            ClientStatements(admin),
                            SinkFixtures.MANIFEST,
                            ClickHouseSinkOptions(database = db, ddl = Ddl.AUTO),
                        ).sinkOf("shop", "order").prepare()

                        // Operator adds their own custom MV targeting a separate table.
                        exec(
                            "CREATE TABLE $db.operator_audit (id String) ENGINE = MergeTree ORDER BY id",
                        )
                        exec(
                            "CREATE MATERIALIZED VIEW $db.operator_audit_mv TO $db.operator_audit AS " +
                                "SELECT id FROM $db.shop__order__state_events",
                        )

                        // Least-privilege writer granted INSERT/SELECT only on _state_events (other 4 Sink objects hidden).
                        exec("CREATE USER $user IDENTIFIED BY 'writer_pw'")
                        exec("GRANT INSERT, SELECT ON $db.shop__order__state_events TO $user")

                        val checkpoints = FakeCheckpoints()
                        val processor = ClickHouseSinks.processorOf(2)
                        Client.Builder()
                            .addEndpoint(container.httpUrl)
                            .setUsername(user)
                            .setPassword("writer_pw")
                            .build()
                            .use { writer ->
                                val sink = ClickHouseSinks(
                                    ClientStatements(writer),
                                    SinkFixtures.MANIFEST,
                                    ClickHouseSinkOptions(database = db, ddl = Ddl.NONE),
                                    processor = processor,
                                    sinkCheckpoints = checkpoints,
                                ).sinkOf("shop", "order")
                                sink.write(listOf(recordOf(version = 1)))
                                checkpoints.advancedProcessors += processor

                                // Drop only the operator's table -> insert hits code 60, but all 5 Sink objects exist
                                // (4 hidden -> EXISTS TABLE returns 497 -> treated present) -> raw ServerException(60).
                                exec("DROP TABLE $db.operator_audit SYNC")
                                val thrown = assertThrows<ServerException> {
                                    sink.write(listOf(recordOf(version = 2)))
                                }
                                ClickHouseFailures.codeOf(thrown).assert()
                                    .isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)
                            }
                    }
            }
        }

    @Test
    fun `stampAll under ddl none pauses when _state is dropped and resumes once restored`(): Unit = runBlocking {
        val db = newDatabase("stamp")
        try {
            createTablesAsOperator(db)
            val checkpoints = FakeCheckpoints()
            val processor = ClickHouseSinks.processorOf(2)
            val sink = noDdlSink(db, processor, checkpoints)

            sink.write(listOf(recordOf(version = 1)))
            checkpoints.advancedProcessors += processor

            execute("DROP TABLE $db.shop__order__state SYNC")
            val stamp = AccessStamp(
                ORDER.ref("tenant-1", "order-1"),
                mapOf("owner" to "owner-2", "space" to null),
                asOf = 1,
                epoch = 1,
                from = 1,
                until = 2,
            )
            val thrown = assertThrows<SinkDestinationRemovedException> { sink.stampAll(listOf(stamp)) }
            thrown.message.assert().contains("shop__order__state")
            ClickHouseFailures.codeOf(thrown).assert().isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)
            exists(db, "shop__order__state").assert().isFalse()

            // Restore _state, rewrite version 1, and stampAll resumes cleanly.
            sink.schema.ddl.forEach(::execute)
            sink.write(listOf(recordOf(version = 1)))
            sink.stampAll(listOf(stamp)).assert().isEqualTo(1)
        } finally {
            execute("DROP DATABASE IF EXISTS $db SYNC")
        }
    }

    @Test
    fun `re-created table with another format under ddl none is refused on next write`(): Unit = runBlocking {
        val db = newDatabase("format")
        try {
            createTablesAsOperator(db)
            val checkpoints = FakeCheckpoints()
            val processor = ClickHouseSinks.processorOf(2)
            val sink = noDdlSink(db, processor, checkpoints)

            sink.write(listOf(recordOf(version = 1)))
            checkpoints.advancedProcessors += processor

            execute("DROP TABLE $db.shop__order__state SYNC")
            assertThrows<SinkDestinationRemovedException> { sink.write(listOf(recordOf(version = 2))) }

            // Restore _state with a foreign format comment -> recheckOnWrite re-checks format on the next write and refuses it.
            sink.schema.ddl.forEach(::execute)
            execute("ALTER TABLE $db.shop__order__state MODIFY COMMENT 'wow-sink-format:2'")
            assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 2))) }
                .message.assert().contains("format 2")

            // Fix the format comment -> write succeeds.
            execute("ALTER TABLE $db.shop__order__state MODIFY COMMENT '${ClickHouseSinkSchema.FORMAT_COMMENT}'")
            sink.write(listOf(recordOf(version = 2)))
            sink.prepared.assert().isTrue()
        } finally {
            execute("DROP DATABASE IF EXISTS $db SYNC")
        }
    }

    @Test
    fun `checkpoint at 0 under ddl none rethrows raw UNKNOWN_TABLE ServerException`(): Unit = runBlocking {
        val db = newDatabase("ckpt0")
        try {
            createTablesAsOperator(db)
            val checkpoints = FakeCheckpoints()
            val processor = ClickHouseSinks.processorOf(2)
            val sink = noDdlSink(db, processor, checkpoints)

            sink.write(listOf(recordOf(version = 1)))
            // Checkpoint has NOT advanced past 0.
            execute("DROP TABLE $db.shop__order__state_events SYNC")
            val thrown = assertThrows<ServerException> { sink.write(listOf(recordOf(version = 2))) }
            ClickHouseFailures.codeOf(thrown).assert().isEqualTo(ClickHouseFailures.UNKNOWN_TABLE_CODE)
        } finally {
            execute("DROP DATABASE IF EXISTS $db SYNC")
        }
    }

    private fun exists(database: String, table: String): Boolean = client.queryAll(
        "SELECT count() AS n FROM system.tables WHERE database = {db:String} AND name = {name:String}",
        mapOf<String, Any>("db" to database, "name" to table),
    ).single().getLong("n") > 0L

    private fun tableUuid(database: String, table: String): String = client.queryAll(
        "SELECT toString(uuid) AS id FROM system.tables WHERE database = {db:String} AND name = {name:String}",
        mapOf<String, Any>("db" to database, "name" to table),
    ).single().getString("id")

    private fun catalogUuids(database: String, table: String): List<String> = client.queryAll(
        "SELECT table_uuid FROM $database.wow_catalog WHERE `table` = {name:String}",
        mapOf<String, Any>("name" to table),
    ).map { it.getString("table_uuid") }

    private fun count(database: String, table: String): Long =
        client.queryAll("SELECT count() AS n FROM $database.$table").single().getLong("n")

    private fun stateVersion(database: String, aggregateId: String): Long = client.queryAll(
        "SELECT version FROM $database.shop__order__state FINAL WHERE aggregate_id = {id:String}",
        mapOf<String, Any>("id" to aggregateId),
    ).single().getLong("version")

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
