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

import com.mongodb.MongoException
import com.mongodb.ReadConcern
import com.mongodb.ReadPreference
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.FACTS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VOID
import me.ahoo.wow.mongo.log.MongoLogDocuments.Companion.SOURCE_APPEND_ID
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import org.bson.Document
import org.bson.conversions.Bson

/**
 * Where an aggregate's streams are in its log collection: its partition, the filter of its streams (over the version
 * key), its current version, what holds a request's key (its stream, or a void) and whether the primary holds a stream
 * not yet in a majority. It writes one thing, the void of a request ([voidIn]), whose answer is such a lookup.
 */
internal class MongoLogLookups(private val partitions: Int, private val documents: MongoLogDocuments) {
    fun partitionOf(ref: AggregateRef): Int = Partitioner.partitionOf(ref, partitions)

    /**
     * Whether [one]'s and [other]'s appends of one request meet: the key is `(partition, tenant, request)` within the
     * type's collection, so in one partition only.
     */
    fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
        one.type == other.type && one.tenantId == other.tenantId && partitionOf(one) == partitionOf(other)

    /**
     * What holds [requestId]'s key that an append of [ref] meets, the stream committed for it or a void: the request
     * key in [ref]'s partition. An append reads it within its bound ([deadline]); a read of the log without one.
     */
    fun requestIn(
        collection: AggregateCollection,
        ref: AggregateRef,
        requestId: String,
        deadline: AppendDeadline? = null,
    ) = findByRequestIdIn(
        collection,
        Filters.eq(PARTITION, partitionOf(ref)),
        ref.tenantId,
        requestId,
        deadline?.of(collection.committed) ?: collection.committed,
    )

    /** What holds the request key `(tenantId, requestId)` in [partitions]: its stream, a void ([VOID]), or none. */
    fun findByRequestIdIn(
        collection: AggregateCollection,
        partitions: Bson,
        tenantId: String,
        requestId: String,
        reads: MongoCollection<Document> = collection.committed,
    ): RequestLookup? =
        reads.find(Filters.and(partitions, Filters.eq(TENANT_ID, tenantId), Filters.eq(REQUEST_ID, requestId)))
            .projection(FACTS)
            // A stream before a void: across partitions, a request keyed in each may hold both (one key apiece).
            .sort(Sorts.descending(VERSION))
            .first()
            ?.let { found ->
                if (found.getBoolean(VOID, false)) {
                    documents.voidOf(collection.aggregate, found)
                } else {
                    documents.streamOf(collection.aggregate, found)
                }
            }

    /**
     * Voids [requestId] where an append of [ref] meets its key: a document of the request key alone, in [ref]'s
     * partition, marked [VOID], with no sequence, aggregate or version, so no tail, frontier, block, version key or
     * read by aggregate sees it. One insert by a majority within [deadline]; when the request key refuses it, a read
     * says what holds the key: an earlier void, or the stream committed for the request. Either is answered only once a
     * majority has it: the caller gives a key away on the answer, and what a failover rolls back leaves the request
     * free to commit after all. The void keeps [sourceAppendId], left out when null; an earlier void keeps its own.
     */
    fun voidIn(
        collection: AggregateCollection,
        ref: AggregateRef,
        requestId: String,
        sourceAppendId: String?,
        deadline: AppendDeadline,
    ): RequestLookup {
        val voided = RequestLookup.Voided.of(sourceAppendId)
        val void = Document(PARTITION, partitionOf(ref))
            .append(TENANT_ID, ref.tenantId)
            .append(REQUEST_ID, requestId)
            .append(VOID, true)
            .apply { sourceAppendId?.let { append(SOURCE_APPEND_ID, it) } }
        try {
            deadline.of(collection.appends).insertOne(void)
            return voided
        } catch (failure: MongoException) {
            if (!failure.isDuplicateKey()) throw failure
        }
        // What refused it is on the primary, maybe not yet in a majority (an append or a void in flight): read it there,
        // waiting for a majority to have it. One that never gets it fails the read at the deadline.
        val primary = collection.log.withReadConcern(ReadConcern.LINEARIZABLE)
            .withReadPreference(ReadPreference.primary())
        return requestIn(collection, ref, requestId, deadline)
            ?: findByRequestIdIn(
                collection,
                Filters.eq(PARTITION, partitionOf(ref)),
                ref.tenantId,
                requestId,
                deadline.of(primary),
            )
            // Rolled back by a failover since it refused the void: nothing holds the key, and a void of it can stand.
            ?: throw StorageBusyException(
                "What refused a void of the request $requestId of $ref is gone again, as a failover rolls back " +
                    "what no majority held; retry later.",
            )
    }

