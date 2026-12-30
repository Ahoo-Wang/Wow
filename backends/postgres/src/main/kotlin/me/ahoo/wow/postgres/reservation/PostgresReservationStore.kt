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

package me.ahoo.wow.postgres.reservation

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.postgres.PostgresEnsuredTables
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The [ReservationStore] on PostgreSQL (documentation/designs/01-reservations.md §7), in the
 * same database as the log: one table per aggregate type, `wow_reservation__<context>__<aggregate>`,
 * created with its format record on the type's first use, as the log's and the snapshots' tables are; in it one row per
 * reserved key, keyed by `(tenant_id, namespace, key_digest)`, its text in a column of its own
 * ([PostgresReservationTables]).
 *
 * A read and a replace are each one autocommitted statement; every committed row is what the server keeps, so a read
 * asked for a majority is the same one.
 *
 * JDBC calls run on [dispatcher], virtual threads by default (JDK 21).
 */
@InternalWowApi
class PostgresReservationStore(
    private val dataSource: DataSource,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the store's tables are managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
) : ReservationStore {
    private val created = PostgresEnsuredTables<String, PostgresReservationTables>()

    /**
     * Validates, under a [ddl] that checks, the reservation tables the database already has, those recorded in
     * [PostgresFormat.TABLE] in the current schema, whichever service's they are: one that differs from what Wow makes,
     * its key missing, refuses the start rather than the type's first reservation. Creates none: the store does not
     * know the aggregate types, so each type's table is created on its first use, and one recorded that was dropped is
     * left so.
     */
    fun createSchema() {
        if (!ddl.checks) return
        dataSource.autoCommitted { connection ->
            if (!PostgresFormat.tableExists(connection, PostgresFormat.TABLE)) return@autoCommitted
            PostgresFormat.recordedTables(connection, "${PostgresReservationTables.PREFIX}__").forEach { name ->
                val tables = PostgresReservationTables.recorded(name)
                PostgresFormat.schema(connection, ddl, listOf(name to PostgresReservationTables.FORMAT), tables.ddl)
            }
        }
    }

    /**
     * The table of [type]'s reservations, created on [connection] when this store has not yet made sure of it;
     * refuses one recorded in another format, or one without a record ([PostgresFormat]). Under `ddl: none` a table
     * that does not exist yet is not remembered, so its format is checked once it does.
     */
    private fun tablesOf(connection: Connection, type: AggregateType): PostgresReservationTables =
        created.getIfPresent(type.toString()) {
            val tables = PostgresReservationTables(type.context, type.name)
            val formats = listOf(tables.name to PostgresReservationTables.FORMAT)
            tables.takeIf { PostgresFormat.schema(connection, ddl, formats, tables.ddl) }
        } ?: PostgresReservationTables(type.context, type.name)

    override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? {
        ReservationKey.requireDigest(digest)
        return statement(scope.type, { it.read }) { read ->
            read.setKey(1, scope, digest)
            read.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
        ReservationKey.requireDigest(digest)
        val replaced = when {
            before == null -> {
                requireNotNull(after) { "A row that is not there has nothing to replace it by." }
                statement(scope.type, { it.insert }) { insert ->
                    insert.setString(insert.setKey(1, scope, digest), after)
                    insert.executeUpdate()
                }
            }
            after == null -> statement(scope.type, { it.delete }) { delete ->
                delete.setString(delete.setKey(1, scope, digest), before)
                delete.executeUpdate()
            }
            else -> statement(scope.type, { it.update }) { update ->
                update.setString(1, after)
                update.setString(update.setKey(2, scope, digest), before)
                update.executeUpdate()
            }
        }
        return replaced == 1
    }

    /** Runs [block] with the statement [sql] of [type]'s table. */
    private suspend fun <T> statement(
        type: AggregateType,
        sql: (PostgresReservationTables) -> String,
        block: (PreparedStatement) -> T,
    ): T = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            val tables = tablesOf(connection, type)
            try {
                connection.prepareStatement(sql(tables)).use(block)
            } catch (failure: SQLException) {
                throw if (failure.sqlState == UNDEFINED_COLUMN) unexpectedLayout(tables, failure) else failure
            }
        }
    }

    private companion object {
        const val UNDEFINED_COLUMN = "42703"

        /** A table whose schema does not match this format: it lacks the `reservation` column. */
        fun unexpectedLayout(tables: PostgresReservationTables, cause: SQLException) = IllegalStateException(
            "The table ${tables.name} does not match the reservation format: column `reservation` is missing.",
            cause,
        )

        /** Sets the key's three columns from [index]; the index after them. */
        fun PreparedStatement.setKey(index: Int, scope: ReservationScope, digest: String): Int {
            setString(index, scope.tenantId)
            setString(index + 1, scope.namespace)
            setString(index + 2, digest)
            return index + 3
        }
    }
}
