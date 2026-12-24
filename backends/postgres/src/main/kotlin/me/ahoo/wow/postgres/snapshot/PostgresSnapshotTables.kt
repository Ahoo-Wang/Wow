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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresIdentifiers
import me.ahoo.wow.postgres.inTransaction
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.ConcurrentHashMap

/**
 * The table and statements of one aggregate type's snapshots: one table per bounded context and
 * aggregate, `wow_snapshot__<context>__<aggregate>`, so a query service can read one aggregate's table directly. Each
 * part is lower-cased with every character outside `[a-z0-9_]` as `_`, and the double underscore separates them; a
 * name longer than PostgreSQL's 63 characters is cut by [PostgresIdentifiers.limited]. The name is part of the format,
 * whose version is [FORMAT] and is recorded per table. The key leads with the tenant, so a query within
 * one tenant scans one key range. The scope is two nullable columns, the owner and the space, which the query side
 * filters on. The operator and the first operator are nullable `jsonb` objects, `{id, tenant_id,
 * acted_elsewhere}`, which the query side reads as the system fields `operator` and `firstOperator`; the schedules
 * a nullable `jsonb` object of each rule by its key, null when the aggregate keeps none. The state
 * revision is an integer; the stale version, null unless the row is marked stale, the version up to which a rebuild
 * must rewrite it.
 *
 * The record of each table's claimed state revision is a row of [TABLES], shared by the snapshot
 * tables of the database, keyed by the table's name (`COLLATE "C"`).
 *
 * A save rewrites its aggregate's row, and the table is laid out for that update to stay small: the columns a save
 * seldom changes come first and those every save changes last (`version`, `last_event_time`, `operator`, `state`).
 * PostgreSQL logs an update that stays on its page as the new row less the bytes it shares with the old one at its
 * start and end, so the unchanged columns cost the log nothing. The fixed-width ones lead, the widest first, so the
 * row needs no padding before the text columns.
 *
 * The text columns the query side compares and sorts by use the `C` collation: they order by code point, as the query
 * backend orders the state's text values, and their indexes serve that order. Two partial indexes cover the predicates
 * admission adds to every query: the tenant and the caller's owner or space, over the snapshots that
 * are not deleted.
 */
internal class PostgresSnapshotTables(context: String, aggregate: String) {
    val base: String = PostgresIdentifiers.of(PREFIX, context, aggregate)
    val snapshot = "\"$base\""

    /** The table's primary key constraint name. */
    val primaryKey: String = PostgresIdentifiers.limited(base, "pkey")

    /** The partial index of the owner scope. */
    val ownerIndex: String = PostgresIdentifiers.limited(base, "owner_ix")

    /** The partial index of the space scope. */
    val spaceIndex: String = PostgresIdentifiers.limited(base, "space_ix")

    fun ddl(): List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $snapshot (
            first_event_time bigint NOT NULL,
            state_revision integer NOT NULL DEFAULT 1,
            deleted boolean NOT NULL,
            tenant_id text COLLATE "C" NOT NULL,
            aggregate_id text COLLATE "C" NOT NULL,
            schema_fingerprint text NOT NULL,
            owner_id text COLLATE "C",
            space_id text COLLATE "C",
            first_operator jsonb,
            access jsonb NOT NULL DEFAULT '{}',
            schedules jsonb,
            stale_version integer,
            version integer NOT NULL,
            last_event_time bigint NOT NULL,
            operator jsonb,
            state jsonb NOT NULL,
            CONSTRAINT "$primaryKey" PRIMARY KEY (${KEY.joinToString()})
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS \"$ownerIndex\" ON $snapshot (${OWNER_KEYS.joinToString()}) WHERE NOT deleted",
        "CREATE INDEX IF NOT EXISTS \"$spaceIndex\" ON $snapshot (${SPACE_KEYS.joinToString()}) WHERE NOT deleted",
    ) + REGISTRY

