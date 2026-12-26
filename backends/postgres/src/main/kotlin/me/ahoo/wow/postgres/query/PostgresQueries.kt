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

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.runInterruptible
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.CommitCheck
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.store.StorePool
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The queries of a PostgreSQL store, its [StoreQueries] facet: its snapshot tables, with the `x-wow-index` indexes,
 * and its log tables in place for the `events` model; one storage per context, opened once. Both read through the
 * store's [query DataSource][PostgresStore.queryDataSource]; the indexes are created through the store's own.
 */
internal class PostgresQueries(private val store: PostgresStore) : StoreQueries {
    private val replicaProbeSource: DataSource? by lazy {
        if (store.queryDataSource === store.dataSource) {
            null
        } else {
            PostgresTimeouts.timed(store.queryDataSource, store.operationTimeout, CommitCheck.REFUSING)
        }
    }

    override fun snapshots(options: StoreQueryOptions): StoreQueryBindings = PostgresSnapshotQueries(store, options)

    override fun events(options: StoreQueryOptions): StoreQueryBindings = PostgresEventQueries(store, options)

    override suspend fun readsReplica(): Boolean {
        val probeSource = replicaProbeSource ?: return false
        return runInterruptible(VirtualThreads.dispatcher) {
            try {
                probeSource.autoCommitted(readCommitted = false) { connection ->
                    connection.prepareStatement("SELECT pg_is_in_recovery()").use { statement ->
                        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                    }
                }
            } catch (failure: SQLException) {
                throw PostgresFailures.translate(failure)
            }
        }
    }
}

/**
 * The `events` queries of a PostgreSQL store: each context's log tables in place, read through the query DataSource,
 * and the indexes of their access attributes ([PostgresQueryIndexes.planLog]), created through the store's own.
 */
private class PostgresEventQueries(private val store: PostgresStore, options: StoreQueryOptions) : StoreQueryBindings {
    private val indexDdl = options.indexDdl
    private val unseen = PostgresUnseenTables(store)
    private val storages = ConcurrentHashMap<String, PostgresEventQueryStorage>()

    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? =
        storages.computeIfAbsent(key.context) {
            PostgresEventQueryStorage(
                store.queryDataSource,
                it,
                missed = { type -> unseen.refuse(QueryModelRef.Events(type), table(type)) },
            )
        }.binding(key)

    override val indexes: StoreQueryIndexes = object : StoreQueryIndexes {
        // Creates the table on `auto`; runs format and log-registry checks under every `ddl`.
        override fun prepare(type: AggregateType) {
            (store.openedLog(type.context) as? PostgresEventLog)?.createTable(type.name)
        }

        override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            PostgresQueryIndexes.manage(store.dataSource, indexDdl, table(type), planFor(type, plan))

        override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            PostgresQueryIndexes.inspect(store.dataSource, indexDdl, table(type), planFor(type, plan))

        override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> =
            PostgresQueryIndexes.dropUnplanned(store.dataSource, indexDdl, table(type), planFor(type, plan))
    }

    private fun table(type: AggregateType) = PostgresQueryIndexes.logTable(type.context, type.name)

    private fun planFor(type: AggregateType, plan: QueryIndexPlan) =
        PostgresQueryIndexes.planLog(type.context, type.name, plan)
}

/**
 * The pools of a PostgreSQL store, its [StorePool] facet, as HikariCP says them: the size of the pool the queries draw
 * from (`maximumPoolSize`), whether it is the appends' [dataSource], and the threads awaiting a connection of the
 * appends' pool; null where the pool is not HikariCP's.
 */
internal class PostgresPool(private val dataSource: DataSource, private val queryDataSource: DataSource) : StorePool {
    override val queryConnections: Int? get() = queryDataSource.maximumPoolSize()

    override val sharedWithAppends: Boolean get() = queryDataSource === dataSource

    override fun waitingForConnection(): Int? = dataSource.threadsAwaitingConnection()
}

