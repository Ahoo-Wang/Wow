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

import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.postgres.PostgresTimeouts
import me.ahoo.wow.postgres.inReadTransaction
import me.ahoo.wow.postgres.inTransaction
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.postgres.jdbcRead
import me.ahoo.wow.postgres.runCleanup
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotRetraction
import me.ahoo.wow.spi.snapshot.SnapshotTag
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The part of a [PostgresSnapshotStore]'s rebuild control plane that finds the rows no longer to be served and moves
 * them back: [retract], [committedAfter] and [outdated], with their statements. The two reads make sure of no table:
 * one that is missing, or recorded removed, holds nothing.
 */
internal class PostgresSnapshotRebuilds(
    private val dataSource: DataSource,
    private val context: String,
    private val dispatcher: CoroutineDispatcher,
    private val removed: PostgresRemovedTables,
) {
    /** [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.retract] as one autocommitted statement, guarded by the tag. */
    suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
        require(ref.type.context == context) { "$ref is not in context $context." }
        if (!SnapshotRetraction.admits(ref, before, snapshot)) return false
        return dispatcher.jdbc {
            removed.unless(ref.type.name, false) { connection, tables ->
                if (snapshot == null) {
                    connection.prepareStatement(deleteOf(tables.snapshot)).use { delete ->
                        PostgresSnapshotBindings.bindTag(delete, 1, ref, before)
                        delete.executeUpdate() == 1
                    }
                } else {
                    connection.prepareStatement(retractOf(tables.snapshot)).use { update ->
                        bindRetract(update, snapshot, before)
                        update.executeUpdate() == 1
                    }
                }
            }
        }
    }

    /**
     * [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.committedAfter] in the steps of [PendingSnapshots.scanRefs]: no
     * index holds the commit times, so each step reads the next keys along the primary key, a transaction of its own on
     * a connection of its own.
     */
    suspend fun committedAfter(
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> {
        require(type.context == context) { "$type is not in context $context." }
        require(limit >= 1) { "A page holds at least one ref." }
        if (type.name in removed) return emptyList()
        val tables = PostgresSnapshotTables(context, type.name)
        return PendingSnapshots.scanRefs(after, limit) { last, keys ->
            dispatcher.jdbcRead { committedStep(tables, type, commitTime, last, keys) }
        }
    }

    /** One step of [committedAfter]: the next [keys] keys after [after]; null when there is no table to read. */
    private fun committedStep(
        tables: PostgresSnapshotTables,
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        keys: Int,
    ): List<PendingSnapshots.RefKey>? = dataSource.connection.use { connection ->
        try {
            inTransaction(connection, readOnly = true) { bound ->
                if (readable(bound, tables, type.name)) {
                    bound.createStatement().use { it.execute(PostgresSnapshotTables.KEY_ORDER_ONLY) }
                    committedKeys(bound, tables.snapshot, type, commitTime, after, keys)
                } else {
                    null
                }
            }
        } catch (failure: SQLException) {
            // Dropped since this step looked for it.
            if (failure.sqlState == UNDEFINED_TABLE) null else throw failure
        }
    }

    private fun committedKeys(
        connection: Connection,
        table: String,
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        keys: Int,
    ): List<PendingSnapshots.RefKey> =
        connection.prepareStatement(committedOf(table, first = after == null)).use { query ->
            query.setLong(1, commitTime)
            if (after == null) {
                query.setInt(2, keys)
            } else {
                query.setString(2, after.tenantId)
                query.setString(3, after.id)
                query.setInt(4, keys)
            }
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val ref = type.ref(rows.getString(1), rows.getString(2))
                        add(PendingSnapshots.RefKey(ref, listed = rows.getBoolean(3)))
                    }
                }
            }
        }

    /** [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.outdated], a scan that ends at the first row it finds. */
    suspend fun outdated(type: AggregateType, fingerprint: String): Boolean = dispatcher.jdbcRead {
        require(type.context == context) { "$type is not in context $context." }
        require(fingerprint.isNotBlank() && SnapshotRecord.WITHOUT !in fingerprint) {
            "A schema fingerprint is non-blank and carries no '${SnapshotRecord.WITHOUT}' suffix."
        }
        if (type.name in removed) {
            return@jdbcRead false
        }
        dataSource.connection.use { connection ->
            withOutdatedTimeout(connection) {
                try {
                    inReadTransaction(connection, statementMillis = OUTDATED_SERVER_TIMEOUT_MS) { bound ->
                        val tables = PostgresSnapshotTables(context, type.name)
                        if (!readable(bound, tables, type.name)) {
                            return@inReadTransaction false
                        }
                        bound.prepareStatement(tables.outdated).use { query ->
                            query.setString(1, fingerprint)
                            query.executeQuery().use { rows -> rows.next() }
                        }
                    }
                } catch (failure: SQLException) {
                    if (failure.sqlState == UNDEFINED_TABLE) false else throw failure
                }
            }
        }
    }

    /**
     * Whether there is a table to read on [connection], asked read only: [tables] is there and its record, if it has
     * one, does not say removed. A record that does is remembered ([PostgresRemovedTables.found]).
     */
    private fun readable(connection: Connection, tables: PostgresSnapshotTables, aggregateName: String): Boolean {
        if (PostgresFormat.finds(connection, PostgresSnapshotTables.TABLES) &&
            tables.recorded(connection)?.removed == true
        ) {
            removed.found(aggregateName)
            return false
        }
        return PostgresFormat.finds(connection, tables.snapshot)
    }

    /**
     * Gives [outdated] a bounded 2-minute client network timeout (matching `ReadFreshnessSampler.DEFAULT_SHAPE_READ_TIMEOUT`)
     * so a large healthy table is not cut short by the 30 s `operation-timeout`, restoring the connection's original
     * timeout on exit.
     */
    private inline fun <T> withOutdatedTimeout(connection: Connection, block: () -> T): T {
        val original = connection.networkTimeout
        connection.setNetworkTimeout(PostgresTimeouts.DIRECT, OUTDATED_CLIENT_TIMEOUT_MS)
        var primary: Throwable? = null
        try {
            return block()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            runCleanup(primary) { connection.setNetworkTimeout(PostgresTimeouts.DIRECT, original) }
        }
    }

    internal companion object {
        private const val OUTDATED_CLIENT_TIMEOUT_MS = 120_000
        private const val OUTDATED_SERVER_TIMEOUT_MS = 115_000L

        /** The row a [SnapshotTag] names, bound by [PostgresSnapshotBindings.bindTag]: a retract's mark is never null. */
        private const val TAGGED = "WHERE tenant_id = ? AND aggregate_id = ? AND version = ? AND claim_epoch = ? " +
            "AND schema_fingerprint = ? AND stale_version = ?"

        /**
         * The tag-guarded write of an older snapshot over a row of [table] marked stale, its mark set to the older
         * version.
         */
        fun retractOf(table: String): String = """
            UPDATE $table SET version = ?, schema_fingerprint = ?, state = ?::jsonb, owner_id = ?, space_id = ?,
                deleted = ?, first_event_time = ?, last_event_time = ?, access = ?::jsonb, operator = ?::jsonb,
                first_operator = ?::jsonb, schedules = ?::jsonb, state_revision = ?, claim_epoch = ?,
                append_id = ?, stale_version = ?
            $TAGGED AND ? < version AND claim_epoch <= ?
        """.trimIndent()

        /** The tag-guarded delete of a row of [table] marked stale. */
        fun deleteOf(table: String): String = "DELETE FROM $table $TAGGED"

        /**
         * The next keys of [table], the [first] or those after one, in key order, each with whether its snapshot's last
         * commit is after a time.
         */
        fun committedOf(table: String, first: Boolean): String {
            val from = if (first) "" else "WHERE (tenant_id, aggregate_id) > (?, ?) "
            return "SELECT tenant_id, aggregate_id, (last_event_time > ?) FROM $table " +
                "${from}ORDER BY tenant_id, aggregate_id LIMIT ?"
        }

        /** Sets the parameters of [retractOf] for [snapshot] against [before]. */
        private fun bindRetract(update: PreparedStatement, snapshot: SnapshotRecord, before: SnapshotTag) {
            val columns = PostgresSnapshotBindings.bindColumns(update, snapshot)
            update.setInt(columns + 1, snapshot.version)
            val tagged = PostgresSnapshotBindings.bindTag(update, columns + 2, snapshot.ref, before)
            update.setInt(tagged + 1, snapshot.version)
            update.setInt(tagged + 2, snapshot.epoch)
        }
    }
}
