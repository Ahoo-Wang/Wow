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

package me.ahoo.wow.mongo.log

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.TimeSource

/**
 * Integration tests against real Docker MongoDB verifying counter-first [MongoTailReads.headsOf] (#9550):
 * - empty partitions (`sequence == 0`) issue zero registry or aggregate collection queries;
 * - non-empty 64-partition multi-collection reads never run Cartesian `$unionWith` on the counters collection and
 *   execute zero blocking `SORT` (`scanAndOrder`) plans;
 * - partitions whose trailing block holds only sealed/closed/uncommitted slots fall back below `reserved - BLOCK` and
 *   return the exact highest committed stream;
 * - collections registered by another node are discovered on the next `heads` call.
 */
class MongoLogHeadsFastPathTest : MongoLogFixtures() {
    @Test
    fun `empty partitions query only the counters collection and skip registry and aggregate collections`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("heads-empty")
            val aggregates = (0 until 10).map { "agg$it" }
            val log = countedLog(PARTITIONS_64, context, aggregates)
            val partitions = (0 until PARTITIONS_64).toList()

            val (heads, commands) = CountedMongo.commandsOf { log.heads(partitions) }

            heads.assert().isEqualTo(partitions.associateWith { null })
            commands.map { it.name to it.collection }.assert()
                .containsExactly("find" to countersCollection(context))
        }

    @Test
    fun `multi-collection 64-partition heads avoids counter aggregations, skips unused collections, and discovers new ones`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("heads-64")
            val activeNames = (0 until 6).map { "active$it" }
            val idleNames = (0 until 14).map { "idle$it" }
            val reader = countedLog(PARTITIONS_64, context, activeNames + idleNames)
            val writer = MongoLogFixture.log(PARTITIONS_64, context)

            val expected = (0 until PARTITIONS_64).associateWithTo(HashMap<Int, Long?>()) { null }
            for (name in activeNames) {
                val type = AggregateType(context, name)
                for (i in 1..12) {
                    val committed = writer.append(stream("$name-$i", 1, aggregate = type)) as AppendOutcome.Committed
                    val partition = committed.position.partition
                    expected[partition] = maxOf(expected[partition] ?: committed.position.sequence, committed.position.sequence)
                }
            }

            val partitions = (0 until PARTITIONS_64).toList()
            val mark = TimeSource.Monotonic.markNow()
            val (heads, commands) = CountedMongo.commandsOf { reader.heads(partitions) }
            val elapsed = mark.elapsedNow()

            heads.assert().isEqualTo(expected)
            // Never runs Cartesian `$unionWith` aggregations on the partition counters collection.
            commands.none { it.name == "aggregate" && it.collection == countersCollection(context) }.assert().isTrue()
            // Idle collections were checked only via covered `distinct` and never probed with `find` or `aggregate`.
            val idleCollections = idleNames.mapTo(HashSet()) { collection(context, it) }
            commands.none { it.collection in idleCollections && it.name in setOf("find", "aggregate") }.assert().isTrue()
            // Total commands stay bounded by O(collections), far below 64 * 20 = 1,280.
            commands.size.assert().isLessThanOrEqualTo(activeNames.size * 2 + idleNames.size + 4)
            elapsed.inWholeMilliseconds.assert().isLessThan(5_000L)

            // Another node registers a brand new aggregate collection and commits a stream; reader discovers it.
            val newcomer = AggregateType(context, "newcomer")
            val newcomerCommit = writer.append(stream("new-1", 1, aggregate = newcomer)) as AppendOutcome.Committed
            val newcomerPartition = newcomerCommit.position.partition
            expected[newcomerPartition] = maxOf(
                expected[newcomerPartition] ?: newcomerCommit.position.sequence,
                newcomerCommit.position.sequence,
            )
            reader.heads(partitions).assert().isEqualTo(expected)
        }

    @Test
    fun `falls back below trailing sealed, closed, and uncommitted blocks to find the exact highest committed stream`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("heads-fallback")
            val order = AggregateType(context, "order")
            val invoice = AggregateType(context, "invoice")
            val writer = MongoLogFixture.log(2, context, listOf("order", "invoice"))

            // Partition 0: commit 3 streams in the first block (1..256), then hand off to close 4..256.
            val first = writer.sequenceOf(stream(idForPartition(order, 0, "p0-1"), 1, aggregate = order))
            val second = writer.sequenceOf(stream(idForPartition(invoice, 0, "p0-2"), 1, aggregate = invoice))
            val third = writer.sequenceOf(stream(idForPartition(order, 0, "p0-3"), 1, aggregate = order))
            val committedMax = maxOf(first, second, third)
            committedMax.assert().isEqualTo(3L)
            writer.handedOff(0)

            // A second node reserves a trailing block (257..512) and seals it completely without committing a stream:
            // counter.sequence == 512 > BLOCK (256), and (256, 512] holds 256 seal placeholders in every collection.
            val zombie = MongoLogFixture.log(2, context, listOf("order", "invoice"))
            val sealedSeq = zombie.sequenceOf(stream(idForPartition(order, 0, "p0-zombie"), 1, aggregate = order))
            val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            val zombieFilter = Filters.and(
                Filters.eq(MongoEventLog.PARTITION, 0),
                Filters.eq(MongoEventLog.SEQUENCE, sealedSeq),
            )
            database.getCollection(collection(context, "order")).deleteOne(zombieFilter)
            val sealNode = SealNode(MongoLogFixture.client, context, "sealer")
            val trailingBlock = sealNode.blocks().maxBy { it.to }
            sealNode.placeholders.seal(0, trailingBlock)

            // Verify counter.sequence > BLOCK so Pass 1 misses (256, 512] and Pass 2 falls back to [0, 256].
            val reader = MongoLogFixture.log(2, context)
            reader.head(0).assert().isEqualTo(committedMax)
            reader.heads(listOf(0, 1)).assert().isEqualTo(mapOf(0 to committedMax, 1 to null))
        }

    @Test
    fun `heads uses covered DISTINCT_SCAN and descending _id scans with zero blocking SORT stages`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "A mongos has no profiler.")
            val dbName = "wow_log_heads_plan_${UUID.randomUUID().toString().take(8)}"
            val database = MongoLogFixture.client.getDatabase(dbName)
            val context = "wms"
            try {
                val log = MongoEventLog(MongoLogFixture.client, dbName, context, 8).also { it.createSchema() }
                val order = AggregateType(context, "order")
                val sku = AggregateType(context, "sku")
                for (i in 1..20) {
                    log.append(stream("o-$i", 1, aggregate = order))
                        .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.append(stream("s-$i", 1, aggregate = sku))
                        .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                }

                val profiles = profiled(database, dbName) {
                    runBlocking {
                        val all = (0 until 8).toList()
                        log.heads(all).assert().isEqualTo(all.associateWith { log.head(it) })
                    }
                }
                val orderNs = "$dbName.${MongoNames.of(MongoEventLog.PREFIX, context, "order")}"
                val distinctProfiles = profiles.filter {
                    it.getString("op") == "command" &&
                        it.get("command", Document::class.java)?.containsKey("distinct") == true &&
                        it.getString("ns") == orderNs
                }
                distinctProfiles.isNotEmpty().assert().isTrue()
                distinctProfiles.forEach { profile ->
                    profile.getString("planSummary").assert().contains("DISTINCT_SCAN")
                    profile.getInteger("docsExamined").assert().isEqualTo(0)
                }
                // Every head query / aggregation on the log collections must execute with zero in-memory SORT stages.
                val logProfiles = profiles.filter {
                    it.getString("ns")?.startsWith("$dbName.${MongoEventLog.PREFIX}__") == true
                }
                logProfiles.isNotEmpty().assert().isTrue()
                logProfiles.forEach { profile ->
                    (profile.getBoolean("hasSortStage") ?: false).assert().isFalse()
                }
            } finally {
                database.runCommand(Document("profile", 0))
                database.drop()
            }
        }

    private fun idForPartition(type: AggregateType, partition: Int, prefix: String): String =
        generateSequence(0) { it + 1 }
            .map { "$prefix-$it" }
            .first { Partitioner.partitionOf(type.ref("tenant", it), 2) == partition }

    private fun countedLog(partitions: Int, context: String, aggregates: Collection<String>): MongoEventLog =
        MongoEventLog(CountedMongo.client, MongoLogFixture.DATABASE, context, partitions).also { log ->
            log.createSchema()
            aggregates.forEach { log.createCollection(it) }
        }

    private suspend fun MongoEventLog.sequenceOf(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

    private fun profiled(database: MongoDatabase, dbName: String, block: () -> Unit): List<Document> {
        database.runCommand(Document("profile", 0))
        database.getCollection("system.profile").drop()
        database.runCommand(Document("profile", 2))
        block()
        database.runCommand(Document("profile", 0))
        return database.getCollection("system.profile")
            .find(Document("ns", Document("\$regex", "^$dbName\\.")))
            .toList()
    }

    private companion object {
        const val PARTITIONS_64 = 64
    }
}
