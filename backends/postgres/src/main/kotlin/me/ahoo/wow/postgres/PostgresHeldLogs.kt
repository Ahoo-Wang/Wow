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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.HeldLogsDeniedException
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The logs a PostgreSQL store holds ([HeldLogs]), read from the registry of log tables, then from the type's table.
 *
 * A type's place is its table, by the server's start, the database and the table's oid: two pools on one database and
 * schema answer the same, another schema another one. The oids alone would not do, as two servers set up alike give the
 * same ones; nor would the cluster's system identifier, which a physical copy keeps, whose streams may be behind.
 *
 * Finding the registry takes no privilege, reading it and the type's table takes `SELECT`, which a role of a store that
 * keeps snapshots alone may lack: it is refused by the grant's name.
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
            if (!hasRegistry(connection)) return@autoCommitted null
            val table = PostgresEventLogTables(type.context).aggregate(type.name)
            val why = "whether the store holds commits of $type"
            granted(why, "the registry", PostgresEventLogTables.REGISTRY) { placeOf(connection, type, table) }
                ?.takeIf { granted(why, "the log table", table.base) { holdsStream(connection, table) } }
        }
    }

    override suspend fun types(): Set<AggregateType> = dispatcher.jdbc {
        dataSource.autoCommitted(durable = false) { connection ->
            if (!hasRegistry(connection)) return@autoCommitted emptySet()
            granted(
                "which aggregate types the store's logs recorded",
                "the registry",
                PostgresEventLogTables.REGISTRY,
            ) {
                connection.prepareStatement(TYPES).use { query ->
                    query.executeQuery().use { rows ->
                        buildSet {
                            while (rows.next()) {
                                add(AggregateType(rows.getString(1), rows.getString(2)))
                            }
                        }
                    }
                }
            }
        }
    }

    /** The registry and the type's table as [placeOf] reads them, then [firstOutside]: no other grant is asked. */
    override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? = dispatcher.jdbc {
        dataSource.autoCommitted(durable = false) { connection ->
            if (!hasRegistry(connection)) return@autoCommitted null
            val table = PostgresEventLogTables(type.context).aggregate(type.name)
            val why = "whether the store holds commits of $type outside the tenant $tenant"
            granted(why, "the registry", PostgresEventLogTables.REGISTRY) { placeOf(connection, type, table) }
                ?.let { granted(why, "the log table", table.base) { firstOutside(connection, type, table, tenant) } }
        }
    }

    /** The count a log of [context] opened here without one takes: [PostgresLogCatalog.persistedPartitions]. */
    override fun partitionsOf(context: String): Int? =
        PostgresLogCatalog.persistedPartitions(dataSource, PostgresEventLogTables(context))

    private fun hasRegistry(connection: Connection): Boolean {
        if (!registry && !PostgresFormat.finds(connection, PostgresEventLogTables.REGISTRY)) {
            return false
        }
        registry = true
        return true
    }

    /** [read] of the [kind] of table named [table], its `42501` refusal thrown as the one that names the grant. */
    private inline fun <T> granted(why: String, kind: String, table: String, read: () -> T): T = try {
        read()
    } catch (failure: SQLException) {
        if (failure.sqlState != PostgresLogAccess.INSUFFICIENT_PRIVILEGE) throw failure
        throw HeldLogsDeniedException(
            "This store's account may not read $kind $table (${failure.message}), which tells $why. " +
                "Grant the store's account SELECT on $table.",
            failure,
        )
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

    /**
     * The first aggregate of [table] in a tenant below [tenant], else above it ([firstOutsideOf]), read along the version
     * key whatever the planner's costs ([PostgresSnapshotTables.KEY_ORDER_ONLY]): where the table's statistics are stale
     * or missing it may rather scan the whole of it, and every such plan sorts. Void-only tenants are stepped over by
     * tenant (`aggregate_id IS NULL`) so cost stays O(void-only tenants), independent of void count.
     */
    private fun firstOutside(
        connection: Connection,
        type: AggregateType,
        table: AggregateLogTable,
        tenant: String,
    ): AggregateRef? = inTransaction(connection, readOnly = true) { bound ->
        bound.createStatement().use { it.execute(PostgresSnapshotTables.KEY_ORDER_ONLY) }
        bound.prepareStatement(firstOutsideOf(table)).use { query ->
            query.setString(1, tenant)
            query.setString(2, tenant)
            query.setString(3, tenant)
            query.executeQuery().use { rows ->
                if (rows.next()) type.ref(rows.getString(1), rows.getString(2)) else null
            }
        }
    }

    internal companion object {
        /**
         * One aggregate of [table] in another tenant, bound by two loose index scans of the version key `(tenant_id,
         * aggregate_id, version)` (`NULLS LAST`): below [tenant] (`?1`, `?2`) and above it (`?3`). Any tenant with a
         * stream sorts its non-null `aggregate_id` before any void, so it returns on the first seek; a void-only tenant
         * (`aggregate_id IS NULL`) advances directly to `tenant_id > prev` without scanning its remaining voids.
         */
        fun firstOutsideOf(table: AggregateLogTable): String =
            "WITH RECURSIVE below(tenant_id, aggregate_id) AS (" +
                "(SELECT tenant_id, aggregate_id FROM ${table.log} " +
                "WHERE tenant_id < ? ORDER BY tenant_id, aggregate_id LIMIT 1) " +
                "UNION ALL " +
                "(SELECT l.tenant_id, l.aggregate_id FROM below b CROSS JOIN LATERAL (" +
                "SELECT tenant_id, aggregate_id FROM ${table.log} " +
                "WHERE tenant_id > b.tenant_id AND tenant_id < ? ORDER BY tenant_id, aggregate_id LIMIT 1" +
                ") l WHERE b.aggregate_id IS NULL)" +
                "), above(tenant_id, aggregate_id) AS (" +
                "(SELECT tenant_id, aggregate_id FROM ${table.log} " +
                "WHERE tenant_id > ? ORDER BY tenant_id, aggregate_id LIMIT 1) " +
                "UNION ALL " +
                "(SELECT l.tenant_id, l.aggregate_id FROM above a CROSS JOIN LATERAL (" +
                "SELECT tenant_id, aggregate_id FROM ${table.log} " +
                "WHERE tenant_id > a.tenant_id ORDER BY tenant_id, aggregate_id LIMIT 1" +
                ") l WHERE a.aggregate_id IS NULL)" +
                ") " +
                "(SELECT tenant_id, aggregate_id FROM below WHERE aggregate_id IS NOT NULL LIMIT 1) " +
                "UNION ALL " +
                "(SELECT tenant_id, aggregate_id FROM above WHERE aggregate_id IS NOT NULL LIMIT 1) " +
                "LIMIT 1"

        private const val PLACE = "SELECT (extract(epoch FROM pg_postmaster_start_time()) * 1000000)::bigint, " +
            "(SELECT oid FROM pg_database WHERE datname = current_database())::bigint, held.log::bigint " +
            "FROM (SELECT to_regclass(?)::oid AS log FROM ${PostgresEventLogTables.REGISTRY} " +
            "WHERE context = ? AND aggregate = ?) AS held WHERE held.log IS NOT NULL"
        private const val TYPES = "SELECT context, aggregate FROM ${PostgresEventLogTables.REGISTRY}"
    }
}

/** A log table: its server, by when it [started] (epoch microseconds), its [database] and the [table], by their oids. */
internal data class PostgresLogPlace(val started: Long, val database: Long, val table: Long)
