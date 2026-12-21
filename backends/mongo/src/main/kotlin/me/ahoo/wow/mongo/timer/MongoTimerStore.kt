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

package me.ahoo.wow.mongo.timer

import com.mongodb.ExplainVerbosity
import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.UpdateOneModel
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.MongoUniqueKeys
import me.ahoo.wow.mongo.UnknownStoredValues
import me.ahoo.wow.mongo.conditionalUpsert
import me.ahoo.wow.mongo.forEachClosing
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mapNotNullClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.mongo.timer.MongoTimerMerge.DueRow
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.schema.EnsuredOnce
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.bson.Document
import org.bson.conversions.Bson
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.InvalidTypeIdException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * The [TimerStore] of one bounded context on MongoDB: a collection per aggregate
 * type, `wow_timer__<context>__<aggregate>`, named by the rule of the log's collections, created on the type's first
 * use and recorded in the registry `wow_timer_aggregate`. One document per timer, keyed by a unique index on its
 * partition, its owner's tenant and id (`aggregate: {tenant_id, id}`, its context and aggregate the collection's)
 * and `key`.
 *
 * A timer is in its owner's partition, among the [partitions] of the context's log ([Timer.partition]). On a sharded
 * cluster each collection is sharded by `{partition: 1}`, one chunk per partition, spread over the shards while it is
 * new (as the log is): every filter by owner carries the owner's partition, so the reads and
 * writes by owner and the due read of a node's partitions reach the shards of those partitions alone, and the key
 * stays unique across the shards. A retry's read of a target's parked timers ([parked]) asks every shard.
 *
 * Every write is one single-document operation, but for [cancelAll] and [settle]. A put is a conditional upsert (see
 * [conditionalUpsert]) whose filter admits only another timer at the same or a later version; a cancel is a
 * conditional update; a settle is one unordered bulk write of conditional updates per collection, each on the document
 * as it was loaded. The due read first checks the registry for unseen collections of this context, then reads each
 * known collection directly over its partial index on `(partition, due_at, timer_id)` of the PENDING and FIRING
 * (claimed) timers, ordered by `(partition, due_at, timer_id)` with no `$unionWith` and no blocking `SORT`
 * (`scanAndOrder`). Under empty or normal load each collection takes one bounded `find`; if a probe saturates, the
 * store advances past every completed partition so a backlog in one partition never starves another, then merges and
 * caps each partition to `perPartition` in memory ([MongoTimerMerge]). A timer whose rule this version cannot read
 * (a later version's) is skipped and warned of once per value; only a partition whose page came back full and held
 * such a timer is read on past it, from the last document read, so those documents never starve the timers behind
 * them. The body is kept
 * as the command's JSON text, the rule as a subdocument (`{type, ...}`, as Wow's JSON writes it). The layout is one
 * collection per aggregate type; the timers are a view rebuilt from the log.
 *
 * Calls run on [dispatcher], virtual threads by default.
 */