    /**
     * [ref]'s current version, which an append that conflicted reads within its bound ([deadline]): projected to
     * [VERSION] alone (excluding `_id`) over the version key (`version >= 1`) so MongoDB answers from the index
     * without fetching the stream document or its event payloads (#9282).
     */
    fun currentVersion(collection: AggregateCollection, ref: AggregateRef, deadline: AppendDeadline): Int =
        deadline.of(collection.committed)
            .find(versionFilter(ref))
            .sort(Sorts.descending(VERSION))
            .projection(VERSION_ONLY)
            .limit(1)
            .first()
            ?.getInteger(VERSION) ?: 0

    /**
     * Whether the primary, as it stands (`local`), holds [stream]'s request at [stream]'s version: one read of its
     * version key's slot within [deadline]. A majority read may not show it yet; a failure is thrown.
     */
    fun heldOnPrimary(collection: AggregateCollection, stream: EventStreamRecord, deadline: AppendDeadline): Boolean =
        deadline.of(collection.log.withReadConcern(ReadConcern.LOCAL).withReadPreference(ReadPreference.primary()))
            .find(
                Filters.and(
                    Filters.eq(PARTITION, partitionOf(stream.ref)),
                    Filters.eq(AGGREGATE_ID, stream.ref.id),
                    Filters.eq(TENANT_ID, stream.ref.tenantId),
                    Filters.eq(VERSION, stream.version),
                    Filters.eq(REQUEST_ID, stream.requestId),
                ),
            )
            .projection(Projections.include(ID))
            .first() != null

    /**
     * The streams of [ref] with a positive version (`version >= 1`, matching every stream and the partial
     * `version_key` index without `$exists`, which prevents a covered index scan).
     */
    internal fun versionFilter(ref: AggregateRef): Bson = Filters.and(
        Filters.eq(PARTITION, partitionOf(ref)),
        Filters.eq(AGGREGATE_ID, ref.id),
        Filters.eq(TENANT_ID, ref.tenantId),
        Filters.gte(VERSION, 1),
    )

    /**
     * The streams of [ref]. The version key is a partial index over the documents with a version, so
     * a read uses it only when its filter implies one: a lookup of the latest stream by its key alone would scan the
     * collection.
     */
    fun refFilter(ref: AggregateRef): Bson = Filters.and(
        Filters.eq(PARTITION, partitionOf(ref)),
        Filters.eq(AGGREGATE_ID, ref.id),
        Filters.eq(TENANT_ID, ref.tenantId),
        Filters.exists(VERSION),
    )

    internal companion object {
        /** Projection for [currentVersion]: version alone, excluding `_id` so `version_key` covers the query. */
        val VERSION_ONLY: Bson = Projections.fields(Projections.include(VERSION), Projections.excludeId())
    }
}

/** The outcome of an append whose request key [held] holds: its committed stream's duplicate, or the void's. */
internal fun heldBy(held: RequestLookup): AppendOutcome = when (held) {
    is EventStreamRecord -> AppendOutcome.AlreadyCommitted(held)
    is RequestLookup.Voided -> AppendOutcome.Voided.of(held.sourceAppendId)
}
