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
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit coverage of [ClickHouseSink] and [ClickHouseSinkValidator] destination-removal refusal across `auto`,
 * `validate`, `none`, `stampAll`, and `UNKNOWN_TABLE` (60) insert errors (#10433).
 */
class ClickHouseSinkRemovedTest {
    private val advanced = AtomicBoolean(false)
    private val checkpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    @Test
    fun `auto and validate refuse missing data tables under an advanced checkpoint without running DDL`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val statements = RecordingStatements()
                val sink = ClickHouseSinks(
                    statements,
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                advanced.set(true)

                assertThrows<SinkDestinationRemovedException>("ddl=$ddl") { sink.prepare() }
                    .message.assert().contains("shop__order__state").contains("sink.generation")
                statements.executed.assert().isEmpty()
            }
        }

    @Test
    fun `ddl none does not refuse missing tables on prepare`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.NONE),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        advanced.set(true)

        sink.prepare()
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `stampAll refuses when _state is missing under an advanced checkpoint`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.AUTO),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        advanced.set(true)

        assertThrows<SinkDestinationRemovedException> {
            sink.stampAll(listOf(AccessStamp(ORDER.ref("tenant-1", "o-1"), mapOf("owner" to "u1"), 1, 1, 1, 2)))
        }.message.assert().contains("shop__order__state")
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `insert catching UNKNOWN_TABLE preserves original ClickHouse cause on SinkDestinationRemovedException`(): Unit =
        runTest {
            val base = RecordingStatements()
            val failInsert = AtomicBoolean(false)
            val unknownTable = ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "UNKNOWN_TABLE", 404, "q-1")
            val statements = object : ClickHouseStatements by base {
                override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                    if (failInsert.get()) throw unknownTable
                    base.insert(table, token, write)
                }
            }
            val sink = ClickHouseSinks(
                statements,
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = Ddl.AUTO),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            base.create(sink.schema)
            sink.write(listOf(recordOf(version = 1)))

            // Simulate dropping _state while checkedAt is fresh, then failing the next insert with UNKNOWN_TABLE (60).
            advanced.set(true)
            base.tables.remove("default.shop__order__state")
            failInsert.set(true)

            val thrown = assertThrows<SinkDestinationRemovedException> { sink.write(listOf(recordOf(version = 2))) }
            thrown.cause.assert().isSameAs(unknownTable)
            thrown.message.assert().contains("shop__order__state")
        }

    private fun unknownTable(queryId: String) =
        ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "UNKNOWN_TABLE", 404, queryId)

    private fun unknownDatabase(queryId: String) =
        ServerException(ClickHouseFailures.UNKNOWN_DATABASE_CODE, "UNKNOWN_DATABASE", 404, queryId)

    @Test
    fun `UNKNOWN_TABLE on insert under none and validate with advanced checkpoint pauses with SinkDestinationRemovedException`(): Unit =
        runTest {
            listOf(Ddl.NONE, Ddl.VALIDATE).forEach { ddl ->
                val base = RecordingStatements()
                val failInsert = AtomicReference<Throwable?>(null)
                val unknownTable = unknownTable("q-$ddl")
                val statements = object : ClickHouseStatements by base {
                    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                        failInsert.get()?.let { throw it }
                        base.insert(table, token, write)
                    }
                }
                val sink = ClickHouseSinks(
                    statements,
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                base.create(sink.schema)
                advanced.set(false)
                sink.write(listOf(recordOf(version = 1)))

                advanced.set(true)
                base.tables.remove("default.shop__order__state")
                failInsert.set(unknownTable)

                val thrown = assertThrows<SinkDestinationRemovedException>("ddl=$ddl") {
                    sink.write(listOf(recordOf(version = 2)))
                }
                thrown.cause.assert().isSameAs(unknownTable)
                thrown.message.assert().contains("shop__order__state")
            }
        }

    @Test
    fun `UNKNOWN_TABLE on insert under ddl none with checkpoint at 0 rethrows original failure`(): Unit = runTest {
        val base = RecordingStatements()
        val failInsert = AtomicReference<Throwable?>(null)
        val unknownTable = unknownTable("q-zero")
        val statements = object : ClickHouseStatements by base {
            override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                failInsert.get()?.let { throw it }
                base.insert(table, token, write)
            }
        }
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.NONE),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        base.create(sink.schema)
        advanced.set(false)
        sink.write(listOf(recordOf(version = 1)))
        sink.prepared.assert().isTrue()

        base.tables.remove("default.shop__order__state")
        failInsert.set(unknownTable)

        val thrown = assertThrows<ServerException> { sink.write(listOf(recordOf(version = 2))) }
        thrown.assert().isSameAs(unknownTable)
        sink.prepared.assert().isFalse()
    }

    @Test
    fun `UNKNOWN_TABLE when none of the Sink's tables is missing rethrows original failure across all ddl modes`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val base = RecordingStatements()
                val failInsert = AtomicReference<Throwable?>(null)
                val unknownTable = unknownTable("q-$ddl")
                val statements = object : ClickHouseStatements by base {
                    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                        failInsert.get()?.let { throw it }
                        base.insert(table, token, write)
                    }
                }
                val sink = ClickHouseSinks(
                    statements,
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                base.create(sink.schema)
                advanced.set(false)
                sink.write(listOf(recordOf(version = 1)))

                // All expected tables still exist on this node: code 60 must rethrow the original failure.
                advanced.set(true)
                failInsert.set(unknownTable)

                val thrown = assertThrows<ServerException>("ddl=$ddl") {
                    sink.write(listOf(recordOf(version = 2)))
                }
                thrown.assert().isSameAs(unknownTable)
            }
        }

    @Test
    fun `UNKNOWN_TABLE from stateRows in stampAll pauses with SinkDestinationRemovedException across all ddl modes`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val base = RecordingStatements()
                val failStateRows = AtomicReference<Throwable?>(null)
                val unknownTable = unknownTable("q-$ddl")
                val statements = object : ClickHouseStatements by base {
                    override suspend fun stateRows(
                        database: String,
                        name: String,
                        refs: Collection<AggregateRef>,
                        take: (ObjectNode) -> Boolean,
                    ): Boolean {
                        failStateRows.get()?.let { throw it }
                        return base.stateRows(database, name, refs, take)
                    }
                }
                val sink = ClickHouseSinks(
                    statements,
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                base.create(sink.schema)
                advanced.set(false)
                sink.write(listOf(recordOf(version = 1)))

                // Drop _state while preparation is fresh; stampAll's stateRows answers code 60 -> pauses.
                advanced.set(true)
                base.tables.remove("default.shop__order__state")
                failStateRows.set(unknownTable)

                val thrown = assertThrows<SinkDestinationRemovedException>("ddl=$ddl") {
                    sink.stampAll(
                        listOf(AccessStamp(ORDER.ref("tenant-1", "order-1"), mapOf("owner" to "u1"), 1, 1, 1, 2)),
                    )
                }
                thrown.cause.assert().isSameAs(unknownTable)
                thrown.message.assert().contains("shop__order__state")
            }
        }

    @Test
    fun `UNKNOWN_TABLE under ddl none arms recheckOnWrite for a re-created table`(): Unit =
        runTest {
            val base = RecordingStatements()
            val failInsert = AtomicReference<Throwable?>(null)
            val unknownTable = unknownTable("q-recreate")
            val statements = object : ClickHouseStatements by base {
                override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                    if (!table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        failInsert.get()?.let { throw it }
                    }
                    base.insert(table, token, write)
                }
            }
            val sink = ClickHouseSinks(
                statements,
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = Ddl.NONE),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            base.create(sink.schema)
            base.uuids["default.shop__order__state"] = "uuid-old"
            advanced.set(false)

            sink.write(listOf(recordOf(version = 1)))
            sink.prepared.assert().isTrue()
            base.catalog.size.assert().isEqualTo(1)
            base.catalog.single().second.assert().contains("uuid-old")

            // Drop _state and hit code 60 -> pauses and sets recheckOnWrite.
            advanced.set(true)
            base.tables.remove("default.shop__order__state")
            failInsert.set(unknownTable)
            assertThrows<SinkDestinationRemovedException> { sink.write(listOf(recordOf(version = 2))) }
            sink.prepared.assert().isFalse()

            // A background retryPreparation() while _state is still absent must NOT clear recheckOnWrite.
            sink.retryPreparation()
            sink.prepared.assert().isFalse()

            // Re-create _state by hand with a wrong format comment -> recheckOnWrite still triggers format check.
            val stateObj = sink.schema.expected.single { it.name == "shop__order__state" }
            base.tables["default.shop__order__state"] = stateObj.columns.orEmpty()
            base.comments["default.shop__order__state"] = "wow-sink-format:2"
            base.uuids["default.shop__order__state"] = "uuid-new"
            failInsert.set(null)
            assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 2))) }
                .message.assert().contains("format 2")
            sink.prepared.assert().isFalse()

            // Restore the expected format comment -> next write re-describes the new UUID in wow_catalog and succeeds.
            base.comments["default.shop__order__state"] = ClickHouseSinkSchema.FORMAT_COMMENT
            sink.write(listOf(recordOf(version = 2)))
            sink.prepared.assert().isTrue()
            // 1 initial + 1 partial during retryPreparation() while _state was absent + 1 complete with uuid-new.
            base.catalog.size.assert().isEqualTo(3)
            base.catalog.last().second.assert().contains("uuid-new")
        }

    @Test
    fun `UNKNOWN_DATABASE on insert or stateRows pauses across all ddl modes and rethrows at checkpoint 0`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val base = RecordingStatements()
                val failInsert = AtomicReference<Throwable?>(null)
                val failStateRows = AtomicReference<Throwable?>(null)
                val unknownDb = unknownDatabase("q-db-$ddl")
                val statements = object : ClickHouseStatements by base {
                    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                        if (!table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                            failInsert.get()?.let { throw it }
                        }
                        base.insert(table, token, write)
                    }

                    override suspend fun stateRows(
                        database: String,
                        name: String,
                        refs: Collection<AggregateRef>,
                        take: (ObjectNode) -> Boolean,
                    ): Boolean {
                        failStateRows.get()?.let { throw it }
                        return base.stateRows(database, name, refs, take)
                    }
                }
                val sink = ClickHouseSinks(
                    statements,
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(ddl = ddl),
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                base.create(sink.schema)
                advanced.set(false)
                sink.write(listOf(recordOf(version = 1)))

                // Drop the entire database (all tables disappear) with checkpoint at 0 -> raw UNKNOWN_DATABASE rethrown.
                base.tables.clear()
                failInsert.set(unknownDb)
                if (ddl == Ddl.NONE) {
                    assertThrows<ServerException>("ddl=$ddl ckpt=0") { sink.write(listOf(recordOf(version = 2))) }
                        .assert().isSameAs(unknownDb)
                }

                // With advanced checkpoint: both insert and stampAll's stateRows pause with SinkDestinationRemovedException.
                advanced.set(true)
                val fromInsert = assertThrows<SinkDestinationRemovedException>("ddl=$ddl insert") {
                    sink.write(listOf(recordOf(version = 2)))
                }
                fromInsert.cause.assert().isSameAs(unknownDb)
                fromInsert.message.assert().contains("shop__order__state")

                // Reset fresh state for stateRows test.
                base.create(sink.schema)
                failInsert.set(null)
                sink.write(listOf(recordOf(version = 1)))
                base.tables.clear()
                failStateRows.set(unknownDb)
                val fromStamp = assertThrows<SinkDestinationRemovedException>("ddl=$ddl stampAll") {
                    sink.stampAll(
                        listOf(AccessStamp(ORDER.ref("tenant-1", "order-1"), mapOf("owner" to "u1"), 1, 1, 1, 2)),
                    )
                }
                fromStamp.cause.assert().isSameAs(unknownDb)
                fromStamp.message.assert().contains("shop__order__state")
            }
        }

    @Test
    fun `grant-hidden tables under ddl none count as present via tableExists so unrelated code 60 rethrows raw`(): Unit =
        runTest {
            val base = RecordingStatements()
            val failInsert = AtomicReference<Throwable?>(null)
            val unknownTable = unknownTable("q-hidden")
            val hidden = setOf(
                "shop__order__state",
                "shop__order__events",
                "shop__order__state_mv",
                "shop__order__events_mv",
            )
            val statements = object : ClickHouseStatements by base {
                override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                    if (!table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        failInsert.get()?.let { throw it }
                    }
                    base.insert(table, token, write)
                }

                override suspend fun tableExists(database: String, name: String): ObjectLookup<Unit> =
                    if (name in hidden) ObjectLookup.Hidden else base.tableExists(database, name)
            }
            val sink = ClickHouseSinks(
                statements,
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = Ddl.NONE),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            // Only _state_events is visible in system.tables; the other 4 objects are hidden by grants (comment == null).
            base.create(sink.schema)
            hidden.forEach { base.tables.remove("default.$it") }
            advanced.set(false)
            sink.write(listOf(recordOf(version = 1)))

            advanced.set(true)
            failInsert.set(unknownTable)
            val thrown = assertThrows<ServerException> { sink.write(listOf(recordOf(version = 2))) }
            thrown.assert().isSameAs(unknownTable)
        }

    @Test
    fun `ClientStatements tableExists classifies 1, 0, 497, 81, rejects empty, and rethrows others`(): Unit =
        runTest {
            fun row(body: String): CompletableFuture<QueryResponse> {
                val response = mockk<QueryResponse>(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
                }
                return CompletableFuture.completedFuture(response)
            }
            val client = mockk<Client>()
            val statements = ClientStatements(client, dispatcher = Dispatchers.Unconfined)
            val other = ServerException(47, "UNKNOWN_IDENTIFIER", 500, "q-47")
            val cancelled = CancellationException("stop")
            every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
                when (firstArg<String>()) {
                    "EXISTS TABLE `db`.`present`" -> row("""{"result":1}""" + "\n")
                    "EXISTS TABLE `db`.`absent`" -> row("""{"result":0}""" + "\n")
                    "EXISTS TABLE `db`.`empty`" -> row("")
                    "EXISTS TABLE `db`.`denied`" -> CompletableFuture.failedFuture(
                        ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "ACCESS_DENIED", 403, "q-497"),
                    )
                    "EXISTS TABLE `db`.`missing_db`" -> CompletableFuture.failedFuture(unknownDatabase("q-81"))
                    "EXISTS TABLE `db`.`broken`" -> CompletableFuture.failedFuture(other)
                    "EXISTS TABLE `db`.`cancelled`" -> throw cancelled
                    else -> error("Unexpected SQL: ${firstArg<String>()}")
                }
            }

            statements.tableExists("db", "present").assert().isEqualTo(ObjectLookup.Present(Unit))
            statements.tableExists("db", "absent").assert().isEqualTo(ObjectLookup.Absent)
            assertThrows<IllegalStateException> { statements.tableExists("db", "empty") }
            statements.tableExists("db", "denied").assert().isEqualTo(ObjectLookup.Hidden)
            statements.tableExists("db", "missing_db").assert().isEqualTo(ObjectLookup.Absent)
            assertThrows<ServerException> { statements.tableExists("db", "broken") }.assert().isSameAs(other)
            assertThrows<CancellationException> { statements.tableExists("db", "cancelled") }
                .assert().isSameAs(cancelled)
        }

    @Test
    fun `unavailable insert failures keep preparation state and do not run removal check`(): Unit = runTest {
        val base = RecordingStatements()
        val failInsert = AtomicReference<Throwable?>(null)
        val statements = object : ClickHouseStatements by base {
            override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                if (!table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                    failInsert.get()?.let { throw it }
                }
                base.insert(table, token, write)
            }
        }
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.NONE),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        base.create(sink.schema)
        advanced.set(true)
        sink.write(listOf(recordOf(version = 1)))
        sink.prepared.assert().isTrue()

        val unavailable = StorageUnavailableException("ClickHouse down")
        failInsert.set(unavailable)
        assertThrows<StorageUnavailableException> { sink.write(listOf(recordOf(version = 2))) }
            .assert().isSameAs(unavailable)
        sink.prepared.assert().isTrue()

        val tooManyParts = ServerException(252, "TOO_MANY_PARTS", 500, "q-252")
        failInsert.set(tooManyParts)
        assertThrows<ServerException> { sink.write(listOf(recordOf(version = 2))) }
            .assert().isSameAs(tooManyParts)
        sink.prepared.assert().isTrue()
    }

    @Test
    fun `checkNotRemoved treats grant-hidden unlisted tables as present`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.VALIDATE),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        statements.create(sink.schema)
        // Hide a materialized view from system.tables while EXISTS TABLE answers 497 (Hidden).
        statements.tables.remove("default.${sink.schema.stateView}")
        statements.hidden += "default.${sink.schema.stateView}"
        advanced.set(true)

        val validator = ClickHouseSinkValidator(sink.schema, statements, ClickHouseCatalog.ADDITIVE_COLUMNS)
        validator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints)

        // Under ddl=validate, a grant-hidden table reports missing visibility rather than "does not exist / drop them".
        val hiddenError = assertThrows<SinkRefusedException> { sink.prepare() }
        hiddenError.message.assert()
            .contains(sink.schema.stateView, "not visible", "SHOW TABLES", "SHOW COLUMNS")
            .doesNotContain("does not exist", "drop them")
    }

    @Test
    fun `a view dropped between two prepares fails the write that missed it`(): Unit = runTest {
        listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
            val statements = RecordingStatements()
            var now = 1_000L
            val sink = ClickHouseSinks(
                statements,
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = ddl),
                clock = { now },
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            statements.create(sink.schema)
            advanced.set(false)
            sink.write(listOf(recordOf(version = 1)))

            // Drop _state_mv without advancing the clock past recheckEvery; checkpoint has advanced.
            advanced.set(true)
            statements.tables.remove("default.${sink.schema.stateView}")
            statements.views.remove(sink.schema.stateView)

            assertThrows<SinkDestinationRemovedException>("ddl=$ddl") {
                sink.write(listOf(recordOf(version = 2)))
            }.message.assert().contains(sink.schema.stateView)
        }
    }

    @Test
    fun `ddl none refuses to prepare without a view its source table feeds`(): Unit = runTest {
        val statements = RecordingStatements()
        val sink = ClickHouseSinks(
            statements,
            SinkFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.NONE),
            processor = ClickHouseSinks.processorOf(2),
            sinkCheckpoints = checkpoints,
        ).sinkOf("shop", "order")
        statements.create(sink.schema)
        statements.tables.remove("default.${sink.schema.stateView}")
        statements.views.remove(sink.schema.stateView)
        advanced.set(false)

        assertThrows<SinkRefusedException> { sink.prepare() }
            .message.assert().contains(sink.schema.stateView)

        // Under an advanced checkpoint the view is a destination removed under the Sink.
        advanced.set(true)
        assertThrows<SinkDestinationRemovedException> { sink.prepare() }
            .message.assert().contains(sink.schema.stateView, "sink.generation")

        // Created by hand, the same Sink writes.
        statements.create(sink.schema)
        sink.write(listOf(recordOf(version = 1)))
        statements.inserts.assert().hasSize(1)
    }

    @Test
    fun `at checkpoint 0 a write that missed a view fails, and auto creates the view before it is tried again`(): Unit =
        runTest {
            val base = RecordingStatements()
            val statements = object : ClickHouseStatements by base {
                override suspend fun execute(sql: String) {
                    base.execute(sql)
                    if (sql.startsWith("CREATE MATERIALIZED VIEW")) base.create(schema)
                }
            }
            val sink = sinkOf(statements, Ddl.AUTO)
            base.create(schema)
            advanced.set(false)
            sink.write(listOf(recordOf(version = 1)))
            base.executed.clear()

            base.drop(schema.eventsView)
            assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 2))) }
                .message.assert().contains(schema.eventsView, "ddl=auto").doesNotContain(schema.stateView)
            sink.prepared.assert().isFalse()
            base.executed.assert().isEmpty()

            // The refusal backs nothing off: the next write prepares at once, and inserts the same records again.
            sink.write(listOf(recordOf(version = 2)))
            base.executed.assert().anyMatch { it.startsWith("CREATE MATERIALIZED VIEW") && schema.eventsView in it }
            base.inserts.map { it.third }.assert().containsExactly(
                recordOf(version = 1).id,
                recordOf(version = 2).id,
                recordOf(version = 2).id,
            )
            sink.prepared.assert().isTrue()
        }

    @Test
    fun `at checkpoint 0 validate and none refuse the write that missed a view, and every one after it`(): Unit = runTest {
        listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val statements = RecordingStatements()
            val sink = sinkOf(statements, ddl)
            statements.create(schema)
            advanced.set(false)
            sink.write(listOf(recordOf(version = 1)))

            statements.drop(schema.stateView)
            repeat(2) {
                assertThrows<SinkRefusedException>("ddl=$ddl") { sink.write(listOf(recordOf(version = 2))) }
                    .message.assert().contains(schema.stateView)
            }
            // The first of them had inserted before it looked; the second did not get that far.
            statements.inserts.assert().describedAs("ddl=$ddl").hasSize(2)
        }
    }

    @Test
    fun `a view created again behind a write's back fails that write, once`(): Unit = runTest {
        val base = RecordingStatements()
        val answers = AtomicBoolean(true)
        val statements = object : ClickHouseStatements by base {
            override suspend fun tableExists(database: String, name: String): ObjectLookup<Unit> =
                if (answers.get()) base.tableExists(database, name) else ObjectLookup.Absent
        }
        val sink = sinkOf(statements, Ddl.NONE)
        base.create(schema)
        base.uuids["default.${schema.stateView}"] = "uuid-old"
        advanced.set(true)
        sink.write(listOf(recordOf(version = 1)))

        // Gone when the write looked, and there again, another view, when it asked what the database has.
        answers.set(false)
        base.uuids["default.${schema.stateView}"] = "uuid-new"
        assertThrows<SinkRefusedException> { sink.write(listOf(recordOf(version = 2))) }
            .message.assert().contains(schema.stateView).doesNotContain(schema.eventsView)
        sink.write(listOf(recordOf(version = 2)))
        base.inserts.assert().hasSize(3)
    }

    @Test
    fun `a view a write may not see, and one without the history, are not looked for`(): Unit = runTest {
        listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val base = RecordingStatements()
            val probed = mutableListOf<String>()
            val statements = object : ClickHouseStatements by base {
                override suspend fun tableExists(database: String, name: String): ObjectLookup<Unit> {
                    probed += name
                    return base.tableExists(database, name)
                }
            }
            val sink = ClickHouseSinks(
                statements,
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(ddl = ddl, aggregates = mapOf(ORDER to AggregateSinkOptions(history = false))),
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            base.create(sink.schema)
            advanced.set(true)
            sink.write(listOf(recordOf(version = 1)))
            probed.assert().describedAs("ddl=$ddl").isEmpty()
        }

        val hidden = RecordingStatements()
        val sink = sinkOf(hidden, Ddl.NONE)
        hidden.create(schema)
        hidden.drop(schema.stateView)
        hidden.hidden += "default.${schema.stateView}"
        advanced.set(true)
        repeat(2) { sink.write(listOf(recordOf(version = it + 1))) }
        hidden.inserts.assert().hasSize(2)
        // A grant lost after the Sink had seen the view is no removal either.
        hidden.hidden += "default.${schema.eventsView}"
        sink.write(listOf(recordOf(version = 3)))
        hidden.inserts.assert().hasSize(3)
    }

    private val schema: ClickHouseSinkSchema =
        ClickHouseSinks(RecordingStatements(), SinkFixtures.MANIFEST).schemaOf(ORDER)

    private fun sinkOf(statements: ClickHouseStatements, ddl: Ddl): ClickHouseSink = ClickHouseSinks(
        statements,
        SinkFixtures.MANIFEST,
        ClickHouseSinkOptions(ddl = ddl),
        processor = ClickHouseSinks.processorOf(2),
        sinkCheckpoints = checkpoints,
    ).sinkOf("shop", "order")

    private fun RecordingStatements.drop(view: String) {
        tables.remove("default.$view")
        views.remove("default.$view")
    }
}