/**
 * The most connections this pool opens, when it says (HikariCP's `getMaximumPoolSize`, read without depending on
 * HikariCP); null for a pool that does not.
 */
internal fun DataSource.maximumPoolSize(): Int? {
    val source = PostgresTimeouts.unwrap(this)
    return try {
        (source.javaClass.getMethod("getMaximumPoolSize").invoke(source) as? Int)?.takeIf { it > 0 }
    } catch (ignored: ReflectiveOperationException) {
        null
    }
}

/**
 * How many threads wait now for a connection of this pool, when it says (HikariCP's
 * `getHikariPoolMXBean().getThreadsAwaitingConnection()`, read without depending on HikariCP); null for a pool that
 * does not, or one not started yet.
 */
internal fun DataSource.threadsAwaitingConnection(): Int? = try {
    val pool = javaClass.getMethod("getHikariPoolMXBean").invoke(this)
    pool?.let { publicMethod(it, "getThreadsAwaitingConnection").invoke(it) as? Int }
} catch (ignored: ReflectiveOperationException) {
    null
}

/** [name] of [target], looked up on the public interface that declares it when its class is not public itself. */
private fun publicMethod(target: Any, name: String): Method =
    (listOf(target.javaClass) + target.javaClass.interfaces).firstNotNullOfOrNull { type ->
        type.methods.firstOrNull { it.name == name && it.parameterCount == 0 }?.takeIf { Modifier.isPublic(type.modifiers) }
    } ?: throw NoSuchMethodException(name)

private class PostgresSnapshotQueries(
    private val store: PostgresStore,
    options: StoreQueryOptions,
) : StoreQueryBindings {
    private val queryOptions = PostgresQueryOptions(indexDdl = options.indexDdl)
    private val unseen = PostgresUnseenTables(store)
    private val storages = ConcurrentHashMap<String, PostgresSnapshotQueryStorage>()

    private fun storage(context: String) = storages.computeIfAbsent(context) {
        PostgresSnapshotQueryStorage(
            store.queryDataSource,
            it,
            queryOptions,
            ddlDataSource = store.dataSource,
            missed = ::refuseMissed,
            operationTimeout = store.operationTimeout,
        )
    }

    /**
     * Refuses a query that found [type]'s table missing when it was removed under its record, whatever the store's
     * `ddl`, or when the store holds it and the query DataSource does not see it ([PostgresUnseenTables]): nothing is
     * answered from either. One that does not exist yet is answered as empty.
     */
    private fun refuseMissed(type: AggregateType) {
        val table = storage(type.context).table(type.name)
        if ((store.snapshots(type.context) as? PostgresSnapshotStore)?.missed(type.name) == true) {
            val unmade = "the table $table".takeUnless { store.config.ddl.checks }
            throw QueryDatasetUnavailableException.snapshotsRemoved(type, store.name, unmade)
        }
        unseen.refuse(QueryModelRef.Snapshot(type), table)
    }

    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? = storage(key.context).binding(key)

    override val indexes: StoreQueryIndexes = object : StoreQueryIndexes {
        // Creates the table on `auto`; runs format checks under every `ddl`.
        override fun prepare(type: AggregateType) {
            (store.snapshots(type.context) as? PostgresSnapshotStore)?.createTable(type.name)
        }

        override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            if (removed(type)) {
                QueryIndexReport.NONE
            } else {
                storage(type.context).manageIndexes(type.name, planFor(type, plan))
            }

        // Read from the catalog alone, which makes nothing: a table not made yet, or removed, holds no index.
        override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
            storage(type.context).inspectIndexes(type.name, planFor(type, plan))

        override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> =
            storage(type.context).dropUnplannedIndexes(type.name, planFor(type, plan))
    }

    // A table removed under its record is not created again, nor indexed.
    private fun removed(type: AggregateType): Boolean =
        (store.snapshots(type.context) as? PostgresSnapshotStore)?.removed(type.name) == true

    private fun planFor(type: AggregateType, plan: QueryIndexPlan) =
        PostgresQueryIndexes.plan(type.context, type.name, plan)
}
