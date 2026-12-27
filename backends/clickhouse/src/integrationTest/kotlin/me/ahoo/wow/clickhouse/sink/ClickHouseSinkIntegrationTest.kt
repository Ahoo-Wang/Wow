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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.days

/**
 * The ClickHouse Sink on a ClickHouse server (decisions D142, D164): the base table, the views it fills, the
 * deduplication of retried inserts through them, and the typed flat view, with exact decimals (D122).
 */
class ClickHouseSinkIntegrationTest {
    private val database = "wow_sink_${databases.incrementAndGet()}"

    init {
        execute("CREATE DATABASE IF NOT EXISTS $database")
    }

    private fun sinks(options: ClickHouseSinkOptions = ClickHouseSinkOptions(database = database)) =
        ClickHouseSinks(ClientStatements(client), SinkFixtures.MANIFEST, options)

    @Test
    fun `a commit should fill the history, the current state and the events, once though retried`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        sink.write(listOf(recordOf(version = 1)))
        sink.write(listOf(recordOf(version = 2, state = SinkFixtures.stateOf(2, total = "99.90"))))
        // A retry after a lost acknowledgement, and an old owner's late write.
        sink.write(listOf(recordOf(version = 1)))
        sink.write(listOf(recordOf(version = 2, state = SinkFixtures.stateOf(2, total = "99.90"))))
        sink.write(listOf(recordOf(id = "order-2", version = 1)))

        count("shop__order__state_events").assert().isEqualTo(3)
        count("shop__order__events").assert().isEqualTo(6)
        count("shop__order__state FINAL").assert().isEqualTo(2)
        val current = row(
            "SELECT version, state FROM $database.shop__order__state FINAL WHERE aggregate_id = 'order-1'"
        )
        current.getLong("version").assert().isEqualTo(2)
        current.getString("state").assert().isEqualTo(SinkFixtures.stateOf(2, total = "99.90"))

