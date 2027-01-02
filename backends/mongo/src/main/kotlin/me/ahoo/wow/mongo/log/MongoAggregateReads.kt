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

import com.mongodb.client.MongoClient
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Field
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.forEachClosing
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.BRANCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.COMMAND_TYPE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.FACTS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.KEY_CHANGES
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.mongo.mongoRead
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.VersionPages
import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonString
import org.bson.conversions.Bson

/**
 * The reads of one aggregate's streams in a context's log on MongoDB, each by the version key in the aggregate's
 * collection as a majority committed it ([AggregateCollection.committed]): a range of streams or of entries, the tail
 * with the request keys before it, a version's position, and the stream of a request. A tail read records the
 * sequence of the last stream it read, with its version ([lastSequences]), so the append of the next version lands
 * after it without reading it; an aggregate whose tail goes on past the page reads it.
 */
internal class MongoAggregateReads(
    private val client: MongoClient,
    private val standalone: Boolean,
    private val dispatcher: CoroutineDispatcher,
    private val collections: MongoLogCollections,
    private val documents: MongoLogDocuments,
    private val lookups: MongoLogLookups,
    /** Each aggregate's last sequence as the log saw it, which a tail read records. */
    private val lastSequences: LastSequences,
    partitions: Int,
) {
    /** Every partition of the log: a lookup of the request key without the aggregate seeks it in each. */
    private val everyPartition: Bson = Filters.`in`(PARTITION, (0 until partitions).toList())

    /**
     * A page of [VersionPages.SIZE] streams a `find`, each emitted before the next is read. When [point] is non-null,
     * opens a short-lived causal session per page so reads inside [MongoClaimedLog] are ordered at or after the
     * linearizable claim read.
     */
    fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int, point: MongoReadPoint?): Flow<EventStreamRecord> =
        VersionPages.byVersion(fromVersion, toVersion, EventStreamRecord::version) { from ->
            dispatcher.mongo {
                val collection = collections.of(ref.type)
                val filter = Filters.and(
                    lookups.refFilter(ref),
                    Filters.gte(VERSION, from),
                    Filters.lte(VERSION, toVersion),
                )
                point.withCausalSession(client, standalone) { session ->
                    val found = if (session == null) {
                        collection.committed.find(filter)
                    } else {
                        collection.committed.find(session, filter)
                    }
                    found.projection(FACTS)
                        .sort(Sorts.ascending(VERSION))
                        .limit(VersionPages.SIZE)
                        .batchSize(VersionPages.SIZE)
                        .mapClosing { documents.streamOf(collection.aggregate, it) }
                }
            }
        }

    /**
     * All non-null [KeyChanges] of [ref] from [fromVersion] onward in version order, served by the partial
     * `key_changes_ix` index on majority-committed documents.
     */
    suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        val collection = dispatcher.mongo { collections.of(ref.type) }
        val filter = Filters.and(
            lookups.refFilter(ref),
            Filters.gte(VERSION, fromVersion),
            Filters.exists(KEY_CHANGES),
        )
        return dispatcher.mongoRead {
            collection.committed.find(filter)
                .projection(KEY_CHANGES_PROJECTION)
                .sort(Sorts.ascending(VERSION))
                .mapClosing { KeyChanges.ofText(it.getString(KEY_CHANGES)) }
        }
    }

    /**
     * One aggregation: the first page of the tail by the version key, a number of streams and never a range of versions
     * ([me.ahoo.wow.spi.log.EventLog.readTail]), then, through `$unionWith` on the same collection, the request keys of
     * the latest streams before it, newest first. The first batch holds them all ([READ_TAIL_BATCH]), so a read is one
     * command. Its stages are BSON already ([tailStages]): the driver renders builders on every call, and the last
     * stage once more.
     */
    suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        require(earlier >= 0) { "At most a non-negative number of earlier requests." }
        return dispatcher.mongo {
            val collection = collections.of(ref.type)
            val pipeline = tailStages(ref, fromVersion, earlier, collection.name)
            val streams = ArrayList<EventStreamRecord>()
            val requests = ArrayList<CommittedRequest>()
            var last: LastSequence? = null
            collection.committed.aggregate(pipeline).batchSize(earlier + READ_TAIL_BATCH).forEachClosing { document ->
                val version = document.getInteger(VERSION)
                if (last.let { it == null || version > it.version }) {
                    last = LastSequence(version, document.getLong(SEQUENCE))
                }
                if (document.getInteger(BRANCH) == 0) {
                    streams += documents.streamOf(collection.aggregate, document)
                } else {
                    requests += CommittedRequest(
                        document.getInteger(VERSION),
                        document.getString(REQUEST_ID),
                        document.getString(COMMAND_TYPE),
                    )
                }
            }
            streams.sortBy { it.version }
            requests.sortByDescending { it.version }
            last?.let { lastSequences[ref] = it }
            AggregateTail(streams, requests)
        }
    }

    /** A page of [VersionPages.SIZE] entries a `find`, as [read]. */
    fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        VersionPages.byVersion(fromVersion, toVersion, { it.stream.version }) { from ->
            dispatcher.mongo {
                val collection = collections.of(ref.type)
                collection.committed.find(
                    Filters.and(lookups.refFilter(ref), Filters.gte(VERSION, from), Filters.lte(VERSION, toVersion)),
                )
                    .sort(Sorts.ascending(VERSION))
                    .limit(VersionPages.SIZE)
                    .batchSize(VersionPages.SIZE)
                    .mapClosing { documents.entryOf(collection.aggregate, it) }
            }
        }

    suspend fun positionOf(ref: AggregateRef, version: Int, point: MongoReadPoint?): LogPosition? = dispatcher.mongo {
        val collection = collections.of(ref.type)
        val filter = Filters.and(lookups.refFilter(ref), Filters.eq(VERSION, version))
        point.withCausalSession(client, standalone) { session ->
            val found = if (session == null) {
                collection.committed.find(filter)
            } else {
                collection.committed.find(session, filter)
            }
            found.projection(POSITION_PROJECTION)
                .first()
                ?.let { LogPosition(it.getInteger(PARTITION), it.getLong(SEQUENCE)) }
        }
    }

    /**
     * What holds [requestId]'s key in [ref]'s partition of its collection, its stream or a void: one indexed find.
     * The request key is unique within a partition, which is what an append of [ref] meets.
     */
    suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        dispatcher.mongo {
            lookups.requestIn(collections.of(ref.type), ref, requestId)
        }

    /**
     * What holds [requestId]'s key within [tenantId] in [type]'s collection, in any partition, its stream or a void:
     * one find, an index seek per partition.
     */
    suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        dispatcher.mongo { lookups.findByRequestIdIn(collections.of(type), everyPartition, tenantId, requestId) }

    /** [readTail]'s stages, as BSON: the dynamic matches and the keys' limit built here, the rest rendered once. */
    private fun tailStages(ref: AggregateRef, fromVersion: Int, earlier: Int, collection: String): List<Bson> {
        fun versions(operator: String) = BsonDocument(
            "\$match",
            BsonDocument(PARTITION, BsonInt32(lookups.partitionOf(ref)))
                .append(AGGREGATE_ID, BsonString(ref.id))
                .append(TENANT_ID, BsonString(ref.tenantId))
                .append(VERSION, BsonDocument(operator, BsonInt32(fromVersion))),
        )
        val tail = listOf(versions("\$gte"), TAIL_ORDER, TAIL_PAGE, TAIL_FACTS, TAIL_BRANCH)
        if (earlier == 0) return tail
        val keys = BsonArray(
            listOf(versions("\$lt"), KEYS_ORDER, BsonDocument("\$limit", BsonInt32(earlier)), KEYS_FIELDS, KEYS_BRANCH),
        )
        return tail + BsonDocument("\$unionWith", BsonDocument("coll", BsonString(collection)).append("pipeline", keys))
    }

    internal companion object {
        /**
         * What [readTail]'s first batch may hold beyond the earlier request keys: more than a page of the tail, so a
         * full page never fills the batch, which would leave the cursor open for one more command.
         */
        const val READ_TAIL_BATCH = 1000

        /** The fixed stages of [readTail], rendered once. */
        private val TAIL_ORDER = Aggregates.sort(Sorts.ascending(VERSION)).toBsonDocument()
        private val TAIL_PAGE = Aggregates.limit(VersionPages.SIZE).toBsonDocument()
        private val TAIL_FACTS = Aggregates.project(FACTS).toBsonDocument()
        private val TAIL_BRANCH = Aggregates.addFields(Field(BRANCH, 0)).toBsonDocument()
        private val KEYS_ORDER = Aggregates.sort(Sorts.descending(VERSION)).toBsonDocument()
        private val POSITION_PROJECTION =
            Projections.fields(Projections.include(PARTITION, SEQUENCE), Projections.excludeId())
        private val KEY_CHANGES_PROJECTION =
            Projections.fields(Projections.include(KEY_CHANGES), Projections.excludeId())
        private val KEYS_FIELDS = Aggregates.project(
            Projections.fields(
                Projections.include(VERSION, REQUEST_ID, COMMAND_TYPE, SEQUENCE),
                Projections.excludeId(),
            ),
        ).toBsonDocument()
        private val KEYS_BRANCH = Aggregates.addFields(Field(BRANCH, 1)).toBsonDocument()
    }
}
