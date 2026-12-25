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
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The access attributes of a [PostgresEventLog]: the stamps of its streams, the pages of a type's aggregates, and the
 * registry's access walks.
 *
 * Claiming and advancing a walk needs `UPDATE` on [PostgresEventLogTables.REGISTRY], and every stamp, the walk's and
 * the follower's, needs `UPDATE` on the log table of its type. A store whose account lacks either for a type its node
 * walks is refused at its start ([verifyWalkGrant]), and a claim, advance or stamp refused later (`42501`, the grant
 * taken away under a running node) fails naming the table, the grant and the type ([refusal], [logRefusal]).
 */
internal class PostgresLogAccess(
    private val dataSource: DataSource,
    private val dispatcher: CoroutineDispatcher,
    private val context: String,
    private val catalog: PostgresLogCatalog,
    private val tables: PostgresEventLogTables,
) {
    /** One statement by the version key, autocommitted: a stamp of a range writes it whole or not at all. */
    suspend fun stamp(stamp: AccessStamp): Int {
        if (stamp.from >= stamp.until) return 0
        return dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                catalog.withTable(connection, stamp.ref.type) { table ->
                    logGranted(stamp.ref.type, table.base) {
                        connection.prepareStatement(table.stamp).use { update ->
                            update.setString(1, PostgresLogAccessColumn.text(stamp.access))
                            update.setInt(2, stamp.asOf)
                            update.setInt(3, stamp.epoch)
                            update.setString(4, stamp.ref.id)
                            update.setString(5, stamp.ref.tenantId)
                            update.setInt(6, stamp.from)
                            update.setInt(7, stamp.until)
                            update.setInt(8, stamp.asOf)
                            update.setInt(9, stamp.asOf)
                            update.setInt(10, stamp.epoch)
                            update.executeUpdate()
                        }
                    }
                }
            }
        }
    }

    /**
     * A statement a page: each aggregate's first stream, by the version key, its cursor [AggregatePage.cursorOf]; none
     * of a type whose table does not exist, which it does not create.
     */
    suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage {
        require(limit > 0) { "A page holds at least one aggregate." }
        val key = after?.let(AggregatePage::keyOf)
        val refs = dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                val table = catalog.existing(connection, type) ?: return@autoCommitted emptyList()
                connection.prepareStatement(if (key == null) table.firstAggregates else table.aggregatesAfter).use {
                    var index = 1
                    key?.let { (id, tenant) ->
                        it.setString(index++, tenant)
                        it.setString(index++, id)
                    }
                    it.setInt(index, limit)
                    it.executeQuery().use { rows -> rows.map { type.ref(it.getString(2), it.getString(1)) } }
                }
            }
        }
        return AggregatePage.of(refs, limit)
    }

    /** [ranges], of distinct streams: one autocommitted statement per aggregate type. */
    suspend fun stampAll(ranges: List<AccessStamp>): Int {
        return dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                ranges.groupBy { it.ref.type }.entries.sumOf { (type, group) ->
                    catalog.withTable(connection, type) { table ->
                        logGranted(type, table.base) {
                            connection.prepareStatement(table.stampRows).use { update ->
                                fun array(kind: String, values: List<Any>) =
                                    connection.createArrayOf(kind, values.toTypedArray())
                                update.setArray(1, array("text", group.map { PostgresLogAccessColumn.text(it.access) }))
                                update.setArray(2, array("int4", group.map { it.asOf }))
                                update.setArray(3, array("int4", group.map { it.epoch }))
                                update.setArray(4, array("text", group.map { it.ref.id }))
                                update.setArray(5, array("text", group.map { it.ref.tenantId }))
                                update.setArray(6, array("int4", group.map { it.from }))
                                update.setArray(7, array("int4", group.map { it.until }))
                                update.executeUpdate()
                            }
                        }
                    }
                }
            }
        }
    }

    /** Whether [type]'s table exists: this log made sure of it, or the registry lists it. */
    suspend fun holds(type: AggregateType): Boolean = dispatcher.jdbc {
        dataSource.autoCommitted { catalog.existing(it, type) != null }
    }

    /**
     * The registry's `access_walk` of [type] ([PostgresAccessWalks]); none before the type's table is created, which
     * the read does not do: a type has a registry row from its table's creation on.
     */
    suspend fun walk(type: AggregateType): AccessWalk? = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            connection.prepareStatement(tables.walk).use { query ->
                query.setString(1, context)
                query.setString(2, type.name)
                query.executeQuery().use { rows ->
                    if (rows.next()) rows.getString(1)?.let(PostgresAccessWalks::walkOf) else null
                }
            }
        }
    }

    /**
     * Verifies, taking no lock and writing nothing, that this store's account may update the registry's `access_walk`
     * column and the `access` and `access_version` columns of each existing log table of [aggregates], the types of
     * [context] the node walks (#7801). Uses PostgreSQL's `has_column_privilege`, so both table-level `UPDATE` and
     * column-level `UPDATE` (direct or inherited) satisfy it, and a type whose log table does not exist yet is not
     * created or refused. Refused, it fails naming the table, the grant and the types ([refusal], [logRefusal]); a
     * store that walks none of the context's types (such as a migration tool) verifies nothing.
     */
    fun verifyWalkGrant(aggregates: Collection<String>) {
        if (aggregates.isEmpty()) return
        dataSource.autoCommitted { connection ->
            if (canUpdateRegistry(connection) == false) {
                throw refusal(aggregates.map { AggregateType(context, it) })
            }
            aggregates.forEach { aggregate ->
                val table = tables.aggregate(aggregate)
                if (canUpdateLog(connection, table.log) == false) {
                    throw logRefusal(AggregateType(context, aggregate), table.base)
                }
            }
        }
    }

    /**
     * Whether the current account may `UPDATE` `access_walk` on [PostgresEventLogTables.REGISTRY], or null when the
     * registry table does not exist (only reachable under `ddl: none` on an uninitialized database).
     */
    private fun canUpdateRegistry(connection: Connection): Boolean? =
        connection.prepareStatement(CHECK_REGISTRY_UPDATE).use { query ->
            query.setString(1, PostgresEventLogTables.REGISTRY)
            query.executeQuery().use { rows -> if (rows.next()) rows.getBoolean(1) else null }
        }

    /**
     * Whether the current account may `UPDATE` `access` and `access_version` on [logTable], or null when [logTable]
     * does not exist yet.
     */
    private fun canUpdateLog(connection: Connection, logTable: String): Boolean? =
        connection.prepareStatement(CHECK_LOG_UPDATE).use { query ->
            query.setString(1, logTable)
            query.executeQuery().use { rows -> if (rows.next()) rows.getBoolean(1) else null }
        }

    /**
     * One whole-record compare-and-set on the registry row: concurrent claims and advances serialize on it. A type
     * whose table does not exist has no row, and the update matches none.
     */
    suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            granted(listOf(type)) {
                val sql = if (before == null) PostgresAccessWalks.REPLACE_WHEN_ABSENT else PostgresAccessWalks.REPLACE_RECORDED
                connection.prepareStatement(sql).use { update ->
                    update.setString(1, PostgresAccessWalks.textOf(after))
                    update.setString(2, context)
                    update.setString(3, type.name)
                    if (before != null) {
                        update.setString(4, before.schema)
                        update.setInt(5, before.epoch)
                        update.setString(6, PostgresAccessWalks.headsTextOf(before.heads))
                        update.setNullableString(7, before.cursor)
                        update.setLong(8, before.walked)
                        update.setBoolean(9, before.completed)
                        update.setInt(10, before.crossings)
                    }
                    update.executeUpdate() == 1
                }
            }
        }
    }

    /** [write], an update of the walks of [types], its `42501` refusal thrown as the [refusal] naming them. */
    private inline fun <T> granted(types: List<AggregateType>, write: () -> T): T = try {
        write()
    } catch (failure: SQLException) {
        if (failure.sqlState != INSUFFICIENT_PRIVILEGE) throw failure
        throw refusal(types, failure)
    }

    /** [write], a stamp on [table] for [type], its `42501` refusal thrown as the [logRefusal] naming them. */
    private inline fun <T> logGranted(type: AggregateType, table: String, write: () -> T): T = try {
        write()
    } catch (failure: SQLException) {
        if (failure.sqlState != INSUFFICIENT_PRIVILEGE) throw failure
        throw logRefusal(type, table, failure)
    }

    internal companion object {
        /** SQLSTATE `42501`: PostgreSQL refused the statement for a missing privilege. */
        const val INSUFFICIENT_PRIVILEGE = "42501"

        private const val CHECK_REGISTRY_UPDATE =
            "SELECT has_column_privilege(r, 'access_walk', 'UPDATE') FROM (SELECT to_regclass(?) AS r) t " +
                "WHERE r IS NOT NULL"

        private const val CHECK_LOG_UPDATE =
            "SELECT has_column_privilege(r, 'access', 'UPDATE') " +
                "AND has_column_privilege(r, 'access_version', 'UPDATE') " +
                "AND has_column_privilege(r, 'access_as_of_epoch', 'UPDATE') " +
                "FROM (SELECT to_regclass(?) AS r) t WHERE r IS NOT NULL"

        /** The refusal of an update of the walks of [types] the store's account is not granted. */
        fun refusal(types: List<AggregateType>, cause: SQLException? = null): IllegalStateException {
            val detail = cause?.message?.let { " ($it)" }.orEmpty()
            return IllegalStateException(
                "This store's account may not update the registry ${PostgresEventLogTables.REGISTRY}$detail, where " +
                    "the access walks of $types record their claim and their progress: they could never complete, " +
                    "and the streams they have to stamp would keep the access attributes they were written with. " +
                    "Grant the store's account UPDATE on ${PostgresEventLogTables.REGISTRY}.",
                cause,
            )
        }

        /** The refusal of the stamps of [type]'s streams in [table], which the store's account may not update. */
        fun logRefusal(type: AggregateType, table: String, cause: SQLException? = null): IllegalStateException {
            val detail = cause?.message?.let { " ($it)" }.orEmpty()
            return IllegalStateException(
                "This store's account may not update the log table $table$detail, where the access walk of $type " +
                    "and the subscription wow.access stamp its streams with their aggregates' access attributes: the " +
                    "streams written before a change of them would keep the attributes they were written with. Grant " +
                    "the store's account UPDATE on $table, as on every log table of the context.",
                cause,
            )
        }
    }
}
