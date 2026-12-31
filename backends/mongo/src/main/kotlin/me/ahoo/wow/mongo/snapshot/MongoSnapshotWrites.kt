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

import com.mongodb.MongoWriteException
import com.mongodb.ReadConcern
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.ACCESS
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore.Companion.APPEND_ID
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
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveDecision
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.snapshot.StoredHead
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
 * The writes of a [MongoSnapshotStore]: a snapshot's guards and single-statement atomic updates for a save alone, a
 * batch, and a tag-CAS rewrite.
 *
 * - **The update** is a modifier `$set` of every field a snapshot has ([fieldsOf]), so a value is always written as it
 *   is, whatever it reads like, and a field name holding dots or dollars too. An upsert's insert takes the key's
 *   fields from the filter's equalities, so the stored document is the same, field for field, however it was written.
 * - **The fast-path guard** ([unmarkedGuardOf]) matches an unmarked (for complete saves), same-or-lower-epoch, lower-
 *   version, non-higher-revision row in one atomic upsert. Any marked, refused, or higher-epoch row meets the key on
 *   upsert and settles via [settle]: a majority head read, [SnapshotSaveDecision.decide], and one atomic 4-field
 *   head-CAS update (or no write at all on [SnapshotSaveDecision.Keep]).
 * - **An incomplete snapshot** ([SnapshotRecord.incomplete]) is marked stale by its own update, whose `$max` keeps a
 *   mark of a higher version and needs no field of the document read.
 */
internal object MongoSnapshotWrites {
    private const val MAX_SAVE_ATTEMPTS = 128
    private val UPSERT = UpdateOptions().upsert(true)

    /**
     * Single-snapshot save of [snapshot] on [snapshots]: tries the one-round-trip [writeUnmarked] upsert first, and
     * falls back to [settle] on any marked, higher-epoch, or refused row.
     */
    fun saveNow(snapshots: MongoCollection<Document>, snapshot: SnapshotRecord): SnapshotSaveOutcome =
        writeUnmarked(snapshots, snapshot) ?: settle(snapshots, snapshot)

    /**
     * Fast-path conditional upsert using [unmarkedGuardOf] and [updateOf]: returns the outcome when written, or null
     * when an existing document did not match the guard (duplicate key on upsert).
     */
    fun writeUnmarked(snapshots: MongoCollection<Document>, snapshot: SnapshotRecord): SnapshotSaveOutcome? = try {
        snapshots.updateOne(unmarkedGuardOf(snapshot), updateOf(snapshot), UPSERT)
        SnapshotSaveDecision.decide(null, snapshot).outcome
    } catch (failure: MongoWriteException) {
        if (failure.isDuplicateKey()) null else throw failure
    }

    /**
     * Settles [snapshot] after [writeUnmarked] (or a batch upsert) missed: reads the stored head at
     * [ReadConcern.MAJORITY], applies [SnapshotSaveDecision.decide], and commits the resulting write or stale mark in
     * one atomic head-CAS update (bounded by [MAX_SAVE_ATTEMPTS] retries under contention).
     */
    fun settle(snapshots: MongoCollection<Document>, snapshot: SnapshotRecord): SnapshotSaveOutcome {
        // Majority, not local: a Keep (Refused) passes the entry without writing, so the row it rests on must survive
        // a failover. Not linearizable: Write and MarkStale validate the head linearizably via their w: majority CAS,
        // and a slightly stale majority head on a no-op Keep only orders this save before a newer primary's write.
        val committed = snapshots.withReadConcern(ReadConcern.MAJORITY)
        repeat(MAX_SAVE_ATTEMPTS) {
            settled(snapshots, committed, snapshot)?.let { return it }
            writeUnmarked(snapshots, snapshot)?.let { return it }
        }
        throw StorageUnavailableException(
            "The snapshot save of ${snapshot.ref}@${snapshot.version} contended past $MAX_SAVE_ATTEMPTS attempts.",
        )
    }

    private fun settled(
        snapshots: MongoCollection<Document>,
        committed: MongoCollection<Document>,
        snapshot: SnapshotRecord,
    ): SnapshotSaveOutcome? {
        val head = committed.find(MongoSnapshotReads.keyFilter(snapshot.ref))
            .projection(MongoSnapshotReads.HEAD_PROJECTION)
            .first()
            ?.let(MongoSnapshotReads::headOf)
            ?: return null
        return when (val decision = SnapshotSaveDecision.decide(head, snapshot)) {
            is SnapshotSaveDecision.Write -> {
                val matched = snapshots.updateOne(
                    headFilter(snapshot.ref, head),
                    writeOf(snapshot, decision.staleVersion),
                ).matchedCount == 1L
                decision.outcome.takeIf { matched }
            }

            is SnapshotSaveDecision.MarkStale -> {
                val matched = snapshots.updateOne(
                    headFilter(snapshot.ref, head),
                    Updates.set(STALE_VERSION, decision.staleVersion),
                ).matchedCount == 1L
                decision.outcome.takeIf { matched }
            }

            is SnapshotSaveDecision.Keep -> decision.outcome
        }
    }

