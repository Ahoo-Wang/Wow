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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessStamp
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.io.OutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ClickHouseSinkTest {
    private val statements = RecordingStatements()

    private fun sinks(options: ClickHouseSinkOptions = ClickHouseSinkOptions()) =
        ClickHouseSinks(statements, SinkFixtures.MANIFEST, options)

    @Test
    fun `auto should create the tables once, then insert each record deduplicated by its id`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        statements.create(sink.schema)
        sink.write(listOf(recordOf(version = 1)))
        sink.write(listOf(recordOf(version = 2)))
        sink.write(emptyList())
        statements.executed.assert().isEqualTo(
            listOf(ClickHouseCatalog.ddl("default")) + sink.schema.ddl +
                sink.schema.flatView(FlatLineage(listOf(sink.schema.flatFingerprint))),
        )
        statements.inserts.map { it.first }.assert().containsOnly("`default`.`shop__order__state_events`")
        statements.inserts.map { it.third }.assert()
            .containsExactly("shop.order/tenant-1/order-1@1", "shop.order/tenant-1/order-1@2")
        statements.inserts.first().second.assert().isEqualTo(
            ClickHouseRows.bodyOf(listOf(recordOf())).toString(Charsets.UTF_8)
        )
        sink.toString().assert()
            .isEqualTo("ClickHouseSink(default.shop__order__state_events, wow.clickhouse.sink.insert-interval=1s)")
        // Paced: its subscription starts an insert no sooner than a second after the last one started.
        sink.minWriteInterval.assert().isEqualTo(1.seconds)
        sinks(ClickHouseSinkOptions(insertInterval = Duration.ZERO)).sinkOf("shop", "order").minWriteInterval
            .assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `a batch should be split by the batch size, each part deduplicated by a digest of its ids`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 2)).sinkOf("shop", "order")
        val records = (1..5).map { recordOf(version = it) }
        sink.write(records)
        sink.write(records)
        statements.executed.assert().isEmpty()
        statements.inserts.size.assert().isEqualTo(6)
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(2, 2, 1, 2, 2, 1)
        val tokens = statements.inserts.map { it.third }
        tokens.take(3).assert().isEqualTo(tokens.drop(3))
        tokens[0].assert().startsWith("batch:").hasSize("batch:".length + 64)
        tokens[2].assert().isEqualTo("shop.order/tenant-1/order-1@5")
        ClickHouseSink.tokenOf(records.take(2)).assert().isNotEqualTo(ClickHouseSink.tokenOf(records.drop(1).take(2)))
    }

    @Test
    fun `a write should be one insert at a time, of the batch the subscription hands it`(): Unit = runTest {
        // Finding A2-10: one INSERT per commit, three parts each with the views, overran ClickHouse's merges. The sink
        // subscription hands the sink its batches (Sink.maxBatch), of at most the batch size.
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 3)).sinkOf("shop", "order")
        sink.maxBatch.assert().isEqualTo(3)
        val gate = CompletableDeferred<Unit>().also { statements.gate = it }
        val first = async { sink.write((1..3).map { recordOf(version = it) }) }
        statements.waiting.await()
        val second = async { sink.write((4..5).map { recordOf(version = it) }) }
        testScheduler.runCurrent()
        // The second waits for the first insert to end.
        statements.inserts.assert().isEmpty()
        statements.gate = null
        gate.complete(Unit)
        listOf(first, second).awaitAll()
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(3, 2)
        statements.inserts[0].third.assert().startsWith("batch:")
        // More than the batch size, which the subscription never hands it, is cut into inserts of the batch size.
        sink.write((6..9).map { recordOf(version = it) })
        statements.inserts.drop(2).map { it.second.trimEnd().lines().size }.assert().containsExactly(3, 1)
    }

    @Test
    fun `a failed insert should fail its write, and the next writes go on`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE)).sinkOf("shop", "order")
        val gate = CompletableDeferred<Unit>().also { statements.gate = it }
        val first = async { runCatching { sink.write(listOf(recordOf(version = 1))) } }
        statements.waiting.await()
        val queued = (2..3).map { version -> async { runCatching { sink.write(listOf(recordOf(version = version))) } } }
        testScheduler.runCurrent()
        statements.failInsert = IllegalStateException("down")
        gate.complete(Unit)
        (listOf(first) + queued).awaitAll().forEach { it.exceptionOrNull()?.message.assert().isEqualTo("down") }
        statements.failInsert = null
        sink.write(listOf(recordOf(version = 4)))
        statements.inserts.size.assert().isEqualTo(1)
    }

    /** A server that takes each insert of records once [gate] opens, and counts those it has in hand. */
    private class GatedStatements(private val server: RecordingStatements = RecordingStatements()) :
        ClickHouseStatements by server {
        val gate = CompletableDeferred<Unit>()
        var active = 0
        var most = 0
        val inserted: List<String> get() = server.inserts.map { it.first }

        fun failWith(failure: Throwable?) {
            server.failInsert = failure
        }

        override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
            if (table.endsWith("`${ClickHouseCatalog.TABLE}`")) return server.insert(table, token, write)
            most = maxOf(most, ++active)
            try {
                gate.await()
                server.insert(table, token, write)
            } finally {
                active--
            }
        }
    }

    /** The Sinks of two aggregate types over [server], at most [maxConcurrentInserts] inserting at once. */
    private fun twoSinks(server: GatedStatements, maxConcurrentInserts: Int): List<ClickHouseSink> {
        val names = listOf("order", "refund")
        val aggregates = names.map { AggregateManifest(it, state = StateManifest("#/\$defs/OrderState")) }
        val manifest = Manifest(
            contexts = listOf(ContextManifest("shop", aggregates = aggregates)),
            defs = SinkFixtures.MANIFEST.defs,
        )
        val options = ClickHouseSinkOptions(ddl = Ddl.NONE, maxConcurrentInserts = maxConcurrentInserts)
        val sinks = ClickHouseSinks(server, manifest, options)
        return names.map { sinks.sinkOf("shop", it) }
    }

    @Test
    fun `without a bound the Sinks of two aggregate types should insert at once`(): Unit = runTest {
        val server = GatedStatements()
        val writes = twoSinks(server, ClickHouseSinkOptions.DEFAULT_MAX_CONCURRENT_INSERTS).map {
            async { it.write(listOf(recordOf(type = it.schema.type))) }
        }
        testScheduler.runCurrent()
        server.active.assert().isEqualTo(2)
        server.gate.complete(Unit)
        writes.awaitAll()
        server.inserted.assert().hasSize(2)
    }

    @Test
    fun `a bound of one should have the Sinks of two aggregate types insert in turn`(): Unit = runTest {
        val server = GatedStatements()
        val writes = twoSinks(server, maxConcurrentInserts = 1).map {
            async { it.write((1..2).map { version -> recordOf(version = version, type = it.schema.type) }) }
        }
        testScheduler.runCurrent()
        server.active.assert().isEqualTo(1)
        server.inserted.assert().isEmpty()
        server.gate.complete(Unit)
        writes.awaitAll()
        server.most.assert().isEqualTo(1)
        server.inserted.assert().containsExactlyInAnyOrder(
            "`default`.`shop__order__state_events`",
            "`default`.`shop__refund__state_events`",
        )
    }

    @Test
    fun `a failed insert should give its turn to the next`(): Unit = runTest {
        val server = GatedStatements().also { it.gate.complete(Unit) }
        val (orders, refunds) = twoSinks(server, maxConcurrentInserts = 1)
        server.failWith(IllegalStateException("down"))
        runCatching { orders.write(listOf(recordOf())) }.exceptionOrNull()?.message.assert().isEqualTo("down")
        server.failWith(null)
        refunds.write(listOf(recordOf(type = refunds.schema.type)))
        orders.write(listOf(recordOf()))
        server.inserted.assert().hasSize(2)
        server.most.assert().isEqualTo(1)
    }

    @Test
    fun `without the history the sink should insert into the current state`(): Unit = runTest {
        val options = ClickHouseSinkOptions(
            ddl = Ddl.NONE,
            aggregates = mapOf(ORDER to AggregateSinkOptions(history = false)),
        )
        sinks(options).sinkOf("shop", "order").write(listOf(recordOf()))
        val (table, body) = statements.inserts.single()
        table.assert().isEqualTo("`default`.`shop__order__state`")
        // The current state's own columns: no events and no headers.
        body.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(recordOf()), history = false).toString(Charsets.UTF_8))
    }

    @Test
    fun `validate should create nothing and pass over the expected tables`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(database = "analytics", ddl = Ddl.VALIDATE)).sinkOf("shop", "order")
        statements.create(sink.schema)
        sink.write(listOf(recordOf()))
        statements.executed.assert().isEmpty()
        statements.inserts.size.assert().isEqualTo(1)
    }

    @Test
    fun `validate should name what is missing or different and write nothing`(): Unit = runTest {
        var now = 0L
        val schema = sinks(ClickHouseSinkOptions(ddl = Ddl.VALIDATE)).schemaOf(ORDER)
        val sink = ClickHouseSink(schema, statements, Ddl.VALIDATE, clock = { now })
        statements.create(sink.schema)
        statements.tables.remove("default.shop__order__events_mv")
        statements.tables.remove("default.shop__order__events")
        statements.tables["default.shop__order__state"] = listOf(ClickHouseColumn("id", "String"))
        val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert()
            .contains("shop__order__events does not exist")
            .contains("shop__order__events_mv does not exist")
            .contains("shop__order__state has no tenant_id String; no aggregate_id String;")
        statements.inserts.assert().isEmpty()
        // Once the tables are there and the refusal backoff window passes, the next write prepares again and succeeds.
        statements.create(sink.schema)
        now += RefusalBackoff.DEFAULT_INITIAL.inWholeMilliseconds
        sink.write(listOf(recordOf()))
        statements.inserts.size.assert().isEqualTo(1)
    }

    @Test
    fun `a table whose comment does not say the format is refused, and never altered`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.VALIDATE)).sinkOf("shop", "order")
        statements.create(sink.schema)
        statements.comments["default.shop__order__state"] = ""
        statements.comments["default.shop__order__events"] = "wow-sink-format:2"
        statements.comments["default.shop__order__state_mv"] = "an operator's note"
        val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert()
            .contains("The ClickHouse tables of shop.order in default are not the Sink's")
            .contains("shop__order__state is not of format 1")
            .contains("shop__order__events is not of format 1")
            .contains("shop__order__state_mv is not of format 1")
            .doesNotContain("shop__order__state_events is not")
            .contains("raise the Sink's generation (wow.clickhouse.sink.generation")
        statements.executed.assert().isEmpty()
        statements.inserts.assert().isEmpty()
    }

    @Test
    fun `auto creates what is missing with the format, and refuses an existing table without it`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        statements.create(sink.schema)
        statements.comments["default.shop__order__state_events"] = ""
        val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
        error!!.message.assert().contains("shop__order__state_events is not of format 1")
        // CREATE … IF NOT EXISTS leaves the existing table as it is: nothing but the creations ran.
        statements.executed.all { it.startsWith("CREATE ") }.assert().isTrue()
        statements.inserts.assert().isEmpty()
    }

    @Test
    fun `auto should add the computed columns the current state lacks, before the flat view selects them`(): Unit =
        runTest {
            val sink = sinks().sinkOf("shop", "order")
            statements.create(sink.schema)
            // A _state created before the state schema had its properties: its stored columns alone.
            statements.tables["default.shop__order__state"] = ClickHouseSinkSchema.STATE_COLUMNS
            val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
            val alters = sink.schema.addColumns(sink.schema.computed)
            statements.executed.filter { it.startsWith("ALTER") }.assert().isEqualTo(alters)
            statements.executed.indexOf(alters.last()).assert()
                .isLessThan(statements.executed.indexOfFirst { it.startsWith("CREATE OR REPLACE VIEW") })
            // The recording server added nothing, so the check after it still finds them missing.
            val lacking = "shop__order__state lacks replacing_order, access_owner, access_space, status, note, quantity"
            error!!.message.assert().contains(lacking)
        }

    @Test
    fun `validate should name the computed columns missing, with the statements that add them`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.VALIDATE)).sinkOf("shop", "order")
        statements.create(sink.schema)
        statements.tables["default.shop__order__state"] = statements.tables.getValue("default.shop__order__state")
            .filterNot { it.name == "total" }
        val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
        val total = sink.schema.computed.single { it.name == "total" }
        error!!.message.assert().contains(
            "shop__order__state lacks total, which a Sink with ddl=auto adds: " +
                sink.schema.addColumns(listOf(total)).single(),
        )
        statements.executed.assert().isEmpty()
    }

    @Test
    fun `a computed column of another definition should be refused, and nothing added`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        statements.create(sink.schema)
        statements.tables["default.shop__order__state"] = statements.tables.getValue("default.shop__order__state")
            .map { if (it.name == "total") ClickHouseColumn("total", "Float64", "wow:0123456789abcdef") else it }
            .filterNot { it.name == "paid" }
        val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
        error!!.message.assert().contains("shop__order__state has total Float64 (wow:0123456789abcdef)")
            .contains("raise the Sink's generation (wow.clickhouse.sink.generation")
        statements.executed.none { it.startsWith("ALTER") }.assert().isTrue()
        statements.inserts.assert().isEmpty()
    }

    @Test
    fun `a failed insert should fail the write`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE)).sinkOf("shop", "order")
        statements.failInsert = IllegalStateException("down")
        runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()?.message.assert().isEqualTo("down")
    }

    @Test
    fun `the sinks should take each aggregate's schema and options from the Manifest`() {
        val options = ClickHouseSinkOptions(
            database = "analytics",
            deduplicationWindow = 10,
            aggregates = mapOf(ORDER to AggregateSinkOptions(historyTtl = 7.days)),
        )
        val sinks = sinks(options)
        val schema = sinks.schemaOf(ORDER)
        schema.database.assert().isEqualTo("analytics")
        schema.aggregate.historyTtl.assert().isEqualTo(7.days)
        schema.flatColumns.map { it.name }.assert().contains("total", "state_version")
        schema.ddl.first().assert().contains("non_replicated_deduplication_window = 10")
        sinks.options.assert().isSameAs(options)
        sinks.toString().assert().isEqualTo("ClickHouseSinks(analytics)")
        assertThrows<IllegalArgumentException> { sinks.sinkOf("shop", "cart") }
        assertThrows<IllegalArgumentException> { sinks.schemaOf(AggregateType("billing", "order")) }
        ClickHouseSinks.PROCESSOR.assert().isEqualTo("wow.clickhouse-sink")
    }

    @Test
    fun `a batch should be split by maxBatchBytes before batchSize on wide rows`(): Unit = runTest {
        val wide = """{"status":"CREATED","note":"${"x".repeat(400)}","quantity":1}"""
        val records = (1..4).map { recordOf(version = it, state = wide) }
        val twoRowsBytes = (ClickHouseRows.rowBytes(records[0]) + ClickHouseRows.rowBytes(records[1])).toInt()
        val sink = sinks(
            ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 100, maxBatchBytes = twoRowsBytes),
        ).sinkOf("shop", "order")
        sink.write(records)
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(2, 2)
        statements.inserts.forEach { (_, body, token) ->
            body.toByteArray(Charsets.UTF_8).size.assert().isLessThanOrEqualTo(twoRowsBytes)
            token.assert().startsWith("batch:")
        }
        // One byte below two rows forces every row into its own insert.
        statements.inserts.clear()
        val tighter = sinks(
            ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 100, maxBatchBytes = twoRowsBytes - 1),
        ).sinkOf("shop", "order")
        tighter.write(records.take(2))
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(1, 1)
        statements.inserts.map { it.third }.assert()
            .containsExactly("shop.order/tenant-1/order-1@1", "shop.order/tenant-1/order-1@2")
    }

    @Test
    fun `an oversized single row should flush buffered rows first and insert on its own`(): Unit = runTest {
        val small = """{"status":"CREATED","note":"s","quantity":1}"""
        val huge = """{"status":"CREATED","note":"${"w".repeat(2000)}","quantity":1}"""
        val r1 = recordOf(version = 1, state = small)
        val r2 = recordOf(version = 2, state = small)
        val r3 = recordOf(version = 3, state = huge)
        val r4 = recordOf(version = 4, state = small)
        val r5 = recordOf(version = 5, state = small)
        val limit = (ClickHouseRows.rowBytes(r1) + ClickHouseRows.rowBytes(r2)).toInt()
        ClickHouseRows.rowBytes(r3).assert().isGreaterThan(limit.toLong())
        val sink = sinks(
            ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 100, maxBatchBytes = limit),
        ).sinkOf("shop", "order")
        sink.write(listOf(r1, r2, r3, r4, r5))
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(2, 1, 2)
        statements.inserts[1].third.assert().isEqualTo(r3.id)
        statements.inserts[1].second.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r3)).toString(Charsets.UTF_8))

        // Consecutive oversized rows and a lone oversized row each flush cleanly without loss.
        statements.inserts.clear()
        val r6 = recordOf(version = 6, state = huge)
        sink.write(listOf(r3, r6))
        sink.write(listOf(r3))
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(1, 1, 1)
        statements.inserts.map { it.third }.assert().containsExactly(r3.id, r6.id, r3.id)
    }

    @Test
    fun `batchSize 1 should insert each record on its own`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 1)).sinkOf("shop", "order")
        sink.write((1..3).map { recordOf(version = it) })
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(1, 1, 1)
        statements.inserts.map { it.third }.assert().containsExactly(
            "shop.order/tenant-1/order-1@1",
            "shop.order/tenant-1/order-1@2",
            "shop.order/tenant-1/order-1@3",
        )
    }

    @Test
    fun `options should refuse what cannot be kept`() {
        assertThrows<IllegalArgumentException> { AggregateSinkOptions(history = false, historyTtl = 1.days) }
        assertThrows<IllegalArgumentException> { AggregateSinkOptions(historyTtl = 10.milliseconds) }
        assertThrows<IllegalArgumentException> { ClickHouseSinkOptions(database = " ") }
        assertThrows<IllegalArgumentException> { ClickHouseSinkOptions(batchSize = 0) }
        assertThrows<IllegalArgumentException> { ClickHouseSinkOptions(maxBatchBytes = 0) }
        assertThrows<IllegalArgumentException> { ClickHouseSinkOptions(maxBatchBytes = -1) }
        assertThrows<IllegalArgumentException> { ClickHouseSinkOptions(deduplicationWindow = 0) }
        assertThrows<IllegalArgumentException> { ClickHouseSinkOptions(insertInterval = (-1).seconds) }
        assertThrows<IllegalArgumentException> {
            ClickHouseSink(sinks().schemaOf(ORDER), statements, Ddl.NONE, insertInterval = (-1).seconds)
        }
        assertThrows<IllegalArgumentException> {
            ClickHouseSink(sinks().schemaOf(ORDER), statements, Ddl.NONE, batchSize = 0)
        }
        assertThrows<IllegalArgumentException> {
            ClickHouseSink(sinks().schemaOf(ORDER), statements, Ddl.NONE, maxBatchBytes = 0)
        }
        ClickHouseSinkOptions().aggregate(ORDER).assert().isEqualTo(AggregateSinkOptions())
    }

    @Test
    fun `sink should strip remote_ip and user_agent headers by default and retain them when opted in`(): Unit = runTest {
        val headers = linkedMapOf(
            RequestFacts.APP_ID to "console",
            RequestFacts.REMOTE_IP to "203.0.113.9",
            RequestFacts.USER_AGENT to "shop-app/1.0",
            "X-Trace" to "t-1",
        )
        val record = recordOf(headers = headers)
        val defaultSink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE)).sinkOf("shop", "order")
        defaultSink.write(listOf(record))
        statements.inserts.single().second.assert()
            .contains(""""headers":{"app_id":"console","X-Trace":"t-1"}""")
            .doesNotContain("remote_ip", "203.0.113.9", "user_agent", "shop-app/1.0")

        statements.inserts.clear()
        val auditSink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, includeClientFacts = true)).sinkOf("shop", "order")
        auditSink.write(listOf(record))
        statements.inserts.single().second.assert().contains(
            """"headers":{"app_id":"console","remote_ip":"203.0.113.9","user_agent":"shop-app/1.0","X-Trace":"t-1"}""",
        )

        // Byte-budget batching uses the same includeClientFacts flag so retained client facts never overflow maxBatchBytes.
        val wideFacts = linkedMapOf(
            RequestFacts.APP_ID to "console",
            RequestFacts.REMOTE_IP to "203.0.113.9",
            RequestFacts.USER_AGENT to "u".repeat(300),
        )
        val r1 = recordOf(version = 1, headers = wideFacts)
        val r2 = recordOf(version = 2, headers = wideFacts)
        val strippedTwoRowsBytes = (ClickHouseRows.rowBytes(r1) + ClickHouseRows.rowBytes(r2)).toInt()
        statements.inserts.clear()
        sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, maxBatchBytes = strippedTwoRowsBytes))
            .sinkOf("shop", "order")
            .write(listOf(r1, r2))
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(2)

        statements.inserts.clear()
        sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, maxBatchBytes = strippedTwoRowsBytes, includeClientFacts = true))
            .sinkOf("shop", "order")
            .write(listOf(r1, r2))
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(1, 1)
    }

    @Test
    fun `multi-record write should encode each row once and match bodyOf byte-for-byte across splits`(): Unit = runTest {
        val headerReads = IntArray(4)
        fun countedRecord(index: Int, state: String): me.ahoo.wow.spi.state.StateEventRecord {
            val delegate = linkedMapOf("app" to "web")
            val countedHeaders = object : AbstractMap<String, String>() {
                override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
                    get() {
                        headerReads[index]++
                        return delegate.entries
                    }
            }
            return recordOf(version = index + 1, state = state, headers = countedHeaders)
        }
        val small = """{"status":"CREATED","note":"ok","quantity":1}"""
        val big = """{"status":"CREATED","note":"${"x".repeat(400)}","quantity":2}"""
        val records = listOf(
            countedRecord(0, small),
            countedRecord(1, small),
            countedRecord(2, big),
            countedRecord(3, small),
        )
        val limit = (ClickHouseRows.rowBytes(records[0]) + ClickHouseRows.rowBytes(records[1])).toInt()
        headerReads.fill(0)
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 10, maxBatchBytes = limit))
            .sinkOf("shop", "order")
        sink.write(records)

        // Each record in the multi-record batch is serialized exactly once.
        headerReads.toList().assert().containsExactly(1, 1, 1, 1)
        // Byte-bounded chunks flush [0, 1], then oversized [2] alone, then [3].
        statements.inserts.size.assert().isEqualTo(3)
        statements.inserts[0].second.assert()
            .isEqualTo(ClickHouseRows.bodyOf(records.subList(0, 2)).toString(Charsets.UTF_8))
        statements.inserts[1].second.assert()
            .isEqualTo(ClickHouseRows.bodyOf(listOf(records[2])).toString(Charsets.UTF_8))
        statements.inserts[2].second.assert()
            .isEqualTo(ClickHouseRows.bodyOf(listOf(records[3])).toString(Charsets.UTF_8))
        statements.inserts[0].third.assert().isEqualTo(ClickHouseSink.tokenOf(records.subList(0, 2)))
        statements.inserts[1].third.assert().isEqualTo(records[2].id)
        statements.inserts[2].third.assert().isEqualTo(records[3].id)
    }

    @Test
    fun `none should refuse tables and views of another format for write and stampAll without writing wow_catalog`(): Unit =
        runTest {
            var formatSnapshots = 0
            var failSnapshot = false
            lateinit var expectedNames: Set<String>
            val tracked = object : ClickHouseStatements by statements {
                override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
                    if (failSnapshot) throw IOException("snapshot read failed")
                    if (names.toSet() == expectedNames) formatSnapshots++
                    return statements.snapshot(database, names)
                }
            }
            val sink = ClickHouseSinks(tracked, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.NONE))
                .sinkOf("shop", "order")
            expectedNames = sink.schema.expected.mapTo(HashSet()) { it.name }
            statements.create(sink.schema)
            statements.comments["default.shop__order__state"] = "wow-sink-format:2"
            statements.comments["default.shop__order__state_flat"] = "wow-sink-format:2 wow-sink-flat:abc"
            val stamp = AccessStamp(AggregateRef(ORDER, "t1", "order-1"), mapOf("region" to "eu"), 1, 1, 1, 2)

            val writeError = assertThrows<IllegalStateException> { sink.write(listOf(recordOf())) }
            writeError.message.assert()
                .contains("shop__order__state (format 2)")
                .contains("shop__order__state_flat (format 2)")
                .contains("format 1")
                .doesNotContain("drop them")
            val stampError = assertThrows<IllegalStateException> { sink.stampAll(listOf(stamp)) }
            stampError.message.assert()
                .contains("shop__order__state (format 2)")
                .contains("shop__order__state_flat (format 2)")
            statements.inserts.assert().isEmpty()
            statements.catalog.assert().isEmpty()

            // A failed comment read also fails the write and is not cached.
            failSnapshot = true
            assertThrows<IOException> { sink.write(listOf(recordOf())) }
            statements.inserts.assert().isEmpty()
            statements.catalog.assert().isEmpty()
            failSnapshot = false

            // Fixing the comments (leaving _events without any format comment) lets write and stampAll proceed once.
            statements.comments["default.shop__order__state"] = ClickHouseSinkSchema.FORMAT_COMMENT
            statements.comments["default.shop__order__state_flat"] =
                "${ClickHouseSinkSchema.FORMAT_COMMENT} wow-sink-flat:abc"
            statements.comments["default.shop__order__events"] = "operator note"
            sink.write(listOf(recordOf()))
            val readsAfterFirstSuccess = formatSnapshots
            readsAfterFirstSuccess.assert().isGreaterThan(0)
            statements.catalog.assert().isNotEmpty()
            statements.inserts.any { it.first.endsWith(".`shop__order__state_events`") }.assert().isTrue()

            // Subsequent write and stampAll do not re-read comments.
            sink.write(listOf(recordOf(version = 2)))
            sink.stampAll(listOf(stamp))
            formatSnapshots.assert().isEqualTo(readsAfterFirstSuccess)
        }

    @Test
    fun `resolveEngine carries shardingKey and falls back to unresolved Distributed for missing or macro targets`(): Unit =
        runTest {
            val local = ClientStatements.TableRow(
                engine = "ReplacingMergeTree",
                engineFull = "ReplacingMergeTree(version)",
                sortingKey = "tenant_id, aggregate_id",
                partitionKey = "toYYYYMM(commit_time)",
            )
            val dist = ClientStatements.TableRow(
                engine = "Distributed",
                engineFull = "Distributed('default', 'db', 'state_local', sipHash64(tenant_id, aggregate_id))",
                sortingKey = "",
                partitionKey = "",
            )
            ClientStatements.resolveEngine("db", local) { _, _ -> null }.assert().isEqualTo(local.engine())
            ClientStatements.resolveEngine("db", dist) { db, name ->
                if (db == "db" && name == "state_local") local else null
            }.assert().isEqualTo(
                local.engine().copy(
                    table = "`db`.`state_local`",
                    cluster = "'default'",
                    shardingKey = "sipHash64(tenant_id, aggregate_id)",
                ),
            )
            ClientStatements.resolveEngine("db", dist) { _, _ -> null }.assert().isEqualTo(
                ClickHouseEngine("Distributed", null, "", "", null, null, null, "sipHash64(tenant_id, aggregate_id)"),
            )
            val macroTarget = ClientStatements.TableRow(
                engine = "Distributed",
                engineFull = "Distributed('default', '{database}', 'state_local', sipHash64(tenant_id))",
                sortingKey = "",
                partitionKey = "",
            )
            ClientStatements.resolveEngine("db", macroTarget) { _, _ -> local }.assert().isEqualTo(
                ClickHouseEngine("Distributed", null, "", "", null, null, null, "sipHash64(tenant_id)"),
            )
        }
}
