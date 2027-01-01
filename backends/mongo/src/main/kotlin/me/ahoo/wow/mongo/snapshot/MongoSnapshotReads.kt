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

import com.mongodb.client.MongoClient
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.connection.ClusterType
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ACCESS
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.APPEND_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.CLAIM_EPOCH
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.DELETED
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.FIRST_EVENT_TIME
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.FIRST_OPERATOR
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.KEY_AGGREGATE
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.KEY_TENANT
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.LAST_EVENT_TIME
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.OPERATOR
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.OWNER_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.SCHEDULES
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.SCHEMA_FINGERPRINT
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.SPACE_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.STALE_VERSION
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.STATE
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.STATE_REVISION
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.TENANT_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.VERSION
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.keyOf
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.UnreadableJson
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.StoredHead
import me.ahoo.wow.spi.store.UnknownStoredValues
import org.bson.BsonDocument
import org.bson.BsonMaxKey
import org.bson.BsonMinKey
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException

/**
 * Snapshot document decoding, projections, and topology-aware read filters for [MongoSnapshotStore] (#8930, #10716).
 */
internal object MongoSnapshotReads {
    /** The schedule values of a later version this JVM's snapshot stores read, each warned of once. */
    val unknown = UnknownStoredValues("the snapshots", LoggerFactory.getLogger(UnknownStoredValues::class.java)::warn)

    /** What a rebuild scan reads of each snapshot: its key and the four tag fields without the redundant `_id`. */
    val PENDING_PROJECTION: Bson = Projections.fields(
        Projections.include(TENANT_ID, AGGREGATE_ID, VERSION, CLAIM_EPOCH, SCHEMA_FINGERPRINT, STALE_VERSION),
        Projections.excludeId(),
    )

    /** What a contended save reads of the stored snapshot to decide its single atomic CAS write. */
    val HEAD_PROJECTION: Bson = Projections.fields(
        Projections.include(VERSION, STATE_REVISION, CLAIM_EPOCH, STALE_VERSION),
        Projections.excludeId(),
    )

    /** Decodes a [StoredHead] from a document projected with [HEAD_PROJECTION]. */
    fun headOf(document: Document): StoredHead = StoredHead(
        version = (document[VERSION] as Number).toInt(),
        stateRevision = (document[STATE_REVISION] as Number).toInt(),
        epoch = (document[CLAIM_EPOCH] as Number?)?.toInt() ?: 0,
        staleVersion = (document[STALE_VERSION] as Number?)?.toInt(),
    )

    /** The keys of [tenantId]'s snapshots: one range of `_id`. */
    fun tenantKeys(tenantId: String): Bson = Filters.and(
        Filters.gt(ID, BsonDocument(KEY_TENANT, BsonString(tenantId)).append(KEY_AGGREGATE, BsonMinKey())),
        Filters.lt(ID, BsonDocument(KEY_TENANT, BsonString(tenantId)).append(KEY_AGGREGATE, BsonMaxKey())),
    )

    fun isShardedTopology(client: MongoClient): Boolean {
        val type = client.clusterDescription.type
        return type == ClusterType.SHARDED || type == ClusterType.LOAD_BALANCED
    }

    fun keyFilter(ref: AggregateRef): Bson = Filters.and(
        Filters.eq(ID, keyOf(ref)),
        Filters.eq(TENANT_ID, ref.tenantId),
        Filters.eq(AGGREGATE_ID, ref.id),
    )

    /**
     * Filter of a single-snapshot [MongoSnapshotStore.load]: `_id` alone on a replica set or standalone server so
     * MongoDB takes its `_id` fast path instead of `IXSCAN` + `FETCH`, and with `tenant_id` and `aggregate_id` on a
     * sharded cluster so `mongos` targets one shard (#8930).
     */
    fun loadFilter(ref: AggregateRef, sharded: Boolean, client: MongoClient): Bson =
        if (sharded || isShardedTopology(client)) keyFilter(ref) else Filters.eq(ID, keyOf(ref))

