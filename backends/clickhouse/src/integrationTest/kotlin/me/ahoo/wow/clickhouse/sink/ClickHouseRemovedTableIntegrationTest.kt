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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetOptions
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetSources
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * ClickHouse removed-table and history-enablement invariants (#10433) over a real ClickHouse container:
 * - each data table (`_state_events`, `_state`, `_events`) and materialized view (`_state_mv`, `_events_mv`) dropped
 *   alone under an advanced checkpoint is not recreated by `auto`, and every dataset it feeds answers 409;
 * - `_state_flat` and `wow_catalog` hold no rows of the log: `auto` still recreates them (`_state_flat` answers 409
 *   until recreated, while a missing `wow_catalog` stops nothing);
 * - turning `history.enabled` on under an advanced checkpoint refuses preparation and answers 409 on all datasets of
 *   the aggregate until `sink.generation` is raised;
 * - a restricted ClickHouse account granted only `_state_flat` still gets answers (`EXISTS TABLE` returns 497
 *   `ACCESS_DENIED` on backing tables, which counts as present).
 */
class ClickHouseRemovedTableIntegrationTest {
    private val run = UUID.randomUUID().toString().replace("-", "").take(8)

    private fun newDatabase(suffix: String): String = "wow_rm_${run}_$suffix".also {
        execute("CREATE DATABASE IF NOT EXISTS $it")
    }

    private class FakeCheckpoints(
        val advancedProcessors: MutableSet<String> = HashSet(),
        val processor: AtomicReference<String?> = AtomicReference(ClickHouseSinks.processorOf(2)),
        val history: AtomicBoolean = AtomicBoolean(true),
    ) : SinkCheckpoints {
        override suspend fun hasAdvanced(type: AggregateType, processor: String): Boolean =
            processor in advancedProcessors

        override fun processorOf(type: AggregateType, sinkType: String): String? = processor.get()

        override fun settingOf(type: AggregateType, sinkType: String, key: String): String? =
            if (sinkType == ClickHouseSinkProvider.TYPE && key == ClickHouseSinkProvider.HISTORY_ENABLED.key) {
                history.get().toString()
            } else {
                null
            }
    }

    private fun datasetFor(table: String, deduplicate: String? = null): QueryDataset =
        QueryDataset.of(AggregateType("shop", "ds_$table")) {
            tenant("tenant_id")
            identity("aggregate_id")
            storage(
                WowJson.mapper.createObjectNode().put("table", table).apply {
                    deduplicate?.let { put("deduplicate", it) }
                },
            )
            listOf("tenant_id", "aggregate_id").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
        }

    private suspend fun queryCount(
        dataset: QueryDataset,
        database: String,
        checkpoints: SinkCheckpoints,
        queryClient: Client = client,
    ): Long {
        val sources = ClickHouseDatasetSources(SinkFixtures.MANIFEST, database)
        val bindings = ClickHouseDatasetBindings(
            queryClient,
            ClickHouseDatasetOptions(database = database, metadataTtl = Duration.ZERO),
            sources,
            sinkCheckpoints = checkpoints,
        )
        val datasets = QueryDatasets(listOf(dataset))
        val binding = checkNotNull(bindings.binding(dataset))
        val schema = QueryModelCompiler.of(datasets = datasets)
            .compile(QuerySchemaContext(dataset.name, QueryModel.DATASET), binding.storage)
            .schema()
        return binding.backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 100), schema)).count
    }

    @Test
    fun `each data table and materialized view dropped alone is not recreated and datasets it feeds answer 409`(): Unit =
        runBlocking {
            val cases = listOf(
                Triple("shop__order__state_events", "TABLE", ALL_TABLES),
                Triple(
                    "shop__order__state",
                    "TABLE",
                    listOf("shop__order__state", "shop__order__state_flat", "shop__order__state_mv"),
                ),
                Triple(
                    "shop__order__state_mv",
                    "VIEW",
                    listOf("shop__order__state", "shop__order__state_flat", "shop__order__state_mv"),
                ),
                Triple(
                    "shop__order__events",
                    "TABLE",
                    listOf("shop__order__events", "shop__order__events_mv"),
                ),
                Triple(
                    "shop__order__events_mv",
                    "VIEW",
                    listOf("shop__order__events", "shop__order__events_mv"),
                ),
            )
            cases.forEachIndexed { idx, (dropped, kind, affected) ->
                verifyDroppedObject(idx, dropped, kind, affected)
            }
        }

    private suspend fun verifyDroppedObject(idx: Int, dropped: String, kind: String, affected: List<String>) {
        val db = newDatabase("drop_$idx")
        try {
            val checkpoints = FakeCheckpoints()
            val processor = ClickHouseSinks.processorOf(2)
            val sink = ClickHouseSinks(
                ClientStatements(client),
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(database = db),
                processor = processor,
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            sink.write(listOf(recordOf(version = 1)))
            checkpoints.advancedProcessors += processor

            execute("DROP $kind $db.$dropped SYNC")
            exists(db, dropped).assert().describedAs("$dropped dropped").isFalse()

            // A fresh sink (simulating restart or recheck) refuses to recreate the dropped table/MV.
            val restarted = ClickHouseSinks(
                ClientStatements(client),
                SinkFixtures.MANIFEST,
                ClickHouseSinkOptions(database = db),
                processor = processor,
                sinkCheckpoints = checkpoints,
            ).sinkOf("shop", "order")
            assertThrows<SinkDestinationRemovedException> { restarted.prepare() }
                .message.assert().contains(dropped).contains("sink.generation")
            exists(db, dropped).assert().describedAs("$dropped must not be recreated").isFalse()

            // Every dataset fed by the dropped object refuses with 409 QueryDatasetUnavailableException.
            affected.forEach { table ->
                val dedup = if (table in FINAL_TABLES) "FINAL" else null
                assertThrows<QueryDatasetUnavailableException>("$dropped -> $table") {
                    queryCount(datasetFor(table, dedup), db, checkpoints)
                }
            }
        } finally {
            execute("DROP DATABASE IF EXISTS $db SYNC")
        }
    }

    @Test
    fun `dropping _state_flat or wow_catalog alone lets auto recreate them, with 409 on _state_flat until back`(): Unit =
        runBlocking {
            val db = newDatabase("flat_cat")
            try {
                val checkpoints = FakeCheckpoints()
                val processor = ClickHouseSinks.processorOf(2)
                val sink = ClickHouseSinks(
                    ClientStatements(client),
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(database = db),
                    processor = processor,
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                sink.write(listOf(recordOf(version = 1)))
                checkpoints.advancedProcessors += processor

                // Dropping wow_catalog stops nothing and auto recreates it.
                execute("DROP TABLE $db.wow_catalog SYNC")
                queryCount(datasetFor("shop__order__state_flat"), db, checkpoints).assert().isEqualTo(1L)

                // Dropping _state_flat causes 409 until auto recreates it.
                execute("DROP VIEW $db.shop__order__state_flat SYNC")
                assertThrows<QueryDatasetUnavailableException> {
                    queryCount(datasetFor("shop__order__state_flat"), db, checkpoints)
                }

                val restarted = ClickHouseSinks(
                    ClientStatements(client),
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(database = db),
                    processor = processor,
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                restarted.prepare()
                exists(db, "shop__order__state_flat").assert().isTrue()
                exists(db, "wow_catalog").assert().isTrue()
                queryCount(datasetFor("shop__order__state_flat"), db, checkpoints).assert().isEqualTo(1L)
            } finally {
                execute("DROP DATABASE IF EXISTS $db SYNC")
            }
        }

    @Test
    fun `enabling history under an existing checkpoint refuses all datasets until sink generation is raised`(): Unit =
        runBlocking {
            val db = newDatabase("history_on")
            try {
                val checkpoints = FakeCheckpoints(history = AtomicBoolean(false))
                val gen2 = ClickHouseSinks.processorOf(2)
                val noHistoryOptions = ClickHouseSinkOptions(
                    database = db,
                    aggregates = mapOf(ORDER to AggregateSinkOptions(history = false)),
                )
                val sink = ClickHouseSinks(
                    ClientStatements(client),
                    SinkFixtures.MANIFEST,
                    noHistoryOptions,
                    processor = gen2,
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                sink.write(listOf(recordOf(version = 1)))
                checkpoints.advancedProcessors += gen2
                queryCount(datasetFor("shop__order__state_flat"), db, checkpoints).assert().isEqualTo(1L)

                // Turn history.enabled ON at the same generation (gen 2): sink refuses and all datasets answer 409.
                checkpoints.history.set(true)
                val historyOnSink = ClickHouseSinks(
                    ClientStatements(client),
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(database = db),
                    processor = gen2,
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                assertThrows<SinkDestinationRemovedException> { historyOnSink.prepare() }
                exists(db, "shop__order__state_events").assert().isFalse()

                ALL_TABLES.forEach { table ->
                    val dedup = if (table in FINAL_TABLES) "FINAL" else null
                    assertThrows<QueryDatasetUnavailableException>("history turned on -> $table") {
                        queryCount(datasetFor(table, dedup), db, checkpoints)
                    }
                }

                // Raise generation to 3 (no checkpoint > 0 for gen 3 yet): sink creates history tables and queries work.
                val gen3 = ClickHouseSinks.processorOf(3)
                checkpoints.processor.set(gen3)
                val raisedSink = ClickHouseSinks(
                    ClientStatements(client),
                    SinkFixtures.MANIFEST,
                    ClickHouseSinkOptions(database = db),
                    processor = gen3,
                    sinkCheckpoints = checkpoints,
                ).sinkOf("shop", "order")
                raisedSink.write(listOf(recordOf(version = 1)))
                checkpoints.advancedProcessors += gen3

                queryCount(datasetFor("shop__order__state_flat"), db, checkpoints).assert().isEqualTo(1L)
                queryCount(datasetFor("shop__order__events", "FINAL"), db, checkpoints).assert().isEqualTo(2L)
            } finally {
                execute("DROP DATABASE IF EXISTS $db SYNC")
            }
        }

    @Test
    fun `restricted ClickHouse account granted only _state_flat still gets dataset answers`(): Unit = runBlocking {
        WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").use { container ->
            container.start()
            val db = "wow_rm_${run}_restricted"
            val user = "wow_flat_reader_$run"
            Client.Builder()
                .addEndpoint(container.httpUrl)
                .setUsername(container.username)
                .setPassword(container.password)
                .build()
                .use { admin ->
                    fun exec(sql: String) = admin.execute(sql).get(30, TimeUnit.SECONDS).close()
                    exec("CREATE DATABASE IF NOT EXISTS $db")
                    val checkpoints = FakeCheckpoints()
                    val processor = ClickHouseSinks.processorOf(2)
                    val sink = ClickHouseSinks(
                        ClientStatements(admin),
                        SinkFixtures.MANIFEST,
                        ClickHouseSinkOptions(database = db),
                        processor = processor,
                        sinkCheckpoints = checkpoints,
                    ).sinkOf("shop", "order")
                    sink.write(listOf(recordOf(version = 1)))
                    checkpoints.advancedProcessors += processor

                    // Case 1: reader granted SELECT on _state_flat and _state only (no grant on _state_events or
                    // _state_mv): EXISTS TABLE on _state_events/_state_mv returns 497 ACCESS_DENIED -> treated present.
                    exec("CREATE USER $user IDENTIFIED BY 'reader_pw'")
                    exec("GRANT SELECT ON $db.shop__order__state_flat TO $user")
                    exec("GRANT SELECT ON $db.shop__order__state TO $user")

                    Client.Builder()
                        .addEndpoint(container.httpUrl)
                        .setUsername(user)
                        .setPassword("reader_pw")
                        .build()
                        .use { restrictedClient ->
                            queryCount(datasetFor("shop__order__state_flat"), db, checkpoints, restrictedClient)
                                .assert()
                                .isEqualTo(1L)
                        }

                    // Case 2: SQL SECURITY DEFINER view with a reader granted ONLY _state_flat (no grant on _state,
                    // _state_events, or _state_mv at all): all three EXISTS TABLE checks return 497 -> still succeeds.
                    val flatOnlyUser = "${user}_only"
                    exec(
                        "ALTER TABLE $db.shop__order__state_flat MODIFY SQL SECURITY DEFINER " +
                            "DEFINER = ${container.username}",
                    )
                    exec("CREATE USER $flatOnlyUser IDENTIFIED BY 'reader_pw'")
                    exec("GRANT SELECT ON $db.shop__order__state_flat TO $flatOnlyUser")

                    Client.Builder()
                        .addEndpoint(container.httpUrl)
                        .setUsername(flatOnlyUser)
                        .setPassword("reader_pw")
                        .build()
                        .use { flatOnlyClient ->
                            queryCount(datasetFor("shop__order__state_flat"), db, checkpoints, flatOnlyClient)
                                .assert()
                                .isEqualTo(1L)
                        }
                }
        }
    }

    private fun exists(database: String, table: String): Boolean = client.queryAll(
        "SELECT count() AS n FROM system.tables WHERE database = {db:String} AND name = {name:String}",
        mapOf<String, Any>("db" to database, "name" to table),
    ).single().getLong("n") > 0L

    private fun execute(sql: String) {
        client.execute(sql).get(30, TimeUnit.SECONDS).close()
    }

    private companion object {
        val ALL_TABLES = listOf(
            "shop__order__state_events",
            "shop__order__state",
            "shop__order__state_flat",
            "shop__order__events",
            "shop__order__state_mv",
            "shop__order__events_mv",
        )
        val FINAL_TABLES = setOf("shop__order__state_events", "shop__order__state", "shop__order__events")

        val client: Client by lazy {
            Client.Builder()
                .addEndpoint(WowContainers.clickHouse.httpUrl)
                .setUsername(WowContainers.clickHouse.username)
                .setPassword(WowContainers.clickHouse.password)
                .build()
        }
    }
}
