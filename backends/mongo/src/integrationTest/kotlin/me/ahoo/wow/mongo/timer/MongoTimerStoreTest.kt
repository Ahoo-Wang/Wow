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

package me.ahoo.wow.mongo.timer

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.losingFirstMongoWrite
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStore
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.tck.timer.TimerStoreSpec
import org.bson.BsonDocument
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class MongoTimerStoreTest : TimerStoreSpec() {
    /** A context of each test's own: the due read takes every aggregate type of the context. */
    override val context: String = MongoLogFixture.newContext("timer")

    override fun createStore(): TimerStore = store(context)

    override fun losingAnswer(lost: () -> Unit): TimerStore {
        createStore()
        return MongoTimerStore(
            losingFirstMongoWrite("wow_timer__", lost),
            MongoLogFixture.DATABASE,
            context,
            logPartitions,
        )
    }

    @Test
    fun `creating the schema twice is harmless`() {
        store("timer-twice")
        store("timer-twice")
    }

    @Test
    fun `a collection recorded in another format is refused`(): Unit = runBlocking {
        val ref = AggregateType(context, "order").ref("t", "o-1")
        store(context).put(timer(ref))
        MongoLogFixture.bumpFormat(store(context).collectionName("order"))
        assertThrownBy<IllegalStateException> { runBlocking { store(context).find(ref, "k") } }
    }

    @Test
    fun `each type's collection is named after its context and type`() {
        store("Shop.Orders").collectionName("Line.Item").assert().isEqualTo("wow_timer__shop_orders__line_item")
    }

    @Test
    fun `an owner that looks like a field path is stored as it is, and one of another context is refused`(): Unit =
        runBlocking {
            val ref = AggregateType(context, "\$order").ref("\$t.x", "\$id-${System.nanoTime()}")
            val timer = timer(ref)
            store(context).put(timer).assert().isTrue()
            store(context).find(ref, "k")?.owner.assert().isEqualTo(ref)
            val elsewhere = AggregateType("elsewhere", "order").ref("t", "o-1")
            assertThrownBy<IllegalArgumentException> { runBlocking { store(context).put(timer(elsewhere)) } }
        }

    @Test
    fun `a timer outside its owner's partition is refused`() {
        val ref = AggregateType(context, "order").ref("t", "o-1")
        val timer = timer(ref)
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store(context).put(timer.copyWith(partition = (timer.partition + 1) % logPartitions)) }
        }
    }

    @Test
    fun `a timer whose command is beyond the document size limit is refused as a value`() {
        // A command's body as JSON text, whose escapes may take six times what the log's BSON takes of the same event.
        val timer = timer(AggregateType(context, "order").ref("t", "o-1"))
            .copyWith(body = """{"note":"${"x".repeat(OVERSIZED_BYTES)}"}""")
        assertThrownBy<StorageRefusedException> { runBlocking { store(context).put(timer) } }
    }

    @Test
    fun `the due read takes each type's collection over its partial index with no blocking sort`(): Unit = runBlocking {
        // Each collection is read directly over its partial index timer_due in index order, with zero $unionWith and
        // zero blocking SORT (scanAndOrder), for both multi-partition and single-partition queries: each find as the
        // store sends it, explained, on every shard of a sharded cluster too.
        val types = listOf("order", "invoice", "shipment")
        val store = store(context, CHUNKED_PARTITIONS)
        types.forEach { store.put(timer(AggregateType(context, it).ref("t", "$it-1"), CHUNKED_PARTITIONS)) }
        listOf((0 until CHUNKED_PARTITIONS).toSet(), setOf(0)).forEach { partitions ->
            val finds = dueFinds(partitions)
            finds.map { it.getString("find").value }.assert()
                .containsExactlyInAnyOrderElementsOf(types.map(store::collectionName))
            finds.forEach { assertIndexedWithoutSort(explained(it)) }
        }
    }

    @Test
    fun `six collections across 64 partitions execute zero scanAndOrder and examine zero docs when idle`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "A mongos has no profiler.")
            val databaseName = "wow_v10_timer_plan_${UUID.randomUUID().toString().replace('-', '_')}"
            val database = MongoLogFixture.client.getDatabase(databaseName)
            try {
                val store = MongoTimerStore(MongoLogFixture.client, databaseName, context, CHUNKED_PARTITIONS)
                    .also { it.createSchema() }
                val types = (1..6).map { "svc$it" }
                types.forEach {
                    val ref = AggregateType(context, it).ref("t", "$it-1")
                    store.put(timer(ref, CHUNKED_PARTITIONS, dueAt = 10_000L))
                    // Cancel so the document leaves the partial timer_due index (steady-state idle collection).
                    store.cancel(ref, "k", 2).assert().isTrue()
                }
                // Keep one future pending timer in svc1 to verify future timers still examine zero documents.
                val futureRef = AggregateType(context, "svc1").ref("t", "future-1")
                store.put(timer(futureRef, CHUNKED_PARTITIONS, dueAt = 10_000L))
                val collectionNames = types.mapTo(HashSet(), store::collectionName)
                val all = (0 until CHUNKED_PARTITIONS).toSet()
                // Warm registry cache so the profiled poll reflects steady-state empty polling.
                store.due(all, until = 0L, perPartition = 1_000).assert().isEmpty()

                database.runCommand(Document("profile", 2))
                store.due(all, until = 0L, perPartition = 1_000).assert().isEmpty()
                // A node of one partition reads it by its own filter: the one the future timer is in.
                val one = setOf(Partitioner.partitionOf(futureRef, CHUNKED_PARTITIONS))
                store.due(one, until = 0L, perPartition = 1_000).assert().isEmpty()
                val profiled = database.getCollection("system.profile")
                    .find(Filters.eq("op", "query"))
                    .toList()
                    .filter { it.getString("ns").substringAfter('.') in collectionNames }
                profiled.size.assert().isEqualTo(2 * types.size)
                profiled.forEach { entry ->
                    entry.getString("planSummary").assert()
                        .contains("IXSCAN { partition: 1, due_at: 1, timer_id: 1 }")
                        .doesNotContain("SORT ")
                        .doesNotContain("COLLSCAN")
                    entry.getBoolean("hasSortStage", false).assert().isFalse()
                    entry.getInteger("docsExamined").assert().isZero()
                    val coll = entry.getString("ns").substringAfter('.')
                    if (coll == store.collectionName("svc1")) {
                        entry.getInteger("keysExamined").assert().isLessThanOrEqualTo(1)
                    } else {
                        entry.getInteger("keysExamined").assert().isZero()
                    }
                }
            } finally {
                database.runCommand(Document("profile", 0))
                database.drop()
            }
        }

    @Test
    fun `the due read issues lightweight per-collection finds with zero unionWith aggregations`(): Unit = runBlocking {
        val commands = ConcurrentLinkedQueue<String>()
        MongoClients.create(
            MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                .addCommandListener(
                    object : CommandListener {
                        override fun commandStarted(event: CommandStartedEvent) {
                            commands += event.commandName
                        }
                    },
                )
                .build(),
        ).use { client ->
            val store = MongoTimerStore(client, MongoLogFixture.DATABASE, context, CHUNKED_PARTITIONS)
                .also { it.createSchema() }
            val types = listOf("order", "invoice", "shipment")
            types.forEach { store.put(timer(AggregateType(context, it).ref("t", "$it-1"), CHUNKED_PARTITIONS)) }

            commands.clear()
            val all = (0 until CHUNKED_PARTITIONS).toSet()
            // Empty due read (until = 0): 1 tiny registry find + 1 tiny find per known collection, zero aggregate.
            store.due(all, until = 0L, perPartition = 1_000).assert().isEmpty()
            val sent = commands.filter { it !in MONITORING }
            sent.assert().containsOnly("find")
            // First due() call calls register() (1 find on registry) + 3 finds on timer collections = 4 finds.
            sent.size.assert().isEqualTo(1 + types.size)

            commands.clear()
            // Subsequent due() call: 1 unseen registry find + 3 timer finds, still zero aggregate.
            val due = store.due(all, until = Long.MAX_VALUE, perPartition = 1_000)
            due.size.assert().isEqualTo(types.size)
            val second = commands.filter { it !in MONITORING }
            second.assert().containsOnly("find")
            second.size.assert().isEqualTo(1 + types.size)
        }
    }

    @Test
    fun `a saturated hot partition never starves other partitions and preserves exact perPartition order`(): Unit =
        runBlocking {
            val store = store(context, CHUNKED_PARTITIONS)
            val type = AggregateType(context, "order")
            // Partition 0 has 10 due timers, partition 1 has 3, partition 2 has 3. With perPartition = 2 and
            // partitions = {0, 1, 2}, probeLimit = min(3 * 2, 1000) = 6:
            //   probe 1 ([0, 1, 2], limit 6) saturates entirely in partition 0 (lastComplete = true -> keeps first 2),
            //   probe 2 ([1, 2], limit 4) reads 3 from partition 1 + 1 from partition 2 (lastComplete = false ->
            //     keeps first 2 of partition 1 and re-reads partition 2 completely),
            //   probe 3 ([2], limit 2) reads the first 2 of partition 2.
            val p0 = refsIn(type, 0, 10)
            val p1 = refsIn(type, 1, 3)
            val p2 = refsIn(type, 2, 3)
            p0.forEachIndexed { idx, ref ->
                store.put(timer(ref, CHUNKED_PARTITIONS, dueAt = 10L + idx, id = "p0-$idx"))
            }
            p1.forEachIndexed { idx, ref ->
                store.put(timer(ref, CHUNKED_PARTITIONS, dueAt = 20L + idx, id = "p1-$idx"))
            }
            p2.forEachIndexed { idx, ref ->
                store.put(timer(ref, CHUNKED_PARTITIONS, dueAt = 5L + idx, id = "p2-$idx"))
            }

            val due = store.due(setOf(0, 1, 2), until = Long.MAX_VALUE, perPartition = 2)
            due.map { it.id }.assert().containsExactly("p2-0", "p2-1", "p0-0", "p0-1", "p1-0", "p1-1")
        }

    @Test
    fun `a node that owns every partition of the default 64 reads the due timers of 16 aggregate types`(): Unit =
        runBlocking {
            // 64 partitions x 16 collections: 1,024 unions, past MongoDB's 1,000 stages in one aggregation (#6743).
            val store = store(context, CHUNKED_PARTITIONS)
            val refs = (1..TYPES).map { AggregateType(context, "type$it").ref("t", "a-$it") }
            refs.forEach { store.put(timer(it, CHUNKED_PARTITIONS)).assert().isTrue() }

            val due = store.due((0 until CHUNKED_PARTITIONS).toSet(), Long.MAX_VALUE, 10)

            due.map { it.owner }.assert().containsExactlyInAnyOrderElementsOf(refs)
        }

    @Test
    fun `a node that owns 1024 partitions reads the due timers of one aggregate type`(): Unit = runBlocking {
        val partitions = 1024
        val store = store(context, partitions)
        val ref = AggregateType(context, "order").ref("t", "o-1")
        store.put(timer(ref, partitions)).assert().isTrue()

        val due = store.due((0 until partitions).toSet(), Long.MAX_VALUE, 10)

        due.map { it.owner }.assert().containsExactly(ref)
    }

    @Test
    fun `a due read in several aggregations keeps one aggregation's order and each partition's limit`(): Unit =
        runBlocking {
            val store = store(context, CHUNKED_PARTITIONS)
            val all = (0 until CHUNKED_PARTITIONS).toSet()
            // Partition A (45): types 9, 16 and 2 first, at 10, 20 and 30, the rest at 50 + n. Partition B (5): every
            // timer at 15, so its first three go by id, by code point: b-84, b-85 and b-86 (types 16, 15 and 14).
            for (n in 1..TYPES) {
                val type = AggregateType(context, "type$n")
                val dueAt = when (n) {
                    9 -> 10L
                    16 -> 20L
                    2 -> 30L
                    else -> 50L + n
                }
                store.put(timer(refIn(type, PARTITION_A), CHUNKED_PARTITIONS, dueAt = dueAt, id = "a-$n"))
                store.put(timer(refIn(type, PARTITION_B), CHUNKED_PARTITIONS, dueAt = 15, id = "b-${100 - n}"))
            }
            val due = store.due(all, Long.MAX_VALUE, LIMIT)

            due.map { it.id }.assert().containsExactly("a-9", "b-84", "b-85", "b-86", "a-16", "a-2")
        }

    @Test
    fun `timers whose rule a later version wrote should be skipped by the due read, never starving the readable`(): Unit =
        runBlocking {
            val store = store(context)
            val type = AggregateType(context, "order")
            // More unreadable timers than the page holds, all due before more readable ones than it holds, all of one
            // partition: the read goes on past the unreadable ones, and stops at a page of the readable.
            val partition = Partitioner.partitionOf(type.ref("t", "o-0"), logPartitions)
            val same = generateSequence(0) { it + 1 }.map { type.ref("t", "o-$it") }
                .filter { Partitioner.partitionOf(it, logPartitions) == partition }.take(2 * (PAGE + 1)).toList()
            val ahead = same.take(PAGE + 1)
            val behind = same.drop(PAGE + 1)
            ahead.forEachIndexed { at, ref -> store.put(timer(ref, dueAt = at + 1L)).assert().isTrue() }
            behind.forEachIndexed { at, ref -> store.put(timer(ref, dueAt = 100L + at)).assert().isTrue() }
            val later = Updates.set("rule", Document.parse(LATER_RULE))
            timers(store, "order").updateMany(Filters.lt("due_at", 100L), later).modifiedCount.assert()
                .isEqualTo(ahead.size.toLong())

            val partitions = (0 until logPartitions).toSet()
            store.due(partitions, until = 1_000, perPartition = PAGE).map { it.owner }.assert()
                .containsExactlyElementsOf(behind.take(PAGE))
            MongoTimerStore.unknown.seen.assert().contains("rule.misfire=later")
            // One timer read by its key is refused, naming the value.
            assertThrownBy<IllegalStateException> { runBlocking { store.find(ahead.first(), "k") } }
                .message().contains("later")
        }

    @Test
    fun `a read past skipped timers should stop where the due timers end`(): Unit = runBlocking {
        val store = store(context)
        val type = AggregateType(context, "order")
        // A page filled by unreadable timers, then fewer readable ones behind them than the page holds.
        val partition = Partitioner.partitionOf(type.ref("t", "o-0"), logPartitions)
        val same = generateSequence(0) { it + 1 }.map { type.ref("t", "o-$it") }
            .filter { Partitioner.partitionOf(it, logPartitions) == partition }.take(PAGE + 2).toList()
        same.forEachIndexed { at, ref -> store.put(timer(ref, dueAt = at + 1L)).assert().isTrue() }
        val later = Updates.set("rule", Document.parse(LATER_RULE))
        timers(store, "order").updateMany(Filters.lte("due_at", PAGE + 1L), later).modifiedCount.assert()
            .isEqualTo(PAGE + 1L)

        store.due((0 until logPartitions).toSet(), until = 1_000, perPartition = PAGE).map { it.owner }.assert()
            .containsExactly(same.last())
    }

    @Test
    fun `a stored timer without the commit that set it is refused by find and due, naming the field`(): Unit =
        runBlocking {
            val store = store(context)
            val ref = AggregateType(context, "order").ref("t", "o-1")
            store.put(timer(ref)).assert().isTrue()
            listOf("source_request_id", "source_append_id").forEach { field ->
                val whole = timers(store, "order").find().single().getString(field)
                listOf(Updates.unset(field), Updates.set(field, null), Updates.set(field, " "), Updates.set(field, 5))
                    .forEach { corrupt ->
                        timers(store, "order").updateOne(Filters.empty(), corrupt)
                        assertThrownBy<IllegalArgumentException> { runBlocking { store.find(ref, "k") } }
                            .hasMessageContaining(field)
                        assertThrownBy<IllegalArgumentException> {
                            runBlocking {
                                store.due(
                                    (0 until logPartitions).toSet(),
                                    until = 1_000,
                                    perPartition = PAGE,
                                )
                            }
                        }.hasMessageContaining(field)
                    }
                timers(store, "order").updateOne(Filters.empty(), Updates.set(field, whole))
            }
            store.find(ref, "k").assert().isEqualTo(timer(ref))
        }

    /**
     * The read every poll runs: each collection's first due timers of each partition, nothing more. A timer whose rule
     * this version cannot read is the store's to skip; the read on past such timers runs only when one filled a page.
     */
    @Test
    fun `the due read should stay the plain read of each partition's first due timers`(): Unit = runBlocking {
        val store = store(context)
        store.put(timer(AggregateType(context, "order").ref("t", "o-1"))).assert().isTrue()
        listOf(setOf(0, 1), setOf(0)).forEach { partitions ->
            dueFinds(partitions).single().getDocument("filter").toJson().assert()
                .contains("partition").contains("due_at").contains("status").doesNotContain("rule")
        }
    }

    @Test
    fun `a parked timer whose rule a later version wrote should be skipped by the parked read`(): Unit = runBlocking {
        val store = store(context)
        val type = AggregateType(context, "invoice")
        val target = type.ref("t", "target")
        val readable = type.ref("t", "readable")
        val later = type.ref("t", "later")
        listOf(readable, later).forEach { store.put(timer(it, target = target)).assert().isTrue() }
        val stored = timers(store, "invoice")
        stored.updateMany(Filters.empty(), Updates.set("status", "parked"))
        // Many, not one: a sharded collection takes a single update only by its shard key.
        stored.updateMany(Filters.eq("aggregate.id", later.id), Updates.set("rule", Document.parse(LATER_TYPE)))
            .modifiedCount.assert().isEqualTo(1)

        store.parked(target).map { it.owner }.assert().containsExactly(readable)
        MongoTimerStore.unknown.seen.assert().contains("rule.type=later")
    }

    /** The timer collection of [aggregate] that [store] writes. */
    private fun timers(store: MongoTimerStore, aggregate: String) =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(store.collectionName(aggregate))

    /** The `find` commands a due read of [partitions] sends to the timer collections of this [context]. */
    private suspend fun dueFinds(partitions: Set<Int>): List<BsonDocument> {
        val finds = ConcurrentLinkedQueue<BsonDocument>()
        val listener = object : CommandListener {
            override fun commandStarted(event: CommandStartedEvent) {
                if (event.commandName != "find") return
                val find = event.command.clone()
                if (find.getString("find").value.startsWith("wow_timer__")) finds += find
            }
        }
        MongoClients.create(
            MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
                .addCommandListener(listener)
                .build(),
        ).use { client ->
            val store = MongoTimerStore(client, MongoLogFixture.DATABASE, context, CHUNKED_PARTITIONS)
                .also { it.createSchema() }
            finds.clear()
            store.due(partitions, until = Long.MAX_VALUE, perPartition = 100)
        }
        return finds.toList()
    }

    /** The plan of [find], a command as it was sent, less what a session adds to it. */
    private fun explained(find: BsonDocument): Document {
        val read = BsonDocument()
        listOf("find", "filter", "sort", "limit").forEach { read[it] = find.getValue(it) }
        return MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .runCommand(Document("explain", read).append("verbosity", "queryPlanner"))
    }

    /** Asserts that every shard's winning plan scans `timer_due` with no `COLLSCAN` and no blocking `SORT`. */
    private fun assertIndexedWithoutSort(explained: Document) {
        val plans = winningPlansOf(explained)
        plans.isNotEmpty().assert().isTrue()
        plans.forEach { plan ->
            val stages = documentsWith(plan, "stage").map { it.getString("stage") }
            val indexes = documentsWith(plan, "indexName").map { it.getString("indexName") }
            indexes.assert().containsOnly(MongoTimerStore.DUE_INDEX)
            stages.assert().contains("IXSCAN").doesNotContain("COLLSCAN").doesNotContain("SORT")
        }
    }

    /**
     * The winning plan(s) of [explained]: on a sharded cluster, `queryPlanner.winningPlan.shards[*]` carries each
     * shard's own `winningPlan` beside its `rejectedPlans`, so walking `queryPlanner.winningPlan` blindly would pick
     * up rejected `SORT` plans.
     */
    private fun winningPlansOf(explained: Document): List<Document> {
        val plan = explained.get("queryPlanner", Document::class.java).get("winningPlan", Document::class.java)
        val shards = plan.getList("shards", Document::class.java)
        return if (shards.isNullOrEmpty()) {
            listOf(plan)
        } else {
            shards.map { it.get("winningPlan", Document::class.java) }
        }
    }

    /** [count] distinct aggregates of [type] in [partition] of [CHUNKED_PARTITIONS]. */
    private fun refsIn(type: AggregateType, partition: Int, count: Int): List<AggregateRef> =
        generateSequence(0) { it + 1 }
            .map { type.ref("t", "p$partition-$it") }
            .filter { Partitioner.partitionOf(it, CHUNKED_PARTITIONS) == partition }
            .take(count)
            .toList()

    /** An aggregate of [type] in [partition] of [CHUNKED_PARTITIONS]. */
    private fun refIn(type: AggregateType, partition: Int): AggregateRef = refsIn(type, partition, 1).single()

    /** Every document in [value], however deep, that has [key]. */
    private fun documentsWith(value: Any?, key: String): List<Document> = when (value) {
        is Document -> listOfNotNull(value.takeIf { key in it }) + value.values.flatMap { documentsWith(it, key) }
        is List<*> -> value.flatMap { documentsWith(it, key) }
        else -> emptyList()
    }

    private fun timer(
        ref: AggregateRef,
        partitions: Int = logPartitions,
        dueAt: Long = 5,
        id: String = "$ref#k@1",
        target: AggregateRef = ref,
    ) = Timer(
        id = id,
        owner = ref,
        key = "k",
        version = 1,
        partition = Partitioner.partitionOf(ref, partitions),
        rule = ScheduleRule.At(dueAt),
        dueAt = dueAt,
        target = target,
        commandType = "c.order.Cancel",
        body = "{}",
        sourceRequestId = "req-$id",
        sourceAppendId = "append-1",
    )

    private fun store(context: String, partitions: Int = logPartitions) =
        MongoTimerStore(MongoLogFixture.client, MongoLogFixture.DATABASE, context, partitions)
            .also { it.createSchema() }

    private companion object {
        /** The default partition count: with [TYPES] collections, more unions than one aggregation holds. */
        const val CHUNKED_PARTITIONS = 64
        const val TYPES = 16
        const val LIMIT = 3

        /** Beyond the 16 MiB document limit. */
        const val OVERSIZED_BYTES = 17 * 1024 * 1024
        const val PARTITION_A = 45
        const val PARTITION_B = 5

        /** The due read's page of a partition, which the unreadable timers outnumber. */
        const val PAGE = 2

        /** A cron rule of a later version: a misfire this one does not know. */
        const val LATER_RULE = """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"later"}"""

        /** A rule of a type a later version adds. */
        const val LATER_TYPE = """{"type":"later","at":5}"""

        val MONITORING = setOf("hello", "isMaster", "ismaster", "buildInfo", "endSessions", "ping")
    }
}
