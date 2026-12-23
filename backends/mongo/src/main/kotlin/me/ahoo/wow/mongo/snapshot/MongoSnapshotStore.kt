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

import com.mongodb.ErrorCategory
import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoException
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Projections
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import com.mongodb.connection.ClusterType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoPoolGauge
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.UnknownStoredValues
import me.ahoo.wow.mongo.conditionalUpsert
import me.ahoo.wow.mongo.forEachClosing
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.mongo.mongoRead
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.schema.EnsuredOnce
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.HeldStoreCallMarks
import me.ahoo.wow.spi.store.StoreCallMarks
import org.bson.BsonDocument
import org.bson.BsonMaxKey
import org.bson.BsonMaximumSizeExceededException
import org.bson.BsonMinKey
import org.bson.BsonString
import org.bson.Document
import org.bson.conversions.Bson
import tools.jackson.core.JacksonException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * The [SnapshotStore] of one bounded context on MongoDB (documentation/designs/03-log-and-snapshot.md §3).
 *
 * Each aggregate type has its own collection, `wow_snapshot__<context>__<aggregate>`, holding one
 * document per aggregate, whose `_id` is its key `{t: tenant, a: aggregate id}`: no index besides
 * `_id_` keeps it unique, and the key's order is the tenant's, then the aggregate id's. The document also holds the
 * two as `tenant_id` and `aggregate_id`, which the queries read, and every write's filter names them, the shard key of
 * a sharded collection; it has no aggregate name, the collection is the aggregate type. An aggregate type's collection is created, with its key and format record, the
 * first time this store touches the type, or up front by [createCollection]. Two partial indexes cover the predicates
 * the query side adds to every query: `{tenant_id, owner_id}` and `{tenant_id, space_id}`, over the
 * snapshots that are not deleted.
 * The state and the access attributes are BSON documents, so the snapshot can be queried in place as the default
 * read model; the
 * state's decimals are `Decimal128`, exact ([ExactBson]).
 * A save is one conditional upsert whose filter carries the version and state revision guard (`version < new`, the
 * stored `state_revision` not above the new one): no transaction, and concurrent saves leave the highest version (see
 * [conditionalUpsert]). A save refused for a higher state revision then marks the document stale (`stale_version`).
 * The claimed state revision of each collection is a document of [TABLES], keyed by the collection.
 *
 * Calls run on [dispatcher], virtual threads by default. A failure of the database is a defect and is
 * thrown: a snapshot is a cache, so the caller may drop it and rebuild later.
 */