    private fun upsert(
        guard: String,
        rows: Int = 1,
        returning: String = "version",
        source: String = "VALUES ${List(rows) { ROW }.joinToString(", ")}",
    ) = """
        INSERT INTO $snapshot AS stored (tenant_id, aggregate_id, version, schema_fingerprint, state,
            owner_id, space_id, deleted, first_event_time, last_event_time, access, operator, first_operator, schedules,
            state_revision, stale_version)
        $source
        ON CONFLICT (tenant_id, aggregate_id) DO UPDATE SET
            version = excluded.version,
            schema_fingerprint = excluded.schema_fingerprint,
            state = excluded.state,
            owner_id = excluded.owner_id,
            space_id = excluded.space_id,
            deleted = excluded.deleted,
            first_event_time = excluded.first_event_time,
            last_event_time = excluded.last_event_time,
            access = excluded.access,
            operator = excluded.operator,
            first_operator = excluded.first_operator,
            schedules = excluded.schedules,
            state_revision = excluded.state_revision,
            stale_version = CASE WHEN stored.stale_version > excluded.version THEN stored.stale_version
                ELSE excluded.stale_version END
        WHERE $guard
        RETURNING $returning
    """.trimIndent()

    /**
     * The whole version-guarded save as one autocommitted statement: insert, or on the key's conflict replace the
     * row only when the new version is higher and its state revision is not lower. PostgreSQL locks
     * the conflicting row and evaluates the guard against its latest committed version, so concurrent saves leave the
     * highest version whatever their order.
     *
     * The row's last parameter is the stale mark it is written with, its own version when the snapshot is incomplete
     * and null otherwise ([me.ahoo.wow.spi.snapshot.SnapshotRecord.incomplete]); a mark above that version stays.
     *
     * Returns the version when the row was inserted or replaced, no row when the guard refused it.
     */
    val save = upsert(SAVE_GUARD)

    /**
     * [save] of [rows] snapshots of distinct refs as one autocommitted statement, each row guarded as [save] guards
     * one; given in key order, the rows are locked in that order. Returns the key of each row inserted or replaced; a
     * refused one returns none.
     *
     * The conflict path's row lock, which PostgreSQL logs for each row it updates, is what keeps concurrent saves of
     * common rows from crossing: every row, inserted or updated, is taken in one pass in key order. It is not to be
     * optimized away. A save that updates the existing rows and inserts the others in two passes deadlocks under
     * concurrent writers of the same new aggregates, which this one never does.
     */
    fun saveRows(rows: Int): String = saves.computeIfAbsent(rows) { upsert(SAVE_GUARD, it, "tenant_id, aggregate_id") }

    /**
     * [saveRows] with one text whatever the batch's size, for batches above [PostgresBatches.ARRAYS_ABOVE] rows:
     * [ROW_PARAMETERS] array parameters, one per column, unnested in the order given (`WITH ORDINALITY`), so the rows
     * are still taken in key order.
     */
    val saveRowsArrays: String = upsert(
        SAVE_GUARD,
        returning = "tenant_id, aggregate_id",
        source = "SELECT $SAVED FROM unnest(?::text[], ?::text[], ?::integer[], ?::text[], ?::jsonb[], ?::text[], " +
            "?::text[], ?::boolean[], ?::bigint[], ?::bigint[], ?::jsonb[], ?::jsonb[], ?::jsonb[], ?::jsonb[], " +
            "?::integer[], ?::integer[]) WITH ORDINALITY AS t ($SAVED, ord) ORDER BY ord",
    )

    /** [saveRows] and [markRefusedRows] by row count, built once each: a batch is at most the writer's batch. */
    private val saves = ConcurrentHashMap<Int, String>()
    private val marks = ConcurrentHashMap<Int, String>()

    /**
     * [markRefused] of [rows] refused snapshots of distinct refs as one statement: the key, the refused version and
     * its state revision of each. It locks the rows it marks in key order first, as [saveRows] does.
     */
    fun markRefusedRows(rows: Int): String = marks.computeIfAbsent(rows, ::markRefused)

