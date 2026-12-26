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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.query.store.StoreQueryOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The queries of a MongoDB store, its [StoreQueries] facet: its snapshot collections, with the `x-wow-index` indexes,
 * and its log collections in place for the `events` model, each read from the replica the store's
 * `query-read-preference` option names ([MongoStore.queryReadPreference]), the primary when not set; one storage per
 * context, opened once.
 */
internal class MongoQueries(private val store: MongoStore) : StoreQueries {
    override fun snapshots(options: StoreQueryOptions): StoreQueryBindings = MongoSnapshotQueries(store, options)

    override fun events(options: StoreQueryOptions): StoreQueryBindings = MongoEventQueries(store, options)

    override suspend fun readsReplica(): Boolean =
        store.queryReadPreference != null && store.queryReadPreference != ReadPreference.primary()
}

/**
 * The `events` queries of a MongoDB store: each context's log collections in place, read from the store's query
 * replica, and the indexes of their access attributes ([MongoQueryIndexes.planLog]).
 */
private class MongoEventQueries(private val store: MongoStore, options: StoreQueryOptions) : StoreQueryBindings {
    private val indexDdl = options.indexDdl
    private val preference = store.queryReadPreference
    private val storages = ConcurrentHashMap<String, MongoEventQueryStorage>()

    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? =
        storages.computeIfAbsent(key.context) {
            MongoEventQueryStorage(
                store.client,
                store.database,
                it,
                readPreference = preference,
                partitions = { store.openedLog(key.context)?.partitions },
            )
        }.binding(key)

    override val indexes: StoreQueryIndexes = object : StoreQueryIndexes {
        // Creates the collection on `auto`; records existing collections in the registry under every `ddl`.
        override fun prepare(type: AggregateType) {
            logOf(type)?.createCollection(type.name)
        }

        override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            MongoQueryIndexManagement.manage(builds, admin, indexDdl, collection(type), planOf(type, plan)) {
                logOf(type)?.createCollection(type.name)
            }

        override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            MongoQueryIndexManagement.manage(
                builds,
                admin,
                indexDdl,
                collection(type),
                planOf(type, plan),
                create = false,
            )

        override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> =
            MongoQueryIndexManagement.dropUnplanned(builds, admin, indexDdl, collection(type), planOf(type, plan))
    }

    /**
     * The database as the stores write it, primary and majority, without a call's bound: a build over a large log
     * collection outlasts any, and is waited for as long as it takes, as the snapshot queries' are.
     */
    private val builds get() = MongoDatabases.of(store.client, store.database, store.operationTimeout)
        .withTimeout(0, TimeUnit.MILLISECONDS)

    /** The `admin` database, whose `$currentOp` shows a build's progress and whose `killOp` ends a waiting one. */
    private val admin get() = store.client.getDatabase(ADMIN)

    private fun collection(type: AggregateType) = MongoQueryIndexes.logCollection(type.context, type.name)

    private fun planOf(type: AggregateType, plan: QueryIndexPlan) = MongoQueryIndexes.planLog(
        type.context,
        type.name,
        plan
    )

    private fun logOf(type: AggregateType): MongoEventLog? = store.openedLog(type.context) as? MongoEventLog
}

private class MongoSnapshotQueries(private val store: MongoStore, options: StoreQueryOptions) : StoreQueryBindings {
    private val queryOptions = MongoQueryOptions(indexDdl = options.indexDdl)
    private val readPreference = store.queryReadPreference
    private val storages = ConcurrentHashMap<String, MongoSnapshotQueryStorage>()

    private fun storage(context: String) = storages.computeIfAbsent(context) {
        MongoSnapshotQueryStorage(
            store.client,
            store.database,
            it,
            queryOptions,
            readPreference = readPreference,
            storeDdl = store.config.ddl,
            operationTimeout = store.operationTimeout,
            store = store.name,
        )
    }

    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? = storage(key.context).binding(key)

    override val indexes: StoreQueryIndexes = object : StoreQueryIndexes {
        override fun prepare(type: AggregateType) = Unit

        override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            storage(type.context).manageIndexes(type.name, MongoQueryIndexes.plan(type.context, type.name, plan))

        override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            storage(type.context).inspectIndexes(type.name, MongoQueryIndexes.plan(type.context, type.name, plan))

        override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> =
            storage(type.context).dropUnplannedIndexes(type.name, MongoQueryIndexes.plan(type.context, type.name, plan))
    }
}

/** The database whose `$currentOp` and `killOp` index management reads and runs. */
internal const val ADMIN = "admin"
