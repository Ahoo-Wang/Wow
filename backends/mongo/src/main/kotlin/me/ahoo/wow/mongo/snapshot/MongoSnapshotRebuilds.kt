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

package me.ahoo.wow.mongo.snapshot

import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.mongo.mongoRead
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.CLAIM_EPOCH
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.LAST_EVENT_TIME
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.SCHEMA_FINGERPRINT
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.STALE_VERSION
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.TENANT_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.VERSION
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.collectionName
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.keyOf
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotRetraction
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.bson.Document
import org.bson.conversions.Bson
import java.util.concurrent.TimeUnit

/**
 * The part of a [MongoSnapshotStore]'s rebuild control plane that finds the snapshots a rebuild visits and moves them
 * back: [pending], [retract], [committedAfter] and [outdated]. The last two make sure of no collection: one that is
 * missing, or recorded removed, holds nothing.
 */
internal class MongoSnapshotRebuilds(
    private val database: MongoDatabase,
    private val context: String,
    private val dispatcher: CoroutineDispatcher,
    private val tables: MongoSnapshotTables,
    /** The store's aggregate types whose collection was removed under its record. */
    private val removed: MutableSet<String>,
    /** An aggregate type's collection, made sure of; null once it was removed under its record. */
    private val collectionOf: (aggregate: String) -> MongoCollection<Document>?,
) {
    /** Each step a dispatcher call and one `find` along `_id`, in one batch: a node that stops waits for one step only. */
    suspend fun pending(
        type: AggregateType,
        epoch: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<PendingSnapshot> = PendingSnapshots.scan(after, limit) { last, keys ->
        dispatcher.mongo {
            require(type.context == context) { "$type is not in context $context." }
            val snapshots = collectionOf(type.name) ?: return@mongo null
            snapshots.step(last, keys, MongoSnapshotReads.PENDING_PROJECTION) { doc ->
                val storedEpoch = (doc[CLAIM_EPOCH] as Number?)?.toInt() ?: 0
                val staleVersion = (doc[STALE_VERSION] as Number?)?.toInt()
                val tag = if (storedEpoch != epoch || staleVersion != null) {
                    SnapshotTag(
                        version = doc.getInteger(VERSION),
                        epoch = storedEpoch,
                        schemaFingerprint = doc.getString(SCHEMA_FINGERPRINT),
                        staleVersion = staleVersion,
                    )
                } else {
                    null
                }
                PendingSnapshots.Key(refOf(type, doc), tag)
            }
        }
    }

    /** [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.retract] as one write, its filter the tag's four fields. */
    suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
        require(ref.type.context == context) { "$ref is not in context $context." }
        if (!SnapshotRetraction.admits(ref, before, snapshot)) return false
        return dispatcher.mongo {
            val snapshots = collectionOf(ref.type.name) ?: return@mongo false
            val stored = MongoSnapshotWrites.tagGuardOf(ref, before)
            if (snapshot == null) {
                snapshots.deleteOne(stored).deletedCount == 1L
            } else {
                MongoFailures.refusing("the snapshot of $ref") {
                    snapshots.updateOne(stored, MongoSnapshotWrites.writeOf(snapshot, snapshot.version))
                        .matchedCount == 1L
                }
            }
        }
    }

    /**
     * [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.committedAfter] in the steps of [PendingSnapshots.scanRefs]: no
     * index holds the commit times, so each step reads the next keys along `_id`, as [pending] does.
     */
    suspend fun committedAfter(
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> {
        require(type.context == context) { "$type is not in context $context." }
        require(limit >= 1) { "A page holds at least one ref." }
        return PendingSnapshots.scanRefs(after, limit) { last, keys ->
            dispatcher.mongoRead {
                val snapshots = readable(type) ?: return@mongoRead null
                snapshots.step(last, keys, COMMITTED_PROJECTION) { doc ->
                    val listed = (doc[LAST_EVENT_TIME] as Number).toLong() > commitTime
                    PendingSnapshots.RefKey(refOf(type, doc), listed)
                }
            }
        }
    }

    /** [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.outdated], a scan that ends at the first document it finds. */
    suspend fun outdated(type: AggregateType, fingerprint: String): Boolean = dispatcher.mongoRead {
        require(type.context == context) { "$type is not in context $context." }
        require(fingerprint.isNotBlank() && SnapshotRecord.WITHOUT !in fingerprint) {
            "A schema fingerprint is non-blank and carries no '${SnapshotRecord.WITHOUT}' suffix."
        }
        val snapshots = readable(type) ?: return@mongoRead false
        val rawFingerprint = Document("\$ifNull", listOf("\$$SCHEMA_FINGERPRINT", ""))
        val base = Document(
            "\$arrayElemAt",
            listOf(
                Document("\$split", listOf(rawFingerprint, SnapshotRecord.WITHOUT)),
                0,
            ),
        )
        val filter = Document("\$expr", Document("\$ne", listOf(base, fingerprint)))
        snapshots
            .withTimeout(OUTDATED_CLIENT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .find(filter)
            .maxTime(OUTDATED_SERVER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .projection(Projections.include(ID))
            .limit(1)
            .first() != null
    }

    /**
     * [type]'s collection as it is, made sure of in no way: a read of one that does not exist finds nothing and creates
     * nothing. Null when its table is recorded removed, which this store remembers from then on.
     */
    private fun readable(type: AggregateType): MongoCollection<Document>? {
        if (type.name in removed) return null
        val name = collectionName(context, type.name)
        if (tables.isRemovedPersisted(name)) {
            removed += type.name
            return null
        }
        return database.getCollection(name)
    }

    /** The next [keys] documents after [last] (null: from the first) in key order, [projection] of each, in one batch. */
    private fun <T> MongoCollection<Document>.step(
        last: AggregateRef?,
        keys: Int,
        projection: Bson,
        transform: (Document) -> T,
    ): List<T> = find(last?.let { Filters.gt(ID, keyOf(it)) } ?: Filters.empty())
        .projection(projection)
        .sort(Sorts.ascending(ID))
        .limit(keys).batchSize(keys).mapClosing(transform)

    private fun refOf(type: AggregateType, document: Document): AggregateRef =
        type.ref(document.getString(TENANT_ID), document.getString(AGGREGATE_ID))

    private companion object {
        /** What a step of [committedAfter] reads of each snapshot: its key and its last commit's time. */
        private val COMMITTED_PROJECTION: Bson = Projections.fields(
            Projections.include(TENANT_ID, AGGREGATE_ID, LAST_EVENT_TIME),
            Projections.excludeId(),
        )

        private const val OUTDATED_CLIENT_TIMEOUT_MS = 120_000L
        private const val OUTDATED_SERVER_TIMEOUT_MS = 115_000L
    }
}
