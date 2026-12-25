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
     * [type]'s refusal, when the store cannot take it: [PostgresLogCatalog.tableOf]'s or
     * [PostgresLogCatalog.requireKeys]'s [IllegalStateException], or a privilege the store's account lacks to make sure
     * of the table (`42501`: its schema's CREATE, the format table's, the catalogs' reads), naming the table and what
     * PostgreSQL refused. Before a statement of the chunk, nothing of the type's streams was sent. Without [grants]
     * (the re-check after a `42P01` once a statement of the chunk may have committed some), a `42501` — direct or
     * wrapped by `ensureRecord` — is thrown, never a refusal. Without [refuse] (a type that already ran in an earlier
     * partition of the chunk), every refusal of [type] is thrown so already-committed streams stay unknown (#8202).
     */
    fun refusalOf(
        connection: Connection,
        type: AggregateType,
        grants: Boolean = true,
        refuse: Boolean = true,
    ): IllegalStateException? {
        if (!refuse) {
            catalog.requireKeys(connection, catalog.tableOf(connection, type))
            return null
        }
        return ensureRefusal(connection, type, grants)
    }

    private fun ensureRefusal(connection: Connection, type: AggregateType, grants: Boolean): IllegalStateException? =
        try {
            catalog.requireKeys(connection, catalog.tableOf(connection, type))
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
        var firstType: AggregateType? = null
        var seen: HashSet<AggregateType>? = null
        for (i in group.indices) {
            val type = group[i].stream.ref.type
            if (type == firstType) continue
            if (firstType == null) {
                firstType = type
            } else {
                val set = seen ?: HashSet<AggregateType>(4).also {
                    it.add(firstType)
                    seen = it
                }
                if (!set.add(type)) continue
            }
            if (type !in refusals) {
                refusalOf(connection, type, grants, refuse = type !in unrefusable)?.let { refusals[type] = it }
            }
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
            UNDEFINED_TABLE -> refuseMissing(connection, group, pending, refusals, rounds)
            INSUFFICIENT_PRIVILEGE -> !rounds.ran && refuseUngranted(connection, pending, refusals)
            else -> false
        }
    }

    private fun refuseMissing(
        connection: Connection,
        group: List<Append>,
        pending: List<AggregateType>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
        rounds: Rounds,
    ): Boolean {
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
            val remaining = pending.filter { it !in refusals }
            val tablesMissing = remaining.count { type ->
                missingRefusal(connection, type)?.also { refusals[type] = it } != null
            }
            val countersMissing = if (remaining.size > tablesMissing) {
                countersMissingRefusal(connection)?.let { refusal ->
                    remaining.filter { it !in refusals }.onEach { refusals[it] = refusal }.size
                } ?: 0
            } else {
                0
            }
            tablesMissing + countersMissing
        }
        return first || missing > 0
    }

    private fun refuseUngranted(
        connection: Connection,
        pending: List<AggregateType>,
        refusals: MutableMap<AggregateType, IllegalStateException>,
    ): Boolean {
        val tablesUngranted = pending.count { type ->
            ungrantedTableRefusal(connection, type)?.also { refusals[type] = it } != null
        }
        if (tablesUngranted > 0) return true
        val countersRefusal = countersUngrantedRefusal(connection) ?: return false
        pending.forEach { refusals[it] = countersRefusal }
        return true
    }

    /**
     * After a statement that met no table (`42P01`), which ran nothing, and once the table was made sure of again: the
     * refusal of [type] when its table still does not exist, as under `ddl: none`, which makes none. Null when it
     * exists, or when the read fails: the failure is then answered as before.
     */
    fun missingRefusal(connection: Connection, type: AggregateType): IllegalStateException? {
        val table = tables.aggregate(type.name)
        return missingTableOrRefusal(connection, table.log) {
            "The log table ${table.base} of the aggregate ${type.name} in ${type.context} does not exist, and the " +
                "store did not create it: PostgreSQL refused the append, which wrote nothing. Create the table " +
                "first, or open the log under ddl auto."
        }
    }

    /**
     * After a statement that met no table (`42P01`), which ran nothing: the refusal when the context's partition
     * counters table itself does not exist, since every append of the context updates it and the store never recreates
     * it under a running log (#8088, #8760). Null when it exists, or when the read fails: the failure is then answered
     * as before.
     */
    fun countersMissingRefusal(connection: Connection): IllegalStateException? =
        missingTableOrRefusal(connection, tables.partitions) {
            "The partition counters table ${tables.partitionsBase} of ${tables.context} does not exist: " +
                "PostgreSQL refused the append, which wrote nothing. Restore ${tables.partitionsBase} with its " +
                "log tables."
        }

    private fun missingTableOrRefusal(
        connection: Connection,
        relation: String,
        message: () -> String,
    ): IllegalStateException? {
        val exists = try {
            PostgresSchema.exists(connection, relation, PostgresSchema.Kind.TABLE)
        } catch (refused: IllegalStateException) {
            return refused
        } catch (_: SQLException) {
            return null
        }
        return if (exists) null else IllegalStateException(message())
    }

    /**
     * After a statement PostgreSQL refused for a privilege (`42501`), which ran nothing: the refusal of [type] when the
     * store's account may not insert into or read its table, or may not update or read the context's partition counters
     * table, as each append of it does (#8756). Null when it may, when the table does not exist, or when the read
     * fails: the failure is then answered as before.
     */
    fun ungrantedRefusal(connection: Connection, type: AggregateType): IllegalStateException? =
        ungrantedTableRefusal(connection, type) ?: countersUngrantedRefusal(connection)

    private fun ungrantedTableRefusal(connection: Connection, type: AggregateType): IllegalStateException? {
        val table = tables.aggregate(type.name)
        val lacking = lackingPrivileges(connection, TABLE_PRIVILEGES, table.log, "INSERT", "SELECT") ?: return null
        val privileges = lacking.joinToString(" and ")
        return IllegalStateException(
            "The store's account lacks $privileges on the log table ${table.base} of the aggregate ${type.name} in " +
                "${type.context}, which an append of it needs: PostgreSQL refused the append, which wrote nothing. " +
                "Grant $privileges on ${table.base} to the store's account."
        )
    }

    /**
     * After a statement PostgreSQL refused for a privilege (`42501`), which ran nothing: the refusal when the store's
     * account may not update or read the context's partition counters table, which every append bumps (#8756). Null
     * when it may, when the table does not exist, or when the read fails: the failure is then answered as before.
     */
    fun countersUngrantedRefusal(connection: Connection): IllegalStateException? {
        val lacking = lackingPrivileges(connection, COUNTERS_PRIVILEGES, tables.partitions, "UPDATE", "SELECT")
            ?: return null
        val privileges = lacking.joinToString(" and ")
        return IllegalStateException(
            "The store's account lacks $privileges on the partition counters table ${tables.partitionsBase} of " +
                "${tables.context}, which every append needs: PostgreSQL refused the append, which wrote nothing. " +
                "Grant $privileges on ${tables.partitionsBase} to the store's account."
        )
    }

    private fun lackingPrivileges(
        connection: Connection,
        sql: String,
        relation: String,
        first: String,
        second: String,
    ): List<String>? = try {
        connection.prepareStatement(sql).use { query ->
            query.setString(1, relation)
            query.executeQuery().use { rows ->
                if (!rows.next()) return null
                listOfNotNull(
                    first.takeUnless { rows.getBoolean(1) },
                    second.takeUnless { rows.getBoolean(2) },
                ).takeIf { it.isNotEmpty() }
            }
        }
    } catch (_: SQLException) {
        null
    }

    private companion object {
        /**
         * Whether the current account may insert into and read a table, by its quoted name, at the table's level or a
         * column's (a type is refused only when it surely lacks one); no row when no table is.
         */
        const val TABLE_PRIVILEGES =
            "SELECT has_any_column_privilege(r, 'INSERT'), has_any_column_privilege(r, 'SELECT') " +
                "FROM (SELECT to_regclass(?) AS r) t WHERE r IS NOT NULL"

        /**
         * Whether the current account may update `sequence` and read `partition` and `sequence` on the partition
         * counters table, by its quoted name; no row when no table is.
         */
        const val COUNTERS_PRIVILEGES =
            "SELECT has_column_privilege(r, 'sequence', 'UPDATE'), " +
                "has_column_privilege(r, 'partition', 'SELECT') AND has_column_privilege(r, 'sequence', 'SELECT') " +
                "FROM (SELECT to_regclass(?) AS r) t WHERE r IS NOT NULL"
    }
}
