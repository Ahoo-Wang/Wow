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

package me.ahoo.wow.mongo

import com.mongodb.MongoCommandException
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import org.bson.Document
import org.slf4j.LoggerFactory

/**
 * Whether a store shards the collections it creates on a sharded cluster: [AUTO] when it is connected
 * to a mongos and creates its schema ([Ddl.AUTO]), [NONE] for a cluster whose operators shard it themselves. The
 * option `sharding` of a MongoDB store (`wow.mongo.sharding`), `auto` or `none`.
 */
@InternalWowApi
enum class MongoSharding {
    AUTO,
    NONE;

    /** Whether a store over [client] with [ddl] shards its collections: asks the server only when it may. */
    fun shards(client: MongoClient, ddl: Ddl): Boolean =
        this == AUTO && ddl.creates && MongoShards.isMongos(client)

    /** Whether a store with [ddl] shards its collections, given whether the server is already known to be a [mongos]. */
    internal fun shards(ddl: Ddl, mongos: Boolean): Boolean = this == AUTO && ddl.creates && mongos
}

/**
 * Shards a store's collections. Each step is idempotent, so nodes creating one collection at once
 * agree: `shardCollection` of a collection sharded by the same key is a no-op. A collection already sharded by
 * another key is refused, as a layout this version does not know.
 */
internal object MongoShards {
    private val log = LoggerFactory.getLogger(MongoShards::class.java)

    /**
     * The name of the index Wow creates for a sharded collection's shard key. Nothing reads it, so an index of the same
     * keys and options that an operator made under another name serves as well ([MongoFormat.holds]).
     */
    const val SHARD_KEY = "shard_key"

    /** Whether [client] talks to a mongos: the server a sharded cluster's clients connect to. */
    fun isMongos(client: MongoClient): Boolean =
        MongoTimeouts.ddl(client.getDatabase(ADMIN)).runCommand(Document("hello", 1)).getString("msg") == MONGOS

    /** How many contiguous ranges of partitions a new log collection is split into for each shard. */
    internal const val CHUNKS_PER_SHARD = 2

    /**
     * Shards the log collection [collection] of [partitions] partitions by partition, so a partition's entries are in
     * one chunk. While the collection is new, it is split into contiguous ranges of partitions, about
     * [CHUNKS_PER_SHARD] a shard ([logChunkBounds]), spread over the shards. The shard key's index is
     * `(partition, _id)`: the log's unique keys are partial, and no partial index serves a shard key. A spread the
     * cluster refuses a part of is told to [observer] ([spread]).
     */
    fun shardLog(
        client: MongoClient,
        database: MongoDatabase,
        collection: MongoCollection<Document>,
        partitions: Int,
        observer: Observer = Observer.NONE,
    ) = shard(client, database, collection, Document(PARTITION, 1), LOG_INDEX, partitions, observer)

    /**
     * The first partition of each range that a new log collection of [partitions] partitions is split into over
     * [shardCount] shards: [CHUNKS_PER_SHARD] ranges a shard, no more than there are partitions, contiguous from 0 to
     * the last partition, the larger ones first and larger by one partition at most. Given to the shards in turn, they
     * leave the partitions of any two shards differing by one at most. Empty when there is nothing to spread: one
     * partition, or fewer than two shards.
     */
    internal fun logChunkBounds(partitions: Int, shardCount: Int): List<Int> {
        if (partitions <= 1 || shardCount < 2) return emptyList()
        val chunkCount = minOf(partitions.toLong(), shardCount.toLong() * CHUNKS_PER_SHARD).toInt()
        val base = partitions / chunkCount
        val remainder = partitions % chunkCount
        return List(chunkCount) { chunk -> chunk * base + minOf(chunk, remainder) }
    }

    /**
     * Checks the shard key's index of a log collection when present, whatever its name (under `validate`, or `auto`
     * without sharding).
     */
    fun checkLog(collection: MongoCollection<Document>) =
        MongoFormat.indexIfPresent(collection, LOG_INDEX, matchByKey = true)

    /**
     * Checks the shard key's index of a timer collection when present, the same as a log collection's: a store shards
     * no timer collection, but operators or an earlier version may have, by partition as the log is.
     */
    fun checkTimers(collection: MongoCollection<Document>) = checkLog(collection)

    /**
     * Shards the snapshot collection [collection] by tenant, then the aggregate id's hash: new
     * aggregates spread over the shards, a load reads one, a query of one tenant that tenant's chunks.
     */
    fun shardSnapshots(client: MongoClient, database: MongoDatabase, collection: MongoCollection<Document>) =
        shard(client, database, collection, Document(TENANT_ID, 1).append(AGGREGATE_ID, HASHED), SNAPSHOT_INDEX)

    /** Checks the shard key's index of a snapshot collection when present, whatever its name. */
    fun checkSnapshots(collection: MongoCollection<Document>) =
        MongoFormat.indexIfPresent(collection, SNAPSHOT_INDEX, matchByKey = true)

    /**
     * Shards the reservation collection [collection] by tenant, then the hash of the key's digest, as the snapshots
     * are: every write names both, with the `_id` they derive from, so it routes to the one shard the key lives on.
     */
    fun shardReservations(client: MongoClient, database: MongoDatabase, collection: MongoCollection<Document>) =
        shard(client, database, collection, Document(TENANT_ID, 1).append(KEY_DIGEST, HASHED), RESERVATION_INDEX)

    /** Checks the shard key's index of a reservation collection, whatever its name, when collection and index exist. */
    fun checkReservations(database: MongoDatabase, collection: MongoCollection<Document>) =
        MongoFormat.indexIfPresent(collection, RESERVATION_INDEX, database, matchByKey = true)

