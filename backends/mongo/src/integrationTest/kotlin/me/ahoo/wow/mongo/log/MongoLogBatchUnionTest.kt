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

import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test

/**
 * Integration tests against real MongoDB verifying batched `$unionWith` reads across multiple aggregate collections
 * (#8872): tail window merge, `tailBatch` limit, `beyond` detection, `headOf`, `headsOf`, and `frontierOf`.
 */
class MongoLogBatchUnionTest : MongoLogFixtures() {
    @Test
    fun `batched unionWith reads merge interleaved collections across tail, beyond, head, heads, and frontier`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("union")
            val names = (0 until 6).map { "agg$it" }
            val types = names.map { AggregateType(context, it) }
            val writer = MongoLogFixture.log(PARTITIONS, context, names)
            val (p0Expected, p1Expected) = appendInterleaved(writer, types)
            val (batchedReads, batchedFrontier) = batchedReaders(context)

            // 1. Tail reads with tailBatch = 3 deliver all 7 entries on partition 0 in strict sequence order.
            val readP0 = ArrayList<Pair<Long, String>>()
            var last = 0L
            while (readP0.size < p0Expected.size) {
                val batch = batchedReads.read(0, last)
                batch.entries.size.assert().isLessThanOrEqualTo(3)
                batch.entries.forEach { readP0 += it.position.sequence to it.stream.ref.id }
                last = batch.through
            }
            readP0.assert().containsExactlyElementsOf(p0Expected.sortedBy { it.first })

            // 2. headOf and headsOf return the exact maximum sequence across all 3 collection batches.
            val expectedP0Head = p0Expected.maxOf { it.first }
            val expectedP1Head = p1Expected.maxOf { it.first }
            batchedReads.headOf(0).assert().isEqualTo(expectedP0Head)
            batchedReads.headOf(1).assert().isEqualTo(expectedP1Head)
            batchedReads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to expectedP0Head, 1 to expectedP1Head))

            // 3. frontierOf settles all entries across all 3 batches while the writer's block is still open.
            batchedFrontier.frontierOf(0).assert().isEqualTo(expectedP0Head)
            batchedFrontier.frontierOf(1).assert().isEqualTo(expectedP1Head)

            // 4. Delete sequences 1..3 on partition 0 so a hole spans tailBatch = 3; beyond() finds later batches.
            deleteSequences(context, names, p0Expected.sortedBy { it.first }.take(3).map { it.first })
            val gapBatch = batchedReads.read(0, 0)
            gapBatch.entries.assert().isEmpty()
            gapBatch.missing.assert().isEqualTo(1L)
        }

    private suspend fun appendInterleaved(
        writer: MongoEventLog,
        types: List<AggregateType>,
    ): Pair<List<Pair<Long, String>>, List<Pair<Long, String>>> {
        val p0 = ArrayList<Pair<Long, String>>()
        val p1 = ArrayList<Pair<Long, String>>()
        types.forEachIndexed { index, type ->
            val p0Id = idForPartition(type, 0, "p0-$index")
            p0 += writer.sequenceOf(stream(p0Id, 1, aggregate = type)) to p0Id
            val p1Id = idForPartition(type, 1, "p1-$index")
            p1 += writer.sequenceOf(stream(p1Id, 1, aggregate = type)) to p1Id
        }
        val lastP0Id = idForPartition(types.last(), 0, "p0-last")
        p0 += writer.sequenceOf(stream(lastP0Id, 1, aggregate = types.last())) to lastP0Id
        return p0 to p1
    }

    private fun batchedReaders(context: String): Pair<MongoTailReads, MongoFrontier> {
        val database = MongoDatabases.of(MongoLogFixture.client, MongoLogFixture.DATABASE)
        val countersName = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
        val counters = database.getCollection(countersName)
        val committedCounters = counters.withReadConcern(ReadConcern.MAJORITY)
        val registry = database.getCollection(MongoEventLog.REGISTRY)
        val collections = MongoLogCollections(
            MongoLogFixture.client,
            database,
            registry,
            context,
            PARTITIONS,
            countersName,
            Ddl.AUTO,
            MongoLogFixture.sharded,
            MongoEventLogOptions().appendTimeout.inWholeMilliseconds,
        )
        collections.register()
        val sequencer = MongoSequencer(
            counters.withWriteConcern(WriteConcern.MAJORITY),
            "batched-reader",
            MongoEventLog.BLOCK,
            PARTITIONS,
        )
        val reads = MongoTailReads(
            client = MongoLogFixture.client,
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            documents = MongoLogDocuments(context),
            tailBatch = 3,
            committedRegistry = registry.withReadConcern(ReadConcern.MAJORITY),
            context = context,
            maxUnions = 2,
        )
        val frontier = MongoFrontier(
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            window = 4,
            headOf = reads::headOf,
            maxUnions = 2,
        )
        return reads to frontier
    }

    private fun deleteSequences(context: String, names: List<String>, sequences: List<Long>) {
        val database = MongoDatabases.of(MongoLogFixture.client, MongoLogFixture.DATABASE)
        for (seq in sequences) {
            val filter = Filters.and(
                Filters.eq(MongoEventLog.PARTITION, 0),
                Filters.eq("_id", positionId(0, seq)),
            )
            for (name in names) {
                database.getCollection(MongoNames.of(MongoEventLog.PREFIX, context, name)).deleteOne(filter)
            }
        }
    }

    private fun idForPartition(type: AggregateType, partition: Int, prefix: String): String =
        generateSequence(0) { it + 1 }
            .map { "$prefix-$it" }
            .first { Partitioner.partitionOf(type.ref("tenant", it), PARTITIONS) == partition }

    private suspend fun MongoEventLog.sequenceOf(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

    private companion object {
        const val PARTITIONS = 2
    }
}
