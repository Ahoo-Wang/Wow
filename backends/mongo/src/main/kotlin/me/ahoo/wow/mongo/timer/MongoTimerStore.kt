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

import com.mongodb.MongoException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.BulkWriteOptions
import com.mongodb.client.model.Field
import com.mongodb.client.model.Filters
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
import me.ahoo.wow.mongo.isDuplicateKey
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
 * as it was loaded. The due read is an aggregation over the registry: the count of the context's collections, then,
 * through `$unionWith`, each collection's first due timers of each partition over its partial index on
 * `(partition, due_at, timer_id)` of the PENDING and FIRING (claimed) timers, merged by due time. Its unions, one a
 * partition and collection, go in aggregations of at most [UNIONS] each, below MongoDB's 1,000 stages, whose timers
 * are merged as one aggregation would have merged them ([MongoTimerMerge]). A count other than the collections read
 * tells the store to read the registry again, so a collection another node created is read at once. A timer whose
 * rule this version cannot read (a later version's) is skipped and warned of once per value; only a partition whose
 * page came back full and held such a timer is read on past it, from the last document read, so those documents never
 * starve the timers behind them. The body is kept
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
            .map { TimerCollection(it.getString(AGGREGATE), database.getCollection(it.getString(REGISTRY_ID))) }
            .toList()
        return registered.updateAndGet { previous -> (read + previous.orEmpty()).distinctBy { it.name } }!!
    }

    /** The collections this store knows: the registry as last read, and the ones it made sure of since. */
    private fun known(): List<TimerCollection> =
        ((registered.get() ?: register()) + ensured.values).distinctBy { it.name }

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
        val branches = dueBranches(partitions, until, perPartition)
        return dispatcher.mongo {
            val rows = unioned(branches, perPartition)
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
                    readOn(partition, until, perPartition, wanted, page.last())
                }
                (timers + behind).sortedWith(MongoTimerMerge.TIMERS)
            }
        }
    }

    /**
     * Up to [wanted] readable due timers of [partition] after [last], read [page] documents at a time in due order
     * until there are [wanted] or the due documents end: the due read's continuation past documents it skipped, run
     * in that case alone.
     */
    private fun readOn(partition: Int, until: Long, page: Int, wanted: Int, last: DueRow): List<Timer> = buildList {
        var after = last
        while (size < wanted) {
            val rows = unioned(afterBranches(partition, until, after, page), perPartition = null).take(page)
            rows.forEach { row -> if (row.timer != null && size < wanted) add(row.timer) }
            if (rows.size < page) {
                break
            }
            after = rows.last()
        }
    }

    /** Each collection's share of the read on past [after]: [partition]'s next [limit] due timers, in due order. */
    private fun afterBranches(partition: Int, until: Long, after: DueRow, limit: Int): List<List<Bson>> = listOf(
        listOf(
            Aggregates.match(
                Filters.and(
                    Filters.eq(PARTITION, partition),
                    Filters.`in`(STATUS, DUE_STATUSES),
                    Filters.lte(DUE_AT, until),
                    Filters.or(
                        Filters.gt(DUE_AT, after.dueAt),
                        Filters.and(Filters.eq(DUE_AT, after.dueAt), Filters.gt(TIMER_ID, after.id)),
                    ),
                ),
            ),
            Aggregates.sort(DUE_ORDER),
            Aggregates.limit(limit),
        ),
    )

    /**
     * Each collection's share of the due read: for each of [partitions], its first [limit] timers due by [until],
     * earliest first, each read over the collection's partial index.
     */
    private fun dueBranches(partitions: Set<Int>, until: Long, limit: Int): List<List<Bson>> = partitions.map {
        listOf(
            Aggregates.match(
                Filters.and(
                    Filters.eq(PARTITION, it),
                    Filters.`in`(STATUS, DUE_STATUSES),
                    Filters.lte(DUE_AT, until),
                ),
            ),
            Aggregates.sort(DUE_ORDER),
            Aggregates.limit(limit),
        )
    }

    /**
     * The aggregations over [known] that read each of [branches] over each collection, each union tagged with the
     * collection's index in [known]: at most [UNIONS] unions an aggregation, after the registry's count of the
     * context's collections, merged by due time, and with [perPartition] cut to the first [perPartition] of each
     * partition. One aggregation of every union would pass MongoDB's 1,000 stages once the partitions times the
     * collections reach it (#6743). A test asserts the due read's plan: each branch over the collection's partial
     * index.
     */
    private fun pipelines(
        known: List<TimerCollection>,
        branches: List<List<Bson>>,
        perPartition: Int?,
    ): List<List<Bson>> {
        val unions = known.withIndex().flatMap { (index, collection) ->
            branches.map { Aggregates.unionWith(collection.name, it + Aggregates.set(Field(BRANCH, index))) }
        }
        // No collection known: one aggregation all the same, for the unseen count that tells whether there is one now.
        val knownNames = known.map { it.name }
        return unions.chunked(UNIONS).ifEmpty { listOf(emptyList()) }.map { chunk ->
            buildList {
                add(Aggregates.match(Filters.and(Filters.eq(CONTEXT, context), Filters.nin(REGISTRY_ID, knownNames))))
                add(Aggregates.count(REGISTERED))
                addAll(chunk)
                if (perPartition != null) {
                    // Each partition's first [perPartition] in due order; the count has no partition, a group of its
                    // own.
                    add(Aggregates.sort(DUE_ORDER))
                    val first = Document("\$firstN", Document("input", "\$\$ROOT").append("n", perPartition))
                    add(Document("\$group", Document("_id", "\$$PARTITION").append(PARTITION_TIMERS, first)))
                    add(Aggregates.unwind("\$$PARTITION_TIMERS"))
                    add(Aggregates.replaceRoot("\$$PARTITION_TIMERS"))
                }
                // The count has no due time: it sorts first.
                add(Aggregates.sort(DUE_ORDER))
            }
        }
    }

    /** The due read's aggregations as this store runs them now, for [partitions] and [until]: a test explains them. */
    internal fun duePipelines(partitions: Set<Int>, until: Long, perPartition: Int): List<List<Bson>> =
        pipelines(known(), dueBranches(partitions, until, perPartition), perPartition)

    /** The registry, which the due read aggregates over: a test explains it. */
    internal val registryCollection: MongoCollection<Document> get() = registry

    /**
     * Runs [branches] over every timer collection of the context, in the aggregations [pipelines] gives, and merges
     * what they read ([MongoTimerMerge]); when the registry holds other collections than those read, reads the registry
     * and runs them once more.
     */
    private fun unioned(branches: List<List<Bson>>, perPartition: Int?): List<DueRow> {
        var known = known()
        while (true) {
            val counts = ArrayList<Int>()
            val rows = buildList {
                pipelines(known, branches, perPartition).forEach { pipeline ->
                    // No count when the registry lists none of the context's collections.
                    var count = 0
                    registry.aggregate(pipeline).forEach { document ->
                        val branchIndex = document.getInteger(BRANCH)
                        if (branchIndex == null) {
                            count = document.getInteger(REGISTERED)
                        } else {
                            val timer = readableTimerOf(document, known[branchIndex].aggregate)
                            val dueAt = document.getLong(DUE_AT)
                            add(DueRow(document.getInteger(PARTITION), dueAt, document.getString(TIMER_ID), timer))
                        }
                    }
                    counts += count
                }
            }
            if (counts.all { it == 0 }) {
                return MongoTimerMerge.merged(rows, perPartition)
            }
            val refreshed = (register() + ensured.values).distinctBy { it.name }
            if (refreshed.map { it.name }.toSet() == known.map { it.name }.toSet()) {
                return MongoTimerMerge.merged(rows, perPartition)
            }
            known = refreshed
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
            .mapNotNull { readableTimerOf(it, collection.aggregate) }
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
        unioned(listOf(listOf(Aggregates.match(filter))), perPartition = null).mapNotNull { it.timer }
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
        const val REGISTERED = "registered"
        const val BRANCH = "branch"

        /** The due read's merge: a partition's first due timers, grouped. */
        const val PARTITION_TIMERS = "partition_timers"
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

        /**
         * The most `$unionWith` reads one aggregation of the due read holds, a partition's per collection: MongoDB
         * refuses a pipeline of more than 1,000 stages by default (`internalPipelineLengthLimit`), as the log's heads
         * read keeps below it (`MongoTailReads`).
         */
        const val UNIONS = 500
    }
}