    /**
     * Filter of a batch [MongoSnapshotStore.loadAll]: `_id: { $in: [...] }` alone on replica sets and standalone
     * servers, and with `tenant_id` and `aggregate_id` shard-key predicates on sharded or load-balanced topologies so
     * single-tenant batches route directly to their keys' shards and multi-tenant batches prune untouched tenants
     * instead of scatter-gathering across the whole cluster (#10716). The two predicates are each a set, so they alone
     * would match any tenant of the batch with any of its aggregate ids: `_id` holds the filter to the pairs asked.
     * [refs] are distinct and at least one: [MongoSnapshotStore.loadAll] asks nothing for none.
     */
    fun loadAllFilter(refs: List<AggregateRef>, sharded: Boolean, client: MongoClient): Bson {
        require(refs.isNotEmpty()) { "A batch load needs at least one ref." }
        if (!sharded && !isShardedTopology(client)) {
            return Filters.`in`(ID, refs.map(::keyOf))
        }
        if (refs.size == 1) {
            return keyFilter(refs.single())
        }
        val tenants = refs.map { it.tenantId }.distinct()
        val aggregates = refs.map { it.id }.distinct()
        val tenantFilter = if (tenants.size == 1) {
            Filters.eq(TENANT_ID, tenants.single())
        } else {
            Filters.`in`(TENANT_ID, tenants)
        }
        val aggregateFilter = if (aggregates.size == 1) {
            Filters.eq(AGGREGATE_ID, aggregates.single())
        } else {
            Filters.`in`(AGGREGATE_ID, aggregates)
        }
        return Filters.and(
            Filters.`in`(ID, refs.map(::keyOf)),
            tenantFilter,
            aggregateFilter,
        )
    }

    /**
     * The snapshot of [document]: refused first when it names no append, then null when its schedules hold a rule or
     * misfire this version of Wow cannot read (a later version's): warned of once per value and skipped whole so the
     * caller replays from the log instead of poisoning a batch or overwriting the schedule.
     */
    fun snapshotOf(type: AggregateType, document: Document): SnapshotRecord? {
        val appendId = AppendIds.stored(document[APPEND_ID] as? String, APPEND_ID) {
            "The snapshot of $type/${document[TENANT_ID]}/${document[AGGREGATE_ID]}"
        }
        val schedules = document.get(SCHEDULES, Document::class.java)?.let { stored ->
            try {
                stored.keys.associateWith { key ->
                    val rule = stored.get(key) as? Document ?: run {
                        unknown.warn(SCHEDULES, "unexpected")
                        return null
                    }
                    MongoRules.of(rule)
                }
            } catch (failure: JacksonException) {
                val (field, value) = UnreadableJson.forWarning(failure, SCHEDULES)
                unknown.warn(field, value)
                return null
            }
        }.orEmpty()
        return SnapshotRecord(
            ref = type.ref(document.getString(TENANT_ID), document.getString(AGGREGATE_ID)),
            version = document.getInteger(VERSION),
            schemaFingerprint = document.getString(SCHEMA_FINGERPRINT),
            state = ExactBson.json(document.get(STATE, Document::class.java)),
            scope = Scope(document.getString(OWNER_ID), document.getString(SPACE_ID)),
            deleted = document.getBoolean(DELETED),
            firstEventTime = document.getLong(FIRST_EVENT_TIME),
            lastEventTime = document.getLong(LAST_EVENT_TIME),
            access = AccessValues.normalized(document.get(ACCESS, Document::class.java)),
            operator = MongoOperators.of(document.get(OPERATOR, Document::class.java)),
            firstOperator = MongoOperators.of(document.get(FIRST_OPERATOR, Document::class.java)),
            schedules = schedules,
            stateRevision = document.getInteger(STATE_REVISION),
            epoch = (document[CLAIM_EPOCH] as Number?)?.toInt() ?: 0,
            staleVersion = (document[STALE_VERSION] as Number?)?.toInt(),
            appendId = appendId,
        )
    }
}
