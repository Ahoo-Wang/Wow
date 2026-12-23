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
import com.mongodb.connection.ClusterType
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.UnknownStoredValues
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.Document
import org.bson.conversions.Bson
import tools.jackson.core.JacksonException

/**
 * Snapshot document decoding and shard-aware read filters for [MongoSnapshotStore].
 */
internal object MongoSnapshotDocuments {
    /** The schedule values of a later version this JVM's snapshot stores read, each warned of once. */
    val unknown = UnknownStoredValues("the snapshots")

    fun isShardedTopology(client: MongoClient): Boolean {
        val type = client.clusterDescription.type
        return type == ClusterType.SHARDED || type == ClusterType.LOAD_BALANCED
    }

    fun keyFilter(ref: AggregateRef): Bson = Filters.and(
        Filters.eq(MongoSnapshotStore.ID, MongoSnapshotStore.keyOf(ref)),
        Filters.eq(MongoSnapshotStore.TENANT_ID, ref.tenantId),
        Filters.eq(MongoSnapshotStore.AGGREGATE_ID, ref.id),
    )

    fun loadFilter(ref: AggregateRef, sharded: Boolean, client: MongoClient): Bson =
        if (sharded || isShardedTopology(client)) {
            keyFilter(ref)
        } else {
            Filters.eq(MongoSnapshotStore.ID, MongoSnapshotStore.keyOf(ref))
        }

    fun loadAllFilter(refs: Collection<AggregateRef>, sharded: Boolean, client: MongoClient): Bson {
        val unique = refs.toList()
        if (!sharded && !isShardedTopology(client)) {
            return Filters.`in`(MongoSnapshotStore.ID, unique.map(MongoSnapshotStore::keyOf))
        }
        if (unique.size == 1) {
            return keyFilter(unique.single())
        }
        val tenants = unique.map { it.tenantId }.distinct()
        val tenantFilter = if (tenants.size == 1) {
            Filters.eq(MongoSnapshotStore.TENANT_ID, tenants.single())
        } else {
            Filters.`in`(MongoSnapshotStore.TENANT_ID, tenants)
        }
        return Filters.and(
            Filters.`in`(MongoSnapshotStore.ID, unique.map(MongoSnapshotStore::keyOf)),
            tenantFilter,
            Filters.`in`(MongoSnapshotStore.AGGREGATE_ID, unique.map { it.id }.distinct()),
        )
    }

    /**
     * The snapshot of [document], or null when its schedules hold a rule or misfire this version of Wow cannot read
     * (a later version's): warned of once per value and skipped whole so the caller replays from the log instead of
     * poisoning a batch or overwriting the schedule.
     */
    fun snapshotOf(type: AggregateType, document: Document): SnapshotRecord? {
        val schedules = document.get(MongoSnapshotStore.SCHEDULES, Document::class.java)?.let { stored ->
            try {
                stored.keys.associateWith { key ->
                    val rule = stored.get(key) as? Document ?: run {
                        unknown.warn(MongoSnapshotStore.SCHEDULES, "unexpected")
                        return null
                    }
                    MongoRules.of(rule)
                }
            } catch (failure: JacksonException) {
                val (field, value) = MongoRules.unreadableForWarning(failure, MongoSnapshotStore.SCHEDULES)
                unknown.warn(field, value)
                return null
            }
        }.orEmpty()
        return SnapshotRecord(
            ref = type.ref(
                document.getString(MongoSnapshotStore.TENANT_ID),
                document.getString(MongoSnapshotStore.AGGREGATE_ID),
            ),
            version = document.getInteger(MongoSnapshotStore.VERSION),
            schemaFingerprint = document.getString(MongoSnapshotStore.SCHEMA_FINGERPRINT),
            state = ExactBson.json(document.get(MongoSnapshotStore.STATE, Document::class.java)),
            scope = Scope(
                document.getString(MongoSnapshotStore.OWNER_ID),
                document.getString(MongoSnapshotStore.SPACE_ID),
            ),
            deleted = document.getBoolean(MongoSnapshotStore.DELETED),
            firstEventTime = document.getLong(MongoSnapshotStore.FIRST_EVENT_TIME),
            lastEventTime = document.getLong(MongoSnapshotStore.LAST_EVENT_TIME),
            access = AccessValues.normalized(document.get(MongoSnapshotStore.ACCESS, Document::class.java)),
            operator = MongoOperators.of(document.get(MongoSnapshotStore.OPERATOR, Document::class.java)),
            firstOperator = MongoOperators.of(document.get(MongoSnapshotStore.FIRST_OPERATOR, Document::class.java)),
            schedules = schedules,
            stateRevision = document.getInteger(MongoSnapshotStore.STATE_REVISION),
        )
    }
}
