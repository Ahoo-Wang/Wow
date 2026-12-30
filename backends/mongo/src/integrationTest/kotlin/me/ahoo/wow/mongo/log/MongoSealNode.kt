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
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import kotlinx.coroutines.Dispatchers
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A node's tail reads, placeholders and sequencer of [context] over [client], as [MongoEventLog] wires them, its done
 * blocks taken out after [doneGrace] and its missing sequences resolved after the stall grace, both as [time] counts
 * them: what the seal tests drive one read or one seal at a time (#7597).
 */
internal class SealNode(
    client: MongoClient,
    private val context: String,
    name: String,
    doneGrace: Duration = DoneBlocks.GRACE,
    private val time: TimeSource = TimeSource.Monotonic,
    mongos: Boolean = MongoLogFixture.sharded,
) {
    private val database = MongoDatabases.of(client, MongoLogFixture.DATABASE)
    private val countersName = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
    val counters: MongoCollection<Document> = database.getCollection(countersName)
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
        client,
        committedCounters,
        collections,
        sequencer,
        MongoLogDocuments(context),
        MongoEventLogOptions.DEFAULT_TAIL_BATCH,
        registry.withReadConcern(ReadConcern.MAJORITY),
        context,
        DoneBlocks(doneGrace, time),
        mongos,
        primary = client::electedPrimary,
    )
    val placeholders = MongoLogPlaceholders(sequencer, collections)

    /** The missing sequences one tail of the partition meets, as [MongoEventLog.tail] makes them. */
    fun missingSequences() = MongoMissingSequences(
        context,
        0,
        sequencer,
        placeholders,
        collections,
        committedCounters,
        Dispatchers.IO,
        time = time,
    )

    fun counter(): Document? = committedCounters.find(Filters.eq("_id", 0)).first()

    /** The blocks the counter lists, as a majority holds it. */
    fun blocks(): List<MongoSequencer.OpenBlock> = sequencer.openBlocks(counter())
}
