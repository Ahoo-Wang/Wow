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

package me.ahoo.wow.postgres.subscription

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * The crash-life of the database: the time between two crashes, named by the one row of the `UNLOGGED` table
 * [TABLE]. PostgreSQL empties an unlogged table whenever it recovers from a crash, and that is when it may lose the
 * snapshots a covered context commits without waiting for their flush
 * ([me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore.saveAll]): so a row still there says that nothing was lost
 * since it was read, and one gone, or another, that something may have been (#10968).
 *
 * - Whatever makes PostgreSQL recover ends the life: the server or its machine killed, and one backend killed, after
 *   which the postmaster starts every other again without a restart of its own (`pg_postmaster_start_time()` stays). So
 *   does a standby promoted, or a base backup restored: neither holds the contents of an unlogged table.
 * - A clean shutdown keeps the row, as it keeps the snapshots: it flushes both.
 * - The table's definition and its record in `wow_format` are logged as any table's: a crash takes the row alone.
 *
 * The name of a life is a random UUID, made by the first node that asks for one in it ([life]); it is compared, never
 * ordered or shown.
 *
 * Only a store that covers a context's snapshots needs the table ([createSchema]).
 */
internal class PostgresDatabaseLife(
    private val dataSource: DataSource,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the table is managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
) {
    /**
     * Claims the table's format ([PostgresFormat]) and creates it when missing; then, whatever [ddl] says, refuses a
     * table that could not tell a crash: a logged one keeps its row, and the lost snapshots would pass unseen. So
     * does it one that is missing or not the role's to read and write, before the first partition starts on it.
     */
    fun createSchema() {
        dataSource.autoCommitted { connection ->
            PostgresFormat.schema(connection, ddl, listOf(TABLE to FORMAT), listOf(DDL))
            checkUsable(connection)
        }
    }

    private fun checkUsable(connection: Connection) {
        connection.prepareStatement(USABLE).use { query ->
            query.executeQuery().use { rows ->
                check(rows.next()) { "$TABLE does not exist: $NEEDED Create it:\n$DDL" }
                check(rows.getBoolean(1)) {
                    "$TABLE is not an UNLOGGED table: its row would outlive a crash. $NEEDED Make it one: " +
                        "ALTER TABLE $TABLE SET UNLOGGED"
                }
                check(rows.getBoolean(2)) {
                    "The store's role may not read and write $TABLE: $NEEDED Grant it: " +
                        "GRANT SELECT, INSERT ON $TABLE TO <role>"
                }
            }
        }
    }

    /**
     * The current life, named now when it has no name yet. Of nodes that name it at once one does, and each reads that
     * name.
     */
    suspend fun life(): String = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            current(connection) ?: run {
                connection.prepareStatement(BEGIN).use { begin ->
                    begin.setString(1, UUID.randomUUID().toString())
                    begin.executeUpdate()
                }
                checkNotNull(current(connection)) { "The row of $TABLE went as it was written: PostgreSQL crashed." }
            }
        }
    }

    /**
     * Whether [life] is the current one. Read in the transaction that then writes, it holds until that commits: a
     * crash in between ends the transaction too.
     */
    fun isCurrent(connection: Connection, life: String): Boolean = current(connection) == life

    private fun current(connection: Connection): String? = connection.prepareStatement(CURRENT).use { query ->
        query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
    }

    internal companion object {
        const val TABLE = "wow_database_life"

        /** The layout version of the table. */
        const val FORMAT = 1

        val DDL = """
            CREATE UNLOGGED TABLE IF NOT EXISTS $TABLE (
                id integer NOT NULL,
                life text COLLATE "C" NOT NULL,
                CONSTRAINT "${TABLE}__pkey" PRIMARY KEY (id),
                CONSTRAINT "${TABLE}__one" CHECK (id = 1)
            )
        """.trimIndent()

        private const val NEEDED = "by it a node sees that PostgreSQL crashed, and writes the snapshots lost again."

        /** Whether the table statements find by its name is an unlogged one, and the role's to read and insert into. */
        private const val USABLE = "SELECT c.relkind = 'r' AND c.relpersistence = 'u', " +
            "has_table_privilege(c.oid, 'SELECT') AND has_table_privilege(c.oid, 'INSERT') " +
            "FROM pg_class c WHERE c.oid = to_regclass('$TABLE')"

        private const val CURRENT = "SELECT life FROM $TABLE WHERE id = 1"

        /** Names a life that has no name yet; the first name stands. */
        private const val BEGIN = "INSERT INTO $TABLE (id, life) VALUES (1, ?) ON CONFLICT (id) DO NOTHING"
    }
}
