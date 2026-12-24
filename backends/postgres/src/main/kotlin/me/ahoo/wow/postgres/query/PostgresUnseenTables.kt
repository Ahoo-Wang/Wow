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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.CommitCheck
import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The tables [store] holds and its [query DataSource][PostgresStore.queryDataSource] does not see: that one reads
 * another database, another schema, or a replica the table has not reached. What such a table holds is not answered as
 * nothing, so a query that found no table asks here before it is answered as empty ([refuse]). A store whose queries
 * read its own DataSource has none, and asks nothing.
 */
internal class PostgresUnseenTables(private val store: PostgresStore) {
    private val logged = ConcurrentHashMap.newKeySet<String>()
    private val own = timed(store.dataSource)
    private val queries = timed(store.queryDataSource)

    /**
     * Refuses a query of [type] that found its [table] (quoted) missing, naming `query-data-source`, when the store's
     * own DataSource finds it. The query DataSource is asked again after it: one that sees the table by now did not
     * when the query ran, and the query stays empty. Either the table was made since, or a replica applied its creation
     * since; that answer is as old as the replica was, as every answer of a replica behind is.
     */
    fun refuse(type: AggregateType, table: String) {
        if (store.queryDataSource === store.dataSource) return
        if (!own.finds(table) || queries.finds(table)) return
        val option = PostgresStoreProvider.QUERY_DATA_SOURCE.key
        if (logged.add(table)) {
            logger.warn(
                "The store {} holds the table {}, and the DataSource {}.{} names does not see it: its queries are " +
                    "refused. Name one of the same database whose search path has the store's schema; a replica of it " +
                    "sees the table once it has caught up.",
                store.name,
                table,
                store.config.key,
                option,
            )
        }
        throw QueryDatasetUnavailableException(
            type,
            "its table is in the store, and the DataSource the store's $option names does not see it",
        )
    }

    /**
     * [dataSource] bounded by the store's operation timeout, held here as long as its store is: the shared
     * [PostgresTimeouts.timed] keeps each DataSource it is given for good. It only reads, so no commit is judged.
     */
    private fun timed(dataSource: DataSource): DataSource =
        PostgresTimeouts.timed(dataSource, store.operationTimeout, CommitCheck.REFUSING)

    /** Whether a statement of this DataSource finds [table]. */
    private fun DataSource.finds(table: String): Boolean = try {
        autoCommitted(readCommitted = false) { PostgresFormat.finds(it, table) }
    } catch (failure: SQLException) {
        throw PostgresFailures.translate(failure)
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PostgresUnseenTables::class.java)
    }
}