    private fun markRefused(rows: Int): String = """
        UPDATE $snapshot AS stored SET stale_version = GREATEST(COALESCE(stored.stale_version, 0), refused.version)
        FROM (
            SELECT locked.tenant_id, locked.aggregate_id, input.version FROM $snapshot AS locked
            JOIN (VALUES ${List(rows) { "(?::text, ?::text, ?::integer, ?::integer)" }.joinToString(", ")})
                AS input (tenant_id, aggregate_id, version, state_revision)
            ON locked.tenant_id = input.tenant_id AND locked.aggregate_id = input.aggregate_id
            WHERE locked.version < input.version AND locked.state_revision > input.state_revision
            ORDER BY locked.tenant_id, locked.aggregate_id
            FOR UPDATE OF locked
        ) AS refused
        WHERE stored.tenant_id = refused.tenant_id AND stored.aggregate_id = refused.aggregate_id
    """.trimIndent()

    /**
     * After a refused save: marks the row stale up to the refused version when it is of a higher state revision and a
     * lower version.
     */
    val markRefused = """
        UPDATE $snapshot SET stale_version = GREATEST(COALESCE(stale_version, 0), ?)
        WHERE tenant_id = ? AND aggregate_id = ? AND version < ? AND state_revision > ?
    """.trimIndent()

    /** The in-place write of a rebuild: over the same or a lower version, whatever the revision. */
    val rewrite = upsert("excluded.version >= stored.version")

    /** Marks a row stale up to its own version. */
    val markStale = """
        UPDATE $snapshot SET stale_version = GREATEST(COALESCE(stale_version, 0), version)
        WHERE tenant_id = ? AND aggregate_id = ?
    """.trimIndent()

    private val keys =
        "SELECT tenant_id, aggregate_id, (state_revision <> ? OR stale_version IS NOT NULL) FROM $snapshot"

    /** The table's first keys, in key order, each with whether a rebuild at a revision has to rewrite its row. */
    private val keysFirst = "$keys ORDER BY tenant_id, aggregate_id LIMIT ?"

    /** The next keys of [keysFirst], after one. */
    private val keysAfter =
        "$keys WHERE (tenant_id, aggregate_id) > (?, ?) ORDER BY tenant_id, aggregate_id LIMIT ?"

