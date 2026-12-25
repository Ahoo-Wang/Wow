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

package me.ahoo.wow.mongo.reservation

import com.mongodb.MongoException
import com.mongodb.ReadConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.MongoShards
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.MongoTopology
import me.ahoo.wow.mongo.MongoVerifiedFormats
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.schema.EnsuredOnce
import org.bson.Document
import org.bson.conversions.Bson
import kotlin.time.Duration

/**
 * The [ReservationStore] on MongoDB (documentation/designs/01-programming-model.md §7): one collection
 * per aggregate type, `wow_reservation__<context>__<aggregate>` (the type is the unit of placement, so
 * its reservations follow its log's store), created with its format record on the type's first use. One
 * document per reserved key, `{_id: {t: tenant_id, n: namespace, k: key_digest}, tenant_id, key_digest, reservation}`:
 * the key, by its digest ([ReservationScope.digestOf]), is the `_id` (the system tenant is the empty string), its tenant
 * and digest also plain fields, the shard key's; `reservation` is its row, a text the store never reads into. Every
 * operation finds a reservation by its key, so the collection has no index but the `_id`'s (and the shard key's when
 * sharded). The layout is format [FORMAT].
 *
 * **Sharded cluster**: with [MongoSharding.AUTO] on a mongos, each collection is sharded by
 * `(tenant_id, hashed key_digest)`, as the snapshots are. Every filter names the `_id` and the shard key's two fields,
 * so it routes to the one shard a key lives on, and the `_id`'s uniqueness on that shard holds the key unique across the
 * cluster.
 *
 * A replace is one write with write concern `majority`: an insert that meets the `_id`, and an update or a delete whose
 * filter names the text it replaces, change nothing when the row is another by then. A read answers from the primary,
 * which may not have a majority for it yet; one asked for a majority reads with read concern `linearizable`, but on a
 * standalone server, which a node for development may use and which has no majority to ask.
 *
 * Calls run on [dispatcher], virtual threads by default.
 */
@InternalWowApi
class MongoReservationStore(
    private val client: MongoClient,
    databaseName: String,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's collections and indexes are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
    /** Whether the store shards its collections on a sharded cluster. */
    sharding: MongoSharding = MongoSharding.AUTO,
    /** How long each of its calls may take (`wow.mongo.operation-timeout`, [MongoTimeouts]). */
    operationTimeout: Duration = MongoTimeouts.OPERATION,
) : ReservationStore {
    private val database = MongoDatabases.of(client, databaseName, operationTimeout)

    /**
     * Whether this store shards its collections: asked of the server once, as the store is built when its port opens,
     * so a server that cannot answer fails the start, and no first write waits on the round trip under a lock.
     */
    private val sharded: Boolean = sharding.shards(client, ddl)

    /** The collections whose format and indexes this store has made sure of, by aggregate type, each once. */
    private val ensured = EnsuredOnce<String, MongoCollection<Document>>()

    /** Those whose format was found readable: under `ddl: none`, one that does not exist yet is not among them. */
    private val formats = MongoVerifiedFormats(database, FORMAT, ddl)

    /**
     * Whether the server is a standalone mongod, which answers no linearizable read: asked at the first read of a
     * majority alone, and again by the next one when it could not be told.
     */
    private val standalone: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        MongoTopology.standalone(database.runCommand(Document("hello", 1)))
    }

    /**
     * Nothing to create up front: each aggregate type's collection is created on its first use, since the store does
     * not know the aggregate types. Kept for the host, which calls it at startup.
     */
    fun createSchema() = Unit

    /** The collection of [type]'s reservations, its format claimed on first use ([MongoVerifiedFormats]). */
    private fun reservationsOf(type: AggregateType): MongoCollection<Document> = ensured.get(type.toString()) {
        val name = MongoNames.of(PREFIX, type.context, type.name)
        formats.claim(name)
        database.getCollection(name).also { collection ->
            // The oldest document tells, the first in natural order, so the read costs the same however many there are.
            collection.find().sort(Sorts.ascending(NATURAL)).first()?.let { textOf(collection, it) }
            if (sharded) {
                // Sharded by tenant, then the hash of the key's digest, so the keys of a tenant spread over the shards.
                MongoShards.shardReservations(client, database, collection)
            } else if (ddl.checks) {
                MongoShards.checkReservations(database, collection)
            }
        }
    }.also { formats.check(it.namespace.collectionName) }

    override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? {
        val key = keyFilter(scope, digest)
        return dispatcher.mongo {
            val reservations = reservationsOf(scope.type)
            val asked = if (majority && !standalone) {
                reservations.withReadConcern(ReadConcern.LINEARIZABLE)
            } else {
                reservations
            }
            asked.find(key).first()?.let { textOf(reservations, it) }
        }
    }

    override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
        val key = keyFilter(scope, digest)
        require(before != null || after != null) { "A row that is not there has nothing to replace it by." }
        return dispatcher.mongo {
            val reservations = reservationsOf(scope.type)
            val held = Filters.and(key, Filters.eq(RESERVATION, before))
            when {
                before == null -> inserted(reservations, scope, digest, after!!)
                after == null -> reservations.deleteOne(held).deletedCount == 1L
                else -> reservations.updateOne(held, Updates.set(RESERVATION, after)).matchedCount == 1L
            }
        }
    }

    /** Whether the row [text] was inserted: not when the key has one. */
    private fun inserted(
        reservations: MongoCollection<Document>,
        scope: ReservationScope,
        digest: String,
        text: String,
    ): Boolean = try {
        reservations.insertOne(
            Document(ID_FIELD, idOf(scope, digest))
                .append(TENANT_ID, scope.tenantId)
                .append(KEY_DIGEST, digest)
                .append(RESERVATION, text),
        )
        true
    } catch (failure: MongoException) {
        if (!failure.isDuplicateKey()) throw failure
        false
    }

    /**
     * The key's document: its `_id`, and the shard key's tenant and digest, so an operation routes to one shard. Refuses
     * a text that is no digest.
     */
    private fun keyFilter(scope: ReservationScope, digest: String): Bson {
        ReservationKey.requireDigest(digest)
        return Filters.and(
            Filters.eq(ID_FIELD, idOf(scope, digest)),
            Filters.eq(TENANT_ID, scope.tenantId),
            Filters.eq(KEY_DIGEST, digest),
        )
    }

    private companion object {
        /** The version of this layout. */
        const val FORMAT = 1
        const val PREFIX = "wow_reservation"
        const val ID_FIELD = "_id"
        const val T = "t"
        const val N = "n"
        const val K = "k"
        const val TENANT_ID = "tenant_id"
        const val KEY_DIGEST = "key_digest"
        const val RESERVATION = "reservation"
        const val NATURAL = "\$natural"

        fun idOf(scope: ReservationScope, digest: String): Document =
            Document(T, scope.tenantId).append(N, scope.namespace).append(K, digest)

        /**
         * The text of [document] in [reservations]. Refuses one a release candidate of Wow 10 wrote, in this format's
         * number, its owner and holds as fields, or its key as text: a key such a one holds would look free.
         */
        fun textOf(reservations: MongoCollection<Document>, document: Document): String =
            checkNotNull(document[RESERVATION] as? String) {
                "The collection ${reservations.namespace.collectionName} holds reserved keys as a release candidate of " +
                    "Wow 10 wrote them, without the text `$RESERVATION`. What a release candidate stored is not " +
                    "carried over: start from an empty database."
            }
    }
}
