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

import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ACCESS
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.DELETED
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.FIRST_EVENT_TIME
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.FIRST_OPERATOR
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ID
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
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonNull
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.conversions.Bson

/**
 * The writes of a [MongoSnapshotStore]: a snapshot's guard and its update, one for a save alone and for a batch alike.
 *
 * - **The update** is a modifier `$set` of every field a snapshot has ([fieldsOf]), so a value is always written as it
 *   is, whatever it reads like, and a field name holding dots or dollars too. An upsert's insert takes the key's
 *   fields from the filter's equalities, so the stored document is the same, field for field, however it was written.
 * - **The guard** ([guardOf]): the key, the key's two fields (the shard key of a sharded collection), a lower stored
 *   version, of the same or a lower state revision. A write of an older or the same version matches nothing.
 * - **A batch's guard** ([unmarkedGuardOf]) adds that the document carries no stale mark, so that one update both
 *   writes the snapshot and leaves no mark behind. A marked document matches nothing either: its upsert meets the key,
 *   and the snapshot is saved alone ([MongoSnapshotStore]), whose write reads the mark and clears it when it is of a
 *   version up to its own. A mark exists only while a rebuild has an aggregate to rewrite: after an operator's or an
 *   access walk's mark, a save refused for a higher state revision, or a write of an incomplete snapshot; the
 *   aggregate's next complete save clears it.
 * - **An incomplete snapshot** ([SnapshotRecord.incomplete]) is marked stale by its own update, whose `$max` keeps a
 *   mark of a higher version and needs no field of the document read. So its write clears nothing after it, and its
 *   batch's guard asks for no unmarked document: one update does all of it, over a marked document too.
 */
internal object MongoSnapshotWrites {
    /** The filter of [snapshot]'s save, as BSON. */
    fun guardOf(snapshot: SnapshotRecord): BsonDocument = BsonDocument(ID, keyOf(snapshot.ref))
        .append(TENANT_ID, BsonString(snapshot.ref.tenantId))
        .append(AGGREGATE_ID, BsonString(snapshot.ref.id))
        .append(VERSION, BsonDocument("\$lt", BsonInt32(snapshot.version)))
        .append(STATE_REVISION, BsonDocument("\$lte", BsonInt32(snapshot.stateRevision)))

    /**
     * [guardOf] over a document that carries no stale mark, or over any for an incomplete [snapshot], whose write leaves
     * none to clear: the filter of [snapshot]'s write in a batch.
     */
    fun unmarkedGuardOf(snapshot: SnapshotRecord): BsonDocument = guardOf(snapshot).also {
        if (!snapshot.incomplete) it.append(STALE_VERSION, BsonDocument("\$exists", BsonBoolean.FALSE))
    }

    /**
     * The filter of the write that clears the stale mark [marked] that [snapshot]'s write found, null when it leaves the
     * mark: there was none, it is of a version above [snapshot]'s, or [snapshot] is incomplete and stays stale itself.
     *
     * It names [snapshot]'s own fingerprint, since another node may write between the two: an incomplete snapshot of the
     * same version, written over this one, carries a mark of that version which this write must not take from it.
     */
    fun clearGuardOf(snapshot: SnapshotRecord, marked: Number?): Bson? =
        if (marked == null || marked.toLong() > snapshot.version || snapshot.incomplete) {
            null
        } else {
            BsonDocument(ID, keyOf(snapshot.ref))
                .append(TENANT_ID, BsonString(snapshot.ref.tenantId))
                .append(AGGREGATE_ID, BsonString(snapshot.ref.id))
                .append(STALE_VERSION, BsonDocument("\$lte", BsonInt32(snapshot.version)))
                .append(SCHEMA_FINGERPRINT, BsonString(snapshot.schemaFingerprint))
        }

    /**
     * The update of [snapshot]'s save: every field set to its value, plus [ACCESS_NULL] naming the declared access
     * attributes held as explicit null ([nullsOf]), set when non-empty and unset otherwise so a save never leaves a
     * stale marker behind (#7425); an incomplete [snapshot] is also marked stale at its version, or left so at a higher.
     */
    fun updateOf(snapshot: SnapshotRecord): BsonDocument {
        val nulls = nullsOf(snapshot.access)
        val set = fieldsOf(snapshot)
        val update = if (nulls.isEmpty()) {
            BsonDocument("\$set", set).append("\$unset", BsonDocument(ACCESS_NULL, BsonString("")))
        } else {
            BsonDocument("\$set", set.append(ACCESS_NULL, BsonArray(nulls.map(::BsonString))))
        }
        if (snapshot.incomplete) {
            update.append("\$max", BsonDocument(STALE_VERSION, BsonInt32(snapshot.version)))
        }
        return update
    }

    /**
     * The field of a snapshot document that names, sorted, each declared access attribute it holds as an explicit
     * null; absent when there is none. A policy's `IS_NULL` of a declared attribute compiles to an equality on this
     * field, answered index-only by its partial multikey index ([me.ahoo.wow.mongo.query.MongoQueryIndexes], #7425).
     */
    const val ACCESS_NULL = "access_null"

    /** The declared attributes [access] holds as null, sorted, built-ins excluded. */
    fun nullsOf(access: Map<String, Any?>): List<String> =
        AccessValues.declared(access).filterValues { it == null }.keys.sorted()

    /**
     * The fields a save writes of [snapshot], as BSON: the driver writes them without rendering or looking a codec up
     * (the state included, [ExactBson.bson]).
     */
    fun fieldsOf(snapshot: SnapshotRecord): BsonDocument = BsonDocument()
        .append(VERSION, BsonInt32(snapshot.version))
        .append(SCHEMA_FINGERPRINT, BsonString(snapshot.schemaFingerprint))
        .append(STATE, ExactBson.bson(snapshot.state))
        .append(OWNER_ID, stringOf(snapshot.scope.ownerId))
        .append(SPACE_ID, stringOf(snapshot.scope.spaceId))
        .append(DELETED, BsonBoolean.valueOf(snapshot.deleted))
        .append(FIRST_EVENT_TIME, BsonInt64(snapshot.firstEventTime))
        .append(LAST_EVENT_TIME, BsonInt64(snapshot.lastEventTime))
        .append(ACCESS, MongoAccess.bson(snapshot.access))
        .append(OPERATOR, MongoOperators.bson(snapshot.operator))
        .append(FIRST_OPERATOR, MongoOperators.bson(snapshot.firstOperator))
        .append(SCHEDULES, schedulesOf(snapshot.schedules))
        .append(STATE_REVISION, BsonInt32(snapshot.stateRevision))

    private fun stringOf(value: String?): BsonValue = value?.let(::BsonString) ?: BsonNull.VALUE

    private fun schedulesOf(schedules: Map<String, ScheduleRule>) = BsonDocument().apply {
        schedules.forEach { (name, rule) -> put(name, MongoRules.bson(rule)) }
    }
}