    /**
     * One step of the scan for [type]'s pending snapshots at [revision] ([PendingSnapshots.scan]) on [connection]: the
     * next [limit] keys after [after], in a transaction of its own.
     *
     * It reads them along the primary key, so no more rows than it asks for. The planner would rather read and sort the
     * whole of a table of up to some tens of thousands of rows when they do not lie in key order; every such plan sorts,
     * so the transaction rules sorting out ([KEY_ORDER_ONLY]).
     */
    fun pendingStep(
        connection: Connection,
        type: AggregateType,
        revision: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<PendingSnapshots.Key> = inTransaction(connection, readOnly = true) { bound ->
        bound.createStatement().use { it.execute(KEY_ORDER_ONLY) }
        bound.prepareStatement(if (after == null) keysFirst else keysAfter).use { query ->
            query.setInt(1, revision)
            if (after == null) {
                query.setInt(2, limit)
            } else {
                query.setString(2, after.tenantId)
                query.setString(3, after.id)
                query.setInt(4, limit)
            }
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(PendingSnapshots.Key(type.ref(rows.getString(1), rows.getString(2)), rows.getBoolean(3)))
                    }
                }
            }
        }
    }

    val load = "SELECT * FROM $snapshot WHERE tenant_id = ? AND aggregate_id = ?"

    /** [load] of several keys in one statement: the tenants and the ids as two arrays, joined on both key columns. */
    val loadAll = "SELECT stored.* FROM $snapshot AS stored " +
        "JOIN unnest(?::text[], ?::text[]) AS asked (tenant_id, aggregate_id) " +
        "ON stored.tenant_id = asked.tenant_id AND stored.aggregate_id = asked.aggregate_id"

    /**
     * Whether this table is missing under its record on [connection]: then it was removed, which its record says from
     * now on ([me.ahoo.wow.spi.snapshot.SnapshotTable.removed]). The mark lands only on the record read first, while it
     * is still at that generation and not removed, as on the other stores; when it lands nowhere, the record as it is
     * then answers: renewed in between (the renewal made the table), it stays served; marked by another node, it is
     * removed. Asked only of a store that manages its structures.
     */
    fun removedUnder(connection: Connection, store: String): Boolean {
        if (!PostgresFormat.tableExists(connection, TABLES)) return false
        val checked = recorded(connection) ?: return false
        if (checked.removed) return true
        val removed = connection.prepareStatement(markRemoved).use { update ->
            update.setString(1, base)
            update.setInt(2, checked.generation)
            update.setString(3, snapshot)
            update.executeQuery().use { it.next() }
        }
        if (!removed) return recorded(connection)?.removed == true
        logger.warn(
            "The table {} of the store {} is missing under its record in {}: the snapshots it held were removed, " +
                "and the store serves it no more.",
            base,
            store,
            TABLES,
        )
        return true
    }

    /**
     * Whether this table was removed under its record on [connection], read only, as a store that does not manage its
     * structures (`ddl: none`) asks: its record says so, or it has a record and is missing. The record is read first,
     * then the table: a first claim makes the table before it writes the record. Both are looked for as the queries
     * look, in every schema of the search path: under `none` someone else made them, in whichever schema.
     */
    fun missingUnder(connection: Connection): Boolean {
        if (!PostgresFormat.finds(connection, TABLES)) return false
        val recorded = recorded(connection) ?: return false
        return recorded.removed || !PostgresFormat.finds(connection, snapshot)
    }

    /** The table's record. */
    val table = "SELECT $RECORD FROM $TABLES WHERE structure = ?"

    /** The table's record on [connection], or null when it has none. */
    fun recorded(connection: Connection): SnapshotTable? =
        connection.prepareStatement(table).use { query ->
            query.setString(1, base)
            query.executeQuery().use { rows -> if (rows.next()) tableOf(rows) else null }
        }

    /**
     * Records the table removed while its record is at the generation read (the second parameter) and not removed, and
     * its own table is missing (the third, its quoted name); returns a row when it marked it.
     */
    private val markRemoved = """
        UPDATE $TABLES SET removed = true
        WHERE structure = ? AND generation = ? AND NOT removed
            AND NOT EXISTS (SELECT 1 FROM pg_class WHERE oid = to_regclass(?) AND relkind IN ('r', 'p'))
        RETURNING structure
    """.trimIndent()

    /**
     * A claim: records the table with who fills it, or raises its revision, or lowers it when the claim says so (the
     * fifth parameter); a change starts a rebuild, and keeps the fill recorded first. Returns the record when it was
     * written, no row otherwise.
     */
    val claim = """
        INSERT INTO $TABLES AS recorded (structure, revision, rebuilding, backfilled, fill) VALUES (?, ?, ?, false, ?)
        ON CONFLICT (structure) DO UPDATE SET revision = excluded.revision, rebuilding = true
        WHERE excluded.revision > recorded.revision OR (?::boolean AND excluded.revision < recorded.revision)
        RETURNING $RECORD
    """.trimIndent()

    /** Sets the flags given (null keeps one) while the table is claimed at a revision. */
    val mark = """
        UPDATE $TABLES SET rebuilding = COALESCE(?::boolean, rebuilding), backfilled = COALESCE(?::boolean, backfilled)
        WHERE structure = ? AND revision = ?
        RETURNING $RECORD
    """.trimIndent()

    /** Marks the table backfilled while it is claimed at a revision and a generation. */
    private val backfilledMark = """
        UPDATE $TABLES SET backfilled = true WHERE structure = ? AND revision = ? AND generation = ?
        RETURNING $RECORD
    """.trimIndent()

    /** Marks the table backfilled on [connection] while it is at [revision] and [generation]; its record, or null. */
    fun markBackfilled(connection: Connection, revision: Int, generation: Int): SnapshotTable? =
        connection.prepareStatement(backfilledMark).use { mark ->
            mark.setString(1, base)
            mark.setInt(2, revision)
            mark.setInt(3, generation)
            mark.executeQuery().use { rows -> if (rows.next()) tableOf(rows) else null }
        }

    /**
     * Resets the table's record on [connection] while its generation is below [generation] ([renew]); the record
     * written, or null when none was.
     */
    fun renewed(connection: Connection, generation: Int): SnapshotTable? =
        connection.prepareStatement(renew).use { statement ->
            statement.setString(1, WireNames.of(SnapshotFill.BACKFILL))
            statement.setInt(2, generation)
            statement.setString(3, base)
            statement.setInt(4, generation)
            statement.executeQuery().use { rows -> if (rows.next()) tableOf(rows) else null }
        }

    /**
     * A renewal: while the table's generation is below the given one (the fourth parameter), resets its record to be
     * filled again by a backfill at it, not removed; its revision and rebuilding stay. Returns the record when it was
     * written, no row otherwise.
     */
    private val renew = """
        UPDATE $TABLES SET backfilled = false, fill = ?, removed = false, generation = ?
        WHERE structure = ? AND generation < ?
        RETURNING $RECORD
    """.trimIndent()

    /**
     * Makes sure of this table before its first use on [connection], as [ddl] says; one missing under its record was
     * removed ([removedUnder]), of which it tells [removed] and which it does not create again. Answers whether there
     * is nothing left to make sure of ([schema]).
     */
    fun ensure(connection: Connection, ddl: Ddl, store: String, removed: () -> Unit): Boolean {
        if (ddl.checks) {
            // The registry first, with its columns: the check after it reads them.
            registry(connection, ddl)
            if (removedUnder(connection, store)) {
                removed()
                return true
            }
        }
        return schema(connection, ddl)
    }

    /**
     * Makes sure of the registry on [connection], as [ddl] says: before a first use reads a table's record. Under
     * `ddl: none` it makes nothing, and refuses a registry recorded in another format, wherever the search path has it.
     */
    fun registry(connection: Connection, ddl: Ddl) {
        if (ddl.checks) {
            PostgresFormat.schema(connection, ddl, listOf(TABLES to FORMAT), REGISTRY)
        } else {
            PostgresFormat.checkFound(connection, TABLES, FORMAT)
        }
    }

    /**
     * Makes sure of this table and of the registry on [connection], as [ddl] says; refuses snapshots recorded in
     * another format version ([PostgresFormat]). Answers whether their formats are checked for good
     * ([PostgresFormat.schema]).
     */
    fun schema(connection: Connection, ddl: Ddl): Boolean = PostgresFormat.schema(
        connection,
        ddl,
        // The registry of the snapshot tables has its format record too, as the log's and the timers' do: a registry
        // missing under validate is refused at start, naming it, not at its first read.
        listOf(base to FORMAT, TABLES to FORMAT),
        ddl(),
    )

    companion object {
        /** The table's key, led by the tenant: one snapshot an aggregate. */
        val KEY: List<String> = listOf("tenant_id", "aggregate_id")

        /** The columns of the owner's scope index ([ownerIndex]), led by the tenant. */
        val OWNER_KEYS: List<String> = listOf("tenant_id", "owner_id")

        /** The columns of the space's scope index ([spaceIndex]), led by the tenant. */
        val SPACE_KEYS: List<String> = listOf("tenant_id", "space_id")

        /**
         * The columns the table's own key and indexes lead with: the tenant, and the column after it. A query is
         * scoped to its tenant, so a sort by one of them reads in an index's order
         * ([me.ahoo.wow.postgres.query.PostgresSnapshotStorageAdapter]).
         */
        val INDEX_LEADS: Set<String> = listOf(KEY, OWNER_KEYS, SPACE_KEYS).flatMap { it.take(2) }.toSet()

        /** A row of [TABLES]: a table's record. */
        fun tableOf(row: ResultSet) = SnapshotTable(
            revision = row.getInt("revision"),
            rebuilding = row.getBoolean("rebuilding"),
            backfilled = row.getBoolean("backfilled"),
            fill = checkNotNull(WireNames.entryOf<SnapshotFill>(row.getString("fill"))) {
                // By its wire name; no case is added within 10.x (SnapshotFill), so one this version does not know is
                // refused, naming it.
                "A snapshot table's fill ${row.getString("fill")} is not one this version of Wow reads."
            },
            removed = row.getBoolean("removed"),
            generation = row.getInt("generation"),
        )

        /** Has the transaction read in an index's order whatever the planner's costs ([pendingStep]). */
        private const val KEY_ORDER_ONLY = "SET LOCAL enable_sort = off"

        /** The version of this layout: the registry of the tables ([TABLES]) is keyed by code point (`COLLATE "C"`). */
        const val FORMAT = 1

        /**
         * The columns a snapshot is read from ([PostgresSnapshotStore.snapshotOf]) with the SQL type each is read as:
         * the `jsonb` ones as `text`, so that a statement can union them with typed NULLs.
         */
        val READ_COLUMNS: List<Pair<String, String>> = listOf(
            "tenant_id" to "text",
            "aggregate_id" to "text",
            "version" to "integer",
            "schema_fingerprint" to "text",
            "state" to "text",
            "owner_id" to "text",
            "space_id" to "text",
            "deleted" to "boolean",
            "first_event_time" to "bigint",
            "last_event_time" to "bigint",
            "access" to "text",
            "operator" to "text",
            "first_operator" to "text",
            "schedules" to "text",
            "state_revision" to "integer",
        )

        const val PREFIX = "wow_snapshot"

        /** The parameters of one snapshot's row. */
        const val ROW_PARAMETERS = 16

        /** How many snapshots one statement saves at most: under the protocol's 65,535 parameters. */
        const val MAX_ROWS = 1_000

        private const val ROW = "(?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?)"

        /** The columns a save writes, in the order of its parameters. */
        private const val SAVED = "tenant_id, aggregate_id, version, schema_fingerprint, state, owner_id, space_id, " +
            "deleted, first_event_time, last_event_time, access, operator, first_operator, schedules, state_revision, " +
            "stale_version"

        /** A save's guard: a higher version, of the same or a higher state revision. */
        private const val SAVE_GUARD =
            "excluded.version > stored.version AND excluded.state_revision >= stored.state_revision"

        /** The records of the snapshot tables' claimed state revisions. */
        const val TABLES = "wow_snapshot_table"

        /** The registry of the snapshot tables: each table's claimed revision, its fill, and its generation. */
        val REGISTRY: List<String> = listOf(
            """
            CREATE TABLE IF NOT EXISTS $TABLES (
                structure text COLLATE "C" CONSTRAINT "${TABLES}__pkey" PRIMARY KEY,
                revision integer NOT NULL,
                rebuilding boolean NOT NULL,
                backfilled boolean NOT NULL,
                fill text NOT NULL,
                removed boolean NOT NULL DEFAULT false,
                generation integer NOT NULL DEFAULT 1
            )
            """.trimIndent(),
        )

        /** The columns of a table's record, as [tableOf] reads them. */
        private const val RECORD = "revision, rebuilding, backfilled, fill, removed, generation"
    }
}

/** The store's own: these lines moved from it, and an operator's filter names it. */
private val logger = LoggerFactory.getLogger(PostgresSnapshotStore::class.java)
