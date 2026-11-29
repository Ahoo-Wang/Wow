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
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotTables
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads

/**
 * The snapshot query storage of one bounded context on MongoDB: the [MongoSnapshotQueryBackend] of each of its
 * aggregate types, over that aggregate's own snapshot collection, which `MongoSnapshotStore` writes,
 * with the facts [MongoQuerySchemaAdapter] reads from the collection; and the management of its query indexes
 * ([manageIndexes]). [readPreference] moves the queries off the primary (`secondaryPreferred`, say),
 * at the cost of reading snapshots a little behind the ones a command's default wait waited for; the
 * primary's by default. The indexes are managed on the primary.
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
    val options: MongoQueryOptions = MongoQueryOptions(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    private val readPreference: ReadPreference? = null,
    /**
     * How the store manages its snapshot collections: one that does not (`none`) cannot tell a removed collection,
     * and its collections are indexed whatever their owner index.
     */
    private val storeDdl: Ddl = Ddl.AUTO,
) : CachedQueryBindings<AggregateType>({ it }) {
    private val database = client.getDatabase(databaseName)

    /** The snapshot collection of [aggregateName]. */
    fun collection(aggregateName: String): String = MongoSnapshotStore.collectionName(context, aggregateName)

    override fun createBinding(key: AggregateType): QueryBackendBinding<MongoSnapshotQueryBackend> {
        require(key.context == context) { "$key is not in context $context." }
        val collection = collection(key.name)
        val documents = database.getCollection(collection)
        val read = readPreference?.let(documents::withReadPreference) ?: documents
        return QueryBackendBinding(
            MongoSnapshotQueryBackend(key, read, options, dispatcher),
            MongoQuerySchemaAdapter(database, collection, dispatcher),
        )
    }

    /**
     * Manages [indexes] (planned by [MongoQueryIndexes.plan] for aggregates of this context) as
     * [MongoQueryOptions.indexDdl] says. Blocking: a host calls it once at startup. `auto` makes sure of a missing
     * collection as the snapshot store does (its format record and key) before it indexes it.
     */
    fun manageIndexes(indexes: List<MongoQueryIndex>): MongoQueryIndexReport {
        indexes.forEach {
            require(
                it.context == context
            ) { "${it.collection} is not a snapshot collection of context $context." }
        }
        // A collection removed under its table's record is not created again, nor indexed.
        val kept = indexes.filterNot { MongoSnapshotTables.removedUnder(database, it.collection, storeDdl) }
        return MongoQueryIndexes.manage(database, options.indexDdl, kept) { index ->
            MongoSnapshotStore.ensure(database, context, index.aggregate)
        }
    }
}
