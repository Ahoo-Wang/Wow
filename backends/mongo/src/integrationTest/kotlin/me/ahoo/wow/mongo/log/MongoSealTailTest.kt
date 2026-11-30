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
import com.mongodb.client.MongoClient
import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * A seal of another node's block writes its placeholders one collection after another (#7597): until the last is
 * written, that node's late insert may still land in a collection not sealed yet, and its append answers committed.
 * A tail that reads meanwhile must not step over the sequence on the strength of the placeholder another collection
 * holds: a seal's placeholder inside a block the counter still lists is not final.
 */
class MongoSealTailTest : MongoLogFixtures() {
    @Test
    fun `a stream that lands in a collection a seal has not reached yet is delivered`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("seal")
        val order = AggregateType(context, ORDER)
        val refund = AggregateType(context, REFUND)
        // Node Z: its block lists both collections; its refund stream's insert is late, held back here.
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = (zombie.append(stream("o-1", 1, aggregate = order)) as AppendOutcome.Committed).position.sequence
        val late = (zombie.append(stream("r-1", 1, aggregate = refund)) as AppendOutcome.Committed).position.sequence
        val refunds = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoNames.of(MongoEventLog.PREFIX, context, REFUND))
        val stream = checkNotNull(refunds.findOneAndDelete(Filters.eq("_id", positionId(0, late))))

        val reader = Node(MongoLogFixture.client, context, "reader")
        var during: TailBatch? = null
        // The seal's `insertMany`s of the late stream's sequences so far: one a collection, in the block's order.
        var seals = 0
        // Node A seals Z's block. Between its two collections' seals, a tail reads once, then Z's insert lands.
        val sealer = Node(
            faulty(
                many = { documents, insert ->
                    if (documents.all { it.getString(MongoEventLog.GAP) == MongoEventLog.GAP_SEALED } &&
                        documents.first().getLong(MongoEventLog.SEQUENCE) == late &&
                        ++seals == 2
                    ) {
                        during = reader.reads.read(0, first)
                        refunds.withWriteConcern(WriteConcern.MAJORITY).insertOne(stream)
                    }
                    insert(documents)
                },
            ),
            context,
            "sealer",
        )
        val block = sealer.sequencer.openBlocks(sealer.counter()).single()
        block.collections.assert().containsExactly(
            MongoNames.of(MongoEventLog.PREFIX, context, ORDER),
            MongoNames.of(MongoEventLog.PREFIX, context, REFUND),
        )
        sealer.placeholders.seal(0, late, block)
        sealer.sequencer.openBlocks(sealer.counter()).assert().isEmpty()

        // The tail goes on from where the read during the seal left it: Z's committed stream is delivered.
        val read = checkNotNull(during)
        val after = reader.reads.read(0, read.through)
        (read.entries + after.entries).map { it.stream.ref.id }.assert().contains("r-1")
        read.through.assert().describedAs("the read while the seal was half done").isLessThan(late)
    }

    /** A node's tail reads and placeholders of [context] over [client], as [MongoEventLog] wires them. */
    private class Node(client: MongoClient, context: String, name: String) {
        private val database = MongoDatabases.of(client, MongoLogFixture.DATABASE)
        private val countersName = MongoNames.of(MongoEventLog.PREFIX, context, MongoEventLog.PARTITION_COUNTERS)
        private val counters = database.getCollection(countersName)
        private val committedCounters = counters.withReadConcern(ReadConcern.MAJORITY)
        private val registry = database.getCollection(MongoEventLog.REGISTRY)
        val sequencer = MongoSequencer(counters.withWriteConcern(WriteConcern.MAJORITY), name, MongoEventLog.BLOCK, 1)
        private val collections = MongoLogCollections(
            client,
            database,
            registry,
            context,
            1,
            countersName,
            Ddl.AUTO,
            MongoLogFixture.sharded,
            MongoEventLogOptions().appendTimeout.inWholeMilliseconds,
        )
        val reads = MongoTailReads(
            committedCounters,
            collections,
            sequencer,
            MongoLogDocuments(context),
            MongoEventLogOptions.DEFAULT_TAIL_BATCH,
            registry.withReadConcern(ReadConcern.MAJORITY),
            context,
        )
        val placeholders = MongoLogPlaceholders(sequencer, collections)

        fun counter(): Document? = committedCounters.find(Filters.eq("_id", 0)).first()
    }

    private companion object {
        const val ORDER = "order"
        const val REFUND = "refund"
    }
}