@InternalWowApi
class MongoSnapshotStore(
    private val client: MongoClient,
    databaseName: String,
    private val context: String,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's collections and indexes are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** Whether the store shards its collections on a sharded cluster. */
    sharding: MongoSharding = MongoSharding.AUTO,
    /** How long each of its calls may take (`wow.mongo.operation-timeout`, [MongoTimeouts]). */
    operationTimeout: Duration = MongoTimeouts.OPERATION,
    /** The store's configured name, which its warnings name. */
    store: String = MongoStoreProvider.TYPE,
    /** The client's pool, whose size bounds the writes while the subscription is behind; none, the size is unknown. */
    private val pool: MongoPoolGauge? = null,
) : SnapshotStore, SnapshotRebuildStore {
    /** This store rewrites its snapshots in place: it is its own rebuild control plane. */
    override val rebuilds: SnapshotRebuildStore get() = this

    /**
     * The writes while the subscription is behind: [CATCH_UP_WRITES_IN_FLIGHT], or a quarter of the client's pool
     * when that is fewer ([catchUpOf]), never under the steady two. A write here is one unordered `bulkWrite` of at most
     * the batch, which returns only once a majority journaled it ([MongoDatabases]), and mongod spends about the same a
     * snapshot whatever the batch (0.08–0.14 ms, measured 2026-11-13): calls at once scale, a larger batch does not.
     * Two keep up below the peak with their calls large. Behind, a subscription whose writes cannot keep up leaves the
     * shared states' handoff and reloads each entry's snapshot from the store, which slows its writes further: on a
     * mongod spending three times its CPU a commit (the image's `rseq=0`, measured 2026-12-09), four held it there
     * (about 260,000 loads in 30 s), eight let 27 loads back at 4,096 clients, and sixteen and thirty-two kept it in
     * the handoff at 1,024 and 4,096 clients with no check-out waiting, the appends 5% slower at most. Each write holds
     * one of the client's connections, so the bound is a share of the pool: a small pool is not taken over by the
     * subscription's catch-up. Without a [pool] gauge the pool's size is unknown, and the count is sixteen.
     */
    override val catchUpWritesInFlight: Int get() = catchUpOf(pool?.maxConnections, writesInFlight)

    private val database = MongoDatabases.of(client, databaseName, operationTimeout)

    /**
     * Whether this store shards its collections: asked of the server once, as the store is built when its port opens,
     * so a server that cannot answer fails the start, and no first write waits on the round trip under a lock.
     */
    private val sharded: Boolean = sharding.shards(client, ddl)

    /** The collections whose key and format this store has made sure of, by aggregate name, each once. */
    private val ensured = EnsuredOnce<String, MongoCollection<Document>>()

    /** The aggregate types whose collection was removed under its record: served no more ([SnapshotTable.removed]). */
    private val removed = ConcurrentHashMap.newKeySet<String>()

    /** The registry of the snapshot collections, [TABLES]. */
    private val tables = MongoSnapshotTables(database, ddl, store)

    /**
     * Nothing to create up front: each aggregate type's collection is created on its first use ([createCollection]),
     * since the store does not know the context's aggregate types. Kept for the host, which calls it at startup.
     */
    fun createSchema() = Unit

    /**
     * Creates the key index of [aggregateName]'s collection when missing, once per store; refuses snapshots recorded
     * in another format version ([MongoFormat]).
     */
    fun createCollection(aggregateName: String) {
        collectionOf(aggregateName)
    }

    /** [aggregate]'s collection, made sure of once; null once it was removed under its record. */
    private fun collectionOf(aggregate: String): MongoCollection<Document>? {
        val collection = ensured.get(aggregate) {
            val name = collectionName(context, aggregate)
            // Read before anything creates it: a collection or its index missing under a record was removed.
            if (tables.checked(name)?.removed == true) {
                removed += aggregate
                database.getCollection(name)
            } else {
                ensure(aggregate)
            }
        }
        return collection.takeIf { aggregate !in removed }
    }

    private fun ensure(aggregate: String): MongoCollection<Document> =
        ensure(database, context, aggregate, ddl).also { collection ->
            if (sharded) {
                // Sharded by tenant, then the aggregate id's hash, so new aggregates spread over the shards.
                MongoShards.shardSnapshots(client, database, collection)
            } else if (ddl.checks) {
                MongoShards.checkSnapshots(collection)
            }
        }

    /**
     * [failure], making sure of one aggregate type's collection in a batch ([saveAll]), as that type's own: a schema
     * the store refuses (a missing collection under `ddl: validate`, a format or an index it does not hold) fails the
     * type's snapshots, as each one's [save] would. MongoDB unavailable, or this node's client closed, fails the
     * whole call instead, thrown as [MongoFailures.translate] names it.
     */
    private fun typeOwn(failure: RuntimeException): RuntimeException {
        if (failure is CancellationException) throw failure
        val translated = MongoFailures.translate(failure)
        if (translated is StorageUnavailableException) throw translated
        return failure
    }

    override suspend fun save(snapshot: SnapshotRecord): Boolean = dispatcher.mongo {
        require(snapshot.ref.type.context == context) { "${snapshot.ref} is not in context $context." }
        val snapshots = collectionOf(snapshot.ref.type.name) ?: return@mongo false
        try {
            MongoFailures.refusing("the snapshot of ${snapshot.ref}") { saveNow(snapshots, snapshot) }
        } catch (failure: MongoException) {
            tables.invalidateIndexCheck(collectionName(context, snapshot.ref.type.name))
            throw failure
        }
    }

    /** The version-guarded save of [snapshot]; a refused one marks a higher state revision stale. */
    private fun saveNow(snapshots: MongoCollection<Document>, snapshot: SnapshotRecord): Boolean {
        val written = upsert(snapshots, MongoSnapshotWrites.guardOf(snapshot), snapshot)
        if (!written) {
            // Refused: when the stored snapshot is of a higher state revision, the log has moved past it.
            snapshots.updateOne(
                Filters.and(
                    keyFilter(snapshot.ref),
                    Filters.lt(VERSION, snapshot.version),
                    Filters.gt(STATE_REVISION, snapshot.stateRevision),
                ),
                Updates.max(STALE_VERSION, snapshot.version),
            )
        }
        return written
    }

    /**
     * Saves [snapshots]: in the rounds [SnapshotSaveOutcome.rounds] gives, each round's snapshots of one aggregate type
     * with one unordered `bulkWrite` of conditional upserts ([MongoSnapshotWrites]), each the save's own modifier
     * `$set`, guarded as [save] guards one and over a document without a stale mark. Each operation either applied (it
     * matched and wrote the snapshot, or found no document and inserted it: written) or met the key with its insert
     * (the document exists and the filter did not match it: the guard refused the version, the document carries a stale
     * mark, or a concurrent insert won the key). Such a snapshot is saved again alone, as [save] would
     * ([conditionalUpsert]), which tells the three apart: it writes over a stale mark and clears one of a version up to
     * its own, and marks a higher state revision stale. So a batch that all lands is one round trip; a marked document,
     * during a rebuild, costs its save alone; one the server refused with another error, or whose state cannot be BSON,
     * is [SnapshotSaveOutcome.Failed] alone. A type whose collection cannot be made sure of (missing under
     * `ddl: validate`, a format or an index the store does not hold) fails its own snapshots, each as its [save] would;
     * MongoDB unavailable, or this node's client closed, is thrown for the whole call.
     *
     * A write the snapshot subscription clocks ([StoreCallMarks] in its context) is marked from its entry to its work
     * done: sent at its first `bulkWrite`, its documents built, and read after its last round. The driver checks a
     * connection out within each command, so the call has none of its own: it is marked acquired once on its thread.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever making sure of one type's schema throws is that type's (typeOwn).
    override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
        val marks = currentCoroutineContext()[StoreCallMarks]?.apply { entered() }
        return dispatcher.mongo {
            marks?.onThread()
            marks?.acquired()
            snapshots.forEach { require(it.ref.type.context == context) { "${it.ref} is not in context $context." } }
            val outcomes = arrayOfNulls<SnapshotSaveOutcome>(snapshots.size)
            val refused = HashMap<String, RuntimeException>()
            HeldStoreCallMarks.hold(marks)
            try {
                SnapshotSaveOutcome.rounds(snapshots).forEach { round ->
                    round.groupBy { snapshots[it].ref.type.name }.forEach { (aggregate, indexes) ->
                        // A type whose collection this call could not make sure of fails alone, as its save would.
                        val collection = try {
                            refused[aggregate]?.let { throw it }
                            collectionOf(aggregate)
                        } catch (failure: RuntimeException) {
                            refused[aggregate] = typeOwn(failure)
                            indexes.forEach { outcomes[it] = SnapshotSaveOutcome.Failed(failure) }
                            return@forEach
                        }
                        if (collection == null) {
                            indexes.forEach { outcomes[it] = SnapshotSaveOutcome.of(false) }
                        } else {
                            try {
                                saveRound(collection, indexes, snapshots, outcomes, marks)
                            } catch (failure: MongoException) {
                                tables.invalidateIndexCheck(collectionName(context, aggregate))
                                throw failure
                            }
                        }
                    }
                }
                marks?.read()
            } finally {
                HeldStoreCallMarks.release(marks)
            }
            outcomes.map { checkNotNull(it) }.also { marks?.released() }
        }
    }

    /** Saves the [indexes] of [batch], of distinct refs of the collection [snapshots], into [outcomes]. */
    private fun saveRound(
        snapshots: MongoCollection<Document>,
        indexes: List<Int>,
        batch: List<SnapshotRecord>,
        outcomes: Array<SnapshotSaveOutcome?>,
        marks: StoreCallMarks?,
    ) {
        val written = ArrayList<Int>(indexes.size)
        val upserts = ArrayList<UpdateOneModel<Document>>(indexes.size)
        indexes.forEach { index ->
            val snapshot = batch[index]
            try {
                upserts += UpdateOneModel(
                    MongoSnapshotWrites.unmarkedGuardOf(snapshot),
                    MongoSnapshotWrites.updateOf(snapshot),
                    UPSERT,
                )
                written += index
            } catch (refused: IllegalArgumentException) {
                // The state cannot be BSON, as a save would refuse it (ExactBson).
                outcomes[index] =
                    SnapshotSaveOutcome.Failed(checkNotNull(MongoFailures.refusalOf("the snapshot of ${snapshot.ref}", refused)))
            }
        }
        if (upserts.isEmpty()) {
            return
        }
        val again = try {
            marks?.sent()
            snapshots.bulkWrite(upserts, UNORDERED)
            emptyList()
        } catch (tooLarge: BsonMaximumSizeExceededException) {
            // The driver refuses a document beyond the size limit as it reaches it, after the batches before it went:
            // each is saved again alone, guarded, so the one too large is refused alone.
            written
        } catch (failure: MongoBulkWriteException) {
            if (failure.writeConcernError != null) {
                throw failure
            }
            failure.writeErrors.mapNotNull { error ->
                val index = written[error.index]
                if (error.category == ErrorCategory.DUPLICATE_KEY) {
                    index
                } else {
                    val write = MongoWriteException(error, failure.serverAddress, failure.errorLabels)
                    outcomes[index] = SnapshotSaveOutcome.Failed(
                        MongoFailures.refusalOf("the snapshot of ${batch[index].ref}", write)
                            ?: MongoFailures.translate(write),
                    )
                    null
                }
            }
        }
        written.forEach { index -> if (outcomes[index] == null && index !in again) outcomes[index] = SnapshotSaveOutcome.Written }
        again.forEach { index -> outcomes[index] = alone(snapshots, batch[index]) }
    }

    /** [snapshot] saved alone, as [save] saves it: one the store can never take fails alone, refused. */
    private fun alone(snapshots: MongoCollection<Document>, snapshot: SnapshotRecord): SnapshotSaveOutcome = try {
        SnapshotSaveOutcome.of(
            MongoFailures.refusing("the snapshot of ${snapshot.ref}") { saveNow(snapshots, snapshot) }
        )
    } catch (refused: StorageRefusedException) {
        SnapshotSaveOutcome.Failed(refused)
    }

    override suspend fun rewrite(snapshot: SnapshotRecord): Boolean = dispatcher.mongo {
        require(snapshot.ref.type.context == context) { "${snapshot.ref} is not in context $context." }
        val snapshots = collectionOf(snapshot.ref.type.name) ?: return@mongo false
        MongoFailures.refusing("the snapshot of ${snapshot.ref}") {
            upsert(snapshots, Filters.and(keyFilter(snapshot.ref), Filters.lte(VERSION, snapshot.version)), snapshot)
        }
    }

    /**
     * Writes [snapshot] over the document [guarded] matches, or inserts it when there is none; then clears a stale
     * mark of a version up to its own. Whether it was written.
     *
     * The write returns the prior stale mark, so the clearing write runs only when a mark at or below [snapshot]'s
     * version existed (one round trip otherwise), unsetting any `stale_version <= snapshot.version`.
     */
    private fun upsert(snapshots: MongoCollection<Document>, guarded: Bson, snapshot: SnapshotRecord): Boolean {
        val update = MongoSnapshotWrites.updateOf(snapshot)
        // Before the write: the stored document's stale mark, null when it has none or there was no document.
        var marked: Number? = null
        val written = conditionalUpsert { upsert ->
            val before = snapshots.findOneAndUpdate(
                guarded,
                update,
                FindOneAndUpdateOptions().upsert(upsert).projection(STALE_PROJECTION)
                    .returnDocument(ReturnDocument.BEFORE),
            )
            marked = before?.get(STALE_VERSION) as Number?
            // With upsert, no document before means it inserted one; without, that it matched none.
            before != null || upsert
        }
        if (written && marked.let { it != null && it.toLong() <= snapshot.version }) {
            snapshots.updateOne(
                Filters.and(keyFilter(snapshot.ref), Filters.lte(STALE_VERSION, snapshot.version)),
                Updates.unset(STALE_VERSION),
            )
        }
        return written
    }

    override suspend fun markStale(ref: AggregateRef): Boolean = dispatcher.mongo {
        require(ref.type.context == context) { "$ref is not in context $context." }
        val stale = Document("\$max", listOf("\$$STALE_VERSION", "\$$VERSION"))
        val snapshots = collectionOf(ref.type.name) ?: return@mongo false
        snapshots.updateOne(
            keyFilter(ref),
            listOf(Document("\$set", Document(STALE_VERSION, stale))),
        ).matchedCount > 0
    }

    override suspend fun pending(
        type: AggregateType,
        revision: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> = dispatcher.mongo {
        require(type.context == context) { "$type is not in context $context." }
        require(limit >= 1) { "A page holds at least one ref." }
        val pending = Filters.or(Filters.ne(STATE_REVISION, revision), Filters.exists(STALE_VERSION))
        val filter = if (after == null) {
            pending
        } else {
            Filters.and(pending, Filters.gt(ID, keyOf(after)))
        }
        val snapshots = collectionOf(type.name) ?: return@mongo emptyList()
        snapshots.find(filter)
            .projection(PENDING_PROJECTION)
            .sort(Sorts.ascending(ID))
            .limit(limit).mapClosing { type.ref(it.getString(TENANT_ID), it.getString(AGGREGATE_ID)) }
    }

    override suspend fun table(type: AggregateType): SnapshotTable? = dispatcher.mongo {
        require(type.context == context) { "$type is not in context $context." }
        // Each round reads whether the collection is still there: an insert recreates a dropped one, without its index.
        // And whether it was renewed, here or by another node: then it is served again.
        tables.checked(collectionName(context, type.name))?.also {
            if (it.removed) removed += type.name else removed -= type.name
        }
    }

    override suspend fun claim(
        type: AggregateType,
        revision: Int,
        fill: SnapshotFill,
        lower: Boolean,
    ): SnapshotTable = dispatcher.mongo {
        require(type.context == context) { "$type is not in context $context." }
        require(revision >= 1) { "A state revision starts at 1." }
        // The collection before the record: one missing under a record was removed, not yet created.
        collectionOf(type.name)
        tables.claim(collectionName(context, type.name), revision, fill, lower)
    }

    /**
     * Makes [type]'s collection and its indexes when missing, then resets its record while its generation is below
     * [generation] (`SnapshotRebuildStore.renew`); the record after, or null when it has none.
     */
    override suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? = dispatcher.mongo {
        require(type.context == context) { "$type is not in context $context." }
        tables.renew(collectionName(context, type.name), generation) { ensure(type.name) }
            ?.also { if (!it.removed) removed -= type.name }
    }

    override suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? =
        dispatcher.mongo {
            require(type.context == context) { "$type is not in context $context." }
            tables.markBackfilled(collectionName(context, type.name), revision, generation)
        }

    override suspend fun mark(
        type: AggregateType,
        revision: Int,
        rebuilding: Boolean?,
        backfilled: Boolean?,
    ): SnapshotTable? = dispatcher.mongo {
        require(type.context == context) { "$type is not in context $context." }
        tables.mark(collectionName(context, type.name), revision, rebuilding, backfilled)
    }

    // Interruptible: the kernel gives up on a load past its timeout, and the read ends with it.
    override suspend fun load(ref: AggregateRef): SnapshotRecord? = dispatcher.mongoRead {
        require(ref.type.context == context) { "$ref is not in context $context." }
        try {
            collectionOf(ref.type.name)?.find(loadFilter(ref))?.first()?.let { snapshotOf(ref.type, it) }
        } catch (failure: MongoException) {
            tables.invalidateIndexCheck(collectionName(context, ref.type.name))
            throw failure
        }
    }

    /**
     * The snapshots of [refs] with one `find` a type: `_id` in the batch's keys, carrying the shard-key fields
     * (`tenant_id`, `aggregate_id`) on sharded topologies so `mongos` routes to owning shards instead of
     * scatter-gathering, each document kept only for a ref asked.
     */
    override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
        dispatcher.mongoRead {
            val found = LinkedHashMap<AggregateRef, SnapshotRecord>()
            LinkedHashSet(refs).groupBy { it.type }.forEach { (type, theirs) ->
                require(type.context == context) { "$type is not in context $context." }
                val collection = collectionOf(type.name) ?: return@forEach
                val asked = theirs.toSet()
                try {
                    collection.find(loadAllFilter(theirs)).forEachClosing { document ->
                        val ref = type.ref(document.getString(TENANT_ID), document.getString(AGGREGATE_ID))
                        if (ref in asked) snapshotOf(type, document)?.let { found[ref] = it }
                    }
                } catch (failure: MongoException) {
                    tables.invalidateIndexCheck(collectionName(context, type.name))
                    throw failure
                }
            }
            found
        }

    /**
     * The filter of a single-snapshot [load]: `_id` alone on a replica set or standalone server so MongoDB takes its
     * `_id` fast path instead of `IXSCAN` + `FETCH`, and with `tenant_id` and `aggregate_id` on a sharded cluster so
     * `mongos` targets one shard (#8930).
     */
    internal fun loadFilter(ref: AggregateRef): Bson =
        if (sharded || isShardedTopology()) keyFilter(ref) else Filters.eq(ID, keyOf(ref))

    /**
     * The filter of a batch [loadAll]: `_id: { $in: [...] }` alone on replica sets/standalone, and with `tenant_id`
     * and `aggregate_id` shard-key predicates on sharded topologies so `mongos` targets owning shards instead of
     * scatter-gathering across the cluster.
     */
    internal fun loadAllFilter(refs: Collection<AggregateRef>): Bson {
        val unique = refs.toList()
        if (!sharded && !isShardedTopology()) {
            return Filters.`in`(ID, unique.map(::keyOf))
        }
        if (unique.size == 1) {
            return keyFilter(unique.single())
        }
        val tenants = unique.map { it.tenantId }.distinct()
        val tenantFilter = if (tenants.size == 1) {
            Filters.eq(TENANT_ID, tenants.single())
        } else {
            Filters.`in`(TENANT_ID, tenants)
        }
        return Filters.and(
            Filters.`in`(ID, unique.map(::keyOf)),
            tenantFilter,
            Filters.`in`(AGGREGATE_ID, unique.map { it.id }.distinct()),
        )
    }

    private fun isShardedTopology(): Boolean {
        val type = client.clusterDescription.type
        return type == ClusterType.SHARDED || type == ClusterType.LOAD_BALANCED
    }

    private fun keyFilter(ref: AggregateRef): Bson = Filters.and(
        Filters.eq(ID, keyOf(ref)),
        Filters.eq(TENANT_ID, ref.tenantId),
        Filters.eq(AGGREGATE_ID, ref.id),
    )

    /**
     * The snapshot of [document], or null when its schedules hold a rule or misfire this version of Wow cannot read
     * (a later version's): warned of once per value and skipped whole so the caller replays from the log instead of
     * poisoning a batch or overwriting the schedule.
     */
    internal fun snapshotOf(type: AggregateType, document: Document): SnapshotRecord? {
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
                val (field, value) = MongoRules.unreadableForWarning(failure, SCHEDULES)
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
        )
    }

    internal companion object {
        /** The version of this layout. */
        const val FORMAT = 1

        /** The schedule values of a later version this JVM's snapshot stores read, each warned of once. */
        internal val unknown = UnknownStoredValues("the snapshots")

        /** [catchUpWritesInFlight] with a pool of 64 connections or more, or an unknown one. */
        const val CATCH_UP_WRITES_IN_FLIGHT = 16

        /** The share of the client's pool the writes may hold while the subscription is behind: one in four. */
        const val POOL_SHARE = 4

        /**
         * The writes while the subscription is behind, for a pool of [maxConnections] (null: unknown): a quarter of it,
         * at most [CATCH_UP_WRITES_IN_FLIGHT] and never under the [steady] count.
         */
        fun catchUpOf(maxConnections: Int?, steady: Int): Int =
            maxConnections?.let { minOf(CATCH_UP_WRITES_IN_FLIGHT, maxOf(it / POOL_SHARE, steady)) }
                ?: CATCH_UP_WRITES_IN_FLIGHT

        /** The partial index of the owner scope. */
        const val OWNER_INDEX = "owner_ix"

        /** The partial index of the space scope. */
        const val SPACE_INDEX = "space_ix"

        /**
         * The indexes that cover the predicates admission adds to every query: the tenant and the
         * caller's owner or space, by index name and the scope field after the tenant.
         */
        val SCOPE_INDEXES: Map<String, String> = linkedMapOf(OWNER_INDEX to "owner_id", SPACE_INDEX to "space_id")

        /** The partial filter of every query index: the snapshots that are not deleted, the default scope. */
        fun notDeleted(): Document = Document(DELETED, false)

        /** The options of a query index of this collection: [name], partial on the snapshots that are not deleted. */
        fun scopeIndexOptions(name: String): IndexOptions =
            IndexOptions().name(name).partialFilterExpression(notDeleted())

        /** The collection of [aggregate]'s snapshots in [context]. */
        fun collectionName(context: String, aggregate: String): String = MongoNames.of(PREFIX, context, aggregate)

        /** The `_id` of [ref]'s snapshot: its tenant, then its aggregate id. */
        fun keyOf(ref: AggregateRef): BsonDocument = keyOf(ref.tenantId, ref.id)

        /** The `_id` of the snapshot of [tenantId]'s aggregate [aggregateId]. */
        fun keyOf(tenantId: String, aggregateId: String): BsonDocument =
            BsonDocument(KEY_TENANT, BsonString(tenantId)).append(KEY_AGGREGATE, BsonString(aggregateId))

        /** The keys of [tenantId]'s snapshots: one range of `_id`. */
        fun tenantKeys(tenantId: String): Bson = Filters.and(
            Filters.gt(ID, BsonDocument(KEY_TENANT, BsonString(tenantId)).append(KEY_AGGREGATE, BsonMinKey())),
            Filters.lt(ID, BsonDocument(KEY_TENANT, BsonString(tenantId)).append(KEY_AGGREGATE, BsonMaxKey())),
        )

        /**
         * Makes sure of the snapshot collection of [aggregate] in [context]: claims its format record ([MongoFormat]),
         * refuses snapshots an alpha wrote, then creates its scope indexes when missing, which creates the collection
         * itself.
         */
        fun ensure(
            database: MongoDatabase,
            context: String,
            aggregate: String,
            ddl: Ddl = Ddl.AUTO,
        ): MongoCollection<Document> {
            val name = collectionName(context, aggregate)
            MongoFormat.claim(database, name, FORMAT, ddl)
            // The registry of the snapshot collections has its format record too, as the log's and the timers' do.
            MongoFormat.claim(database, TABLES, FORMAT, ddl)
            return database.getCollection(name).also { collection ->
                SCOPE_INDEXES.forEach { (index, field) ->
                    val scope = MongoIndexDefinition(Indexes.ascending(TENANT_ID, field), scopeIndexOptions(index))
                    MongoFormat.index(collection, scope, ddl)
                }
            }
        }

        const val TENANT_ID = "tenant_id"
        const val PREFIX = "wow_snapshot"
        const val AGGREGATE_ID = "aggregate_id"
        const val VERSION = "version"
        const val SCHEMA_FINGERPRINT = "schema_fingerprint"
        const val STATE = "state"
        const val OWNER_ID = "owner_id"
        const val SPACE_ID = "space_id"
        const val DELETED = "deleted"
        const val FIRST_EVENT_TIME = "first_event_time"
        const val LAST_EVENT_TIME = "last_event_time"
        const val ACCESS = "access"
        const val OPERATOR = "operator"
        const val FIRST_OPERATOR = "first_operator"
        const val SCHEDULES = "schedules"
        const val STATE_REVISION = "state_revision"
        const val STALE_VERSION = "stale_version"

        /** The bulk write of a batch: unordered, so one refused upsert does not stop the others. */
        private val UNORDERED: BulkWriteOptions = BulkWriteOptions().ordered(false)

        private val UPSERT: UpdateOptions = UpdateOptions().upsert(true)

        /** What a rebuild scan reads of each pending snapshot: tenant and aggregate id without redundant `_id`. */
        private val PENDING_PROJECTION: Bson = Projections.fields(
            Projections.include(TENANT_ID, AGGREGATE_ID),
            Projections.excludeId(),
        )

        /** What a save reads of the document it replaces: the stale mark alone. */
        private val STALE_PROJECTION: Bson = Projections.fields(
            Projections.include(STALE_VERSION),
            Projections.excludeId()
        )

        /** The records of the snapshot collections' claimed state revisions. */
        const val TABLES = "wow_snapshot_table"
        const val ID = "_id"
        private const val KEY_TENANT = "t"
        private const val KEY_AGGREGATE = "a"
    }
}
