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
import com.mongodb.client.model.Updates
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.TimeSource

/**
 * Integration tests against real Docker MongoDB verifying counter-first [MongoTailReads.headsOf] (#9550, #9591):
 * - empty partitions (`sequence == 0`) issue zero registry or aggregate collection queries;
 * - non-empty 64-partition multi-collection reads issue zero `aggregate` / `$unionWith` commands, resolve exact-ceiling
 *   partitions in O(active collections) batch primary-key lookups, and execute zero blocking `SORT` (`scanAndOrder`)
 *   plans while carrying `partition` shard keys and `_id` index hints on every `find`;
 * - partitions whose trailing block holds only sealed/closed/uncommitted slots or whose counter lacks `sequence` fall
 *   back to shard-targeted `_id`-hinted descending finds and return the exact highest committed stream;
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
                    // Exact-sequence appends (without lease) commit at counter.sequence so Step A resolves every
                    // active partition in one batch primary-key lookup per active collection.
                    val committed = withContext(ExecutionLease.NOT_HELD) {
                        writer.append(stream("$name-$i", 1, aggregate = type)) as AppendOutcome.Committed
                    }
                    val partition = committed.position.partition
                    expected[partition] = maxOf(expected[partition] ?: committed.position.sequence, committed.position.sequence)
                }
            }

            val partitions = (0 until PARTITIONS_64).toList()
            val mark = TimeSource.Monotonic.markNow()
            val (heads, commands) = CountedMongo.commandsOf { reader.heads(partitions) }
            val elapsed = mark.elapsedNow()

            heads.assert().isEqualTo(expected)
            // Zero `aggregate` / `$unionWith` commands on counters or log collections.
            commands.none { it.name == "aggregate" }.assert().isTrue()
            // Idle collections were checked only via covered `distinct` and never probed with `find` or `aggregate`.
            val idleCollections = idleNames.mapTo(HashSet()) { collection(context, it) }
            commands.none { it.collection in idleCollections && it.name in setOf("find", "aggregate") }.assert().isTrue()
            // Step A resolves all exact-ceiling partitions in at most 1 find per active collection.
            commands.size.assert().isLessThanOrEqualTo(activeNames.size * 2 + idleNames.size + 4)
            elapsed.inWholeMilliseconds.assert().isLessThan(5_000L)

            // Another node registers a brand new aggregate collection and commits an open-block stream; reader discovers it.
            val newcomer = AggregateType(context, "newcomer")
            val newcomerCommit = writer.append(stream("new-1", 1, aggregate = newcomer)) as AppendOutcome.Committed
            val newcomerPartition = newcomerCommit.position.partition
            expected[newcomerPartition] = maxOf(
                expected[newcomerPartition] ?: newcomerCommit.position.sequence,
                newcomerCommit.position.sequence,
            )
            val (afterNewcomer, newcomerCommands) = CountedMongo.commandsOf { reader.heads(partitions) }
            afterNewcomer.assert().isEqualTo(expected)
            newcomerCommands.none { it.name == "aggregate" }.assert().isTrue()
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

            // Verify counter.sequence > BLOCK so Step A misses, Step B Pass 1 misses (256, 512], and Pass 2 falls back to [0, 256].
            val reader = MongoLogFixture.log(2, context)
            reader.head(0).assert().isEqualTo(committedMax)
            reader.heads(listOf(0, 1)).assert().isEqualTo(mapOf(0 to committedMax, 1 to null))

            // Corrupted counter missing `sequence` skips Step A and still recovers exact head via Step B full range.
            database.getCollection(countersCollection(context))
                .updateOne(Filters.eq(MongoEventLog.ID, 0), Updates.unset(MongoEventLog.SEQUENCE))
            reader.head(0).assert().isEqualTo(committedMax)
            reader.heads(listOf(0, 1)).assert().isEqualTo(mapOf(0 to committedMax, 1 to null))
        }

    @Test
    fun `heads uses covered DISTINCT_SCAN and shard-routed _id IXSCAN finds with zero aggregates and zero SORT stages`(): Unit =
        runBlocking {
            assumeFalse(MongoLogFixture.sharded, "A mongos has no profiler.")
            val dbName = "wow_log_heads_plan_${UUID.randomUUID().toString().take(8)}"
            val database = MongoLogFixture.client.getDatabase(dbName)
            val context = "wms"
            try {
                val log = MongoEventLog(MongoLogFixture.client, dbName, context, 8).also { it.createSchema() }
                val order = AggregateType(context, "order")
                val sku = AggregateType(context, "sku")
                val all = (0 until 8).toList()
                // Phase 1: exact-sequence appends (every active partition hits Step A batch primary-key lookup).
                for (i in 1..10) {
                    withContext(ExecutionLease.NOT_HELD) {
                        log.append(stream("o-$i", 1, aggregate = order))
                            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                        log.append(stream("s-$i", 1, aggregate = sku))
                            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    }
                }
                val exactProfiles = profiled(database, dbName) {
                    runBlocking {
                        log.heads(all).assert().isEqualTo(all.associateWith { log.head(it) })
                    }
                }
                // Phase 2: open-block appends (Step A misses and Step B runs shard-routed descending _id finds).
                for (i in 11..20) {
                    log.append(stream("o-$i", 1, aggregate = order))
                        .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.append(stream("s-$i", 1, aggregate = sku))
                        .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                }
                val openBlockProfiles = profiled(database, dbName) {
                    runBlocking {
                        log.heads(all).assert().isEqualTo(all.associateWith { log.head(it) })
                    }
                }
                assertHeadsProfiles(dbName, context, exactProfiles, openBlockProfiles)
            } finally {
                database.runCommand(Document("profile", 0))
                database.drop()
            }
        }

    private fun assertHeadsProfiles(
        dbName: String,
        context: String,
        exactProfiles: List<Document>,
        openBlockProfiles: List<Document>,
    ) {
        val profiles = exactProfiles + openBlockProfiles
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
        // Zero aggregate / $unionWith commands across both exact-hit and open-block fallback executions.
        val aggregateProfiles = profiles.filter {
            it.getString("op") == "command" &&
                it.get("command", Document::class.java)?.containsKey("aggregate") == true
        }
        aggregateProfiles.assert().isEmpty()
        // Every `find` on a log collection must carry `partition` shard key, use `_id` IXSCAN, and zero SORT.
        val logFindProfiles = profiles.filter {
            it.getString("op") == "query" &&
                it.getString("ns")?.startsWith("$dbName.${MongoEventLog.PREFIX}__") == true
        }
        logFindProfiles.isNotEmpty().assert().isTrue()
        // Phase 1 must include a multi-partition `$in` exact-ID batch find, and Phase 2 a descending range find.
        exactProfiles.any { profile ->
            val clauses = filterClauses(profile)
            clauses.any { it[MongoEventLog.PARTITION] is Document } && clauses.any { it[MongoEventLog.ID] is Document }
        }.assert().isTrue()
        openBlockProfiles.any { profile ->
            profile.get("command", Document::class.java)?.containsKey("sort") == true
        }.assert().isTrue()
        logFindProfiles.forEach { profile ->
            filterClauses(profile).any { it.containsKey(MongoEventLog.PARTITION) }.assert().isTrue()
            (profile.getBoolean("hasSortStage") ?: false).assert().isFalse()
            profile.getString("planSummary").assert().contains("IXSCAN { _id: 1 }")
        }
    }

    private fun filterClauses(profile: Document): List<Document> {
        val command: Document? = profile.get("command", Document::class.java)
        val filter: Document? = command?.get("filter", Document::class.java)
        return when (filter) {
            null -> emptyList()
            else -> filter.getList("\$and", Document::class.java) ?: listOf(filter)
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
