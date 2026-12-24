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

package me.ahoo.wow.postgres

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.store.HeldLogs
import java.sql.Connection
import javax.sql.DataSource

/**
 * The logs a PostgreSQL store holds ([HeldLogs]), read from the registry of log tables, then from the type's table.
 *
 * A type's place is its table, by the server's start, the database and the table's oid: two pools on one database and
 * schema answer the same, another schema another one. The oids alone would not do, as two servers set up alike give the
 * same ones; nor would the cluster's system identifier, which a physical copy keeps, whose streams may be behind.
 */
internal class PostgresHeldLogs(
    private val dataSource: DataSource,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
) : HeldLogs {
    /** Whether the registry was found: a store that never held a log has none. */
    @Volatile
    private var registry = false

    override suspend fun placeOf(type: AggregateType): PostgresLogPlace? = dispatcher.jdbc {
        dataSource.autoCommitted(durable = false) { connection ->
            if (!registry && !PostgresFormat.finds(connection, PostgresEventLogTables.REGISTRY)) {
                return@autoCommitted null
            }
            registry = true
            val table = PostgresEventLogTables(type.context).aggregate(type.name)
            placeOf(connection, type, table)?.takeIf { holdsStream(connection, table) }
        }
    }

    /** Where [type]'s [table] is, null when it is not registered as the type's or was dropped since. */
    private fun placeOf(connection: Connection, type: AggregateType, table: AggregateLogTable): PostgresLogPlace? =
        connection.prepareStatement(PLACE).use { query ->
            query.setString(1, table.log)
            query.setString(2, type.context)
            query.setString(3, type.name)
            query.executeQuery().use { rows ->
                if (rows.next()) PostgresLogPlace(rows.getLong(1), rows.getLong(2), rows.getLong(3)) else null
            }
        }

    /** Whether [table] holds a stream, a void being none. */
    private fun holdsStream(connection: Connection, table: AggregateLogTable): Boolean =
        connection.prepareStatement(table.firstAggregates).use { query ->
            query.setInt(1, 1)
            query.executeQuery().use { it.next() }
        }

    private companion object {
        const val PLACE = "SELECT (extract(epoch FROM pg_postmaster_start_time()) * 1000000)::bigint, " +
            "(SELECT oid FROM pg_database WHERE datname = current_database())::bigint, held.log::bigint " +
            "FROM (SELECT to_regclass(?)::oid AS log FROM ${PostgresEventLogTables.REGISTRY} " +
            "WHERE context = ? AND aggregate = ?) AS held WHERE held.log IS NOT NULL"
    }
}

/** A log table: its server, by when it [started] (epoch microseconds), its [database] and the [table], by their oids. */
internal data class PostgresLogPlace(val started: Long, val database: Long, val table: Long)
