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

import com.mongodb.client.model.Filters
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ACCESS
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.CLAIM_EPOCH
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
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonNull
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.Document
import org.bson.conversions.Bson

/**
 * The writes of a [MongoSnapshotStore]: a snapshot's guards and updates, for a save alone, a batch, and a tag-CAS
 * rewrite.
 *
 * - **The update** is a modifier `$set` of every field a snapshot has ([fieldsOf]), so a value is always written as it
 *   is, whatever it reads like, and a field name holding dots or dollars too. An upsert's insert takes the key's
 *   fields from the filter's equalities, so the stored document is the same, field for field, however it was written.
 * - **The guard** ([guardOf]): the key, the key's two fields (the shard key of a sharded collection), a lower stored
 *   version, of the same or a lower state revision. A write of an older or the same version matches nothing.
 * - **A batch's guard** ([unmarkedGuardOf]) adds that the stored `claim_epoch` is not above the incoming epoch
 *   (treating missing `claim_epoch` as 0 via `$not: {$gt: epoch}`) and, for a complete snapshot, that the document
 *   carries no stale mark, so that one update both writes the snapshot and guarantees `Written`. Any marked, refused,
 *   or higher-epoch document meets the key on upsert and falls back to the per-row save, which distinguishes
 *   `Written`, `WrittenPending`, `Refused`, and `RefusedPending`.
 * - **An incomplete snapshot** ([SnapshotRecord.incomplete]) is marked stale by its own update, whose `$max` keeps a
 *   mark of a higher version and needs no field of the document read.
 */
internal object MongoSnapshotWrites {
    /** The filter of [snapshot]'s save, as BSON. */
    fun guardOf(snapshot: SnapshotRecord): BsonDocument = BsonDocument(ID, keyOf(snapshot.ref))
        .append(TENANT_ID, BsonString(snapshot.ref.tenantId))
        .append(AGGREGATE_ID, BsonString(snapshot.ref.id))
        .append(VERSION, BsonDocument("\$lt", BsonInt32(snapshot.version)))
        .append(STATE_REVISION, BsonDocument("\$lte", BsonInt32(snapshot.stateRevision)))

    /**
     * [guardOf] over a document whose `claim_epoch` is not above [snapshot]'s epoch (missing treated as 0), and that
     * carries no stale mark when [snapshot] is complete: the filter of [snapshot]'s write in a batch.
     */
    fun unmarkedGuardOf(snapshot: SnapshotRecord): BsonDocument = guardOf(snapshot).also {
        it.append(CLAIM_EPOCH, BsonDocument("\$not", BsonDocument("\$gt", BsonInt32(snapshot.epoch))))
        if (!snapshot.incomplete) it.append(STALE_VERSION, BsonDocument("\$exists", BsonBoolean.FALSE))
    }

    /**
     * The filter of the write that clears the stale mark [marked] that [snapshot]'s write found, null when it leaves the
     * mark: there was none, it is of a version above [snapshot]'s, or [snapshot] is incomplete and stays stale itself.
     *
     * It names [snapshot]'s own version, epoch, and fingerprint, since another node may write between the two.
     */
    fun clearGuardOf(snapshot: SnapshotRecord, marked: Number?): Bson? =
        if (marked == null || marked.toLong() > snapshot.version || snapshot.incomplete) {
            null
        } else {
            BsonDocument(ID, keyOf(snapshot.ref))
                .append(TENANT_ID, BsonString(snapshot.ref.tenantId))
                .append(AGGREGATE_ID, BsonString(snapshot.ref.id))
                .append(VERSION, BsonInt32(snapshot.version))
                .append(CLAIM_EPOCH, BsonInt32(snapshot.epoch))
                .append(STALE_VERSION, BsonDocument("\$lte", BsonInt32(snapshot.version)))
                .append(SCHEMA_FINGERPRINT, BsonString(snapshot.schemaFingerprint))
        }

    /**
     * The filter of the follow-up mark after a lower-epoch save replaced a higher-epoch row: pins the written
     * `(version, claim_epoch)` so a concurrent rebuild or newer save is never marked stale.
     */
    fun lowerEpochMarkGuardOf(snapshot: SnapshotRecord): Bson = BsonDocument(ID, keyOf(snapshot.ref))
        .append(TENANT_ID, BsonString(snapshot.ref.tenantId))
        .append(AGGREGATE_ID, BsonString(snapshot.ref.id))
        .append(VERSION, BsonInt32(snapshot.version))
        .append(CLAIM_EPOCH, BsonInt32(snapshot.epoch))

