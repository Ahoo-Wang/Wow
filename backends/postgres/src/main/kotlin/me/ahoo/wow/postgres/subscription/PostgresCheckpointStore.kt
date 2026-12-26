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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresSchema
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.inTransaction
import me.ahoo.wow.postgres.jdbc
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The [CheckpointStore] on PostgreSQL: one row per (service, group, incarnation, subscription, partition) in
 * `wow_checkpoint`, each part of the group a column of its own.
 *
 * A save moves a row only when the new position is higher, so concurrent saves leave the highest and a lower one
 * changes nothing ([saveAll]). First checkpoints are inserted all or none, by one statement ([begin]). JDBC calls run
 * on [dispatcher], virtual threads by default.
 */
@InternalWowApi
class PostgresCheckpointStore(
    private val dataSource: DataSource,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** How the table is managed: created when missing by default. */
    private val ddl: Ddl = Ddl.AUTO,
) : CheckpointStore {
    /** Claims the table's format ([PostgresFormat]) and creates it when missing. */
    fun createSchema() {
        dataSource.autoCommitted { connection ->
            PostgresFormat.schema(connection, ddl, listOf(TABLE to FORMAT), DDL)
        }
    }

    override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
        dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                connection.prepareStatement(LOAD_CHECKPOINT).use { query ->
                    bind(query, 1, group)
                    query.setString(4, subscription)
                    query.setInt(5, partition)
                    query.executeQuery().use { rows ->
                        if (rows.next()) {
                            Checkpoint.of(
                                subscription,
                                partition,
                                rows.getLong(1),
                                rows.getInt(2).takeUnless { rows.wasNull() },
                            )
                        } else {
                            null
                        }
                    }
                }
            }
        }

    override suspend fun list(group: CheckpointGroup): List<Checkpoint> = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            connection.prepareStatement(LIST).use { query ->
                bind(query, 1, group)
                query.executeQuery().use(::checkpointsOf)
            }
        }
    }

    /** One read of the key's prefix (group, subscription), the primary key's leading columns. */
    override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            connection.prepareStatement(LIST_OF).use { query ->
                bind(query, 1, group)
                query.setString(4, subscription)
                query.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                Checkpoint.of(
                                    subscription,
                                    rows.getInt(1),
                                    rows.getLong(2),
                                    rows.getInt(3).takeUnless { rows.wasNull() },
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    /** One read of the key's prefix (service, group), the primary key's leading columns. */
    override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            connection.prepareStatement(LIST_BY_INCARNATION).use { query ->
                query.setString(1, group.service)
                query.setString(2, group.name)
                query.executeQuery().use { rows ->
                    buildMap<String, MutableList<Checkpoint>> {
                        while (rows.next()) getOrPut(rows.getString(5)) { mutableListOf() }.add(checkpointOf(rows))
                    }
                }
            }
        }
    }

    override suspend fun services(group: String): Set<String> = dispatcher.jdbc {
        dataSource.autoCommitted { connection ->
            connection.prepareStatement(SERVICES).use { query ->
                query.setString(1, group)
                query.executeQuery().use { rows ->
                    buildSet {
                        while (rows.next()) add(rows.getString(1))
                    }
                }
            }
        }
    }

    /**
     * One transaction and one commit, one WAL flush, whatever the rows. A key saved twice keeps its furthest position,
     * as one statement may touch a row once.
     *
     * Two statements, each over the batch as three arrays in key order, no `ON CONFLICT DO UPDATE`:
     * 1. [ADD] inserts the rows not there yet (a subscription's first save in a partition), `ON CONFLICT DO
     *    NOTHING`: a row that exists is left as it is, unlocked, and nothing is written for it.
     * 2. [MOVE] moves every row that is behind with one plain update, its guard [Checkpoint.advance]'s: it locks and
     *    writes the rows it moves and no other, a row the guard refuses neither.
     *
     * So the common save, every row there and behind, writes each row once, a HOT update, with no lock record.
     * `ON CONFLICT DO UPDATE` locks each conflicting row and writes that lock to the WAL (41% of a checkpoint row's WAL
     * on a busy node), a row its guard refuses too.
     *
     * Each statement locks only the rows it writes: [ADD] the rows it inserts, in key order (its select is ordered);
     * [MOVE] the rows it moves, never one the guard refuses, in the order of its plan's outer side: the arrays, in
     * key order, for a custom plan of a large batch; the group's rows, in the table's order, for a small batch or a
     * generic plan, which a pooled connection reaches within a few saves. So two saves of one group that each move
     * rows the other moves too (an owner's last save beside its successor's in a hand-over, a zombie owner's) may
     * lock them in opposite orders and deadlock; a save that is not moving rows another moves never can. The one
     * PostgreSQL picks as the victim (`40P01`) has had its transaction rolled back, and saves the batch again after a
     * backoff ([DEADLOCK_BACKOFF_MILLIS], doubling), at most [DEADLOCK_ATTEMPTS] times in all: the other save has gone
     * on and, its statements taking milliseconds, ended meanwhile, so the next attempt does not meet it. A save still
     * failing then throws, as any failure: the runtime saves the batch again on its next tick, and a stop saves what
     * it can and reports the failure. A row another save inserted between the two statements is moved by [MOVE] if
     * this save is ahead, its guard checked on the latest version, and left if not.
     *
     * A failed batch commits none of it, and the caller saves it again, as it saves any batch that failed: each
     * statement only moves a position forward.
     */
    override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
        saveAllWhile(group, checkpoints) { true }
    }

    /**
     * [saveAll] while [holds], asked first in the transaction of each attempt; when it does not, nothing is written,
     * and it returns false.
     */
    internal suspend fun saveAllWhile(
        group: CheckpointGroup,
        checkpoints: List<Checkpoint>,
        holds: (Connection) -> Boolean,
    ): Boolean {
        if (checkpoints.isEmpty()) {
            return true
        }
        return dispatcher.jdbc {
            var attempt = 1
            var saved: Boolean? = null
            while (saved == null) {
                try {
                    saved = dataSource.autoCommitted { connection ->
                        inTransaction(connection) { bound ->
                            holds(bound).also { if (it) saveBatch(bound, group, checkpoints) }
                        }
                    }
                } catch (failure: SQLException) {
                    // The deadlock's victim: rolled back whole, saved again; any other failure is the caller's.
                    if (failure.sqlState != PostgresSchema.DEADLOCK_DETECTED || attempt >= DEADLOCK_ATTEMPTS) {
                        throw failure
                    }
                    Thread.sleep(DEADLOCK_BACKOFF_MILLIS shl (attempt - 1))
                    attempt++
                }
            }
            saved
        }
    }

    private fun saveBatch(connection: Connection, group: CheckpointGroup, checkpoints: List<Checkpoint>) {
        val rows = checkpoints.groupBy { it.subscription to it.partition }.values
            .map { same -> same.reduce { acc, next -> Checkpoint.advance(acc, next) ?: acc } }
            .sortedWith(compareBy({ it.subscription }, { it.partition }))
        execute(connection, ADD, group, rows)
        execute(connection, MOVE, group, rows)
    }

    /**
     * One autocommitted statement, [BEGIN]: it inserts the rows not there yet, all or none, and answers them with those
     * that stood before. A row that stands is neither locked nor written, and the rows inserted are locked in the order
     * [saveAll] inserts its own in ([ADD]), so neither can deadlock with it, nor two of these with each other.
     *
     * A row another transaction inserted, and committed only after this statement took its snapshot, is one it neither
     * inserts nor sees, so its answer lacks it. The conflict has waited for that commit, so a read after it finds the
     * row ([STANDING]): the one case that takes a second statement.
     */
    override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
        val first = Checkpoint.inKeyOrder(checkpoints)
        if (first.isEmpty()) {
            return emptyList()
        }
        return dispatcher.jdbc {
            dataSource.autoCommitted { connection ->
                val found = query(connection, BEGIN, group, first)
                if (found.size < first.size) query(connection, STANDING, group, first) else found
            }
        }
    }

    /** Runs [sql], [ADD] or [MOVE], over [rows] and [group] ([bindBatch]). */
    private fun execute(connection: Connection, sql: String, group: CheckpointGroup, rows: List<Checkpoint>) {
        connection.prepareStatement(sql).use { statement ->
            bindBatch(connection, statement, group, rows)
            statement.executeUpdate()
        }
    }

    /** The checkpoints [sql], [BEGIN] or [STANDING], answers over [rows] and [group] ([bindBatch]). */
    private fun query(
        connection: Connection,
        sql: String,
        group: CheckpointGroup,
        rows: List<Checkpoint>,
    ): List<Checkpoint> = connection.prepareStatement(sql).use { statement ->
        bindBatch(connection, statement, group, rows)
        statement.executeQuery().use(::checkpointsOf)
    }

    /** Binds [rows], in key order, as four arrays, then [group]. */
    private fun bindBatch(
        connection: Connection,
        statement: PreparedStatement,
        group: CheckpointGroup,
        rows: List<Checkpoint>,
    ) {
        statement.setArray(1, connection.createArrayOf("text", rows.map { it.subscription }.toTypedArray()))
        statement.setArray(2, connection.createArrayOf("integer", rows.map { it.partition }.toTypedArray()))
        statement.setArray(3, connection.createArrayOf("bigint", rows.map { it.position }.toTypedArray()))
        statement.setArray(4, connection.createArrayOf("integer", rows.map { it.leaderEpoch }.toTypedArray()))
        bind(statement, 5, group)
    }

    private fun checkpointsOf(rows: ResultSet): List<Checkpoint> =
        buildList { while (rows.next()) add(checkpointOf(rows)) }

    /** The checkpoint of [row]: its subscription, partition, position and leader epoch, the first four columns. */
    private fun checkpointOf(row: ResultSet): Checkpoint = Checkpoint.of(
        row.getString(1),
        row.getInt(2),
        row.getLong(3),
        row.getInt(4).takeUnless { row.wasNull() },
    )

    internal companion object {
        const val TABLE = "wow_checkpoint"

        /** The layout version of the table: its key compares by code point (`COLLATE "C"`). */
        const val FORMAT = 1

        /** The key's columns. */
        private const val KEY_COLUMNS = "service, lease_group, incarnation, subscription, partition"

        /** Where the group's three columns equal the next three parameters. */
        private const val OF_GROUP = "service = ? AND lease_group = ? AND incarnation = ?"

        val DDL = listOf(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                service text COLLATE "C" NOT NULL,
                lease_group text COLLATE "C" NOT NULL,
                incarnation text COLLATE "C" NOT NULL,
                subscription text COLLATE "C" NOT NULL,
                partition integer NOT NULL,
                position bigint NOT NULL,
                leader_epoch integer,
                CONSTRAINT "${TABLE}__pkey" PRIMARY KEY ($KEY_COLUMNS)
            )
            """.trimIndent(),
        )

        const val LOAD_CHECKPOINT =
            "SELECT position, leader_epoch FROM $TABLE WHERE $OF_GROUP AND subscription = ? AND partition = ?"

        const val LIST = "SELECT subscription, partition, position, leader_epoch FROM $TABLE WHERE $OF_GROUP"

        const val LIST_OF = "SELECT partition, position, leader_epoch FROM $TABLE WHERE $OF_GROUP AND subscription = ?"

        /** Every checkpoint of a lease group, with the incarnation it is kept under ([listByIncarnation]). */
        const val LIST_BY_INCARNATION = "SELECT subscription, partition, position, leader_epoch, incarnation " +
            "FROM $TABLE WHERE service = ? AND lease_group = ?"

        /** Every service holding at least one checkpoint under a lease group's name ([services], #10697). */
        const val SERVICES = "SELECT DISTINCT service FROM $TABLE WHERE lease_group = ?"

        /** Binds [group]'s three columns, in key order, from parameter [first] on. */
        fun bind(statement: PreparedStatement, first: Int, group: CheckpointGroup) {
            statement.setString(first, group.group.service)
            statement.setString(first + 1, group.group.name)
            statement.setString(first + 2, group.incarnation)
        }

        /** The attempts of a batch that a deadlock makes the victim of: the first and two more. */
        const val DEADLOCK_ATTEMPTS = 3

        /** The wait before a deadlock's victim saves its batch again, doubling each time: 100 ms, then 200 ms. */
        const val DEADLOCK_BACKOFF_MILLIS = 100L

        /**
         * Inserts the rows of a batch not there yet, the batch given as three arrays in key order and its group's three
         * columns. The rows its snapshot holds are filtered out first, by one read of the group's rows, so a save whose
         * rows all exist inserts nothing and checks no conflict; a row another save inserted meanwhile conflicts, and
         * is left as it is.
         */
        val ADD = """
            INSERT INTO $TABLE ($KEY_COLUMNS, position, leader_epoch)
            SELECT g.service, g.lease_group, g.incarnation, v.subscription, v.partition, v.position, v.leader_epoch
            FROM unnest(?::text[], ?::integer[], ?::bigint[], ?::integer[]) AS v(subscription, partition, position, leader_epoch),
                (SELECT ?::text AS service, ?::text AS lease_group, ?::text AS incarnation) AS g
            WHERE NOT EXISTS (
                SELECT 1 FROM $TABLE AS c
                WHERE c.service = g.service AND c.lease_group = g.lease_group AND c.incarnation = g.incarnation
                    AND c.subscription = v.subscription AND c.partition = v.partition
            )
            ORDER BY v.subscription, v.partition
            ON CONFLICT ($KEY_COLUMNS) DO NOTHING
        """.trimIndent()

        /**
         * Moves the rows of a batch that advance without regressing leader epoch, the batch given as four arrays in key
         * order and its group's three columns: a plain update, which locks the rows it moves and no other.
         */
        val MOVE = """
            UPDATE $TABLE AS c SET
                position = v.position,
                leader_epoch = CASE WHEN c.position < v.position
                    THEN v.leader_epoch
                    ELSE COALESCE(v.leader_epoch, c.leader_epoch) END
            FROM unnest(?::text[], ?::integer[], ?::bigint[], ?::integer[]) AS v(subscription, partition, position, leader_epoch)
            WHERE c.service = ? AND c.lease_group = ? AND c.incarnation = ?
                AND c.subscription = v.subscription AND c.partition = v.partition
                AND (c.leader_epoch IS NULL OR v.leader_epoch IS NULL OR v.leader_epoch >= c.leader_epoch)
                AND (c.position < v.position OR (c.position = v.position AND v.leader_epoch IS NOT NULL
                    AND (c.leader_epoch IS NULL OR c.leader_epoch < v.leader_epoch)))
        """.trimIndent()

        /** The rows of a batch, given as four arrays in key order and its group's three columns, as the table `v`. */
        private val BATCH = """
            v AS (
                SELECT g.service, g.lease_group, g.incarnation, u.subscription, u.partition, u.position, u.leader_epoch
                FROM unnest(?::text[], ?::integer[], ?::bigint[], ?::integer[])
                        AS u(subscription, partition, position, leader_epoch),
                    (SELECT ?::text AS service, ?::text AS lease_group, ?::text AS incarnation) AS g
            )
        """.trimIndent()

        /** Where the row `c` has the key of the row `v` of [BATCH]. */
        private const val SAME_KEY = "c.service = v.service AND c.lease_group = v.lease_group " +
            "AND c.incarnation = v.incarnation AND c.subscription = v.subscription AND c.partition = v.partition"

        /** The rows of the table that stand under a key of [BATCH], as the statement's snapshot holds them. */
        private const val STANDING_ROWS = "SELECT c.subscription, c.partition, c.position, c.leader_epoch " +
            "FROM v JOIN $TABLE AS c ON $SAME_KEY"

        /**
         * Inserts the rows of [BATCH] not there yet, in key order as [ADD] does, and answers them with those its
         * snapshot holds ([begin]). The two do not overlap: what it inserts is not in its own snapshot.
         */
        val BEGIN = """
            WITH $BATCH, ins AS (
                INSERT INTO $TABLE ($KEY_COLUMNS, position, leader_epoch)
                SELECT $KEY_COLUMNS, position, leader_epoch FROM v
                WHERE NOT EXISTS (SELECT 1 FROM $TABLE AS c WHERE $SAME_KEY)
                ORDER BY v.subscription, v.partition
                ON CONFLICT ($KEY_COLUMNS) DO NOTHING
                RETURNING subscription, partition, position, leader_epoch
            )
            SELECT subscription, partition, position, leader_epoch FROM ins
            UNION ALL
            $STANDING_ROWS
        """.trimIndent()

        /** The rows that stand under the keys of [BATCH] now ([begin]). */
        val STANDING = "WITH $BATCH $STANDING_ROWS"
    }
}
