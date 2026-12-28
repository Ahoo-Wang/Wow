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
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.UpdateManyModel
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_AS_OF_EPOCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_KEY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_WALK
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REGISTRY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import org.bson.BsonDocument
import org.bson.BsonInt32
import org.bson.Document
import org.bson.conversions.Bson
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The access attributes of a context's log on MongoDB and the walks that stamp them ([AccessWalks]): the guarded
 * stamps of a range of an aggregate's streams, a type's aggregates paged partition by partition, and each aggregate
 * type's walk, linearly read and atomically replaced in its registry document ([walks]).
 *
 * Replacing a walk needs `update` on the registry, and every stamp, the walk's and the follower's, needs `update` on
 * the log collection of its type. A store whose account lacks either for a type its node walks is refused at its start
 * ([verifyWalkGrant]), and a replace refused later fails naming the registry, the grant and the type ([granted]).
 */
internal class MongoLogAccess(
    private val client: MongoClient,
    private val standalone: Boolean,
    private val dispatcher: CoroutineDispatcher,
    private val collections: MongoLogCollections,
    private val lookups: MongoLogLookups,
    /** The registry the access walks are replaced in and read from: majority writes and linearizable reads. */
    private val walks: MongoCollection<Document>,
    private val partitions: Int,
    /** How many times [verifyWalkGrant] sends each of its updates at most, while MongoDB fails transiently. */
    grantProbeAttempts: Int = DEFAULT_GRANT_PROBE_ATTEMPTS,
    /** How long it waits before it sends an update again: twice as long each time, up to a second. */
    grantProbeInitialBackoff: Duration = DEFAULT_GRANT_PROBE_INITIAL_BACKOFF,
    sleep: (Duration) -> Unit = { Thread.sleep(it.inWholeMilliseconds) },
) {
    private val probes = MongoGrantProbes(grantProbeAttempts, grantProbeInitialBackoff, sleep)

    /**
     * One update of the range by the version key, on the streams whose stored `(access_version, access_as_of_epoch)`
     * is absent or lexicographically `<= (asOf, epoch)` (treating missing `access_as_of_epoch` as 0). Always writes
     * even when attributes match so `access_as_of_epoch` advances.
     */
    suspend fun stamp(stamp: AccessStamp): Int {
        if (stamp.from >= stamp.until) return 0
        return dispatcher.mongo {
            val log = collections.of(stamp.ref.type).log
            MongoFailures.refusing("the access stamp of ${stamp.ref}") {
                log.updateMany(stampFilter(stamp), stamped(stamp))
            }.matchedCount.toInt()
        }
    }

    /**
     * One unordered `bulkWrite` of the stamps' guarded `updateMany`s per aggregate type, each as [stamp] writes one:
     * each guard holds on the document it writes, so stamps that overlap leave the later `(asOf, epoch)` attributes, in
     * whatever order the server applies them.
     */
    suspend fun stampAll(stamps: List<AccessStamp>): Int {
        val ranges = stamps.filter { it.from < it.until }
        if (ranges.isEmpty()) return 0
        return dispatcher.mongo {
            ranges.groupBy { it.ref.type }.entries.sumOf { (type, group) ->
                val updates = group.map { UpdateManyModel<Document>(stampFilter(it), stamped(it)) }
                val log = collections.of(type).log
                MongoFailures.refusing("the access stamps of $type") {
                    log.bulkWrite(updates, BulkWriteOptions().ordered(false))
                }.matchedCount
            }
        }
    }

    /** The update that stamps a stream with [stamp]'s attributes, tenant-scoped keys, version, and claim epoch. */
    private fun stamped(stamp: AccessStamp): Bson {
        val keys = MongoAccess.keys(stamp.ref.tenantId, stamp.access)
        return Updates.combine(
            Updates.set(ACCESS, MongoAccess.log(stamp.access)),
            if (keys.isEmpty()) Updates.unset(ACCESS_KEY) else Updates.set(ACCESS_KEY, keys),
            Updates.set(ACCESS_VERSION, stamp.asOf),
            Updates.set(ACCESS_AS_OF_EPOCH, stamp.epoch),
        )
    }

    /**
     * The streams of `stamp.ref` from `stamp.from` until `stamp.until` carrying no stamp or whose stored
     * `(access_version, access_as_of_epoch) <= (asOf, epoch)` (missing `access_as_of_epoch` treated as 0 via
     * `$not: {$gt: epoch}`).
     */
    private fun stampFilter(stamp: AccessStamp): Bson = Filters.and(
        lookups.refFilter(stamp.ref),
        Filters.gte(VERSION, stamp.from),
        Filters.lt(VERSION, stamp.until),
        Filters.or(
            Filters.eq(ACCESS_VERSION, null),
            Filters.lt(ACCESS_VERSION, stamp.asOf),
            Filters.and(
                Filters.eq(ACCESS_VERSION, stamp.asOf),
                BsonDocument(ACCESS_AS_OF_EPOCH, BsonDocument("\$not", BsonDocument("\$gt", BsonInt32(stamp.epoch)))),
            ),
        ),
    )

    /**
     * Partition by partition, each by the version key (its aggregates' first streams, read majority-committed); the
     * cursor is the partition, then [AggregatePage.cursorOf] within it. When [point] is non-null, opens a short-lived
     * causal session so reads inside [MongoClaimedLog] are ordered at or after the linearizable claim read.
     */
    suspend fun aggregates(type: AggregateType, after: String?, limit: Int, point: MongoReadPoint?): AggregatePage {
        require(limit > 0) { "A page holds at least one aggregate." }
        return dispatcher.mongo {
            val existing = collections.existing(type) ?: return@mongo AggregatePage(emptyList(), null)
            var partition = after?.substringBefore(CURSOR_PARTITION)?.toInt() ?: 0
            var key = after?.substringAfter(CURSOR_PARTITION)?.let(AggregatePage::keyOf)
            val refs = ArrayList<AggregateRef>(limit)
            point.withCausalSession(client, standalone) { session ->
                while (partition < partitions) {
                    val filters = mutableListOf(Filters.eq(PARTITION, partition), Filters.eq(VERSION, 1))
                    key?.let { (id, tenant) ->
                        filters += Filters.or(
                            Filters.gt(AGGREGATE_ID, id),
                            Filters.and(Filters.eq(AGGREGATE_ID, id), Filters.gt(TENANT_ID, tenant)),
                        )
                    }
                    val filter = Filters.and(filters)
                    val found = if (session == null) {
                        existing.committed.find(filter)
                    } else {
                        existing.committed.find(session, filter)
                    }
                    found.sort(Sorts.ascending(AGGREGATE_ID, TENANT_ID))
                        .projection(AGGREGATE_KEY_PROJECTION)
                        .limit(limit - refs.size)
                        .forEach { refs += type.ref(it.getString(TENANT_ID), it.getString(AGGREGATE_ID)) }
                    if (refs.size == limit) {
                        break
                    }
                    partition++
                    key = null
                }
            }
            val last = refs.takeIf { it.size == limit }?.last()
            AggregatePage(refs, last?.let { "$partition$CURSOR_PARTITION${AggregatePage.cursorOf(it)}" })
        }
    }

    /** Whether [type]'s collection exists: this log made sure of it, or the registry lists it. */
    suspend fun holds(type: AggregateType): Boolean = dispatcher.mongo { collections.existing(type) != null }

    /**
     * Linearizable read of [type]'s `access_walk` ([walkOf]); falls back to a plain primary read on a standalone
     * development server (which supports no linearizable read concern). Creates no collection.
     */
    suspend fun walk(type: AggregateType): AccessWalk? = dispatcher.mongo {
        val source = if (standalone) walks else walks.withReadConcern(ReadConcern.LINEARIZABLE)
        readWalk(source.find(collections.registryOf(type)).projection(WALK_PROJECTION).first(), type)
    }

    /**
     * Linearizable read of [type]'s `access_walk` capturing an immutable [MongoReadPoint] from a short-lived causal
     * session; returns a null read point on a standalone development server.
     */
    suspend fun claimPoint(type: AggregateType): Pair<AccessWalk?, MongoReadPoint?> = dispatcher.mongo {
        if (standalone) {
            val registered = walks.find(collections.registryOf(type)).projection(WALK_PROJECTION).first()
            return@mongo readWalk(registered, type) to null
        }
        val linearizable = walks.withReadConcern(ReadConcern.LINEARIZABLE)
        client.startSession(MongoReadPoint.CAUSAL_SESSION).use { session ->
            val registered = linearizable.find(session, collections.registryOf(type))
                .projection(WALK_PROJECTION)
                .first()
            readWalk(registered, type) to MongoReadPoint(session.clusterTime, session.operationTime)
        }
    }

    /**
     * Verifies, writing nothing, that this store's account may record and stamp the walks of [aggregates], the types of
     * [context] the node walks: one update of the registry, then one of each type's log collection, each with a filter
     * that matches no document, which MongoDB authorizes as any update and refuses as `Unauthorized` when the account
     * lacks `update` there. An update that matches nothing creates no collection, so a type before its first append is
     * checked too (#7474). An update MongoDB fails transiently is sent again, a few times ([MongoGrantProbes]).
     */
    fun verifyWalkGrant(context: String, aggregates: Collection<String>) {
        if (aggregates.isEmpty()) return
        granted(aggregates.map { AggregateType(context, it) }) {
            probes.probe({ REGISTRY }) {
                walks.updateOne(Filters.eq(ID, GRANT_PROBE), Updates.set(ACCESS_WALK, null))
            }
        }
        aggregates.forEach { aggregate ->
            try {
                probes.probe({ collections.logNameOf(aggregate) }) {
                    collections.unensuredLogOf(aggregate)
                        .updateOne(Filters.eq(ID, GRANT_PROBE), Updates.set(ACCESS_VERSION, null))
                }
            } catch (failure: MongoException) {
                if (failure.code != MongoFailures.UNAUTHORIZED) throw failure
                throw logRefusal(AggregateType(context, aggregate), collections.logNameOf(aggregate), failure)
            }
        }
    }

    /**
     * Whole-record compare-and-set over [type]'s `access_walk` in the registry, majority written: matches every field
     * of [before] (or absence when [before] is null) and writes [after]. Returns false without creating anything when
     * [type] has no registry document.
     */
    suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean = dispatcher.mongo {
        val filter = if (before == null) {
            Filters.and(collections.registryOf(type), Filters.eq(ACCESS_WALK, null))
        } else {
            Filters.and(
                collections.registryOf(type),
                Filters.eq("$ACCESS_WALK.$SCHEMA", before.schema),
                Filters.eq("$ACCESS_WALK.$EPOCH", before.epoch),
                Filters.eq("$ACCESS_WALK.$HEADS", headsOf(before.heads)),
                Filters.eq("$ACCESS_WALK.$CURSOR", before.cursor),
                Filters.eq("$ACCESS_WALK.$WALKED", before.walked),
                Filters.eq("$ACCESS_WALK.$COMPLETED", before.completed),
                Filters.eq("$ACCESS_WALK.$CROSSINGS", before.crossings),
            )
        }
        granted(listOf(type)) {
            walks.updateOne(filter, Updates.set(ACCESS_WALK, documentOf(after)))
        }.matchedCount == 1L
    }

    /** [write], an update of the walks of [types], its `Unauthorized` refusal thrown as the [refusal] naming them. */
    private fun <T> granted(types: List<AggregateType>, write: () -> T): T = try {
        write()
    } catch (failure: MongoException) {
        if (failure.code != MongoFailures.UNAUTHORIZED) throw failure
        throw refusal(types, failure)
    }

    internal companion object {
        /**
         * Projection for [aggregates]: `aggregate_id` and `tenant_id` without `_id`, so MongoDB serves the scan
         * index-only (`totalDocsExamined == 0`) from `version_key` (#9282).
         */
        val AGGREGATE_KEY_PROJECTION: Bson =
            Projections.fields(Projections.include(AGGREGATE_ID, TENANT_ID), Projections.excludeId())

        /** Projection for [walk]: `access_walk` alone without `_id` or collection metadata. */
        val WALK_PROJECTION: Bson =
            Projections.fields(Projections.include(ACCESS_WALK), Projections.excludeId())

        /**
         * The document [verifyWalkGrant]'s updates name: no collection, marker or record of the registry, and no
         * entry of a log collection, has this id.
         */
        private const val GRANT_PROBE = "#access-walk-grant"

        /**
         * The attempts of each update of [verifyWalkGrant]: the first and three more, after up to 700 ms of waits in
         * all (worst case: up to 4 × `operation-timeout` per probe plus waits if each attempt times out).
         */
        const val DEFAULT_GRANT_PROBE_ATTEMPTS: Int = 4

        /** The wait before the second attempt of an update of [verifyWalkGrant]. */
        val DEFAULT_GRANT_PROBE_INITIAL_BACKOFF: Duration = 100.milliseconds

        /** The refusal of an update of the walks of [types] the store's account is not granted. */
        fun refusal(types: List<AggregateType>, cause: MongoException): IllegalStateException = IllegalStateException(
            "This store's account may not update the registry $REGISTRY (${MongoFailures.summaryOf(cause)}), where " +
                "the access walks of $types record their claim and their progress: they could never complete, and " +
                "the streams they have to stamp would keep the access attributes they were written with. Grant the " +
                "store's account update on $REGISTRY.",
            cause,
        )

        /** The refusal of the stamps of [type]'s streams in [collection], which the store's account may not update. */
        fun logRefusal(type: AggregateType, collection: String, cause: MongoException): IllegalStateException =
            IllegalStateException(
                "This store's account may not update the log collection $collection " +
                    "(${MongoFailures.summaryOf(cause)}), where the access walk of $type and the subscription " +
                    "wow.access stamp its streams with their aggregates' access attributes: the streams written " +
                    "before a change of them would keep the attributes they were written with. Grant the store's " +
                    "account update on $collection, as on every log collection of the context.",
                cause,
            )

        /** Ends the partition of an [aggregates] cursor. */
        private const val CURSOR_PARTITION = "/"

        private const val SCHEMA = "schema"
        private const val EPOCH = "epoch"
        private const val HEADS = "heads"
        private const val CURSOR = "cursor"
        private const val WALKED = "walked"
        private const val COMPLETED = "completed"
        private const val CROSSINGS = "crossings"

        fun headsOf(heads: Map<Int, Long>): Document =
            Document(heads.toSortedMap().mapKeys { (partition, _) -> partition.toString() })

        fun documentOf(walk: AccessWalk): Document = Document(SCHEMA, walk.schema)
            .append(EPOCH, walk.epoch)
            .append(HEADS, headsOf(walk.heads))
            .append(CURSOR, walk.cursor)
            .append(WALKED, walk.walked)
            .append(COMPLETED, walk.completed)
            .append(CROSSINGS, walk.crossings)

        /**
         * The walk [document] holds, the `access_walk` of [type]'s registry document: refused by the first field that
         * is missing or malformed, naming [type] ([MongoAccessWalkFields]).
         */
        fun walkOf(document: Document, type: AggregateType): AccessWalk {
            val fields = MongoAccessWalkFields(document, type)
            return AccessWalk(
                schema = fields.string(SCHEMA),
                epoch = fields.integer(EPOCH, 1L..Int.MAX_VALUE).toInt(),
                heads = fields.heads(HEADS),
                cursor = fields.optionalString(CURSOR),
                walked = fields.integer(WALKED, 0L..Long.MAX_VALUE),
                completed = fields.boolean(COMPLETED),
                crossings = fields.integer(CROSSINGS, 0L..Int.MAX_VALUE).toInt(),
            )
        }

        /** The walk that [registered], [type]'s registry document, holds; null without one, as before a first claim. */
        private fun readWalk(registered: Document?, type: AggregateType): AccessWalk? =
            when (val walk = registered?.get(ACCESS_WALK)) {
                null -> null
                is Document -> walkOf(walk, type)
                else -> throw MongoAccessWalkFields.malformed(
                    type,
                    ACCESS_WALK,
                    MongoAccessWalkFields.problemOf(walk, "a document"),
                )
            }
    }
}
