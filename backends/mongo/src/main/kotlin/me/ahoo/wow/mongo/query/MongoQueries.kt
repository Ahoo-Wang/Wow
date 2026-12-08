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
import me.ahoo.wow.query.store.EventStoreQueries
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.SnapshotStoreQueries
import me.ahoo.wow.query.store.StoreQueries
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
    override fun snapshots(options: StoreQueryOptions): SnapshotStoreQueries = MongoSnapshotQueries(store, options)

    override fun events(options: StoreQueryOptions): EventStoreQueries = MongoEventQueries(store, options)
}

/**
 * The `events` queries of a MongoDB store: each context's log collections in place, read from the store's query
 * replica, and the indexes of their access attributes ([MongoQueryIndexes.planLog]).
 */
private class MongoEventQueries(private val store: MongoStore, options: StoreQueryOptions) : EventStoreQueries {
    private val indexDdl = options.indexDdl
    private val preference = store.queryReadPreference?.let(ReadPreference::valueOf)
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

    override val managesIndexes: Boolean get() = true

    // The collection is made sure of on an aggregate type's first append; an index needs it now.
    override fun prepare(type: AggregateType) {
        logOf(type)?.createCollection(type.name)
    }

    override fun manageIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
        manage(type, plan, create = true)

    override fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
        manage(type, plan, create = false)

    // No index of a log collection is managed under a name of its own yet (#8435): none is unplanned, none dropped.
    override fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan): List<String> = emptyList()

    private fun manage(type: AggregateType, plan: QueryIndexPlan, create: Boolean): QueryIndexReport {
        if (!indexDdl.checks) return QueryIndexReport.NONE
        // The database as the stores write it, primary and majority, without a call's bound: a build over a large log
        // collection outlasts any, and is waited for as long as it takes, as the snapshot queries' are.
        val database = MongoDatabases.of(store.client, store.database, store.operationTimeout)
            .withTimeout(0, TimeUnit.MILLISECONDS)
        val indexes = MongoQueryIndexes.planLog(type.context, type.name, plan)
        return MongoQueryIndexes.manage(
            database,
            indexDdl,
            indexes,
            create
        ) { logOf(type)?.createCollection(type.name) }
            .toPort()
    }

    private fun logOf(type: AggregateType): MongoEventLog? = store.openedLog(type.context) as? MongoEventLog
}

private class MongoSnapshotQueries(private val store: MongoStore, options: StoreQueryOptions) : SnapshotStoreQueries {
    private val queryOptions = MongoQueryOptions(indexDdl = options.indexDdl)
    private val readPreference = store.queryReadPreference?.let(ReadPreference::valueOf)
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
        )
    }

    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? = storage(key.context).binding(key)

    override val managesIndexes: Boolean get() = true

    override fun manageIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        // The scope indexes come first, then the declared ones; auto makes sure of the collection.
        val indexes = MongoQueryIndexes.plan(type.context, type.name, plan)
        if (!queryOptions.indexDdl.checks) return QueryIndexReport.NONE
        return storage(type.context).manageIndexes(indexes).toPort()
    }

    override fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        val indexes = MongoQueryIndexes.plan(type.context, type.name, plan)
        if (!queryOptions.indexDdl.checks) return QueryIndexReport.NONE
        return storage(type.context).inspectIndexes(indexes).toPort()
    }

    // No index of a snapshot collection is managed under a name of its own yet (#8435): none is unplanned, none dropped.
    override fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan): List<String> = emptyList()
}