@InternalWowApi
class MongoTimerStore(
    private val client: MongoClient,
    databaseName: String,
    private val context: String,
    /** The partitions of the context's log: a timer is in its owner's. */
    private val partitions: Int,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's collections and indexes are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** Whether the store shards its collections on a sharded cluster. */
    sharding: MongoSharding = MongoSharding.AUTO,
    /** How long each of its calls may take (`wow.mongo.operation-timeout`, [MongoTimeouts]). */
    operationTimeout: Duration = MongoTimeouts.OPERATION,
) : TimerStore {
    init {
        Partitioner.requirePartitions(partitions)
    }

    private val database = MongoDatabases.of(client, databaseName, operationTimeout)
    private val registry: MongoCollection<Document> = database.getCollection(REGISTRY)

    /**
     * Whether this store shards its collections: asked of the server once, as the store is built when its port opens,
     * so a server that cannot answer fails the start, and no first write waits on the round trip under a lock.
     */
    private val sharded: Boolean = sharding.shards(client, ddl)

    /** The timer collections whose creation and registration this store has made sure of, each once. */
    private val ensured = EnsuredOnce<String, TimerCollection>()

    /** The key a put stands on, looked for under `ddl: none` before a collection's first put. */
    private val keys = MongoUniqueKeys(MongoTimerIndexes.ALL, ddl)

    /** The timer collections of the context, as of the last read of the registry (keeping collections in hand). */
    private val registered = AtomicReference<List<TimerCollection>?>(null)

    /** The name of [aggregate]'s timer collection, `wow_timer__<context>__<aggregate>`. */
    fun collectionName(aggregate: String): String = MongoNames.of(PREFIX, context, aggregate)

    /**
     * Claims the registry's format; refuses one recorded in another format version ([MongoFormat]). Under a `ddl` that
     * checks, refuses when any timer collection of this context exists without a record in `wow_timer_aggregate`
     * (#8748), then makes sure of each collection the registry lists as its first use would ([ensure]), so an index of
     * one that differs refuses the start (#7599): those are the collections the due read reads. An aggregate type the
     * registry does not list yet has its collection made sure of at its first use.
     */
    fun createSchema() {
        MongoFormat.claim(database, REGISTRY, FORMAT, ddl)
        registered.set(null)
        if (ddl.checks) {
            val listed = register()
            MongoTimerDiscovery.checkUnregistered(database, registry, context)
            listed.forEach { collection -> ensured.get(collection.aggregate) { ensure(collection.aggregate) } }
        }
    }

    /** The collection of [type]'s timers, created and registered when this store has not yet made sure it is. */
    private fun collectionOf(type: AggregateType): TimerCollection {
        require(type.context == context) { "$type keeps its timers in its own context, not $context." }
        return ensured.get(type.name) { ensure(type.name) }
    }

    /**
     * [collectionOf] for a put, the one write that may insert: after its key is made sure of under `ddl: none`
     * ([MongoUniqueKeys]), first, so that a collection refused for it is not recorded.
     */
    private fun writableOf(type: AggregateType): TimerCollection {
        require(type.context == context) { "$type keeps its timers in its own context, not $context." }
        keys.beforeWrite(database.getCollection(collectionName(type.name)))
        return collectionOf(type)
    }

    /**
     * Claims the format of [aggregate]'s collection, creates its indexes ([MongoTimerIndexes]), shards it on a sharded
     * cluster and records it in the registry. Each step is idempotent, so nodes creating one collection at once agree;
     * two aggregates that take one name are refused.
     */
    private fun ensure(aggregate: String): TimerCollection {
        val collection = TimerCollection(aggregate, database.getCollection(collectionName(aggregate)))
        val timers = collection.timers
        MongoFormat.claim(database, collection.name, FORMAT, ddl)
        MongoTimerIndexes.ALL.forEach { MongoFormat.index(timers, it, ddl) }
        if (sharded) {
            MongoShards.shardTimers(client, database, timers, partitions)
        } else if (ddl.checks) {
            MongoShards.checkTimers(timers)
        }
        record(collection, aggregate)
        return collection
    }

    /**
     * Records [collection], [aggregate]'s, in the registry, under every `ddl` (#6768): the record is data, not schema,
     * and the due read reads the collections it lists beside those this store already has in hand, so a collection
     * that exists without one (a database restored without the registry's documents, collections made by hand) would
     * otherwise be invisible to another node. Under `ddl: none` a collection that does not exist yet is recorded too,
     * at a first use that writes nothing (a find, a cancel): MongoDB reads it as empty, and its first put is refused
     * until it exists with its key ([writableOf]).
     *
     * The record is read first and written only when missing, as on PostgreSQL: MongoDB checks an account's privilege
     * before the key, so an insert of a record already there by an account that may only read the registry is refused
     * as unauthorized, not answered as a duplicate (#7069). A record this store cannot write is refused, naming the
     * document to insert; a failure of the store's connection is thrown as it is.
     */
    private fun record(collection: TimerCollection, aggregate: String) {
        val holder = holderOf(collection) ?: run {
            insert(collection, aggregate)
            // Read on the primary (MongoDatabases), which holds the record the duplicate key met: another node's
            // insert. The driver's duplicate key says no more than that the record is there now, not that a majority
            // holds it, which a failover of the primary may still undo.
            holderOf(collection)!!
        }
        check(holder.getString(CONTEXT) == context && holder.getString(AGGREGATE) == aggregate) {
            "The aggregate $aggregate of $context takes the timer collection ${collection.name}, " +
                "which the aggregate ${holder.getString(AGGREGATE)} of ${holder.getString(CONTEXT)} has."
        }
    }

    private fun holderOf(collection: TimerCollection): Document? =
        registry.find(Filters.eq(REGISTRY_ID, collection.name)).first()

    /** Inserts the record of [collection], [aggregate]'s; another node's insert of it first is no failure. */
    private fun insert(collection: TimerCollection, aggregate: String) {
        try {
            registry.insertOne(
                Document(REGISTRY_ID, collection.name).append(CONTEXT, context).append(AGGREGATE, aggregate),
            )
        } catch (failure: MongoException) {
            if (failure.isDuplicateKey()) return
            if (MongoFailures.isTransient(failure)) throw failure
            throw IllegalStateException(
                "The registry $REGISTRY has no record of the timer collection ${collection.name}, and this store " +
                    "could not write it (${MongoFailures.summaryOf(failure)}): its timers would never be due. Let " +
                    "the store's account insert into $REGISTRY, or insert {_id: \"${collection.name}\", context: " +
                    "\"$context\", aggregate: \"$aggregate\"} into it.",
                failure,
            )
        }
    }

    /** Reads the registry again, keeping any timer collection this store already had in hand (#8748). */
    private fun register(): List<TimerCollection> {
        val read = registry.find(Filters.eq(CONTEXT, context)).sort(Sorts.ascending(AGGREGATE))
            .mapClosing { TimerCollection(it.getString(AGGREGATE), database.getCollection(it.getString(REGISTRY_ID))) }
        return registered.updateAndGet { previous -> (read + previous.orEmpty()).distinctBy { it.name } }!!
    }

    /** The collections this store knows, discovering any unseen registry entries for this context in one query. */
    private fun currentCollections(): List<TimerCollection> {
        val cached = registered.get() ?: return (register() + ensured.values).distinctBy { it.name }
        val current = (cached + ensured.values).distinctBy { it.name }
        val knownNames = current.map { it.name }
        val filter = if (knownNames.isEmpty()) {
            Filters.eq(CONTEXT, context)
        } else {
            Filters.and(Filters.eq(CONTEXT, context), Filters.nin(REGISTRY_ID, knownNames))
        }
        val added = registry.find(filter)
            .projection(Projections.include(REGISTRY_ID, AGGREGATE))
            .mapClosing { TimerCollection(it.getString(AGGREGATE), database.getCollection(it.getString(REGISTRY_ID))) }
        if (added.isEmpty()) {
            return current
        }
        val updated = registered.updateAndGet { previous ->
            (previous.orEmpty() + added).distinctBy { it.name }.sortedBy { it.aggregate }
        }!!
        return (updated + ensured.values).distinctBy { it.name }
    }

    override suspend fun put(timer: Timer): Boolean = dispatcher.mongo {
        require(timer.partition == partitionOf(timer.owner)) {
            "The timer ${timer.id} is in partition ${timer.partition}, not its owner's ${partitionOf(timer.owner)} " +
                "of $partitions."
        }
        val timers = writableOf(timer.owner.type).timers
        val replaceable = Filters.and(
            keyFilter(timer.owner, timer.key),
            Filters.ne(TIMER_ID, timer.id),
            Filters.lte(VERSION, timer.version),
        )
        val write = Updates.combine(
            Updates.set(TIMER_ID, timer.id),
            Updates.set(VERSION, timer.version),
            Updates.set(RULE, MongoRules.document(timer.rule)),
            Updates.set(SLOT, timer.slot),
            Updates.set(DUE_AT, timer.dueAt),
            Updates.set(SLOT_DUE_AT, timer.slotDueAt),
            Updates.set(SKIPPED, timer.skipped),
            Updates.set(TARGET_CONTEXT, timer.target.type.context),
            Updates.set(TARGET_AGGREGATE, timer.target.type.name),
            Updates.set(TARGET_TENANT_ID, timer.target.tenantId),
            Updates.set(TARGET_ID, timer.target.id),
            Updates.set(COMMAND_TYPE, timer.commandType),
            Updates.set(BODY, timer.body),
            Updates.set(CORRELATION_ID, timer.causation?.correlationId),
            Updates.set(CAUSATION_ID, timer.causation?.causationId),
            Updates.set(HEADERS, Document(timer.headers)),
            Updates.set(STATUS, WireNames.of(TimerStatus.PENDING)),
            Updates.set(ATTEMPTS, 0),
            Updates.set(OUTCOME, null),
            // The operator, the owner and the space are left out when null; the causation's ids and the outcome
            // above are stored as null.
            setOrUnset(OPERATOR, MongoOperators.document(timer.operator)),
            setOrUnset(OWNER_ID, timer.scope.ownerId),
            setOrUnset(SPACE_ID, timer.scope.spaceId),
            setOrUnset(EXPIRE_FROM, timer.expireFrom),
        )
        keys.hinted(timers) {
            conditionalUpsert { upsert ->
                val result = timers.updateOne(replaceable, write, UpdateOptions().upsert(upsert).hintString(keys.hint))
                result.upsertedId != null || result.matchedCount == 1L
            }
        }
    }

    override suspend fun cancel(owner: AggregateRef, key: String, version: Int): Boolean = dispatcher.mongo {
        collectionOf(owner.type).timers.updateOne(
            Filters.and(keyFilter(owner, key), cancellable(version)),
            cancelled(version),
        ).matchedCount == 1L
    }

    override suspend fun cancelAll(owner: AggregateRef, version: Int): Int = dispatcher.mongo {
        collectionOf(owner.type).timers
            .updateMany(Filters.and(ownerFilter(owner), cancellable(version)), cancelled(version))
            .matchedCount.toInt()
    }

    override suspend fun find(owner: AggregateRef, key: String): Timer? = dispatcher.mongo {
        collectionOf(owner.type).timers.find(keyFilter(owner, key)).first()
            ?.let { refusedTimerOf(it, owner.type.name) }
    }

    override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> {
        require(perPartition >= 1) { "A page holds at least one timer of each partition." }
        if (partitions.isEmpty()) {
            return emptyList()
        }
        val sortedPartitions = partitions.sorted()
        return dispatcher.mongo {
            val collections = currentCollections()
            if (collections.isEmpty()) {
                return@mongo emptyList()
            }
            val raw = collections.flatMap { dueOf(it, sortedPartitions, until, perPartition) }
            val rows = MongoTimerMerge.merged(raw, perPartition)
            val timers = rows.mapNotNull { it.timer }
            // A partition whose page came back full and held documents whose rule this version cannot read: those
            // stay at the head of its due order, so the store reads on past them for the readable timers behind them.
            val skipping = rows.groupBy { it.partition }
                .filterValues { page -> page.size == perPartition && page.any { it.timer == null } }
            if (skipping.isEmpty()) {
                timers
            } else {
                val behind = skipping.flatMap { (partition, page) ->
                    val wanted = perPartition - page.count { it.timer != null }
                    readOn(collections, partition, until, perPartition, wanted, page.last())
                }
                (timers + behind).sortedWith(MongoTimerMerge.TIMERS)
            }
        }
    }

    /**
     * Reads up to the first [perPartition] due timers of each partition in [sortedPartitions] from [collection], using
     * the partial index [DUE_INDEX] in index order with no blocking `SORT`. A single bounded `find` finishes in one
     * round trip whenever total due timers in [collection] are below the probe limit; when saturated, completed
     * partition prefixes are retained and remaining partitions advance strictly so no hot partition starves others.
     */
    private fun dueOf(
        collection: TimerCollection,
        sortedPartitions: List<Int>,
        until: Long,
        perPartition: Int,
    ): List<DueRow> {
        val result = ArrayList<DueRow>()
        var start = 0
        while (start < sortedPartitions.size) {
            val remaining = sortedPartitions.size - start
            if (remaining == 1) {
                val partition = sortedPartitions[start]
                collection.timers.find(partitionDueFilter(partition, until))
                    .sort(DUE_ORDER)
                    .limit(perPartition)
                    .forEachClosing { result += dueRowOf(it, collection.aggregate) }
                break
            }
            val slice = if (start == 0) sortedPartitions else sortedPartitions.subList(start, sortedPartitions.size)
            val probeLimit = probeLimitOf(remaining, perPartition)
            val batch = collection.timers.find(partitionsDueFilter(slice, until))
                .sort(PARTITION_DUE_ORDER)
                .limit(probeLimit)
                .mapClosing { dueRowOf(it, collection.aggregate) }
            if (batch.size < probeLimit) {
                appendCapped(result, batch, perPartition, excludePartition = null)
                break
            }
            val lastPartition = batch.last().partition
            val lastComplete = batch.count { it.partition == lastPartition } >= perPartition
            appendCapped(result, batch, perPartition, excludePartition = if (lastComplete) null else lastPartition)
            val lastIndex = sortedPartitions.binarySearch(lastPartition, fromIndex = start)
            check(lastIndex >= start) { "Partition $lastPartition was not among the requested partitions." }
            start = if (lastComplete) lastIndex + 1 else lastIndex
        }
        return result
    }

    /**
     * Up to [wanted] readable due timers of [partition] after [last], read [page] documents at a time in due order
     * until there are [wanted] or the due documents end: the due read's continuation past documents it skipped, run
     * in that case alone.
     */
    private fun readOn(
        collections: List<TimerCollection>,
        partition: Int,
        until: Long,
        page: Int,
        wanted: Int,
        last: DueRow,
    ): List<Timer> = buildList {
        var after = last
        while (size < wanted) {
            val filter = afterFilter(partition, until, after)
            val raw = collections.flatMap { collection ->
                collection.timers.find(filter)
                    .sort(DUE_ORDER)
                    .limit(page)
                    .mapClosing { dueRowOf(it, collection.aggregate) }
            }
            val rows = MongoTimerMerge.merged(raw, perPartition = null).take(page)
            rows.forEach { row -> if (row.timer != null && size < wanted) add(row.timer) }
            if (rows.size < page) {
                break
            }
            after = rows.last()
        }
    }

    private fun dueRowOf(document: Document, aggregate: String): DueRow = DueRow(
        partition = document.getInteger(PARTITION),
        dueAt = document.getLong(DUE_AT),
        id = document.getString(TIMER_ID),
        timer = readableTimerOf(document, aggregate),
    )

    private fun partitionDueFilter(partition: Int, until: Long): Bson = Filters.and(
        Filters.eq(PARTITION, partition),
        Filters.`in`(STATUS, DUE_STATUSES),
        Filters.lte(DUE_AT, until),
    )

    private fun partitionsDueFilter(partitions: List<Int>, until: Long): Bson = Filters.and(
        Filters.`in`(PARTITION, partitions),
        Filters.`in`(STATUS, DUE_STATUSES),
        Filters.lte(DUE_AT, until),
    )

    private fun afterFilter(partition: Int, until: Long, after: DueRow): Bson = Filters.and(
        Filters.eq(PARTITION, partition),
        Filters.`in`(STATUS, DUE_STATUSES),
        Filters.gte(DUE_AT, after.dueAt),
        Filters.lte(DUE_AT, until),
        Filters.or(
            Filters.gt(DUE_AT, after.dueAt),
            Filters.and(Filters.eq(DUE_AT, after.dueAt), Filters.gt(TIMER_ID, after.id)),
        ),
    )

    private fun appendCapped(
        target: MutableList<DueRow>,
        batch: List<DueRow>,
        perPartition: Int,
        excludePartition: Int?,
    ) {
        var currentPartition: Int? = null
        var taken = 0
        for (row in batch) {
            if (row.partition == excludePartition) {
                continue
            }
            if (row.partition != currentPartition) {
                currentPartition = row.partition
                taken = 0
            }
            if (taken < perPartition) {
                target += row
                taken++
            }
        }
    }

    /** Explains the due `find` query this store runs against each known timer collection: a test asserts its plan. */
    internal fun explainDue(partitions: Set<Int>, until: Long, perPartition: Int): Map<String, Document> {
        val sorted = partitions.sorted()
        return currentCollections().associate { collection ->
            val explained = if (sorted.size == 1) {
                collection.timers.find(partitionDueFilter(sorted.single(), until))
                    .sort(DUE_ORDER)
                    .limit(perPartition)
                    .explain(ExplainVerbosity.EXECUTION_STATS)
            } else {
                collection.timers.find(partitionsDueFilter(sorted, until))
                    .sort(PARTITION_DUE_ORDER)
                    .limit(probeLimitOf(sorted.size, perPartition))
                    .explain(ExplainVerbosity.EXECUTION_STATS)
            }
            collection.name to explained
        }
    }

    /** The due `find` filter this store runs for [partitions] and [until]: a test asserts its shape. */
    internal fun dueFilter(partitions: Set<Int>, until: Long): Bson {
        val sorted = partitions.sorted()
        return if (sorted.size == 1) {
            partitionDueFilter(sorted.single(), until)
        } else {
            partitionsDueFilter(sorted, until)
        }
    }

    /**
     * One unordered `bulkWrite` per collection. Its matched count says which changes were written when it is all of
     * them, none, or the batch is one change: nearly every settle, and every claim. A short count of several, two
     * writers of the same timers at once, reads the batch's documents back ([landed]).
     */
    override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
        if (changes.isEmpty()) {
            return emptyList()
        }
        val written = BooleanArray(changes.size)
        dispatcher.mongo {
            changes.withIndex().groupBy { it.value.loaded.owner.type }.forEach { (type, ofType) ->
                val collection = collectionOf(type)
                val batch = ofType.map { it.value }
                val matched = collection.timers.bulkWrite(batch.map(::writeOf), BulkWriteOptions().ordered(false))
                    .matchedCount
                val landed = when (matched) {
                    batch.size -> batch.map { true }
                    0 -> batch.map { false }
                    else -> landed(collection, batch, matched)
                }
                ofType.forEachIndexed { at, (index, _) -> written[index] = landed[at] }
            }
        }
        return written.toList()
    }

    /** The conditional write of [change]: its next state, while the document holds its timer as loaded. */
    private fun writeOf(change: TimerChange): UpdateOneModel<Document> {
        val loaded = change.loaded
        val next = change.next
        return UpdateOneModel(
            Filters.and(
                keyFilter(loaded.owner, loaded.key),
                Filters.eq(TIMER_ID, loaded.id),
                Filters.eq(STATUS, WireNames.of(loaded.status)),
                Filters.eq(SLOT, loaded.slot),
                Filters.eq(SLOT_DUE_AT, loaded.slotDueAt),
                Filters.eq(ATTEMPTS, loaded.attempts),
                Filters.eq(DUE_AT, loaded.dueAt),
            ),
            Updates.combine(
                Updates.set(STATUS, WireNames.of(next.status)),
                Updates.set(SLOT, next.slot),
                Updates.set(SLOT_DUE_AT, next.slotDueAt),
                Updates.set(SKIPPED, next.skipped),
                Updates.set(DUE_AT, next.dueAt),
                Updates.set(ATTEMPTS, next.attempts),
                Updates.set(OUTCOME, next.outcome),
                setOrUnset(EXPIRE_FROM, next.expireFrom),
            ),
        )
    }

    /**
     * Which of [batch], a `bulkWrite` that matched [matched] of them, the store holds after the call, read back in one
     * query: each change whose document holds its next state, when that is [matched] of them, else none. A write does
     * not mark its writer: a change found may be another writer's identical one, the same outcome recorded once, and a
     * change this call wrote that another replaced before the read is not found, and is claimed or settled again.
     */
    private fun landed(collection: TimerCollection, batch: List<TimerChange>, matched: Int): List<Boolean> {
        val held = collection.timers.find(Filters.or(batch.map { keyFilter(it.loaded.owner, it.loaded.key) }))
            // A document a later version replaced with a rule this one cannot read holds no change of this one's.
            .mapNotNullClosing { readableTimerOf(it, collection.aggregate) }
            .associateBy { it.owner to it.key }
        val holds = batch.map { change -> held[change.next.owner to change.next.key]?.holds(change.next) == true }
        return if (holds.count { it } == matched) holds else batch.map { false }
    }

    /** Whether this timer, as read back, holds [next]'s settled fields. */
    private fun Timer.holds(next: Timer): Boolean =
        id == next.id && status == next.status && slot == next.slot && slotDueAt == next.slotDueAt &&
            skipped == next.skipped && dueAt == next.dueAt && attempts == next.attempts && outcome == next.outcome &&
            expireFrom == next.expireFrom

    override suspend fun parked(target: AggregateRef): List<Timer> = dispatcher.mongo {
        val filter = Filters.and(
            Filters.eq(TARGET_CONTEXT, target.type.context),
            Filters.eq(TARGET_AGGREGATE, target.type.name),
            Filters.eq(TARGET_TENANT_ID, target.tenantId),
            Filters.eq(TARGET_ID, target.id),
            Filters.eq(STATUS, WireNames.of(TimerStatus.PARKED)),
        )
        val rows = currentCollections().flatMap { collection ->
            collection.timers.find(filter).mapClosing { dueRowOf(it, collection.aggregate) }
        }
        MongoTimerMerge.merged(rows, perPartition = null).mapNotNull { it.timer }
    }

    private fun partitionOf(owner: AggregateRef): Int = Partitioner.partitionOf(owner, partitions)

    /** The owner's timers: by its partition first, so a sharded collection reads the one shard holding them. */
    private fun ownerFilter(owner: AggregateRef): Bson = Filters.and(
        Filters.eq(PARTITION, partitionOf(owner)),
        Filters.eq(OWNER_TENANT_ID, owner.tenantId),
        Filters.eq(OWNER_AGGREGATE_ID, owner.id),
    )

    private fun keyFilter(owner: AggregateRef, key: String): Bson = Filters.and(
        ownerFilter(owner),
        Filters.eq(KEY, key)
    )

    private fun cancellable(version: Int): Bson = Filters.and(
        Filters.`in`(STATUS, listOf(TimerStatus.PENDING, TimerStatus.FIRING, TimerStatus.PARKED).map(WireNames::of)),
        Filters.lte(VERSION, version),
    )

    private fun cancelled(version: Int): Bson =
        Updates.combine(Updates.set(STATUS, WireNames.of(TimerStatus.CANCELLED)), Updates.max(VERSION, version))

    /**
     * The timer of [document], or null for one whose rule or status this version cannot read (a later version's), which
     * a read of many timers skips, leaving it for a node that can, and warns of once per value without quoting raw rule
     * text. The rule is decoded once.
     */
    internal fun readableTimerOf(document: Document, aggregate: String): Timer? {
        val stored = document.get(RULE) as? Document ?: run {
            unknown.warn(RULE, "unexpected")
            return null
        }
        val rule = try {
            MongoRules.of(stored)
        } catch (failure: JacksonException) {
            val (field, value) = MongoRules.unreadableForWarning(failure, RULE)
            unknown.warn(field, value)
            return null
        }
        val statusText = document.getString(STATUS)
        val status = WireNames.entryOf<TimerStatus>(statusText)
        if (status == null) {
            unknown.warn(STATUS, statusText)
            return null
        }
        return timerOf(document, aggregate, rule, status)
    }

    /** The timer of [document], read alone: one whose rule this version cannot read is refused, naming the value. */
    private fun refusedTimerOf(document: Document, aggregate: String): Timer {
        val stored = document.get(RULE, Document::class.java)
        val rule = try {
            MongoRules.of(stored)
        } catch (failure: JacksonException) {
            val (field, value) = unreadable(failure, stored)
            val message = "A timer's $field is $value, which this version of Wow does not read: ${stored.toJson()}."
            throw IllegalStateException(message, failure)
        }
        val statusText = document.getString(STATUS)
        // By its wire name; a status this node does not know cannot be stored, as every node reads a new one before one
        // writes it (TimerStatus).
        val status = checkNotNull(WireNames.entryOf<TimerStatus>(statusText)) {
            "A timer's status $statusText is not one this version of Wow reads."
        }
        return timerOf(document, aggregate, rule, status)
    }

    private fun timerOf(document: Document, aggregate: String, rule: ScheduleRule, status: TimerStatus) = Timer(
        id = document.getString(TIMER_ID),
        owner = document.get(OWNER, Document::class.java).let { owner ->
            AggregateType(context, aggregate).ref(owner.getString(TENANT_ID), owner.getString(ID))
        },
        key = document.getString(KEY),
        version = document.getInteger(VERSION),
        partition = document.getInteger(PARTITION),
        rule = rule,
        slot = document.getLong(SLOT),
        dueAt = document.getLong(DUE_AT),
        target = AggregateType(document.getString(TARGET_CONTEXT), document.getString(TARGET_AGGREGATE))
            .ref(document.getString(TARGET_TENANT_ID), document.getString(TARGET_ID)),
        commandType = document.getString(COMMAND_TYPE),
        body = document.getString(BODY),
        causation = document.getString(CORRELATION_ID)?.let { Causation(it, document.getString(CAUSATION_ID)) },
        headers = document.get(HEADERS, Document::class.java).let { headers ->
            headers.keys.associateWith { headers.getString(it) }
        },
        status = status,
        attempts = document.getInteger(ATTEMPTS),
        outcome = document.getString(OUTCOME),
        operator = MongoOperators.of(document.get(OPERATOR, Document::class.java)),
        scope = Scope(document.getString(OWNER_ID), document.getString(SPACE_ID)),
        slotDueAt = document.getLong(SLOT_DUE_AT),
        skipped = document.getLong(SKIPPED),
        expireFrom = document.getLong(EXPIRE_FROM),
    )

    /** The timer collection of one aggregate type. */
    internal class TimerCollection(val aggregate: String, val timers: MongoCollection<Document>) {
        val name: String get() = timers.namespace.collectionName
    }

    /** Sets [field] to [value], or leaves it out of the document when it is null. */
    private fun setOrUnset(field: String, value: Any?): Bson =
        value?.let { Updates.set(field, it) } ?: Updates.unset(field)

    internal companion object {
        /** The version of this layout. */
        const val FORMAT = 1

        /** The rule values of a later version this JVM's timer stores read, each warned of once. */
        internal val unknown = UnknownStoredValues("the timers")

        /**
         * The field and the value of [rule], a stored rule, that [failure] says this version cannot read: a later
         * version's rule type (`rule.type`), or a value of an enumeration (`rule.misfire`); the rule itself otherwise.
         */
        fun unreadable(failure: JacksonException, rule: Document): Pair<String, String> = when (failure) {
            is InvalidTypeIdException -> "$RULE.type" to failure.typeId.toString()
            is InvalidFormatException ->
                failure.path.joinToString(".", prefix = "$RULE.") { it.propertyName ?: "${it.index}" } to
                    "${failure.value}"
            else -> RULE to rule.toJson()
        }
        const val PREFIX = "wow_timer"

        /** The registry of timer collections, shared by every context. */
        const val REGISTRY = "wow_timer_aggregate"
        const val REGISTRY_ID = "_id"
        const val CONTEXT = "context"
        const val TIMER_KEY = "timer_key"
        const val DUE_INDEX = "timer_due"
        const val PARKED_INDEX = "timer_parked"
        val DUE_STATUSES = listOf(TimerStatus.PENDING, TimerStatus.FIRING).map(WireNames::of)

        /** The aggregate a timer belongs to, `{tenant_id, id}`. */
        const val OWNER = "aggregate"
        const val AGGREGATE = "aggregate"
        const val TENANT_ID = "tenant_id"
        const val ID = "id"
        const val OWNER_TENANT_ID = "$OWNER.$TENANT_ID"
        const val OWNER_AGGREGATE_ID = "$OWNER.$ID"
        const val KEY = "key"
        const val TIMER_ID = "timer_id"
        const val VERSION = "version"
        const val PARTITION = "partition"
        const val DUE_AT = "due_at"
        const val SLOT_DUE_AT = "slot_due_at"
        const val SKIPPED = "skipped"
        const val EXPIRE_FROM = "expire_from"
        const val RULE = "rule"
        const val SLOT = "slot"
        const val TARGET_CONTEXT = "target_context"
        const val TARGET_AGGREGATE = "target_aggregate"
        const val TARGET_TENANT_ID = "target_tenant_id"
        const val TARGET_ID = "target_id"
        const val COMMAND_TYPE = "command_type"
        const val BODY = "body"
        const val CORRELATION_ID = "correlation_id"
        const val CAUSATION_ID = "causation_id"
        const val HEADERS = "headers"
        const val STATUS = "status"
        const val ATTEMPTS = "attempts"
        const val OUTCOME = "outcome"
        const val OPERATOR = "operator"
        const val OWNER_ID = "owner_id"
        const val SPACE_ID = "space_id"
        val DUE_ORDER: Bson = Sorts.ascending(DUE_AT, TIMER_ID)
        val PARTITION_DUE_ORDER: Bson = Sorts.ascending(PARTITION, DUE_AT, TIMER_ID)

        /**
         * Maximum documents fetched by one multi-partition probe `find` when [perPartition] is smaller; always at
         * least `perPartition` so every saturated probe guarantees forward progress across remaining partitions.
         */
        const val PROBE_LIMIT = 1_000

        internal fun probeLimitOf(remainingPartitions: Int, perPartition: Int): Int = minOf(
            remainingPartitions.toLong() * perPartition.toLong(),
            maxOf(perPartition, PROBE_LIMIT).toLong(),
        ).toInt()
    }
}
