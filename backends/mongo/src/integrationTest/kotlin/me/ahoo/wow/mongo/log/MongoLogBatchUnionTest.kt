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
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test

/**
 * Integration tests against real MongoDB verifying the reads across multiple aggregate collections (#8872), each by
 * direct finds with zero aggregations (#11591): tail window merge, `tailBatch` limit, `beyond` detection, `headOf`,
 * `headsOf`, and `frontierOf`.
 */
class MongoLogBatchUnionTest : MongoLogFixtures() {
    @Test
    fun `direct finds merge interleaved collections across tail, beyond, head, heads, and frontier`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("union")
            val names = (0 until 6).map { "agg$it" }
            val types = names.map { AggregateType(context, it) }
            val writer = MongoLogFixture.log(PARTITIONS, context, names)
            val (p0Expected, p1Expected) = appendInterleaved(writer, types)
            val (reads, frontier) = readers(context)
            val mark = CountedMongo.begin()

            // 1. Tail reads with tailBatch = 3 deliver all 7 entries on partition 0 in strict sequence order.
            val readP0 = ArrayList<Pair<Long, String>>()
            var last = 0L
            while (readP0.size < p0Expected.size) {
                val batch = reads.read(0, last)
                batch.entries.size.assert().isLessThanOrEqualTo(3)
                batch.entries.forEach { readP0 += it.position.sequence to it.stream.ref.id }
                last = batch.through
            }
            readP0.assert().containsExactlyElementsOf(p0Expected.sortedBy { it.first })

            // 2. headOf and headsOf return the exact maximum sequence across all 6 collections.
            val expectedP0Head = p0Expected.maxOf { it.first }
            val expectedP1Head = p1Expected.maxOf { it.first }
            reads.headOf(0).assert().isEqualTo(expectedP0Head)
            reads.headOf(1).assert().isEqualTo(expectedP1Head)
            reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to expectedP0Head, 1 to expectedP1Head))

            // 3. frontierOf settles all entries across all 6 collections while the writer's block is still open.
            frontier.frontierOf(0).assert().isEqualTo(expectedP0Head)
            frontier.frontierOf(1).assert().isEqualTo(expectedP1Head)

            // 4. Delete sequences 1..3 on partition 0 so a hole spans tailBatch = 3; beyond() finds a later collection.
            deleteSequences(context, names, p0Expected.sortedBy { it.first }.take(3).map { it.first })
            val gapBatch = reads.read(0, 0)
            gapBatch.entries.assert().isEmpty()
            gapBatch.missing.assert().isEqualTo(1L)

            // 5. All of it read the counters and every log collection by finds, never by an aggregation.
            val collections = names.map { collection(context, it) } + countersCollection(context)
            val sent = CountedMongo.since(mark).filter { it.collection in collections }
            sent.filter { it.name == "aggregate" }.assert().isEmpty()
            sent.filter { it.name == "find" }.map { it.collection }.distinct().assert()
                .containsExactlyInAnyOrderElementsOf(collections)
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

    /** The tail and frontier reads of [context], over the client that records the commands it sends. */
    private fun readers(context: String): Pair<MongoTailReads, MongoFrontier> {
        val database = MongoDatabases.of(CountedMongo.client, MongoLogFixture.DATABASE)
        val countersName = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
        val counters = database.getCollection(countersName)
        val committedCounters = counters.withReadConcern(ReadConcern.MAJORITY)
        val registry = database.getCollection(MongoEventLog.REGISTRY)
        val collections = MongoLogCollections(
            CountedMongo.client,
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
            "reader",
            MongoEventLog.BLOCK,
            PARTITIONS,
        )
        val reads = MongoTailReads(
            client = CountedMongo.client,
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            documents = MongoLogDocuments(context),
            tailBatch = 3,
            committedRegistry = registry.withReadConcern(ReadConcern.MAJORITY),
            context = context,
            primary = CountedMongo.client::electedPrimary,
        )
        val frontier = MongoFrontier(
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            window = 4,
            headOf = reads::headOf,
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