    /**
     * The filter of the stale-mark update after a save is refused: matches when the stored row has a higher state
     * revision, already carries a stale mark, or (strictly asymmetric, when [snapshot]'s epoch is claimed) has a lower
     * `claim_epoch` than [snapshot]'s (missing treated as 0 via `$not: {$gte: epoch}`).
     */
    fun refusedPendingGuardOf(snapshot: SnapshotRecord): Bson {
        val reasons = ArrayList<Bson>(3)
        reasons += Filters.and(
            Filters.lt(VERSION, snapshot.version),
            Filters.gt(STATE_REVISION, snapshot.stateRevision),
        )
        reasons += Filters.and(
            Filters.gte(VERSION, snapshot.version),
            Filters.ne(STALE_VERSION, null),
        )
        if (snapshot.epoch > 0) {
            reasons += Filters.and(
                Filters.gte(VERSION, snapshot.version),
                BsonDocument(CLAIM_EPOCH, BsonDocument("\$not", BsonDocument("\$gte", BsonInt32(snapshot.epoch)))),
            )
        }
        return Filters.and(MongoSnapshotReads.keyFilter(snapshot.ref), Filters.or(reasons))
    }

    /** Pipeline update raising `stale_version` to `max(stored.stale_version, stored.version, snapshot.version)`. */
    fun markRefusedStaleUpdate(snapshot: SnapshotRecord): List<Bson> = listOf(
        Document(
            "\$set",
            Document(
                STALE_VERSION,
                Document("\$max", listOf("\$$STALE_VERSION", "\$$VERSION", snapshot.version)),
            ),
        ),
    )

    /**
     * The four-field tag-CAS filter of [MongoSnapshotStore.rewrite]: matches the exact `(version, claim_epoch,
     * schema_fingerprint, stale_version)` of [before] (missing `claim_epoch` treated as 0).
     */
    fun rewriteGuardOf(snapshot: SnapshotRecord, before: SnapshotTag): Bson {
        val epochFilter = if (before.epoch == 0) {
            Filters.or(Filters.eq(CLAIM_EPOCH, 0), Filters.exists(CLAIM_EPOCH, false))
        } else {
            Filters.eq(CLAIM_EPOCH, before.epoch)
        }
        val staleFilter = before.staleVersion?.let { Filters.eq(STALE_VERSION, it) }
            ?: Filters.eq(STALE_VERSION, null)
        return Filters.and(
            MongoSnapshotReads.keyFilter(snapshot.ref),
            Filters.eq(VERSION, before.version),
            epochFilter,
            Filters.eq(SCHEMA_FINGERPRINT, before.schemaFingerprint),
            staleFilter,
        )
    }

    /**
     * The single-statement modifier update of [MongoSnapshotStore.rewrite]: sets all snapshot fields and atomically
     * updates or clears `stale_version` from the known [before] tag.
     */
    fun rewriteUpdateOf(snapshot: SnapshotRecord, before: SnapshotTag): BsonDocument {
        val nulls = nullsOf(snapshot.access)
        val set = fieldsOf(snapshot)
        val unset = BsonDocument()
        if (nulls.isEmpty()) {
            unset.append(ACCESS_NULL, BsonString(""))
        } else {
            set.append(ACCESS_NULL, BsonArray(nulls.map(::BsonString)))
        }
        val nextStale = before.staleVersion?.takeIf { it > snapshot.version }
            ?: snapshot.version.takeIf { snapshot.incomplete }
        if (nextStale != null) {
            set.append(STALE_VERSION, BsonInt32(nextStale))
        } else if (before.staleVersion != null) {
            unset.append(STALE_VERSION, BsonString(""))
        }
        return BsonDocument("\$set", set).also { if (!unset.isEmpty()) it.append("\$unset", unset) }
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
        .append(CLAIM_EPOCH, BsonInt32(snapshot.epoch))

    private fun stringOf(value: String?): BsonValue = value?.let(::BsonString) ?: BsonNull.VALUE

    private fun schedulesOf(schedules: Map<String, ScheduleRule>) = BsonDocument().apply {
        schedules.forEach { (name, rule) -> put(name, MongoRules.bson(rule)) }
    }
}
