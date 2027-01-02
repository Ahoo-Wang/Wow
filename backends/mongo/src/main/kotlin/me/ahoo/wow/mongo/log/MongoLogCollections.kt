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

import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoCatalog
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.mongo.MongoUniqueKeys
import me.ahoo.wow.mongo.MongoVerifiedFormats
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_WALK
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CONTEXT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.FORMAT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.KEY_CHANGES
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.KEY_CHANGES_IX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PREFIX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_KEY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION_KEY
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.schema.EnsuredOnce
import org.bson.Document
import org.bson.conversions.Bson
import java.util.concurrent.TimeUnit

/**
 * The log collection [log] as every reader of the log reads it, the `events` queries among them: what a majority has
 * committed (`readConcern: majority`), so nothing that reads the log sees an entry a failover rolls back. The
 * snapshots' queries read at the client's read concern instead: a snapshot is folded from committed entries, so the
 * worst a failover shows of one is an older state, never an entry that was not.
 */
internal fun committed(log: MongoCollection<Document>): MongoCollection<Document> =
    log.withReadConcern(ReadConcern.MAJORITY)

/** The log collection of one aggregate type, and the claims of its creations ([MongoCreationClaims]). */
internal class AggregateCollection(
    val aggregate: String,
    val name: String,
    database: MongoDatabase,
    appendMillis: Long,
    context: String,
) {
    val log: MongoCollection<Document> = database.getCollection(name)

    /** The entries a majority has committed: every read but a write's checks on the primary ([MongoEventLog]). */
    val committed: MongoCollection<Document> = committed(log)

    /** The appends and placeholders, acknowledged by a majority within the append timeout. */
    val appends: MongoCollection<Document> =
        log.withWriteConcern(WriteConcern.MAJORITY).withTimeout(appendMillis, TimeUnit.MILLISECONDS)

    /** The name of the claims of the type's creations: `wow_claim__<context>__<aggregate>`. */
    val claimsName: String = MongoNames.of(CLAIMS_PREFIX, context, aggregate)

    /**
     * The claims of the type's creations, written as its appends are, by a majority within the append timeout: a
     * claim is as durable as the streams it keeps to one aggregate.
     */
    val claims: MongoCollection<Document> =
        database.getCollection(claimsName).withWriteConcern(WriteConcern.MAJORITY)
            .withTimeout(appendMillis, TimeUnit.MILLISECONDS)

    internal companion object {
        const val CLAIMS_PREFIX = "wow_claim"
    }
}

/**
 * The aggregate collections of one context's log on MongoDB and their registry ([MongoEventLog.REGISTRY]): each
 * collection is made sure of (format claimed, indexes created, sharded on a sharded cluster, registered) once, on its
 * first use, and the log reads across the ones it knows. Under `ddl: none` a collection's unique keys are looked for
 * before its first write ([writable]), not at its first use: a read or a node's start checks its format alone, which
 * is checked under every `ddl`, and again at each use until the collection exists ([MongoVerifiedFormats]).
 */
