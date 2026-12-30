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
import com.clickhouse.client.api.query.GenericRecord
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit coverage of [ClickHouseSinkValidator.checkNotRemoved] and [ClickHouseSink] when a ClickHouse cluster's
 * `Distributed` table remains on the initiator while its shard `_local` table is dropped (#11278).
 */
class ClickHouseSinkDistributedRemovedTest {
    private val advanced = AtomicBoolean(false)
    private val checkpoints = object : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean = advanced.get()
        override fun processorOf(type: AggregateType, sinkType: String): String = ClickHouseSinks.processorOf(2)
    }

    private fun unknownTable(queryId: String = "q-60") =
        ServerException(ClickHouseFailures.UNKNOWN_TABLE_CODE, "UNKNOWN_TABLE", 404, queryId)

    private class ClusterFixture(
        val schema: ClickHouseSinkSchema,
        val localDbByTable: Map<String, String> = mapOf(
            schema.stateEvents to schema.database,
            schema.state to schema.database,
            schema.events to schema.database,
        ),
        val engineFullByTable: Map<String, String>? = null,
    ) {
        val localClusters = mutableSetOf("cluster")
        val macros = mutableMapOf<String, String>()
        val presentLocals = mutableSetOf(
            "${localDb(schema.stateEvents)}.${schema.stateEvents}_local",
            "${localDb(schema.state)}.${schema.state}_local",
            "${localDb(schema.events)}.${schema.events}_local",
        )
        val hiddenLocals = mutableSetOf<String>()
        val droppedFronts = mutableSetOf<String>()
        val brokenSelectViews = mutableSetOf<String>()
        val missingDatabases = mutableSetOf<String>()
        val existsProbeCount = AtomicInteger(0)
        val failInsert = AtomicReference<Throwable?>(null)
        val failStateRows = AtomicReference<Throwable?>(null)

        fun localDb(table: String): String = localDbByTable[table] ?: schema.database

        private fun engineFull(table: String): String {
            engineFullByTable?.get(table)?.let { return it }
            val db = localDb(table)
            return "Distributed('cluster', '$db', '${table}_local', sipHash64(tenant_id, aggregate_id))"
        }

        private fun tableRow(obj: ClickHouseObject): GenericRecord {
            val isDistributed = obj.name in setOf(schema.stateEvents, schema.state, schema.events)
            val isMv = obj.view != null
            val engine = when {
                isDistributed -> DistributedFinal.DISTRIBUTED
                isMv -> "MaterializedView"
                else -> "View"
            }
            val full = if (isDistributed) engineFull(obj.name) else engine
            val asSelect = when {
                obj.name in brokenSelectViews -> "SELECT id FROM ${schema.qualified(schema.stateEvents)} WHERE 1 = 0"
                obj.name == schema.stateView ->
                    schema.expectedView(
                        schema.stateView,
                        ClickHouseSql.qualified(localDb(schema.stateEvents), "${schema.stateEvents}_local"),
                        ClickHouseSql.qualified(localDb(schema.state), "${schema.state}_local"),
                    )!!.select
                obj.name == schema.eventsView ->
                    schema.expectedView(
                        schema.eventsView,
                        ClickHouseSql.qualified(localDb(schema.stateEvents), "${schema.stateEvents}_local"),
                        ClickHouseSql.qualified(localDb(schema.events), "${schema.events}_local"),
                    )!!.select
                else -> ""
            }
            val createQuery = when (obj.name) {
                schema.stateView ->
                    "CREATE MATERIALIZED VIEW ${schema.qualified(schema.stateView)} " +
                        "TO ${ClickHouseSql.qualified(localDb(schema.state), "${schema.state}_local")} AS $asSelect"
                schema.eventsView ->
                    "CREATE MATERIALIZED VIEW ${schema.qualified(schema.eventsView)} " +
                        "TO ${ClickHouseSql.qualified(localDb(schema.events), "${schema.events}_local")} AS $asSelect"
                else -> ""
            }
            return mockk {
                every { getString("name") } returns obj.name
                every { getString("uuid") } returns "uuid-${obj.name}"
                every { getString("comment") } returns ClickHouseSinkSchema.FORMAT_COMMENT
                every { getString("engine") } returns engine
                every { getString("engine_full") } returns full
                every { getString("sorting_key") } returns ""
                every { getString("partition_key") } returns ""
                every { getString("as_select") } returns asSelect
                every { getString("create_table_query") } returns createQuery
            }
        }

        private fun localStorageRow(localName: String, expected: ClickHouseObject): GenericRecord {
            val engine = checkNotNull(expected.engine)
            val version = engine.version?.let { ", $it" }.orEmpty()
            val full = "Replicated${engine.engine}('/clickhouse/tables/{shard}/{database}/{table}', '{replica}'$version)"
            return mockk {
                every { getString("name") } returns localName
                every { getString("engine") } returns "Replicated${engine.engine}"
                every { getString("engine_full") } returns full
                every { getString("sorting_key") } returns engine.sortingKey
                every { getString("partition_key") } returns engine.partitionKey
            }
        }

        private fun columnRows(names: Collection<String>): List<GenericRecord> =
            schema.expected.filter { it.name in names }.flatMap { obj ->
                val allColumns = obj.columns.orEmpty() + obj.computed.map { col ->
                    me.ahoo.wow.clickhouse.ClickHouseColumn(col.name, col.type, col.comment)
                }
                allColumns.map { col ->
                    mockk<GenericRecord> {
                        every { getString("table") } returns obj.name
                        every { getString("name") } returns col.name
                        every { getString("type") } returns col.type
                        every { getString("default_kind") } returns if (col.computed != null) {
                            ClickHouseMetadata.MATERIALIZED
                        } else {
                            ""
                        }
                        every { getString("comment") } returns col.computed.orEmpty()
                    }
                }
            }

        private fun jsonResponse(body: String): CompletableFuture<QueryResponse> {
            val response = mockk<QueryResponse>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
            }
            return CompletableFuture.completedFuture(response)
        }

        private fun queryAllRows(sql: String, params: Map<String, Any>): List<GenericRecord> {
            if (sql == ClientStatements.LOCAL_SHARD_SQL) {
                val cluster = params["cluster"] as String
                val count = if (cluster in localClusters) 1L else 0L
                return listOf(mockk { every { getLong("n") } returns count })
            }
            val db = params["database"] as String

            @Suppress("UNCHECKED_CAST")
            val names = params["names"] as Collection<String>
            return when (sql) {
                ClickHouseMetadata.BATCH_SNAPSHOT_TABLES_SQL, ClientStatements.VISIBLE_UUIDS_SQL ->
                    if (db == schema.database) {
                        schema.expected.filter { it.name in names && it.name !in droppedFronts }.map(::tableRow)
                    } else {
                        emptyList()
                    }
                ClickHouseMetadata.BATCH_TABLE_STORAGE_SQL -> names.mapNotNull { localName ->
                    if ("$db.$localName" !in presentLocals) return@mapNotNull null
                    val front = localName.removeSuffix("_local")
                    val expected = schema.expected.firstOrNull { it.name == front } ?: return@mapNotNull null
                    localStorageRow(localName, expected)
                }
                ClickHouseMetadata.BATCH_COLUMNS_SQL -> columnRows(names)
                else -> emptyList()
            }
        }

        private fun existsResponse(sql: String): CompletableFuture<QueryResponse> {
            existsProbeCount.incrementAndGet()
            val match = EXISTS_SQL.matchEntire(sql) ?: error("Unexpected query: $sql")
            val db = match.groupValues[1]
            val name = match.groupValues[2]
            val qualified = "$db.$name"
            return when {
                db in missingDatabases -> CompletableFuture.failedFuture(
                    ServerException(ClickHouseFailures.UNKNOWN_DATABASE_CODE, "UNKNOWN_DATABASE", 404, "q-81"),
                )
                qualified in hiddenLocals -> CompletableFuture.failedFuture(
                    ServerException(ClickHouseFailures.ACCESS_DENIED_CODE, "ACCESS_DENIED", 403, "q-497"),
                )
                qualified in presentLocals ||
                    (db == schema.database && name !in droppedFronts && schema.expected.any { it.name == name }) ->
                    jsonResponse("""{"result":1}""" + "\n")
                else -> jsonResponse("""{"result":0}""" + "\n")
            }
        }

        fun statements(): ClickHouseStatements {
            val client = mockk<Client>()
            every {
                client.queryAll(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } answers { queryAllRows(firstArg(), secondArg()) }
            every {
                client.queryAll(any<String>(), any<QuerySettings>())
            } answers {
                if (firstArg<String>() == ClientStatements.MACROS_SQL) {
                    macros.map { (k, v) ->
                        mockk<GenericRecord> {
                            every { getString("macro") } returns k
                            every { getString("substitution") } returns v
                        }
                    }
                } else {
                    emptyList()
                }
            }
            every {
                client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>())
            } answers { existsResponse(firstArg()) }
            val real = ClientStatements(client, dispatcher = Dispatchers.Unconfined)
            return object : ClickHouseStatements by real {
                override suspend fun execute(sql: String) = Unit
                override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
                    if (!table.endsWith("`${ClickHouseCatalog.TABLE}`")) {
                        failInsert.get()?.let { throw it }
                    }
                }
                override suspend fun stateRows(
                    database: String,
                    name: String,
                    refs: Collection<AggregateRef>,
                    take: (ObjectNode) -> Boolean,
                ): Boolean {
                    failStateRows.get()?.let { throw it }
                    return true
                }
                override suspend fun catalogFreshness(
                    database: String,
                    tables: Collection<String>,
                ): List<CatalogRowFreshness> = emptyList()
                override suspend fun serverVersion(): String = "25.3.1.1"
                override suspend fun newestStateRow(
                    database: String,
                    name: String,
                    maxExecutionTimeSeconds: Int?,
                ): SampledStateRow? = null
            }
        }

        private companion object {
            val EXISTS_SQL = Regex("""^EXISTS TABLE `([^`]+)`\.`([^`]+)`$""")
        }
    }

    private fun newSchema(): ClickHouseSinkSchema =
        ClickHouseSinks(RecordingStatements(), SinkFixtures.MANIFEST).schemaOf(ORDER)

    @Test
    fun `dropped _local behind Distributed table pauses write and stampAll with SinkDestinationRemovedException across all ddl modes`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val schema = newSchema()
                val fixture = ClusterFixture(schema)
                val sink = ClickHouseSink(
                    schema = schema,
                    statements = fixture.statements(),
                    ddl = ddl,
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                )
                advanced.set(false)
                sink.write(listOf(recordOf(version = 1)))

                // Drop _state_events_local while Distributed _state_events remains on initiator.
                advanced.set(true)
                fixture.presentLocals.remove("default.${schema.stateEvents}_local")
                val insertErr = unknownTable("q-insert-$ddl")
                fixture.failInsert.set(insertErr)

                val thrownWrite = assertThrows<SinkDestinationRemovedException>("write ddl=$ddl") {
                    sink.write(listOf(recordOf(version = 2)))
                }
                thrownWrite.cause.assert().isSameAs(insertErr)
                thrownWrite.message.assert()
                    .contains("${schema.stateEvents} -> default.${schema.stateEvents}_local")
                    .contains("sink.generation")

                // Restore _state_events_local, drop _state_local, and verify stampAll's stateRows also pauses.
                fixture.presentLocals.add("default.${schema.stateEvents}_local")
                fixture.failInsert.set(null)
                sink.write(listOf(recordOf(version = 2)))

                fixture.presentLocals.remove("default.${schema.state}_local")
                val stateErr = unknownTable("q-state-$ddl")
                fixture.failStateRows.set(stateErr)

                val thrownStamp = assertThrows<SinkDestinationRemovedException>("stampAll ddl=$ddl") {
                    sink.stampAll(
                        listOf(AccessStamp(ORDER.ref("tenant-1", "order-1"), mapOf("owner" to "u1"), 1, 1, 1, 2)),
                    )
                }
                thrownStamp.cause.assert().isSameAs(stateErr)
                thrownStamp.message.assert().contains("${schema.state} -> default.${schema.state}_local")
            }
        }

    @Test
    fun `prepare under auto and validate throws SinkDestinationRemovedException when Distributed _local table is dropped after checkpoint advanced`(): Unit =
        runTest {
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val schema = newSchema()
                val fixture = ClusterFixture(schema)
                fixture.presentLocals.remove("default.${schema.events}_local")
                advanced.set(true)

                val sink = ClickHouseSink(
                    schema = schema,
                    statements = fixture.statements(),
                    ddl = ddl,
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                )
                val thrown = assertThrows<SinkDestinationRemovedException>("prepare ddl=$ddl") { sink.prepare() }
                thrown.message.assert().contains("${schema.events} -> default.${schema.events}_local")
            }
        }

    @Test
    fun `grant-hidden _local table (497) is treated as present and does not throw SinkDestinationRemovedException`(): Unit =
        runTest {
            val schema = newSchema()
            val fixture = ClusterFixture(schema)
            fixture.presentLocals.remove("default.${schema.state}_local")
            fixture.hiddenLocals.add("default.${schema.state}_local")
            advanced.set(true)

            // Under ddl=none, unrelated UNKNOWN_TABLE rethrows raw ServerException(60).
            val noneSink = ClickHouseSink(
                schema = schema,
                statements = fixture.statements(),
                ddl = Ddl.NONE,
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            )
            val err = unknownTable("q-hidden-local")
            fixture.failInsert.set(err)
            assertThrows<ServerException> { noneSink.write(listOf(recordOf(version = 1))) }.assert().isSameAs(err)

            // Under ddl=validate, prepare() refuses with SinkRefusedException (not SinkDestinationRemovedException).
            val validateSink = ClickHouseSink(
                schema = schema,
                statements = fixture.statements(),
                ddl = Ddl.VALIDATE,
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            )
            val refused = assertThrows<SinkRefusedException> { validateSink.prepare() }
            refused.message.assert().contains("Distributed table whose local table cannot be inspected")
        }

    @Test
    fun `dropped _local table before checkpoint advances does not throw SinkDestinationRemovedException`(): Unit =
        runTest {
            val schema = newSchema()
            val fixture = ClusterFixture(schema)
            fixture.presentLocals.remove("default.${schema.stateEvents}_local")
            advanced.set(false)

            val sink = ClickHouseSink(
                schema = schema,
                statements = fixture.statements(),
                ddl = Ddl.NONE,
                processor = ClickHouseSinks.processorOf(2),
                sinkCheckpoints = checkpoints,
            )
            val err = unknownTable("q-ckpt-zero")
            fixture.failInsert.set(err)

            assertThrows<ServerException> { sink.write(listOf(recordOf(version = 1))) }.assert().isSameAs(err)
        }

    @Test
    fun `steady-state Distributed tables with present _local tables issue zero EXISTS TABLE probes during checkNotRemoved`(): Unit =
        runTest {
            val schema = newSchema()
            val fixture = ClusterFixture(schema)
            val statements = fixture.statements()
            advanced.set(true)

            val snapshot = statements.snapshot(schema.database, schema.expected.map { it.name })
            val validator = ClickHouseSinkValidator(schema, statements, ClickHouseCatalog.ADDITIVE_COLUMNS)
            validator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints, snapshot = snapshot)

            fixture.existsProbeCount.get().assert().isEqualTo(0)
        }

    @Test
    fun `Distributed table targeting currentDatabase(), another dropped database (81), or macro target behaves safely`(): Unit =
        runTest {
            val schema = newSchema()
            advanced.set(true)

            // 1. currentDatabase() resolves to schema.database.
            val currentDbFixture = ClusterFixture(
                schema = schema,
                engineFullByTable = mapOf(
                    schema.state to "Distributed('cluster', currentDatabase(), '${schema.state}_local', sipHash64(tenant_id, aggregate_id))",
                ),
            )
            currentDbFixture.presentLocals.remove("default.${schema.state}_local")
            val currentDbValidator =
                ClickHouseSinkValidator(schema, currentDbFixture.statements(), ClickHouseCatalog.ADDITIVE_COLUMNS)
            assertThrows<SinkDestinationRemovedException> {
                currentDbValidator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints)
            }.message.assert().contains("${schema.state} -> default.${schema.state}_local")

            // 2. Local target in another database that was dropped (EXISTS TABLE answers 81 UNKNOWN_DATABASE).
            val otherDbFixture = ClusterFixture(
                schema = schema,
                localDbByTable = mapOf(
                    schema.stateEvents to schema.database,
                    schema.state to "shard_db",
                    schema.events to schema.database,
                ),
            )
            otherDbFixture.presentLocals.remove("shard_db.${schema.state}_local")
            otherDbFixture.missingDatabases.add("shard_db")
            val otherDbValidator =
                ClickHouseSinkValidator(schema, otherDbFixture.statements(), ClickHouseCatalog.ADDITIVE_COLUMNS)
            assertThrows<SinkDestinationRemovedException> {
                otherDbValidator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints)
            }.message.assert().contains("${schema.state} -> shard_db.${schema.state}_local")

            // 3. Macro target ({database}) cannot be probed literally and does not throw SinkDestinationRemovedException.
            val macroFixture = ClusterFixture(
                schema = schema,
                engineFullByTable = mapOf(
                    schema.state to "Distributed('cluster', '{database}', '${schema.state}_local', sipHash64(tenant_id, aggregate_id))",
                ),
            )
            macroFixture.presentLocals.remove("default.${schema.state}_local")
            val macroValidator =
                ClickHouseSinkValidator(schema, macroFixture.statements(), ClickHouseCatalog.ADDITIVE_COLUMNS)
            macroValidator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints)
            macroFixture.existsProbeCount.get().assert().isEqualTo(0)
        }

    @Test
    fun `checkNotRemoved reuses queried local table in snapshot and probes unqueried or missing-comment entries`(): Unit =
        runTest {
            fun meta(name: String, target: DistributedTarget? = null) = TableObjectMetadata(
                name,
                "u-$name",
                ClickHouseSinkSchema.FORMAT_COMMENT,
                emptyList(),
                null,
                null,
                distributedTarget = target,
            )

            val schema = newSchema()
            val fixture = ClusterFixture(schema)
            val validator = ClickHouseSinkValidator(schema, fixture.statements(), ClickHouseCatalog.ADDITIVE_COLUMNS)
            advanced.set(true)
            TableMetadataSnapshot.empty(schema.database, emptySet()).distributedTarget("absent").assert().isNull()

            // Partial snapshot omits `schema.events` from `queried` and includes `localName` with comment.
            val localName = "${schema.state}_local"
            val objects = linkedMapOf(
                schema.stateEvents to meta(schema.stateEvents),
                schema.state to meta(schema.state, DistributedTarget("cluster", schema.database, localName)),
                localName to meta(localName),
                schema.stateView to meta(schema.stateView),
                schema.eventsView to meta(schema.eventsView),
            )
            validator.checkNotRemoved(
                ClickHouseSinks.processorOf(2),
                checkpoints,
                snapshot = TableMetadataSnapshot(schema.database, objects, objects.keys),
            )
            // Only unqueried `schema.events` triggered EXISTS TABLE; `localName` was reused from snapshot.
            fixture.existsProbeCount.get().assert().isEqualTo(1)

            // When `localName` is in `queried` with comment == null, checkNotRemoved probes tableExists.
            val missingLocalSnapshot = TableMetadataSnapshot(
                schema.database,
                objects.filterKeys { it != localName },
                objects.keys + schema.events,
            )
            fixture.presentLocals.remove("${schema.database}.$localName")
            assertThrows<SinkDestinationRemovedException> {
                validator.checkNotRemoved(ClickHouseSinks.processorOf(2), checkpoints, snapshot = missingLocalSnapshot)
            }.message.assert().contains("${schema.state} -> ${schema.database}.$localName")
        }

    @Test
    fun `startupRefusal with history allows dropped _local or front table under advanced checkpoint and refuses at checkpoint 0`(): Unit =
        runTest {
            val schema = newSchema()
            val removals = listOf<Pair<String, ClusterFixture.() -> Unit>>(
                "drop _state_events_local" to { presentLocals.remove("${schema.database}.${schema.stateEvents}_local") },
                "drop _state_local" to { presentLocals.remove("${schema.database}.${schema.state}_local") },
                "drop _events_local" to { presentLocals.remove("${schema.database}.${schema.events}_local") },
                "drop front _events" to { droppedFronts += schema.events },
                "drop front _state_events" to { droppedFronts += schema.stateEvents },
            )
            for (ddl in listOf(Ddl.AUTO, Ddl.VALIDATE)) {
                for ((label, remove) in removals) {
                    val fixture = ClusterFixture(schema).apply(remove)
                    val sink = ClickHouseSink(
                        schema = schema,
                        statements = fixture.statements(),
                        ddl = ddl,
                        processor = ClickHouseSinks.processorOf(2),
                        sinkCheckpoints = checkpoints,
                    )
                    advanced.set(false)
                    sink.startupRefusal().assert().describedAs("$ddl $label at checkpoint 0").isNotNull()

                    advanced.set(true)
                    sink.startupRefusal().assert().describedAs("$ddl $label under advanced checkpoint").isNull()
                }
            }
        }

    private fun sinkOf(schema: ClickHouseSinkSchema, fixture: ClusterFixture, ddl: Ddl) = ClickHouseSink(
        schema = schema,
        statements = fixture.statements(),
        ddl = ddl,
        processor = ClickHouseSinks.processorOf(2),
        sinkCheckpoints = checkpoints,
    )

    /** Makes this fixture answer as a coordinator of the cluster: the `Distributed` tables alone, no shard of its own. */
    private fun ClusterFixture.answerAsCoordinator() {
        presentLocals.clear()
        localClusters.clear()
        droppedFronts += schema.stateView
        droppedFronts += schema.eventsView
    }

    @Test
    fun `a view dropped on a shard fails the write that missed it across all ddl modes`(): Unit = runTest {
        listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val schema = newSchema()
            val fixture = ClusterFixture(schema)
            val sink = sinkOf(schema, fixture, ddl)
            advanced.set(false)
            sink.write(listOf(recordOf(version = 1)))

            advanced.set(true)
            fixture.droppedFronts += schema.eventsView
            assertThrows<SinkDestinationRemovedException>("ddl=$ddl") { sink.write(listOf(recordOf(version = 2))) }
                .message.assert().contains(schema.eventsView)
        }
    }

    @Test
    fun `ddl none refuses a view missing on a shard, and asks a coordinator for none`(): Unit = runTest {
        val schema = newSchema()
        advanced.set(false)
        val shard = sinkOf(schema, ClusterFixture(schema).apply { droppedFronts += schema.stateView }, Ddl.NONE)
        shard.startupRefusal()!!.assert().contains(schema.stateView).doesNotContain(schema.eventsView)
        assertThrows<SinkRefusedException> { shard.write(listOf(recordOf(version = 1))) }
            .message.assert().contains(schema.stateView)

        listOf(false, true).forEach { checkpointAdvanced ->
            advanced.set(checkpointAdvanced)
            val coordinator = sinkOf(schema, ClusterFixture(schema).apply { answerAsCoordinator() }, Ddl.NONE)
            coordinator.startupRefusal().assert().describedAs("advanced=$checkpointAdvanced").isNull()
            repeat(2) { coordinator.write(listOf(recordOf(version = it + 1))) }
        }
    }

    @Test
    fun `a coordinator answering behind the load balancer is no removed view`(): Unit = runTest {
        val schema = newSchema()
        val fixture = ClusterFixture(schema)
        val sink = sinkOf(schema, fixture, Ddl.NONE)
        advanced.set(true)
        // The shard prepared the Sink; from here on the coordinator answers, which never had the views.
        sink.write(listOf(recordOf(version = 1)))
        fixture.answerAsCoordinator()
        sink.write(listOf(recordOf(version = 2)))
        sink.prepared.assert().isTrue()
    }

    @Test
    fun `startupRefusal still refuses unrelated MV SELECT mismatch when _events_local is dropped, and throws on hidden _local`(): Unit =
        runTest {
            val schema = newSchema()
            for (ddl in listOf(Ddl.AUTO, Ddl.VALIDATE)) {
                // Unrelated broken SELECT on _events_mv (source _state_events is resolved) still refuses even under advanced checkpoint.
                val broken = ClusterFixture(schema).apply {
                    presentLocals.remove("${schema.database}.${schema.events}_local")
                    brokenSelectViews += schema.eventsView
                }
                advanced.set(true)
                ClickHouseSink(
                    schema = schema,
                    statements = broken.statements(),
                    ddl = ddl,
                    processor = ClickHouseSinks.processorOf(2),
                    sinkCheckpoints = checkpoints,
                ).startupRefusal()!!.assert().contains("${schema.eventsView} selects")

                // Grant-hidden _events_local (497) throws instead of returning a refusal so startup warns and starts.
                val hidden = ClusterFixture(schema).apply {
                    presentLocals.remove("${schema.database}.${schema.events}_local")
                    hiddenLocals += "${schema.database}.${schema.events}_local"
                }
                advanced.set(false)
                assertThrows<IllegalStateException>("$ddl hidden _events_local") {
                    ClickHouseSink(
                        schema = schema,
                        statements = hidden.statements(),
                        ddl = ddl,
                        processor = ClickHouseSinks.processorOf(2),
                        sinkCheckpoints = checkpoints,
                    ).startupRefusal()
                }.message.assert().contains("${schema.events} -> ${schema.database}.${schema.events}_local")
            }
        }
}