    /**
     * Shards the creation claims of one aggregate type's log, [collection], by tenant, then the request id's hash: a
     * claim's every write names both, with the `_id` they derive from, so it routes to the one shard the claim lives
     * on, and the `_id`'s uniqueness there holds one claim per request across the cluster.
     */
    fun shardClaims(client: MongoClient, database: MongoDatabase, collection: MongoCollection<Document>) =
        shard(client, database, collection, Document(TENANT_ID, 1).append(REQUEST_ID, HASHED), CLAIM_INDEX)

    /** Checks the shard key's index of a claims collection, whatever its name, when collection and index exist. */
    fun checkClaims(database: MongoDatabase, collection: MongoCollection<Document>) =
        MongoFormat.indexIfPresent(collection, CLAIM_INDEX, database, matchByKey = true)

    /**
     * Shards [collection] by [key], whose index [index] it creates and compares first ([MongoFormat.createIndex]). One
     * keyed by partition gives its [partitions]: with several, it is split and spread over the shards ([spread]) while
     * it is new (empty, one chunk).
     */
    private fun shard(
        client: MongoClient,
        database: MongoDatabase,
        collection: MongoCollection<Document>,
        key: Document,
        index: MongoIndexDefinition,
        partitions: Int = 1,
        observer: Observer = Observer.NONE,
    ) {
        MongoFormat.createIndex(collection, index, matchByKey = true)
        val namespace = collection.namespace.fullName
        val admin = MongoTimeouts.ddl(client.getDatabase(ADMIN))
        try {
            admin.runCommand(Document("shardCollection", namespace).append("key", key))
        } catch (failure: MongoCommandException) {
            throw IllegalStateException(
                "$namespace cannot be sharded by $key, the key this version of Wow shards it by: ${failure.errorMessage}",
                failure,
            )
        }
        if (partitions > 1 && collection.estimatedDocumentCount() == 0L && chunksOf(client, namespace) == 1L) {
            spread(admin, database, namespace, partitions, observer)
        }
    }

    /** The chunks of [namespace], from the cluster's config database. */
    private fun chunksOf(client: MongoClient, namespace: String): Long {
        val config = MongoTimeouts.ddl(client.getDatabase(CONFIG))
        val uuid = config.getCollection(COLLECTIONS).find(Filters.eq(ID, namespace)).first()?.get(UUID) ?: return 0
        return config.getCollection(CHUNKS).countDocuments(Filters.eq(UUID, uuid))
    }

    /**
     * Splits [namespace], of [partitions] partitions, into its ranges ([logChunkBounds]) and moves the n-th range to the
     * n-th shard, in turn. Best effort: a node doing the same at once, or the balancer, may have moved a chunk already,
     * and the balancer spreads what this leaves. However many of its commands the cluster refuses, [observer] is told
     * of the spread once, by the first refusal.
     */
    private fun spread(
        admin: MongoDatabase,
        database: MongoDatabase,
        namespace: String,
        partitions: Int,
        observer: Observer = Observer.NONE,
    ) {
        val shards = admin.runCommand(Document("listShards", 1)).getList("shards", Document::class.java)
            .map { it.getString(ID) }
        val bounds = logChunkBounds(partitions, shards.size).map { Document(PARTITION, it) }
        var firstFailure: MongoCommandException? = null
        bounds.drop(1).forEach { bound ->
            val failure = tryCommand(admin, database, Document("split", namespace).append("middle", bound))
            firstFailure = firstFailure ?: failure
        }
        bounds.forEachIndexed { index, bound ->
            val target = shards[index % shards.size]
            val failure = tryCommand(
                admin,
                database,
                Document("moveChunk", namespace).append("find", bound).append("to", target),
            )
            firstFailure = firstFailure ?: failure
        }
        firstFailure?.let {
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.SHARD_SPREAD, namespace, it))
        }
    }

    /** Runs [command], and answers its refusal, null when there was none: what it was to do is left to the balancer. */
    private fun tryCommand(admin: MongoDatabase, database: MongoDatabase, command: Document): MongoCommandException? =
        try {
            admin.runCommand(command)
            null
        } catch (failure: MongoCommandException) {
            log.debug("{} in {} left to the balancer: {}", command.toJson(), database.name, failure.errorMessage)
            failure
        }

    private const val PARTITION = "partition"
    private const val TENANT_ID = "tenant_id"
    private const val AGGREGATE_ID = "aggregate_id"
    private const val KEY_DIGEST = "key_digest"
    private const val REQUEST_ID = "request_id"
    private const val HASHED = "hashed"
    private const val ADMIN = "admin"
    private const val CONFIG = "config"
    private const val COLLECTIONS = "collections"
    private const val CHUNKS = "chunks"
    private const val ID = "_id"
    private const val UUID = "uuid"
    private const val MONGOS = "isdbgrid"

    private val LOG_INDEX = MongoIndexDefinition(Indexes.ascending(PARTITION, ID), IndexOptions().name(SHARD_KEY))
    private val SNAPSHOT_INDEX = MongoIndexDefinition(
        Indexes.compoundIndex(Indexes.ascending(TENANT_ID), Indexes.hashed(AGGREGATE_ID)),
        IndexOptions().name(SHARD_KEY),
    )
    private val RESERVATION_INDEX = MongoIndexDefinition(
        Indexes.compoundIndex(Indexes.ascending(TENANT_ID), Indexes.hashed(KEY_DIGEST)),
        IndexOptions().name(SHARD_KEY),
    )
    private val CLAIM_INDEX = MongoIndexDefinition(
        Indexes.compoundIndex(Indexes.ascending(TENANT_ID), Indexes.hashed(REQUEST_ID)),
        IndexOptions().name(SHARD_KEY),
    )
}
