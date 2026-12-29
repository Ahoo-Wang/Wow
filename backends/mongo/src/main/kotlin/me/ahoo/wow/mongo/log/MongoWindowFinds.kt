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

import com.mongodb.ServerAddress
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.ObjectId

/**
 * The window `last + 1 .. end` of [partition], read from one aggregate collection at a time ([of]) by [MongoTailReads]
 * and [MongoFrontier] (#11591, #11613). Each `find` names the partition, the shard key, so a mongos asks one shard;
 * sorts by `_id` ascending along the hinted `_id` index (zero blocking sort, guaranteeing sequence order for mid-window
 * byte-budget cutoffs); and bounds cursor `batchSize` by [maxBatchSize] (defaulting to [size] for position-only reads
 * that project no payload, or to the partition's adapted cursor batch size for tail stream reads).
 */
internal class MongoWindow(
    partition: Int,
    last: Long,
    end: Long,
    maxBatchSize: Int = Int.MAX_VALUE,
) {
    /** The most documents a collection holds in the window: it holds a sequence once. */
    val size: Int = (end - last).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    /** The cursor `batchSize` requested on the wire: matches [size] up to [maxBatchSize]. */
    val batchSize: Int = size.coerceAtMost(maxBatchSize.coerceAtLeast(1))

    private val range: Bson = Filters.and(
        Filters.eq(PARTITION, partition),
        Filters.gt(ID, positionId(partition, last)),
        Filters.lte(ID, positionId(partition, end)),
    )

    /** The window's streams and placeholders in [collection], in ascending `_id` (sequence) order. */
    fun of(collection: AggregateCollection): FindIterable<Document> =
        collection.committed.find(range).hint(ID_HINT).sort(ID_ASC).limit(size).batchSize(batchSize)

    /**
     * [of] by position alone ([POSITION_PROJECTION]), for a collection a filtered tail passes over: no payload is sent,
     * so the whole window fits one batch, whatever [batchSize] the partition's documents adapted it to (#11619).
     */
    fun ofPositionOnly(collection: AggregateCollection): FindIterable<Document> =
        collection.committed.find(range)
            .projection(POSITION_PROJECTION)
            .hint(ID_HINT)
            .sort(ID_ASC)
            .limit(size)
            .batchSize(size)
}

/** The open blocks and the sequence of [partition]'s counter, read in [session] when given; null without a counter. */
internal fun MongoCollection<Document>.counterOf(partition: Int, session: ClientSession? = null): Document? {
    val filter = Filters.eq(ID, partition)
    val found = if (session == null) find(filter) else find(session, filter)
    return found.projection(COUNTER_PROJECTION).first()
}

/** A primary at [address], and the [election] that made it one; null from a server that names none. */
internal data class ElectedPrimary(val address: ServerAddress, val election: ObjectId?)

/**
 * The primary this client's reads go to, as the driver knows it now; null while it knows none. It asks no server. The
 * driver sends a read to a new primary only once it knows its election, so the same answer before a read and after it
 * says that one primary, in one term, answered all of it.
 */
internal fun MongoClient.electedPrimary(): ElectedPrimary? =
    clusterDescription.serverDescriptions
        .firstOrNull { it.isPrimary }
        ?.let { ElectedPrimary(it.address, it.electionId) }

private val COUNTER_PROJECTION: Bson =
    Projections.fields(Projections.excludeId(), Projections.include(MongoSequencer.BLOCKS, SEQUENCE))

/** Ascending `_id` index order: satisfies `IXSCAN { _id: 1 }` with zero blocking sort. */
internal val ID_ASC: Bson = Sorts.ascending(ID)

/**
 * Position-only projection for [MongoFrontier], [MongoTailReads]'s done-block read-through and the collections a
 * filtered tail passes over: no event payload.
 */
internal val POSITION_PROJECTION: Bson = Projections.include(SEQUENCE, GAP, GAP_TO)