        val event = row(
            "SELECT id, event_index, event_name, event_revision, body, causation_id FROM $database.shop__order__events " +
                "WHERE aggregate_id = 'order-1' AND version = 1 ORDER BY event_index LIMIT 1",
        )
        event.getString("id").assert().isEqualTo("shop.order/tenant-1/order-1@1")
        event.getLong("event_index").assert().isEqualTo(1)
        event.getString("event_name").assert().isEqualTo("order_placed")
        event.getLong("event_revision").assert().isEqualTo(1)
        event.getString("body").assert().isEqualTo("""{"total":12.30,"lines":[{"price":0.10}]}""")
        event.getString("causation_id").assert().isEqualTo("upstream@1")
    }

    @Test
    fun `the flat view should hold the state's top-level scalars as typed columns`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        sink.write(
            listOf(recordOf(version = 1), recordOf(version = 2, state = SinkFixtures.stateOf(2, total = "0.10")))
        )

        val columns = ClientStatements(client).snapshot(database, listOf("shop__order__state_flat"))
            .columns("shop__order__state_flat")
            .associate { it.name to it.type }
        columns.assert().containsEntry("total", "Decimal(76, 38)")
            .containsEntry("discount", "Nullable(Decimal(76, 38))")
            .containsEntry("quantity", "Int64")
            .containsEntry("rate", "Float64")
            .containsEntry("paid", "Bool")
            .containsEntry("note", "Nullable(String)")
            .containsEntry("status", "String")
            .containsEntry("state_version", "Int64")
            .containsEntry("commit_time", "DateTime64(3, 'UTC')")
            .doesNotContainKeys("items", "address")
        val flat = row("SELECT * FROM $database.shop__order__state_flat")
        flat.getLong("version").assert().isEqualTo(2)
        flat.getBigDecimal("total").assert().isEqualByComparingTo(BigDecimal("0.10"))
        flat.getBigDecimal("price").assert().isEqualByComparingTo(BigDecimal("1500"))
        flat.getObject("discount").assert().isNull()
        flat.getLong("quantity").assert().isEqualTo(2)
        flat.getDouble("rate").assert().isEqualTo(0.5)
        flat.getBoolean("paid").assert().isFalse()
        flat.getString("status").assert().isEqualTo("CREATED")
        flat.getString("owner_id").assert().isEqualTo("owner-1")
        // What the view reads, the Sink validates.
        sinks(ClickHouseSinkOptions(database = database, ddl = Ddl.VALIDATE)).sinkOf("shop", "order").prepare()
    }

    @Test
    fun `a retried batch should be dropped as a whole`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(database = database, batchSize = 2)).sinkOf("shop", "order")
        val records = (1..3).map { recordOf(version = it) }
        sink.write(records)
        sink.write(records)
        count("shop__order__state_events").assert().isEqualTo(3)
        count("shop__order__events").assert().isEqualTo(6)
    }

    @Test
    fun `a batch of commits from more than a hundred months should be written, once though retried`(): Unit = runTest {
        // An imported history replayed from its start: ClickHouse refuses by default an insert of over 100 partitions.
        val start = ZonedDateTime.of(2010, 1, 15, 0, 0, 0, 0, ZoneOffset.UTC)
        val records = (1..MONTHS).map {
            recordOf(version = it, commitTime = start.plusMonths(it.toLong()).toInstant().toEpochMilli())
        }
        val sink = sinks().sinkOf("shop", "order")
        sink.write(records)
        sink.write(records)
        count("shop__order__state_events").assert().isEqualTo(MONTHS.toLong())
        count("shop__order__events").assert().isEqualTo(2L * MONTHS)
        count("shop__order__state FINAL").assert().isEqualTo(1)
        row(
            "SELECT uniqExact(partition) AS n FROM system.parts " +
                "WHERE database = '$database' AND table = 'shop__order__state_events' AND active",
        ).getLong("n").assert().isEqualTo(MONTHS.toLong())
    }

    @Test
    fun `a batch of the Sink's size spread over as many months as rows should be written`(): Unit = runTest {
        val start = ZonedDateTime.of(1930, 1, 15, 0, 0, 0, 0, ZoneOffset.UTC)
        val size = ClickHouseSinkOptions.DEFAULT_BATCH_SIZE
        val records = (1..size).map {
            recordOf(id = "order-$it", commitTime = start.plusMonths(it.toLong()).toInstant().toEpochMilli())
        }
        sinks().sinkOf("shop", "order").write(records)
        count("shop__order__state_events").assert().isEqualTo(size.toLong())
        count("shop__order__events").assert().isEqualTo(2L * size)
        count("shop__order__state FINAL").assert().isEqualTo(size.toLong())
    }

    @Test
    fun `a replay beyond the deduplication window should be counted once`(): Unit = runTest {
        // Finding A2-10: the tokens only cover the window; a replay in other batches left duplicate history rows.
        val sink = sinks(ClickHouseSinkOptions(database = database, batchSize = 3)).sinkOf("shop", "order")
        val records = (1..3).map { recordOf(version = it) }
        sink.write(records)
        records.forEach { sink.write(listOf(it)) }
        count("shop__order__state_events FINAL").assert().isEqualTo(3)
        count("shop__order__events FINAL").assert().isEqualTo(6)
        client.queryAll("OPTIMIZE TABLE $database.shop__order__state_events FINAL")
        count("shop__order__state_events").assert().isEqualTo(3)
    }

    /**
     * A commit of three events, replayed after the model retired the first and raised the second's revision: each event
     * left keeps its stored position, so it replaces its own row and `FINAL` counts it once. The row the retired event
     * had stays until `_events` and its view are dropped and filled again, and tables filled anew never have it.
     */
    @Test
    fun `a commit replayed after its first event was retired should keep the others at their stored positions`(): Unit =
        runTest {
            val sink = sinks().sinkOf("shop", "order")
            sink.write(listOf(recordOf(version = 1).copyWith(events = STORED_EVENTS)))
            eventsOf(database).assert().containsExactly("1:order_placed@1", "2:order_noted@2", "3:order_audited@1")
            positionsOf(database).assert().isEqualTo("0,1,2")

            // In a batch with the next commit: another deduplication token, so the replayed rows are inserted.
            val replayed = listOf(recordOf(version = 1).copyWith(events = REMAINING_EVENTS), recordOf(version = 2))
            sink.write(replayed)
            eventsOf(database).assert().containsExactly("1:order_placed@1", "2:order_noted@3", "3:order_audited@1")
            positionsOf(database).assert().isEqualTo("1,2")
            count("shop__order__state_events FINAL").assert().isEqualTo(2)

            val fresh = "wow_sink_${databases.incrementAndGet()}"
            execute("CREATE DATABASE IF NOT EXISTS $fresh")
            sinks(ClickHouseSinkOptions(database = fresh)).sinkOf("shop", "order").write(replayed)
            eventsOf(fresh).assert().containsExactly("2:order_noted@3", "3:order_audited@1")
            positionsOf(fresh).assert().isEqualTo("1,2")
        }

    /** The first commit's events in [database], each `<event_index>:<name>@<revision>`, read with `FINAL`. */
    private fun eventsOf(database: String): List<String> = client.queryAll(
        "SELECT event_index, event_name, event_revision FROM $database.shop__order__events FINAL " +
            "WHERE version = 1 ORDER BY event_index",
    ).map { "${it.getLong("event_index")}:${it.getString("event_name")}@${it.getLong("event_revision")}" }

    /** The stored positions of the first commit's events in [database]'s base table, read with `FINAL`. */
    private fun positionsOf(database: String): String = row(
        "SELECT arrayStringConcat(arrayMap(e -> toString(e.index), events), ',') AS positions " +
            "FROM $database.shop__order__state_events FINAL WHERE version = 1",
    ).getString("positions")

    @Test
    fun `without the history only the current state should be kept`(): Unit = runTest {
        val options = ClickHouseSinkOptions(
            database = database,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = false)),
        )
        val sink = sinks(options).sinkOf("shop", "order")
        sink.write(listOf(recordOf(version = 1)))
        sink.write(listOf(recordOf(version = 2)))
        sink.write(listOf(recordOf(version = 2)))
        count("shop__order__state").assert().isEqualTo(2)
        count("shop__order__state FINAL").assert().isEqualTo(1)
        row("SELECT version FROM $database.shop__order__state_flat").getLong("version").assert().isEqualTo(2)
        val absentSnap = ClientStatements(
            client
        ).snapshot(database, listOf("shop__order__state_events", "shop__order__events"))
        absentSnap.comment("shop__order__state_events").assert().isNull()
        absentSnap.comment("shop__order__events").assert().isNull()
    }

    @Test
    fun `the history should be kept for its TTL`(): Unit = runTest {
        val options = ClickHouseSinkOptions(
            database = database,
            aggregates = mapOf(ORDER to AggregateSinkOptions(historyTtl = 30.days)),
        )
        sinks(options).sinkOf("shop", "order").prepare()
        listOf("shop__order__state_events", "shop__order__events").forEach { table ->
            row("SELECT engine_full FROM system.tables WHERE database = '$database' AND name = '$table'")
                .getString("engine_full").assert().contains("TTL toDateTime(commit_time) + toIntervalSecond(2592000)")
        }
    }

    @Test
    fun `validate should refuse tables that are not there`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(database = database, ddl = Ddl.VALIDATE)).sinkOf("shop", "order")
        val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
        error?.message.assert().contains("shop__order__state_events does not exist")
    }

    @Test
    fun `every table and view should say the Sink's format, and the current state keep its own columns`(): Unit =
        runTest {
            val sink = sinks().sinkOf("shop", "order")
            sink.prepare()
            val statements = ClientStatements(client)
            val snap = statements.snapshot(database, sink.schema.expected.map { it.name })
            sink.schema.expected.forEach {
                ClickHouseSinkSchema.hasFormat(snap.comment(it.name)).assert().isTrue()
            }
            val state = sink.schema.expected.single { it.name == "shop__order__state" }
            snap.columns("shop__order__state").assert()
                .isEqualTo(
                    state.columns.orEmpty().map { it.copy(added = null) } +
                        state.computed.map { ClickHouseColumn(it.name, it.type, it.comment) },
                )
        }

    @Test
    fun `a table whose comment does not say the format is refused, and left as it is`(): Unit = runTest {
        sinks().sinkOf("shop", "order").prepare()
        execute("ALTER TABLE $database.shop__order__state MODIFY COMMENT ''")
        execute("ALTER TABLE $database.shop__order__events MODIFY COMMENT 'wow-sink-format:2'")
        val statements = ClientStatements(client)
        val columns = statements.snapshot(database, listOf("shop__order__state")).columns("shop__order__state")
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            val sink = sinks(ClickHouseSinkOptions(database = database, ddl = ddl)).sinkOf("shop", "order")
            val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
            error?.message.assert()
                .contains("are not the Sink's")
                .contains("shop__order__state is not of format 1")
                .contains("shop__order__events is not of format 1")
        }
        val afterState = statements.snapshot(database, listOf("shop__order__state"))
        afterState.columns("shop__order__state").assert().isEqualTo(columns)
        afterState.comment("shop__order__state").assert().isEmpty()
        count("shop__order__state_events").assert().isEqualTo(0)
        // With ddl=none a table of another format is still refused (only the one saying another format, not the
        // uncommented one); once its comment says format 1, the write goes through even though _state has no format.
        val noneSink = sinks(ClickHouseSinkOptions(database = database, ddl = Ddl.NONE)).sinkOf("shop", "order")
        val noneError = runCatching { noneSink.write(listOf(recordOf())) }.exceptionOrNull()
        noneError?.message.assert()
            .contains("shop__order__events")
            .contains("format 2")
            .contains("format 1")
            .doesNotContain("shop__order__state")
            .doesNotContain("drop them")
        count("shop__order__state_events").assert().isEqualTo(0)
        execute("ALTER TABLE $database.shop__order__events MODIFY COMMENT 'wow-sink-format:1'")
        noneSink.write(listOf(recordOf()))
        count("shop__order__state_events").assert().isEqualTo(1)
    }

    @Test
    fun `a table with an operator's own columns should be the Sink's, and written`(): Unit = runTest {
        sinks().sinkOf("shop", "order").prepare()
        execute("ALTER TABLE $database.shop__order__events ADD COLUMN region String DEFAULT 'eu'")
        execute("ALTER TABLE $database.shop__order__state_events ADD COLUMN day Date MATERIALIZED toDate(commit_time)")
        execute("ALTER TABLE $database.shop__order__state ADD COLUMN cents Int64 ALIAS toInt64(version) * 100")
        // Under every mode: the row leaves those columns out, and they take their defaults.
        listOf(Ddl.VALIDATE, Ddl.AUTO, Ddl.NONE).forEachIndexed { at, ddl ->
            sinks(ClickHouseSinkOptions(database = database, ddl = ddl)).sinkOf("shop", "order")
                .write(listOf(recordOf(version = at + 1)))
        }
        count("shop__order__state_events").assert().isEqualTo(3)
        row("SELECT region FROM $database.shop__order__events LIMIT 1").getString("region").assert().isEqualTo("eu")
    }

    /**
     * A warehouse a pre-release wrote: its tables say format 1, but an event's data is `payload` where this version's
     * is `body`, and its place in the commit is counted by the view where this version stores it. Refused under
     * `validate` and `auto`, naming the columns and the generation that fills new tables from the log, and left as it
     * is. `none` checks nothing, but the insert itself refuses an event's `body`, which the old tuple has no element
     * for, rather than drop it: nothing is written.
     */
    @Test
    fun `a table of a pre-release, an event's data its payload, is refused and left as it is`(): Unit = runTest {
        val schema = sinks().sinkOf("shop", "order").schema
        val preRelease = schema.ddl.map {
            it.replace("revision UInt32, body String, index UInt32)", "revision UInt32, payload String)")
                .replace("`body` String", "`payload` String")
                .replace("event.body AS body", "event.payload AS payload")
                .replace("toUInt32(event.index + 1) AS event_index", "toUInt32(event_index) AS event_index")
                .replace(
                    "ARRAY JOIN events AS event)",
                    "ARRAY JOIN events AS event, arrayEnumerate(events) AS event_index)",
                )
        }
        preRelease.forEach { execute(it) }
        val statements = ClientStatements(client)
        val columns = statements.snapshot(database, listOf("shop__order__events")).columns("shop__order__events")
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            val sink = sinks(ClickHouseSinkOptions(database = database, ddl = ddl)).sinkOf("shop", "order")
            val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
            error?.message.assert()
                .contains("shop__order__events has no body String: not the columns of the Sink's format 1")
                .contains("shop__order__state_events has events Array(Tuple(name LowCardinality(String), revision")
                .contains("raise the Sink's generation (wow.clickhouse.sink.generation")
        }
        statements.snapshot(database, listOf("shop__order__events")).columns("shop__order__events")
            .assert().isEqualTo(columns)
        count("shop__order__state_events").assert().isEqualTo(0)
        val none = sinks(ClickHouseSinkOptions(database = database, ddl = Ddl.NONE)).sinkOf("shop", "order")
        runCatching { none.write(listOf(recordOf())) }.exceptionOrNull()?.message.assert()
            .contains("Tuple doesn't have element with name 'body'")
        count("shop__order__state_events").assert().isEqualTo(0)
    }

    /**
     * Under `none`, which checks nothing, a table that lacks a column the Sink writes refuses the insert, naming the
     * field, rather than take the row without it: the write fails, as every write to a table not the Sink's does.
     */
    @Test
    fun `a write to a table that lacks one of its columns should be refused, never written without it`(): Unit =
        runTest {
            // The Sink's own tables, the history without its headers, which neither of its views reads: the insert alone
            // names them. Made so rather than altered, since an ALTER of a view's source makes ClickHouse analyze the
            // view again, which it refuses for the events view's ARRAY JOIN.
            sinks().sinkOf("shop", "order").schema.ddl
                .map { it.replace("    `headers` Map(String, String) CODEC(ZSTD(1)),\n", "") }
                .forEach { execute(it) }
            val none = sinks(ClickHouseSinkOptions(database = database, ddl = Ddl.NONE)).sinkOf("shop", "order")
            runCatching { none.write(listOf(recordOf())) }.exceptionOrNull()?.message.assert()
                .contains("Unknown field found while parsing JSONEachRow format: headers")
            count("shop__order__state_events").assert().isEqualTo(0)
        }

    @Test
    fun `a column Wow adds within the format should be added with its default, read by the rows before`(): Unit =
        runTest {
            val sink = sinks().sinkOf("shop", "order")
            sink.write(listOf(recordOf(version = 1)))
            val tier = ClickHouseColumn("tier", "LowCardinality(String)", added = "'standard'")
            sink.schema.addStoredColumns("shop__order__events", listOf(tier)).forEach { execute(it) }
            val statements = ClientStatements(client)
            statements.snapshot(database, listOf("shop__order__events")).columns("shop__order__events").last().assert()
                .isEqualTo(ClickHouseColumn("tier", "LowCardinality(String)"))
            row(
                "SELECT tier FROM $database.shop__order__events LIMIT 1"
            ).getString("tier").assert().isEqualTo("standard")
        }

    @Test
    fun `a property declared later should be added, and computed for the rows written before`(): Unit = runTest {
        sinks().sinkOf("shop", "order").write(listOf(recordOf(version = 1)))
        // The state had a weight all along; this version declares it.
        execute(
            "ALTER TABLE $database.shop__order__state UPDATE state = replaceOne(state, '{', '{\"weight\":2.5,') " +
                "WHERE 1 SETTINGS mutations_sync = 1",
        )
        val newer = sinksOf(withWeight("number")).sinkOf("shop", "order")
        newer.prepare()
        // Added after the stored columns' last, computed from the parts written before it when they are read.
        row("SELECT weight FROM $database.shop__order__state FINAL").getDouble("weight").assert().isEqualTo(2.5)
        row("SELECT weight FROM $database.shop__order__state_flat").getDouble("weight").assert().isEqualTo(2.5)
        execute("ALTER TABLE $database.shop__order__state MATERIALIZE COLUMN weight SETTINGS mutations_sync = 1")
        row("SELECT weight FROM $database.shop__order__state FINAL").getDouble("weight").assert().isEqualTo(2.5)
        newer.write(listOf(recordOf(version = 2)))
        count("shop__order__state FINAL").assert().isEqualTo(1)
        // An older writer finds a column it does not compute, and writes on.
        sinks().sinkOf("shop", "order").write(listOf(recordOf(version = 3)))
        count("shop__order__state_events").assert().isEqualTo(3)
    }

    @Test
    fun `a computed column of another definition should be refused, and validate name what it would add`(): Unit =
        runTest {
            sinksOf(withWeight("number")).sinkOf("shop", "order").prepare()
            val error = runCatching {
                sinksOf(withWeight("integer")).sinkOf("shop", "order").prepare()
            }.exceptionOrNull()
            error?.message.assert().contains("shop__order__state has weight Float64 (wow:")
                .contains("which this version computes as Int256")
            val missing = runCatching {
                sinksOf(withWeight("number", "height"), Ddl.VALIDATE).sinkOf("shop", "order").prepare()
            }.exceptionOrNull()
            missing?.message.assert()
                .contains("shop__order__state lacks height, which a Sink with ddl=auto adds: ALTER TABLE")
            ClientStatements(client).snapshot(database, listOf("shop__order__state"))
                .columns("shop__order__state").map { it.name }.assert()
                .doesNotContain("height")
        }

    @Test
    fun `each declared access attribute should be computed from the record's access`(): Unit = runTest {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "order",
                            state = StateManifest("#/\$defs/OrderState"),
                            access = listOf(
                                AccessAttributeManifest("colors", AccessAttributeManifest.Type.STRING, multiple = true),
                                AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                            ),
                        ),
                    ),
                ),
            ),
            defs = SinkFixtures.MANIFEST.defs,
        )
        sinksOf(manifest).sinkOf("shop", "order").write(listOf(recordOf()))
        val state = row("SELECT access_colors, access_region FROM $database.shop__order__state FINAL")
        state.getList<String>("access_colors").assert().containsExactly("blue", "red")
        state.getObject("access_region").assert().isNull()
    }

    private fun withWeight(type: String, vararg more: String) = Manifest(
        contexts = SinkFixtures.MANIFEST.contexts,
        defs = mapOf(
            "OrderState" to SinkFixtures.ORDER_STATE_SCHEMA + (
                "properties" to (SinkFixtures.ORDER_STATE_SCHEMA["properties"] as Map<*, *>) +
                    ("weight" to mapOf("type" to type)) + more.associateWith { mapOf("type" to "number") }
                ),
        ),
    )

    private fun sinksOf(manifest: Manifest, ddl: Ddl = Ddl.AUTO) =
        ClickHouseSinks(ClientStatements(client), manifest, ClickHouseSinkOptions(database = database, ddl = ddl))

    @Test
    fun `writers of two state schemas should keep the newer flat view, its lineage in its comment`(): Unit = runTest {
        // Finding X-15: during a rolling upgrade the old and the new instances replaced the view in turn.
        val newer = Manifest(
            contexts = SinkFixtures.MANIFEST.contexts,
            defs = mapOf(
                "OrderState" to SinkFixtures.ORDER_STATE_SCHEMA + (
                    "properties" to (SinkFixtures.ORDER_STATE_SCHEMA["properties"] as Map<*, *>) +
                        ("weight" to mapOf("type" to "number"))
                    ),
            ),
        )
        val old = sinks().sinkOf("shop", "order")
        old.write(listOf(recordOf(version = 1)))
        val new = ClickHouseSinks(ClientStatements(client), newer, ClickHouseSinkOptions(database = database))
            .sinkOf("shop", "order")
        new.write(listOf(recordOf(version = 2)))
        // An old instance restarts.
        sinks().sinkOf("shop", "order").write(listOf(recordOf(version = 3)))

        val statements = ClientStatements(client)
        val flatSnap = statements.snapshot(database, listOf("shop__order__state_flat", "absent"))
        flatSnap.columns("shop__order__state_flat").map { it.name }.assert().contains("weight")
        FlatLineage.of(flatSnap.comment("shop__order__state_flat")).fingerprints
            .assert().containsExactly(old.schema.flatFingerprint, new.schema.flatFingerprint)
        flatSnap.comment("absent").assert().isNull()
        count("shop__order__state_events").assert().isEqualTo(3)
    }

    @Test
    fun `history headers should strip remote_ip and user_agent by default and keep them when includeClientFacts is true`(): Unit =
        runTest {
            val headers = linkedMapOf(
                RequestFacts.APP_ID to "console",
                RequestFacts.REMOTE_IP to "203.0.113.9",
                RequestFacts.USER_AGENT to "shop-app/1.0",
                "X-Trace" to "trace-1",
            )
            sinks().sinkOf("shop", "order").write(
                listOf(recordOf(id = "order-default", version = 1, headers = headers)),
            )
            sinks(ClickHouseSinkOptions(database = database, includeClientFacts = true))
                .sinkOf("shop", "order")
                .write(listOf(recordOf(id = "order-audit", version = 1, headers = headers)))

            val defaultRow = row(
                "SELECT headers['app_id'] AS app_id, headers['X-Trace'] AS trace, " +
                    "mapContains(headers, 'remote_ip') AS has_ip, mapContains(headers, 'user_agent') AS has_ua " +
                    "FROM $database.shop__order__state_events WHERE aggregate_id = 'order-default'",
            )
            defaultRow.getString("app_id").assert().isEqualTo("console")
            defaultRow.getString("trace").assert().isEqualTo("trace-1")
            defaultRow.getInteger("has_ip").assert().isEqualTo(0)
            defaultRow.getInteger("has_ua").assert().isEqualTo(0)

            val auditRow = row(
                "SELECT headers['app_id'] AS app_id, headers['remote_ip'] AS ip, headers['user_agent'] AS ua, " +
                    "headers['X-Trace'] AS trace " +
                    "FROM $database.shop__order__state_events WHERE aggregate_id = 'order-audit'",
            )
            auditRow.getString("app_id").assert().isEqualTo("console")
            auditRow.getString("ip").assert().isEqualTo("203.0.113.9")
            auditRow.getString("ua").assert().isEqualTo("shop-app/1.0")
            auditRow.getString("trace").assert().isEqualTo("trace-1")
        }

    @Test
    fun `batched metadata snapshot resolves local and Distributed tables and skips steady-state DDLs (#10718)`(): Unit =
        runTest {
            val statements = ClientStatements(client)
            val sink = sinks().sinkOf("shop", "order")
            sink.prepare()

            // 1. Batched snapshot returns metadata for all expected objects + wow_catalog and omits absent names.
            val names = sink.schema.expected.map { it.name } + ClickHouseCatalog.TABLE + "absent_table"
            val snapshot = statements.snapshot(database, names)
            for (expected in sink.schema.expected) {
                snapshot.uuid(expected.name).assert().describedAs("uuid:${expected.name}").isNotBlank()
                ClickHouseSinkSchema.hasFormat(snapshot.comment(expected.name)).assert()
                    .describedAs("format:${expected.name}").isTrue()
                snapshot.columns(expected.name).assert().describedAs("columns:${expected.name}").isNotEmpty()
                if (expected.engine != null) {
                    snapshot.engine(expected.name).assert().describedAs("engine:${expected.name}").isNotNull()
                }
                if (expected.view != null) {
                    snapshot.view(expected.name).assert().describedAs("view:${expected.name}").isNotNull()
                }
            }
            snapshot.columns(ClickHouseCatalog.TABLE).map { it.name }.assert()
                .isEqualTo(ClickHouseCatalog.COLUMNS.map { it.name })
            snapshot.uuid("absent_table").assert().isNull()
            snapshot.comment("absent_table").assert().isNull()
            snapshot.columns("absent_table").assert().isEmpty()
            statements.snapshot(database, emptyList()).queried.assert().isEmpty()
            statements.snapshot("absent_wow_db_${databases.incrementAndGet()}", listOf("t")).comment("t").assert()
                .isNull()

            // 2. Distributed tables resolve local engines and definitions (present, omitted from names, and dangling).
            execute(
                "CREATE TABLE $database.dist_local (id String) ENGINE = ReplacingMergeTree() ORDER BY id",
            )
            execute(
                "CREATE TABLE $database.dist_front (id String) " +
                    "ENGINE = Distributed('default', $database, dist_local, sipHash64(id))",
            )
            execute(
                "CREATE TABLE $database.dist_dangling (id String) " +
                    "ENGINE = Distributed('default', $database, dist_missing_local)",
            )
            val distOnly = statements.snapshot(database, listOf("dist_front", "dist_dangling"))
            val expectedDist = checkNotNull(distOnly.engine("dist_front"))
            expectedDist.engine.assert().isEqualTo("ReplacingMergeTree")
            expectedDist.table.assert().isEqualTo("`$database`.`dist_local`")
            expectedDist.shardingKey.assert().isEqualTo("sipHash64(id)")
            distOnly.engine("dist_dangling").assert()
                .isEqualTo(ClickHouseEngine("Distributed", null, "", "", null, null, null, null))
            val distWithLocal = statements.snapshot(database, listOf("dist_front", "dist_local"))
            distWithLocal.engine("dist_front").assert().isEqualTo(expectedDist)

            // 3. Steady-state auto prepare executes zero DDLs and uses a single batched snapshot.
            var executedDdls = 0
            var snapshotCalls = 0
            val counting = object : ClickHouseStatements by statements {
                override suspend fun execute(sql: String) {
                    executedDdls++
                    statements.execute(sql)
                }

                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                    snapshotCalls++
                    return statements.snapshot(database, names)
                }
            }
            ClickHouseSinks(counting, SinkFixtures.MANIFEST, ClickHouseSinkOptions(database = database, ddl = Ddl.AUTO))
                .sinkOf("shop", "order")
                .prepare()
            snapshotCalls.assert().isEqualTo(1)
            executedDdls.assert().isEqualTo(0)
        }

    private fun count(table: String): Long = row("SELECT count() AS n FROM $database.$table").getLong("n")

    private fun row(sql: String) = client.queryAll(sql).single()

    companion object {
        private val databases = AtomicInteger()

        /** More months than ClickHouse's default bound of partitions for one insert, 100. */
        private const val MONTHS = 101

        /** A commit's events as first published, each at its place. */
        private val STORED_EVENTS = listOf(
            StateEventPayload.ofText("order_placed", 1, """{"total":12.30}"""),
            StateEventPayload.ofText("order_noted", 2, """{"note":"fast"}"""),
            StateEventPayload.ofText("order_audited", 1, """{"ok":true}"""),
        )

        /** The same commit's once the model retired the first event and raised the second's revision. */
        private val REMAINING_EVENTS = listOf(
            StateEventPayload.ofText("order_noted", 3, """{"text":"fast"}""", index = 1),
            StateEventPayload.ofText("order_audited", 1, """{"ok":true}""", index = 2),
        )

        private val container get() = WowContainers.clickHouse

        val client: Client by lazy {
            Client.Builder()
                .addEndpoint(container.httpUrl)
                .setUsername(container.username)
                .setPassword(container.password)
                .build()
        }

        fun execute(sql: String) {
            client.execute(sql).get(1, TimeUnit.MINUTES).close()
        }
    }
}