    /** The filter of [snapshot]'s save, as BSON. */
    fun guardOf(snapshot: SnapshotRecord): BsonDocument = BsonDocument(ID, keyOf(snapshot.ref))
        .append(TENANT_ID, BsonString(snapshot.ref.tenantId))
        .append(AGGREGATE_ID, BsonString(snapshot.ref.id))
        .append(VERSION, BsonDocument("\$lt", BsonInt32(snapshot.version)))
        .append(STATE_REVISION, BsonDocument("\$lte", BsonInt32(snapshot.stateRevision)))

    /**
     * [guardOf] over a document whose `claim_epoch` is not above [snapshot]'s epoch (missing treated as 0), and that
     * carries no stale mark when [snapshot] is complete: the filter of [snapshot]'s write in a batch or fast-path save.
     */
    fun unmarkedGuardOf(snapshot: SnapshotRecord): BsonDocument = guardOf(snapshot).also {
        it.append(CLAIM_EPOCH, BsonDocument("\$not", BsonDocument("\$gt", BsonInt32(snapshot.epoch))))
        if (!snapshot.incomplete) it.append(STALE_VERSION, BsonDocument("\$exists", BsonBoolean.FALSE))
    }

    /**
     * The four-field head-CAS filter for a contended save: matches the exact `(version, state_revision, claim_epoch,
     * stale_version)` of [head] (missing `claim_epoch` treated as 0; null `stale_version` matches null or missing).
     */
    fun headFilter(ref: AggregateRef, head: StoredHead): Bson = Filters.and(
        MongoSnapshotReads.keyFilter(ref),
        Filters.eq(VERSION, head.version),
        Filters.eq(STATE_REVISION, head.stateRevision),
        epochFilter(head.epoch),
        staleFilter(head.staleVersion),
    )

    /** The filter of [MongoSnapshotStore.rewrite]: the document of [snapshot]'s aggregate that [before] names. */
    fun rewriteGuardOf(snapshot: SnapshotRecord, before: SnapshotTag): Bson = tagGuardOf(snapshot.ref, before)

    /**
     * The four-field tag-CAS filter of a rewrite and a retract: matches the document of [ref] with the exact `(version,
     * claim_epoch, schema_fingerprint, stale_version)` of [before] (missing `claim_epoch` treated as 0).
     */
    fun tagGuardOf(ref: AggregateRef, before: SnapshotTag): Bson = Filters.and(
        MongoSnapshotReads.keyFilter(ref),
        Filters.eq(VERSION, before.version),
        epochFilter(before.epoch),
        Filters.eq(SCHEMA_FINGERPRINT, before.schemaFingerprint),
        staleFilter(before.staleVersion),
    )

    private fun epochFilter(epoch: Int): Bson = if (epoch == 0) {
        Filters.or(Filters.eq(CLAIM_EPOCH, 0), Filters.exists(CLAIM_EPOCH, false))
    } else {
        Filters.eq(CLAIM_EPOCH, epoch)
    }

    private fun staleFilter(staleVersion: Int?): Bson =
        staleVersion?.let { Filters.eq(STALE_VERSION, it) } ?: Filters.eq(STALE_VERSION, null)

    /**
     * Single-statement modifier update writing [snapshot] and atomically setting [staleVersion] (or unsetting
     * `stale_version` when [staleVersion] is null).
     */
    fun writeOf(snapshot: SnapshotRecord, staleVersion: Int?): BsonDocument {
        val nulls = nullsOf(snapshot.access)
        val set = fieldsOf(snapshot)
        val unset = BsonDocument()
        if (nulls.isEmpty()) {
            unset.append(ACCESS_NULL, BsonString(""))
        } else {
            set.append(ACCESS_NULL, BsonArray(nulls.map(::BsonString)))
        }
        if (staleVersion != null) {
            set.append(STALE_VERSION, BsonInt32(staleVersion))
        } else {
            unset.append(STALE_VERSION, BsonString(""))
        }
        return BsonDocument("\$set", set).also { if (!unset.isEmpty()) it.append("\$unset", unset) }
    }

    /**
     * The single-statement modifier update of [MongoSnapshotStore.rewrite]: sets all snapshot fields and atomically
     * updates or clears `stale_version` from the known [before] tag.
     */
    fun rewriteUpdateOf(snapshot: SnapshotRecord, before: SnapshotTag): BsonDocument =
        writeOf(snapshot, SnapshotSaveDecision.staleAfterWrite(before.staleVersion, snapshot))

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
        .append(APPEND_ID, BsonString(snapshot.appendId))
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