internal class MongoLogCollections(
    private val client: MongoClient,
    private val database: MongoDatabase,
    private val registry: MongoCollection<Document>,
    private val context: String,
    private val partitions: Int,
    private val countersName: String,
    private val ddl: Ddl,
    private val sharded: Boolean,
    /** How long an append may take, in milliseconds: the bound each attempt of its stream's write carries. */
    val appendMillis: Long,
    /** The node's observer, told when the spread of a new collection over the shards is refused. */
    private val observer: Observer = Observer.NONE,
) {
    /** The aggregate collections whose creation and registration this log has made sure of, each once. */
    private val ensured = EnsuredOnce<String, AggregateCollection>()

    /** The unique keys an append stands on, looked for under `ddl: none` before a collection's first write. */
    private val keys = MongoUniqueKeys(INDEXES, ddl)

    /** The access schema the node serves for each aggregate, recorded as its walk when its collection is registered. */
    @Volatile
    var served: Map<String, String> = emptyMap()

    /** The aggregate collections of the context, as of the last read of the registry, in registry order. */
    @Volatile
    private var registered: List<AggregateCollection>? = null

    /** The collections whose format this log has checked, those the registry lists and the claims' among them. */
    private val formats = MongoVerifiedFormats(database, FORMAT, ddl)

    fun of(type: AggregateType): AggregateCollection {
        require(type.context == context) { "$type is not in context $context." }
        return of(type.name)
    }

    /** The collection of [aggregate], created and registered when this log has not yet made sure it is. */
    fun of(aggregate: String): AggregateCollection =
        ensured.get(aggregate) { ensure(aggregate) }.also { formats.check(it.name) }

    /** The claims of [type]'s creations, a collection of its own beside [of]'s, whose format is checked as its is. */
    fun claimsOf(type: AggregateType): MongoCollection<Document> {
        val collection = of(type)
        formats.check(collection.claimsName)
        return collection.claims
    }

    /**
     * The claims collection of [type] as a majority has committed it, without creating or registering the log or claims
     * collection: refuses colliding aggregate names registered under the same collection name, checks the claims
     * collection's format when present, and returns a handle that reads empty when absent.
     */
    fun committedClaimsOf(type: AggregateType): MongoCollection<Document> {
        require(type.context == context) { "$type is not in context $context." }
        val logName = MongoNames.of(MongoEventLog.PREFIX, context, type.name)
        holderOf(logName)?.let { holder ->
            check(holder.getString(CONTEXT) == context && holder.getString(AGGREGATE) == type.name) {
                "The aggregate ${type.name} of $context takes the log collection $logName, " +
                    "which the aggregate ${holder.getString(AGGREGATE)} of ${holder.getString(CONTEXT)} has."
            }
        }
        val name = MongoNames.of(AggregateCollection.CLAIMS_PREFIX, context, type.name)
        formats.checkAll(listOf(name))
        return committed(database.getCollection(name))
    }

    /**
     * The collection of [type] for an append: [of], after its unique keys are made sure of under `ddl: none`
     * ([MongoUniqueKeys]), within the store's operation timeout. The keys come first, so a collection refused for
     * them is not recorded in the registry. An action the store's account may not take while making sure of the
     * collection (`13`, `Unauthorized`: a format claimed or read, an index created or listed, a collection sharded) is
     * refused, naming the collection and what MongoDB refused: nothing of an append has been sent yet.
     */
    fun writable(type: AggregateType): AggregateCollection {
        require(type.context == context) { "$type is not in context $context." }
        val name = logNameOf(type.name)
        keys.beforeWrite(unensuredLogOf(type.name))
        return try {
            of(type.name)
        } catch (denied: MongoException) {
            if (denied.code != MongoFailures.UNAUTHORIZED) throw denied
            throw IllegalStateException(
                "The store's account may not make sure of the log collection $name of the aggregate ${type.name} in " +
                    "$context (MongoDB answered ${refusedCommandOf(denied)} with ${denied.code}, Unauthorized): " +
                    "under ddl ${ddl.name.lowercase()} the store makes sure of a collection before its first append. " +
                    "Grant the store's account that action, or make the collection with an account that has it.",
                denied,
            )
        }
    }

    /**
     * The command MongoDB refused in [denied], as its error message names it (`... to execute command { createIndexes:
     * ...`), else "a command": the message itself also holds the session and the time left, which differ from call to
     * call, so a refusal does not quote it.
     */
    private fun refusedCommandOf(denied: MongoException): String =
        (denied as? MongoCommandException)?.errorMessage?.let { REFUSED_COMMAND.find(it)?.groupValues?.get(1) }
            ?: "a command"

    /**
     * Why a seal may not write into the collections [names] under `ddl: none`: the refusal of the first that does not
     * exist or lacks a unique key ([MongoUniqueKeys]), else null. A seal writes into every collection a block names, and
     * would create a missing one without its keys.
     */
    fun sealRefusal(names: List<String>): String? {
        names.forEach { name ->
            try {
                keys.beforeWrite(database.getCollection(name))
            } catch (refused: IllegalStateException) {
                return refused.message
            }
        }
        return null
    }

    /** The name of [aggregate]'s log collection, `wow_log__<context>__<aggregate>`. */
    fun logNameOf(aggregate: String): String = MongoNames.of(PREFIX, context, aggregate)

    /**
     * The log collection of [aggregate] as it is, neither created nor registered: what a check of the account's grant
     * on it addresses before the collection's first append ([MongoLogAccess.verifyWalkGrant]).
     */
    fun unensuredLogOf(aggregate: String): MongoCollection<Document> = database.getCollection(logNameOf(aggregate))

    /**
     * The collection of [type] when it exists: one this log made sure of, or one the registry lists, read again when
     * this log does not know it; null before its first append. It creates nothing.
     */
    fun existing(type: AggregateType): AggregateCollection? {
        require(type.context == context) { "$type is not in context $context." }
        return known().firstOrNull { it.aggregate == type.name } ?: register().firstOrNull { it.aggregate == type.name }
    }

    /** The registry document of [type]'s collection, which holds its access walk: none before its first append. */
    fun registryOf(type: AggregateType): Bson = Filters.and(
        Filters.eq(ID, MongoNames.of(PREFIX, context, type.name)),
        Filters.eq(CONTEXT, context),
        Filters.eq(AGGREGATE, type.name),
    )

    /**
     * Claims the format of [aggregate]'s collection, creates its indexes ([INDEXES]) and records it in the registry.
     * Each step is idempotent, so nodes creating one collection at once agree; two aggregates that take one name are
     * refused.
     */
    private fun ensure(aggregate: String): AggregateCollection {
        val collection =
            AggregateCollection(aggregate, MongoNames.of(PREFIX, context, aggregate), database, appendMillis, context)
        val created = ddl.creates && !MongoFormat.collectionExists(database, collection.name)
        formats.claim(collection.name)
        val log = collection.log
        INDEXES.forEach { MongoFormat.index(log, it, ddl) }
        // The claims: the `_id`'s index alone, created with the collection by the first claim, after its record.
        formats.claim(collection.claimsName)
        if (sharded) {
            // Sharded by partition, in about two contiguous ranges a shard, spread while the collection is new; the
            // claims by the request.
            MongoShards.shardLog(client, database, log, partitions, observer)
            MongoShards.shardClaims(client, database, collection.claims)
        } else if (ddl.checks) {
            MongoShards.checkLog(log)
            MongoShards.checkClaims(database, collection.claims)
        }
        record(collection, aggregate, created)
        return collection
    }

    /**
     * Records [collection], [aggregate]'s, in the registry, under every `ddl` (#6768): the record is data, not schema,
     * and a tail, `head` and `heads` read the collections it lists, beside those this node made sure of since it
     * started. A collection that exists without one (a database restored without the registry's documents, collections
     * made by hand) would take appends that no other node's tail reads, nor its own after a restart.
     *
     * Under `ddl: none` a collection that does not exist yet is recorded too, at a first use that writes nothing (a
     * read, a node's start): MongoDB reads a missing collection as empty, so its record fails no read, and its first
     * write is refused until it exists with its keys ([writable]).
     *
     * The record is read first and written only when missing ([insert]), as the timer store's is: MongoDB checks an
     * account's privilege before the key, so an insert of a record already there by an account that may only read the
     * registry is refused as unauthorized, not answered as a duplicate (#7230). Only a newly created collection
     * ([created]) records its access walk as done (#8765): a collection recorded after it already existed may hold
     * streams a walk has to stamp.
     */
    private fun record(collection: AggregateCollection, aggregate: String, created: Boolean) {
        val holder = holderOf(collection.name) ?: run {
            val registered = Document(ID, collection.name).append(CONTEXT, context).append(AGGREGATE, aggregate)
            if (created) {
                // The walk its creation records: kept with the document, so one registered before keeps its own.
                served[aggregate]?.let {
                    registered.append(ACCESS_WALK, MongoLogAccess.documentOf(AccessWalk.created(it)))
                }
            }
            insert(
                registered,
                "the log collection ${collection.name}",
                "its tails would not read the collection",
            )
            // Read on the primary (MongoDatabases), which holds the record a duplicate key met: another node's insert.
            holderOf(collection.name)!!
        }
        check(holder.getString(CONTEXT) == context && holder.getString(AGGREGATE) == aggregate) {
            "The aggregate $aggregate of $context takes the log collection ${collection.name}, " +
                "which the aggregate ${holder.getString(AGGREGATE)} of ${holder.getString(CONTEXT)} has."
        }
    }

    /** The partition count the registry already records for the log's counters, or null when none is recorded yet. */
    fun recordedPartitionsOrNull(): Int? =
        holderOf("$countersName${MongoEventLog.PARTITIONS_MARKER}")?.getInteger(MongoEventLog.PARTITIONS)

    /**
     * The partition count the registry records for the log's counters: [count] when none is recorded yet, under every
     * `ddl`, as the log starts ([MongoEventLog.createSchema]). Read first and written only when missing ([insert]), so
     * an account that may only read the registry starts a log whose count is recorded (#7230).
     */
    fun recordedPartitions(count: Int): Int {
        recordedPartitionsOrNull()?.let { return it }
        val marker = "$countersName${MongoEventLog.PARTITIONS_MARKER}"
        insert(
            Document(ID, marker).append(MongoEventLog.PARTITIONS, count),
            "the partition count of the log's counters $countersName",
            "the log would not start",
        )
        return holderOf(marker)!!.getInteger(MongoEventLog.PARTITIONS)
    }

    private fun holderOf(id: String): Document? = registry.find(Filters.eq(ID, id)).first()

    /**
     * Inserts [document], the registry's record of [what], which is missing; another node's insert of it first is no
     * failure. One this store may not write (an account without insert on the registry) is refused, naming
     * [consequence] and the grant it lacks; a failure of the store's connection is thrown as it is, to be retried.
     */
    private fun insert(document: Document, what: String, consequence: String) {
        try {
            registry.insertOne(document)
        } catch (failure: MongoException) {
            if (failure.isDuplicateKey()) return
            if (MongoFailures.isTransient(failure)) throw failure
            throw IllegalStateException(
                "The registry ${MongoEventLog.REGISTRY} has no record of $what, and this store could not write it " +
                    "(${MongoFailures.summaryOf(failure)}): $consequence. Grant the store's account insert on " +
                    "${MongoEventLog.REGISTRY}: the store then writes the record itself.",
                failure,
            )
        }
    }

    /**
     * Why a placeholder may not be inserted into the collection named [name]: under `ddl: none`, one that does not
     * exist or lacks a unique key ([sealRefusal]), or whose check failed, which is then not written either; null when
     * it may.
     */
    fun insertRefusal(name: String): String? = try {
        sealRefusal(listOf(name))
    } catch (failure: MongoException) {
        "The check of the unique keys of $name failed (${MongoFailures.summaryOf(failure)})."
    } catch (
        @Suppress("TooGenericExceptionCaught") // Whatever failed the check, the collection is not written.
        failure: RuntimeException,
    ) {
        "The check of the unique keys of $name failed (${failure.javaClass.simpleName})."
    }

    /** Whether a placeholder may be inserted into the collection named [name] ([insertRefusal]). */
    fun mayInsert(name: String): Boolean = insertRefusal(name) == null

    /**
     * The aggregate collections this log knows, or null when it has not read the registry yet: lets [MongoLogHeads]
     * populate the registry once from its majority-committed handle instead of reading the registry twice on a cold
     * log.
     */
    fun knownOrNull(): List<AggregateCollection>? = registered?.let(::knownFrom)

    /**
     * The aggregate collections this log knows: the registry as last read, and the ones it made sure of since. One that
     * did not exist as its format was checked is checked again, so none is read once it is made in another format.
     */
    fun known(): List<AggregateCollection> = knownFrom(registered ?: register())

    private fun knownFrom(listed: List<AggregateCollection>): List<AggregateCollection> =
        (listed + ensured.values).distinctBy { it.name }
            .also { known -> formats.checkAll(known.map { it.name }) }

    /** The aggregate collection named [name], reading the registry again when this log does not know it. */
    fun named(name: String): AggregateCollection =
        known().firstOrNull { it.name == name } ?: register().first { it.name == name }

    /**
     * Whether this log knows the collection named [name]: the registry lists it as last read, or this log made sure of
     * it. A tail reads the registry again whenever an open block names a collection it does not know ([MongoTailReads]).
     */
    fun lists(name: String): Boolean = known().any { it.name == name }

    /**
     * Under a `ddl` that checks, makes sure of the collection of each type the node serves ([served]) that the registry
     * lists, as its first use would ([of]): what a log checks as it starts, so an index of one that differs refuses the
     * start (#7599). A type the registry does not list yet has its collection made sure of at its first use.
     */
    fun ensureServed() {
        if (!ddl.checks || served.isEmpty()) return
        val listed = register().mapTo(HashSet()) { it.aggregate }
        served.keys.filter { it in listed }.forEach { of(it) }
    }

    /**
     * Refuses to begin the counters of a log that has none at sequence 0 while a log collection of [context]
     * ([survivors]) holds an entry of any partition: one beyond this log's count is lost with its counter all the same.
     */
    fun checkNoSurvivingEntries(counters: MongoCollection<Document>) =
        refuseSurvivors(counters, listOf(Filters.gte(ID, MongoEventLog.positionId(0, 1))), missingCounters = true)

    /**
     * Refuses to recreate missing partition counters ([missing]) at sequence 0 while a log collection of [context]
     * ([survivors]) still holds entries in one of those partitions (#8736), and—when [beyond] is non-null (no
     * partition-count marker is recorded yet)—refuses any surviving entry in a partition at or above [beyond],
     * preventing a start with fewer partitions from orphaning higher-partition entries (#11108).
     */
    fun checkNoSurvivingEntries(
        counters: MongoCollection<Document>,
        missing: List<Int>,
        beyond: Int? = null,
    ) {
        val positions = missing.map { partition ->
            Filters.and(
                Filters.eq(PARTITION, partition),
                Filters.gte(ID, MongoEventLog.positionId(partition, 1)),
                Filters.lte(ID, MongoEventLog.lastPositionId(partition)),
            )
        } + listOfNotNull(
            beyond?.takeIf { it < Partitioner.SLOTS }?.let { Filters.gte(ID, MongoEventLog.positionId(it, 1)) },
        )
        if (positions.isNotEmpty()) refuseSurvivors(counters, positions, missingCounters = missing.isNotEmpty())
    }

    /**
     * Refuses the first document at one of [positions], a stream or a placeholder: its sequence was given out. A void
     * has no position ([MongoEventLog.VOID]). Re-checks [counters] once one is found, so a concurrent first start that
     * created the counter and appended to it is not mistaken for a damaged store.
     */
    private fun refuseSurvivors(
        counters: MongoCollection<Document>,
        positions: List<Bson>,
        missingCounters: Boolean,
    ) {
        val refusal = if (missingCounters) {
            REFUSED_COUNTER
        } else {
            "${MongoEventLog.REGISTRY} has no partition count for $context, " +
                "refusing to start with $partitions partitions"
        }
        for (name in survivors(missingCounters)) {
            MongoFormat.checkRecorded(database, name, FORMAT)
            for (position in positions) {
                val found = readable("find on $name", missingCounters) {
                    database.getCollection(name).find(position).sort(Sorts.descending(ID)).limit(1)
                        .projection(POSITION_ONLY).first()
                } ?: continue
                val partition = found.getInteger(PARTITION)
                if (counters.find(Filters.eq(ID, partition)).first() != null) continue
                val unlisted = if (holderOf(name) == null) " (${MongoEventLog.REGISTRY} does not list it)" else ""
                error(
                    "The log of $context has no counter of partition $partition, while $name$unlisted still holds " +
                        "entries up to sequence ${found.getLong(MongoEventLog.SEQUENCE)}: $refusal. Restore a " +
                        "complete backup, which holds $countersName and ${MongoEventLog.REGISTRY} with the log's " +
                        "collections."
                )
            }
        }
    }

    /**
     * The names of [context]'s log collections as the database has them, whether or not the registry lists them: a
     * restore that lost the counters may have lost the registry's documents too (#11102). One it lists for another
     * context is left out; one it does not list cannot be told from this context's own, and counts as one.
     */
    private fun survivors(missingCounters: Boolean): List<String> {
        val named = readable(
            "listCollections on the database, which the built-in roles read and readWrite hold",
            missingCounters,
        ) {
            MongoCatalog.collectionsOf(database, PREFIX, context)
        }
        if (named.isEmpty()) return named
        val holders = registry.find(Filters.`in`(ID, named)).mapClosing { it.getString(ID) to it.getString(CONTEXT) }
            .toMap()
        return named.filter { holders[it] == null || holders[it] == context }
    }

    /**
     * What [read] finds of the entries a missing counter or unrecorded partition count may hide; refused when the
     * store's account may not take it, naming the [grant]: what it cannot see is not absent. Any other failure is
     * thrown as it is, to be tried again.
     */
    private fun <T> readable(grant: String, missingCounters: Boolean, read: () -> T): T = try {
        read()
    } catch (denied: MongoException) {
        if (denied.code != MongoFailures.UNAUTHORIZED) throw denied
        val reason = if (missingCounters) {
            "lacks partition counters in $countersName, and the store's account may not look for the entries they " +
                "counted (${MongoFailures.summaryOf(denied)}): $REFUSED_COUNTER"
        } else {
            "has no partition count in ${MongoEventLog.REGISTRY} for $countersName, and the store's account may not " +
                "look for surviving entries beyond its $partitions configured partitions " +
                "(${MongoFailures.summaryOf(denied)}): refusing to start with $partitions partitions"
        }
        throw IllegalStateException("The log of $context $reason. Grant the store's account $grant.", denied)
    }

    /**
     * Reads [source] (the registry, or its majority-committed handle when called from [MongoLogHeads]) again: the
     * aggregate collections of the context, in registry order. Each is checked once, under every `ddl`, before the log
     * reads it, since a tail reads the collections of types this node does not serve too: one stored in a format this
     * version does not read is refused ([MongoVerifiedFormats.checkAll]).
     */
    fun register(source: MongoCollection<Document> = registry): List<AggregateCollection> {
        val listed = source.find(Filters.eq(CONTEXT, context)).sort(Sorts.ascending(AGGREGATE))
            .mapClosing {
                AggregateCollection(it.getString(AGGREGATE), it.getString(ID), database, appendMillis, context)
            }
        formats.checkAll(listed.map { it.name })
        registered = listed
        return listed
    }

    private companion object {
        /** The name of the command an `Unauthorized` error message says the account may not execute. */
        val REFUSED_COMMAND = Regex("""execute command \{ *"?(\w+)"?""")

        /** What a start that would write a counter under entries, or cannot tell whether it would, refuses to do. */
        const val REFUSED_COUNTER = "refusing to recreate the counter at sequence 0"

        /** Projection for [checkNoSurvivingEntries]: the position alone, without `_id` or payload fields. */
        val POSITION_ONLY: Bson = Projections.fields(
            Projections.include(PARTITION, MongoEventLog.SEQUENCE),
            Projections.excludeId(),
        )

        /**
         * A log collection's indexes: its two unique keys (the version key, one entry per aggregate and version, and
         * the request key, one request per tenant) and a partial index over commits carrying `key_changes`
         * ([KEY_CHANGES_IX]). Placeholders have no version, request, or key changes, so none of these indexes covers
         * them. All three lead with the partition, keeping them local to one shard on sharded collections.
         */
        val INDEXES = listOf(
            MongoIndexDefinition(
                Indexes.ascending(PARTITION, AGGREGATE_ID, TENANT_ID, VERSION),
                streams(VERSION_KEY, VERSION),
            ),
            MongoIndexDefinition(Indexes.ascending(PARTITION, TENANT_ID, REQUEST_ID), streams(REQUEST_KEY, REQUEST_ID)),
            MongoIndexDefinition(
                Indexes.ascending(PARTITION, TENANT_ID, AGGREGATE_ID, VERSION),
                IndexOptions().name(KEY_CHANGES_IX).partialFilterExpression(Filters.exists(KEY_CHANGES)),
            ),
        )

        /** A unique index named [name] of the documents that have [field]: the streams', and for a request a void's. */
        fun streams(name: String, field: String): IndexOptions =
            IndexOptions().unique(true).name(name).partialFilterExpression(Filters.exists(field))
    }
}
