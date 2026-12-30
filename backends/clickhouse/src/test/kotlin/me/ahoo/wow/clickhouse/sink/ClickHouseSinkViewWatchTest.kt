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
import com.clickhouse.client.api.query.GenericRecord
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * When a [ClickHouseSink] looks for the materialized views its inserts feed ([ClickHouseSinkViewWatch]): under
 * `ddl=none` once the base table is there, however late, and after each write against the views seen before its inserts.
 */
class ClickHouseSinkViewWatchTest {
    private val advanced = AtomicBoolean(false)
    private val checkpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    private val schema: ClickHouseSinkSchema =
        ClickHouseSinks(RecordingStatements(), SinkFixtures.MANIFEST).schemaOf(ORDER)

    /** The statements of [base], counting what is asked of the metadata. */
    private class WatchedStatements(
        val base: RecordingStatements = RecordingStatements(),
    ) : ClickHouseStatements by base {
        var metadataReads = 0

        /** Runs once, after the next insert of records and before the write that made it looks at the views. */
        var afterInsert: (suspend () -> Unit)? = null

        override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
            metadataReads++
            return base.snapshot(database, names)
        }

        override suspend fun tableExists(database: String, name: String): ObjectLookup<Unit> {
            metadataReads++
            return base.tableExists(database, name)
        }

        override suspend fun visibleUuids(database: String, names: Collection<String>): Map<String, String> {
            metadataReads++
            return base.visibleUuids(database, names)
        }

        override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
            base.insert(table, token, write)
            if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) return
            val then = afterInsert ?: return
            afterInsert = null
            then()
        }
    }

    private fun sinkOf(
        statements: ClickHouseStatements,
        ddl: Ddl,
        clock: () -> Long = System::currentTimeMillis,
    ): ClickHouseSink = ClickHouseSinks(
        statements,
        SinkFixtures.MANIFEST,
        ClickHouseSinkOptions(ddl = ddl),
        clock = clock,
        processor = ClickHouseSinks.processorOf(2),
        sinkCheckpoints = checkpoints,
    ).sinkOf("shop", "order")

    private fun RecordingStatements.drop(view: String) {
        tables.remove("default.$view")
        views.remove("default.$view")
    }

    @Test
    fun `ddl none refuses to write to a base table that was created later, without its view`(): Unit = runTest {
        val statements = WatchedStatements()
        val sink = sinkOf(statements, Ddl.NONE)
        sink.prepare()

        statements.base.create(schema)
        statements.base.drop(schema.stateView)
        repeat(2) {
            assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 1))) }
                .message.assert().contains(schema.stateView, "ddl=auto").doesNotContain(schema.eventsView)
        }
        // Under an advanced checkpoint the view is a destination removed under the Sink.
        advanced.set(true)
        assertThrows<SinkDestinationRemovedException> { sink.write(listOf(recordOf(version = 1))) }
            .message.assert().contains(schema.stateView, "sink.generation")
        statements.base.inserts.assert().isEmpty()

        // Created by hand, the same Sink writes.
        statements.base.create(schema)
        sink.write(listOf(recordOf(version = 1)))
        statements.base.inserts.assert().hasSize(1)
    }

    @Test
    fun `ddl none watches the views of a base table that was created later`(): Unit = runTest {
        val statements = WatchedStatements()
        val sink = sinkOf(statements, Ddl.NONE)
        sink.prepare()

        statements.base.create(schema)
        sink.write(listOf(recordOf(version = 1)))
        statements.base.inserts.assert().hasSize(1)

        statements.base.drop(schema.stateView)
        assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 2))) }
            .message.assert().contains(schema.stateView).doesNotContain(schema.eventsView)
        sink.prepared.assert().isFalse()
    }

    @Test
    fun `ddl none fails the write during which the base table was created`(): Unit = runTest {
        val statements = WatchedStatements()
        val sink = sinkOf(statements, Ddl.NONE)
        sink.prepare()

        // The insert that found the table may have come before its views.
        statements.afterInsert = { statements.base.create(schema) }
        assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 1))) }
            .message.assert().contains(schema.stateView, schema.eventsView)
        sink.write(listOf(recordOf(version = 1)))
        statements.base.inserts.map { it.third }.assert()
            .containsExactly(recordOf(version = 1).id, recordOf(version = 1).id)
    }

    @Test
    fun `ddl none asks once for a base table its account may not see`(): Unit = runTest {
        val statements = WatchedStatements()
        schema.expected.forEach { statements.base.hidden += "default.${it.name}" }
        val sink = sinkOf(statements, Ddl.NONE)
        sink.prepare()

        val asked = statements.metadataReads
        asked.assert().isGreaterThan(0)
        repeat(3) { sink.write(listOf(recordOf(version = it + 1))) }
        statements.metadataReads.assert().isEqualTo(asked)
        statements.base.inserts.assert().hasSize(3)
    }

    @Test
    fun `a view dropped and created again while a write inserts fails that write`(): Unit = runTest {
        for (checkpointAdvanced in listOf(false, true)) {
            advanced.set(checkpointAdvanced)
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val statements = WatchedStatements()
                val sink = sinkOf(statements, ddl)
                statements.base.create(schema)
                sink.write(listOf(recordOf(version = 1)))

                statements.afterInsert = { statements.base.uuids["default.${schema.stateView}"] = "uuid-new" }
                assertThrows<SinkRefusedException>("ddl=$ddl") { sink.write(listOf(recordOf(version = 2))) }
                    .message.assert().contains(schema.stateView).doesNotContain(schema.eventsView)
                sink.prepared.assert().describedAs("ddl=$ddl").isFalse()

                // Tried again it prepares, and its records reach the new view.
                sink.write(listOf(recordOf(version = 2)))
                sink.prepared.assert().describedAs("ddl=$ddl").isTrue()
                statements.base.inserts.assert().describedAs("ddl=$ddl").hasSize(3)
            }
        }
    }

    @Test
    fun `a write compares the views with those before its inserts, not with a preparation's meanwhile`(): Unit =
        runTest {
            var now = 1_000L
            val statements = WatchedStatements()
            val sink = sinkOf(statements, Ddl.VALIDATE) { now }
            statements.base.create(schema)
            sink.write(listOf(recordOf(version = 1)))

            statements.afterInsert = {
                statements.base.uuids["default.${schema.stateView}"] = "uuid-new"
                now += ClickHouseSink.DEFAULT_RECHECK.inWholeMilliseconds
                val asked = statements.metadataReads
                sink.prepare()
                statements.metadataReads.assert().isGreaterThan(asked)
            }
            assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 2))) }
                .message.assert().contains(schema.stateView)
            sink.prepared.assert().isFalse()

            sink.write(listOf(recordOf(version = 2)))
            sink.prepared.assert().isTrue()
            statements.base.inserts.assert().hasSize(3)
        }

    @Test
    fun `ClientStatements reads the uuids of those system tables lists in one query`(): Unit = runTest {
        val stateView = schema.stateView
        val listed = mockk<GenericRecord> {
            every { getString("name") } returns stateView
            every { getString("uuid") } returns "uuid-1"
        }
        val client = mockk<Client> {
            every {
                queryAll(
                    ClientStatements.VISIBLE_UUIDS_SQL,
                    mapOf("database" to "default", "names" to schema.views),
                    any<QuerySettings>(),
                )
            } returns listOf(listed)
        }
        ClientStatements(client, dispatcher = Dispatchers.Unconfined).visibleUuids("default", schema.views)
            .assert().isEqualTo(mapOf(schema.stateView to "uuid-1"))
    }
}
