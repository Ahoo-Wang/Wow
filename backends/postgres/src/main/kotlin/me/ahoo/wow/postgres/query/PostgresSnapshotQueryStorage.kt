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

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.postgres.CommitCheck
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.VirtualThreads
import javax.sql.DataSource
import kotlin.time.Duration

/**
 * The snapshot query storage of one bounded context on PostgreSQL: the [PostgresQueryBackend] of each of its
 * aggregate types, over that aggregate's own snapshot table, which `PostgresSnapshotStore` writes, with
 * the facts [PostgresQuerySchemaAdapter] reads from the table; and the management of the expression indexes its
 * aggregates declare ([manageIndexes]). The queries and the facts read [dataSource]; the indexes are
 * created through [ddlDataSource], the store's own, so a [dataSource] of a read replica (`query-data-source`)
 * never takes DDL.
 */
@InternalWowApi
class PostgresSnapshotQueryStorage @JvmOverloads constructor(
    private val dataSource: DataSource,
    val context: String,
    val options: PostgresQueryOptions = PostgresQueryOptions(),
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    private val ddlDataSource: DataSource = dataSource,
    /**
     * Asked when a query finds an aggregate type's table missing: it throws the refusal of one that was removed under
     * its record or that the store holds, and returns for one that does not exist yet, which is answered as empty.
     */
    private val missed: (AggregateType) -> Unit = {},
    /**
     * How long the schema's catalog read may wait for a reply, the store's (`wow.postgres.operation-timeout`).
     */
    private val operationTimeout: Duration = PostgresTimeouts.OPERATION,
) : CachedQueryBindings<AggregateType>({ it }) {
    private val schemaSource = PostgresTimeouts.timed(dataSource, operationTimeout, CommitCheck.REFUSING)

    /** The snapshot table of [aggregateName], quoted. */
    fun table(aggregateName: String): String = PostgresSnapshotTables(context, aggregateName).snapshot

    override fun createBinding(key: AggregateType): QueryBackendBinding<PostgresQueryBackend> {
        require(key.context == context) { "$key is not in context $context." }
        val tables = PostgresSnapshotTables(context, key.name)
        return QueryBackendBinding(
            PostgresQueryBackend(
                QueryModelRef.Snapshot(key),
                dataSource,
                tables.snapshot,
                options,
                dispatcher
            ) { missed(key) },
            PostgresQuerySchemaAdapter(schemaSource, tables, dispatcher, operationTimeout),
        )
    }

    /**
     * Manages [indexes], planned by [PostgresQueryIndexes.plan] for [aggregate] of this context, as
     * [PostgresQueryOptions.indexDdl] says: builds what is missing or invalid, blocking, and answers each as it then
     * stands. A host calls it as it starts, after the table exists.
     */
    fun manageIndexes(aggregate: String, indexes: List<PostgresQueryIndex>): QueryIndexReport =
        PostgresQueryIndexes.manage(ddlDataSource, options.indexDdl, table(aggregate), indexes)

    /** [indexes] of [aggregate] as they stand, changing nothing ([manageIndexes]). */
    fun inspectIndexes(aggregate: String, indexes: List<PostgresQueryIndex>): QueryIndexReport =
        PostgresQueryIndexes.inspect(ddlDataSource, options.indexDdl, table(aggregate), indexes)

    /** Drops the managed indexes of [aggregate] that [indexes] do not name, once they are all valid; their names. */
    fun dropUnplannedIndexes(aggregate: String, indexes: List<PostgresQueryIndex>): List<String> =
        PostgresQueryIndexes.dropUnplanned(ddlDataSource, options.indexDdl, table(aggregate), indexes)
}
