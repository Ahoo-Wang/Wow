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

package me.ahoo.wow.postgres.snapshot

import me.ahoo.wow.postgres.PostgresFailures
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.spi.Ddl
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The tables of a [PostgresSnapshotStore] removed under their records (`SnapshotRebuildStore`'s **A table removed under
 * its record**), by aggregate name: served no more. One is found so at the store's first use of it, by its record read
 * ([found]), or under a running node by the statement that misses it ([missed]: `42P01`, which ran nothing), so a table
 * dropped then fails no write and no load. A store under `ddl: none` holds none so: only its queries ask, each time and
 * read only ([missed]), and its writes and loads of a table that is missing fail.
 */
internal class PostgresRemovedTables(
    private val dataSource: DataSource,
    private val context: String,
    private val ddl: Ddl,
    /** The store's configured name, which its warning names. */
    private val store: String,
    /** The tables of an aggregate name, made sure of on the held connection. */
    private val tables: (Connection, String) -> PostgresSnapshotTables,
) {
    private val removed = ConcurrentHashMap.newKeySet<String>()

    operator fun contains(aggregateName: String): Boolean = aggregateName in removed

    /** [aggregateName]'s table is recorded removed. */
    fun found(aggregateName: String) {
        removed += aggregateName
    }

    /** [aggregateName]'s table is recorded not removed: renewed, here or by another node, it is served again. */
    fun served(aggregateName: String) {
        removed -= aggregateName
    }

    /**
     * Whether [aggregateName]'s table, which a query missed, was removed under its record: its record says so from now
     * on, unless the store is under `ddl: none`, which reads the record alike and writes nothing to it. One with no
     * record is not: it does not exist yet. The query may come before this node's first use of the table, so the
     * registry the check reads is made sure of first. A database that cannot be asked fails the query, as unavailable
     * when it is transient ([PostgresFailures.translate]): what was not read is no answer.
     */
    fun missed(aggregateName: String): Boolean = try {
        dataSource.autoCommitted { connection ->
            val tables = PostgresSnapshotTables(context, aggregateName)
            tables.registry(connection, ddl)
            if (ddl.checks) missed(connection, aggregateName) else tables.missingUnder(connection)
        }
    } catch (failure: SQLException) {
        throw PostgresFailures.translate(failure)
    }

    /**
     * Whether [aggregateName]'s table, which a write or a load missed, was removed under its record, asked on
     * [connection], which a failed transaction or statement left usable: its record says so from now on. It creates
     * nothing: a type with no record, its table not made yet, is not removed, and nothing is made for it here. Under
     * `ddl: none` it is not asked, and the statement's failure stands.
     */
    fun missed(connection: Connection, aggregateName: String): Boolean =
        (ddl.checks && PostgresSnapshotTables(context, aggregateName).removedUnder(connection, store))
            .also { if (it) removed += aggregateName }

    /**
     * [block] on [aggregateName]'s tables using one autocommitted connection, or [served] when its table was removed
     * under its record: found so before (without borrowing a connection), on ensure, or by a statement of [block] that
     * missed it.
     */
    inline fun <T> unless(
        aggregateName: String,
        served: T,
        block: (Connection, PostgresSnapshotTables) -> T,
    ): T {
        if (aggregateName in removed) return served
        return dataSource.autoCommitted { connection ->
            val made = tables(connection, aggregateName)
            if (aggregateName in removed) return@autoCommitted served
            try {
                block(connection, made)
            } catch (failure: SQLException) {
                if (failure.sqlState != UNDEFINED_TABLE || !missed(connection, aggregateName)) throw failure
                served
            }
        }
    }
}
