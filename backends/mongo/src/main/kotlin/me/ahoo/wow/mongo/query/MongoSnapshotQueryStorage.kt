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

package me.ahoo.wow.mongo.query

import com.mongodb.ReadPreference
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.MongoVerifiedFormats
import me.ahoo.wow.mongo.snapshot.MongoSnapshotLatestReads
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotTables
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import org.bson.Document
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/**
 * The snapshot query storage of one bounded context on MongoDB: the [MongoSnapshotQueryBackend] of each of its
 * aggregate types, over that aggregate's own snapshot collection, which `MongoSnapshotStore` writes,
 * with the facts [MongoQuerySchemaAdapter] reads from the collection; and the management of its query indexes
 * ([manageIndexes]). [readPreference] moves the queries off the primary (`secondaryPreferred`, say),
 * at the cost of reading snapshots a little behind the ones a command's default wait waited for; the
 * primary's by default. The indexes are managed through the database as the stores read and write it
 * ([MongoDatabases]), whatever the client's own read preference and write concern.
 *
 * The queries read at the client's read concern (`local` by default), where the `events` queries read what a majority
 * has committed ([me.ahoo.wow.mongo.log.committed]): a snapshot is folded from committed entries, so the worst a
 * failover shows of one is an older state, never an entry that was not.
 */
@InternalWowApi
class MongoSnapshotQueryStorage @JvmOverloads constructor(
    client: MongoClient,
    databaseName: String,
    val context: String,
    /** How the query indexes are managed ([manageIndexes]). */
    private val indexDdl: Ddl = Ddl.AUTO,
    /** How many documents a streamed list fetches at a time. */
    private val fetchSize: Int = MongoSnapshotQueryBackend.DEFAULT_FETCH_SIZE,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    private val readPreference: ReadPreference? = null,
    /**
     * How the store manages its snapshot collections: where it does not (`none`), no maintenance round looks for a
     * collection removed under its record, so each query does ([refuseRemoved]).
     */
    private val storeDdl: Ddl = Ddl.AUTO,
    /**
     * How long the schema's catalog reads and each call of the index management may take (besides an index build),
     * the store's (`wow.mongo.operation-timeout`).
     */
    private val operationTimeout: Duration = MongoTimeouts.OPERATION,
    /** The store's name, which the refusal of a removed collection logs; its type's when none is given. */
    private val store: String = MongoStoreProvider.TYPE,
) : CachedQueryBindings<AggregateType>({ it }) {
    init {
        MongoSnapshotQueryBackend.requireFetchSize(fetchSize)
    }

    private val database = MongoDatabases.plainDocuments(client.getDatabase(databaseName))

    /**
     * The database as the stores read and write it: primary reads, majority writes, each call within the store's
     * timeout. The index management reads the snapshot tables' records and makes the collections through it, as the
     * snapshot store does: a record read from a secondary that does not hold it yet would take a collection removed
     * under it for one never made, and make it again.
     */
    private val stores = MongoDatabases.of(client, databaseName, operationTimeout)

    /**
     * [stores] without its bound, for the query indexes' listings and builds: a build over a large collection outlasts
     * any one call's bound, and is waited for as long as it takes, as it always was.
     */
    private val builds = stores.withTimeout(0, TimeUnit.MILLISECONDS)

    /** The snapshot collection of [aggregateName]. */
    fun collection(aggregateName: String): String = MongoSnapshotStore.collectionName(context, aggregateName)

    internal fun collectionOf(type: AggregateType): MongoCollection<Document> =
        database.getCollection(collection(type.name))
            .let { documents -> readPreference?.let(documents::withReadPreference) ?: documents }

    override fun createBinding(key: AggregateType): QueryBackendBinding<MongoSnapshotQueryBackend> {
        require(key.context == context) { "$key is not in context $context." }
        val collection = collection(key.name)
        return QueryBackendBinding(
            MongoSnapshotQueryBackend(
                QueryModelRef.Snapshot(key),
                collectionOf(key),
                fetchSize,
                dispatcher,
            ) { refuseRemoved(key) },
            MongoQuerySchemaAdapter(stores, collection, dispatcher, operationTimeout),
        )
    }

    /**
     * Refuses a query of [type]'s collection removed under its record, where the store does not manage its collections:
     * MongoDB fails no query of a missing collection, and a write makes it again without its owner index, so the query
     * would answer nothing, or what was written since. It reads the record and the index before each query there, using
     * a plain primary read ([stores], rather than linearizable, so `ddl: none` queries do not pay linearizable-read
     * latency), and writes nothing to the record. Where the store manages them, its maintenance rounds
     * look instead, and a query costs no more. A registry another version of Wow recorded in its own format is refused
     * before a record is read from it ([formats]): one read, until it was found readable.
     */
    private fun refuseRemoved(type: AggregateType) {
        if (storeDdl.checks) return
        formats.check(MongoSnapshotStore.TABLES)
        val collection = collection(type.name)
        if (MongoSnapshotTables.removedUnder(stores.getCollection(MongoSnapshotStore.TABLES), stores, collection)) {
            throw QueryDatasetUnavailableException.snapshotsRemoved(
                type,
                store,
                unmade = "the collection $collection with its index ${MongoSnapshotStore.OWNER_INDEX}",
            )
        }
    }

    /** The registry of the snapshot tables, its format checked before a query reads it under `ddl: none`. */
    private val formats = MongoVerifiedFormats(stores, MongoSnapshotStore.FORMAT, storeDdl)

    /** Linearizable reads of snapshot table records before index management creates a collection. */
    private val latest = MongoSnapshotLatestReads(stores)

    /** The `admin` database, whose `$currentOp` shows a build's progress and whose `killOp` ends a waiting one. */
    private val admin = client.getDatabase(ADMIN)

    /**
     * Manages [indexes], planned by [MongoQueryIndexes.plan] for [aggregate] of this context, as
     * [indexDdl] says ([MongoQueryIndexManagement]): builds what is missing, blocking, and answers
     * what then stands. `auto` makes sure of a missing collection as the snapshot store does (its format record and
     * key) before it indexes it; a collection removed under its table's record is not created again, nor indexed.
     */
    fun manageIndexes(aggregate: String, indexes: List<MongoQueryIndex>): QueryIndexReport {
        indexes.forEach {
            require(it.context == context) { "${it.collection} is not a snapshot collection of context $context." }
        }
        val collection = collection(aggregate)
        val tableRecords = latest.of(stores.getCollection(MongoSnapshotStore.TABLES))
        if (MongoSnapshotTables.removedUnder(tableRecords, stores, collection)) return QueryIndexReport.NONE
        return MongoQueryIndexManagement.manage(builds, admin, indexDdl, collection, indexes) {
            MongoSnapshotStore.ensure(stores, context, aggregate)
        }
    }

    /**
     * [indexes] of [aggregate] as they stand, read from the collection alone, changing nothing: a collection not made
     * yet, or removed under its record, holds no index.
     */
    fun inspectIndexes(aggregate: String, indexes: List<MongoQueryIndex>): QueryIndexReport =
        MongoQueryIndexManagement.manage(
            builds,
            admin,
            indexDdl,
            collection(aggregate),
            indexes,
            create = false
        )

    /** Drops the managed indexes of [aggregate] that [indexes] do not name, once they all stand; their names. */
    fun dropUnplannedIndexes(aggregate: String, indexes: List<MongoQueryIndex>): List<String> =
        MongoQueryIndexManagement.dropUnplanned(builds, admin, indexDdl, collection(aggregate), indexes)
}
