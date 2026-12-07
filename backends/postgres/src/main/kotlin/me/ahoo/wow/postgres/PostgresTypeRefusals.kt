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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresLogAccess.Companion.INSUFFICIENT_PRIVILEGE
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.Append
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.SQLException

/**
 * The reads of a [PostgresLogAppender] and [PostgresLogGroupAppender] about a type the store cannot take as it stands:
 * before any statement of its streams ([refusalOf], [refuseIn]), and after a statement that ran nothing
 * ([missingRefusal], [ungrantedRefusal], [refusedAgain]). Each reads the store; none holds an append's state.
 */
internal class PostgresTypeRefusals(
    private val tables: PostgresEventLogTables,
    private val catalog: PostgresLogCatalog,
) {
    /**
     * [type]'s refusal, when the store cannot take it: a table that would take the counter table's name, found by the
     * name alone, else [PostgresLogCatalog.tableOf]'s [IllegalStateException], or a privilege the store's account lacks
     * to make sure of the table (`42501`: its schema's CREATE, the format table's, the catalogs' reads), naming the
     * table and what PostgreSQL refused. Before a statement of the chunk, nothing of the type's streams was sent.
     * Without [grants] (the re-check after a `42P01` once a statement of the chunk may have committed some), a `42501`
     * — direct or wrapped by `ensureRecord` — is thrown, never a refusal. Without [refuse] (a type that already ran in
     * an earlier partition of the chunk), every refusal of [type] is thrown so already-committed streams stay unknown
     * (#8202).
     */
    fun refusalOf(
        connection: Connection,
        type: AggregateType,
        grants: Boolean = true,
        refuse: Boolean = true,
    ): IllegalStateException? {
        if (!refuse) {
            tables.countersRefusal(type)?.let { throw it }
            catalog.tableOf(connection, type)
            return null
        }
        return tables.countersRefusal(type) ?: ensureRefusal(connection, type, grants)
    }

    private fun ensureRefusal(connection: Connection, type: AggregateType, grants: Boolean): IllegalStateException? =
        try {
            catalog.tableOf(connection, type)
            null
        } catch (refused: IllegalStateException) {
            if (!grants && causesOf(refused).any { it is SQLException && it.sqlState == INSUFFICIENT_PRIVILEGE }) {
                throw refused
            }
            refused
        } catch (denied: SQLException) {
            if (denied.sqlState != INSUFFICIENT_PRIVILEGE || !grants) throw denied
            IllegalStateException(
                "The store's account may not make sure of the log table ${tables.aggregate(type.name).base} of the " +
                    "aggregate ${type.name} in ${type.context} (${denied.message}): the store makes sure of a table " +
                    "before its first append. Grant the store's account that privilege, or make the table with an " +
                    "account that has it.",
                denied,
            )
        }

    /**
     * Adds to [refusals] each type of [group] whose table the store, as it now stands, cannot make sure of; a missing
     * privilege only with [grants], and a type in [unrefusable] is re-ensured without refusing it ([refusalOf]).
     */
    fun refuseIn(
        connection: Connection,
        group: List<Append>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
        grants: Boolean = true,
        unrefusable: Set<AggregateType> = emptySet(),
    ) {
        group.map { it.stream.ref.type }.distinct().filter { it !in refusals }.forEach { type ->
            refusalOf(connection, type, grants, refuse = type !in unrefusable)?.let { refusals[type] = it }
        }
    }

    /**
     * What [PostgresLogGroupAppender.appendRefusing]'s rounds so far did: made the tables sure of again, ran a partition's
     * statement, and which types already ran in an earlier partition of the chunk.
     */
    class Rounds {
        var remade = false
        var ran = false
        val ranTypes: MutableSet<AggregateType> = HashSet()
    }

    /**
     * Whether [PostgresLogGroupAppender.appendRefusing] sends [group] again after [refused], having added to [refusals] each
     * type it names that the store cannot take (see there).
     */
    fun refusedAgain(
        connection: Connection,
        group: List<Append>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
        refused: PSQLException,
        rounds: Rounds,
    ): Boolean {
        val pending = group.map { it.stream.ref.type }.distinct().filter { it !in refusals }
        return when (refused.sqlState) {
            UNDEFINED_TABLE -> {
                val first = !rounds.remade
                if (first) {
                    rounds.remade = true
                    pending.forEach { catalog.forget(it.name) }
                    // Once a partition ran, a type that already ran in one cannot be refused, and a privilege the
                    // re-check lacks (direct or wrapped) is thrown: no new refusal over committed streams (#8202).
                    refuseIn(connection, group, refusals, grants = !rounds.ran, unrefusable = rounds.ranTypes)
                }
                val missing = if (rounds.ran) {
                    0
                } else {
                    pending.filter { it !in refusals }.count { type ->
                        missingRefusal(connection, type)?.also { refusals[type] = it } != null
                    }
                }
                first || missing > 0
            }

            INSUFFICIENT_PRIVILEGE -> !rounds.ran && pending.count { type ->
                ungrantedRefusal(connection, type)?.also { refusals[type] = it } != null
            } > 0

            else -> false
        }
    }

    /**
     * After a statement that met no table (`42P01`), which ran nothing, and once the table was made sure of again: the
     * refusal of [type] when its table still does not exist, as under `ddl: none`, which makes none. Null when it
     * exists, or when the read fails: the failure is then answered as before.
     */
    fun missingRefusal(connection: Connection, type: AggregateType): IllegalStateException? {
        val table = tables.aggregate(type.name)
        val exists = try {
            PostgresSchema.exists(connection, table.log)
        } catch (_: SQLException) {
            return null
        }
        if (exists) return null
        return IllegalStateException(
            "The log table ${table.base} of the aggregate ${type.name} in ${type.context} does not exist, and the " +
                "store did not create it: PostgreSQL refused the append, which wrote nothing. Create the table " +
                "first, or open the log under ddl auto."
        )
    }

    /**
     * After a statement PostgreSQL refused for a privilege (`42501`), which ran nothing: the refusal of [type] when the
     * store's account may not insert into or read its table, as each append of it does. Null when it may, when the
     * table does not exist, or when the read fails: the failure is then answered as before.
     */
    fun ungrantedRefusal(connection: Connection, type: AggregateType): IllegalStateException? {
        val table = tables.aggregate(type.name)
        val lacking = try {
            connection.prepareStatement(TABLE_PRIVILEGES).use { query ->
                query.setString(1, table.log)
                query.executeQuery().use { rows ->
                    if (!rows.next()) return null
                    listOfNotNull(
                        "INSERT".takeUnless { rows.getBoolean(1) },
                        "SELECT".takeUnless { rows.getBoolean(2) },
                    )
                }
            }
        } catch (_: SQLException) {
            return null
        }
        if (lacking.isEmpty()) return null
        val privileges = lacking.joinToString(" and ")
        return IllegalStateException(
            "The store's account lacks $privileges on the log table ${table.base} of the aggregate ${type.name} in " +
                "${type.context}, which an append of it needs: PostgreSQL refused the append, which wrote nothing. " +
                "Grant $privileges on ${table.base} to the store's account."
        )
    }

    private companion object {
        /**
         * Whether the current account may insert into and read a table, by its quoted name, at the table's level or a
         * column's (a type is refused only when it surely lacks one); no row when no table is.
         */
        const val TABLE_PRIVILEGES =
            "SELECT has_any_column_privilege(r, 'INSERT'), has_any_column_privilege(r, 'SELECT') " +
                "FROM (SELECT to_regclass(?) AS r) t WHERE r IS NOT NULL"
    }
}
