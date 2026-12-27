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
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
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
 * are not deleted. Each ends with the aggregate id, the tie-breaker every snapshot sort ends with, and orders its scope
 * column as the query side does, `NULLS FIRST` ascending: one owner's or space's snapshots in the default order, and a
 * tenant's sorted by that column, are read in the index's order, forward or backward, with no sort (#10716).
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
            claim_epoch integer NOT NULL DEFAULT 0,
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
        "CREATE INDEX IF NOT EXISTS \"$ownerIndex\" ON $snapshot ($OWNER_INDEX_KEYS) WHERE NOT deleted",
        "CREATE INDEX IF NOT EXISTS \"$spaceIndex\" ON $snapshot ($SPACE_INDEX_KEYS) WHERE NOT deleted",
    ) + REGISTRY

    private fun upsert(
        guard: String,
        rows: Int = 1,
        returning: String = "stale_version",
        source: String = "VALUES ${List(rows) { ROW }.joinToString(", ")}",
    ) = """
        INSERT INTO $snapshot AS stored ($SAVED)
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
            claim_epoch = excluded.claim_epoch,
            stale_version = CASE WHEN stored.stale_version > excluded.version THEN stored.stale_version
                ELSE excluded.stale_version END
        WHERE $guard
        RETURNING $returning
    """.trimIndent()

    /**
     * The fast-path version-guarded save as one autocommitted statement: insert, or on the key's conflict replace the
     * row when the new version is higher, its state revision is not lower, and its claim epoch is not lower. PostgreSQL
     * locks the conflicting row and evaluates the guard against its latest committed state.
     *
     * Every row returned by this statement was written: [me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome.Written] when
     * `stale_version` is null, [me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome.WrittenPending] when non-null. A row not
     * returned is settled by [settleUnwritten] / [settleUnwrittenRows].
     */
    val save = upsert(SAVE_GUARD)

    /**
     * [save] of [rows] snapshots of distinct refs as one autocommitted statement, each row guarded as [save] guards
     * one; given in key order, the rows are locked in that order. Returns `(tenant_id, aggregate_id, stale_version)`
     * for each row inserted or replaced; a row not returned is settled by [settleUnwrittenRows].
     */
    fun saveRows(rows: Int): String =
        saves.computeIfAbsent(rows) { upsert(SAVE_GUARD, it, "tenant_id, aggregate_id, stale_version") }

    /**
     * [saveRows] with one text whatever the batch's size, for batches above [PostgresBatches.ARRAYS_ABOVE] rows:
     * [ROW_PARAMETERS] array parameters, one per column, unnested in the order given (`WITH ORDINALITY`), so the rows
     * are still taken in key order.
     */
    val saveRowsArrays: String = upsert(
        SAVE_GUARD,
        returning = "tenant_id, aggregate_id, stale_version",
        source = "SELECT $SAVED FROM unnest($ARRAY_PARAMS) WITH ORDINALITY AS t ($SAVED, ord) ORDER BY ord",
    )

    /** [saveRows] by row count, built once each: a batch is at most the writer's batch. */
    private val saves = ConcurrentHashMap<Int, String>()

    private fun settle(source: String, returning: String): String = """
        UPDATE $snapshot AS stored SET
            version = CASE WHEN $SETTLE_SAVE THEN m.version ELSE stored.version END,
            schema_fingerprint = CASE WHEN $SETTLE_SAVE THEN m.schema_fingerprint ELSE stored.schema_fingerprint END,
            state = CASE WHEN $SETTLE_SAVE THEN m.state ELSE stored.state END,
            owner_id = CASE WHEN $SETTLE_SAVE THEN m.owner_id ELSE stored.owner_id END,
            space_id = CASE WHEN $SETTLE_SAVE THEN m.space_id ELSE stored.space_id END,
            deleted = CASE WHEN $SETTLE_SAVE THEN m.deleted ELSE stored.deleted END,
            first_event_time = CASE WHEN $SETTLE_SAVE THEN m.first_event_time ELSE stored.first_event_time END,
            last_event_time = CASE WHEN $SETTLE_SAVE THEN m.last_event_time ELSE stored.last_event_time END,
            access = CASE WHEN $SETTLE_SAVE THEN m.access ELSE stored.access END,
            operator = CASE WHEN $SETTLE_SAVE THEN m.operator ELSE stored.operator END,
            first_operator = CASE WHEN $SETTLE_SAVE THEN m.first_operator ELSE stored.first_operator END,
            schedules = CASE WHEN $SETTLE_SAVE THEN m.schedules ELSE stored.schedules END,
            state_revision = CASE WHEN $SETTLE_SAVE THEN m.state_revision ELSE stored.state_revision END,
            claim_epoch = CASE WHEN $SETTLE_SAVE THEN m.claim_epoch ELSE stored.claim_epoch END,
            stale_version = CASE WHEN $SETTLE_SAVE THEN
                CASE
                    WHEN m.claim_epoch < m.old_claim_epoch
                        THEN GREATEST(COALESCE(m.old_stale_version, 0), m.version)
                    WHEN m.old_stale_version > m.version THEN m.old_stale_version
                    ELSE m.stale_version
                END
                ELSE GREATEST(COALESCE(m.old_stale_version, 0), m.old_version, m.version)
            END
        FROM (
            SELECT locked.version AS old_version, locked.state_revision AS old_state_revision,
                locked.claim_epoch AS old_claim_epoch, locked.stale_version AS old_stale_version,
                input.*
            FROM $snapshot AS locked
            JOIN $source AS input ($SAVED)
                ON locked.tenant_id = input.tenant_id AND locked.aggregate_id = input.aggregate_id
            WHERE input.version > locked.version
                OR locked.stale_version IS NOT NULL
                OR (input.claim_epoch > 0 AND locked.claim_epoch < input.claim_epoch)
            ORDER BY locked.tenant_id, locked.aggregate_id
            FOR UPDATE OF locked
        ) AS m
        WHERE stored.tenant_id = m.tenant_id AND stored.aggregate_id = m.aggregate_id
        RETURNING $returning,
            CASE
                WHEN $SETTLE_SAVE AND m.claim_epoch >= m.old_claim_epoch
                    AND (m.old_stale_version IS NULL OR m.old_stale_version <= m.version)
                    AND m.stale_version IS NULL THEN $OUTCOME_WRITTEN
                WHEN $SETTLE_SAVE THEN $OUTCOME_WRITTEN_PENDING
                ELSE $OUTCOME_REFUSED_PENDING
            END
    """.trimIndent()

    /**
     * Settles one snapshot not returned by [save]: locks the stored row with `FOR UPDATE`, applies lower-epoch writes
     * (`WrittenPending`) or asymmetric stale marks (`RefusedPending`), and returns the exact outcome code; no row means
     * `Refused`.
     */
    val settleUnwritten: String = settle("(VALUES $TYPED_ROW)", "m.version")

    /**
     * Settles a batch of distinct snapshots not returned by [saveRows] / [saveRowsArrays], locking them in key order
     * with `FOR UPDATE` and returning `(tenant_id, aggregate_id, outcome)` for every row updated; rows not returned are
     * `Refused`.
     */
    val settleUnwrittenRows: String = settle("unnest($ARRAY_PARAMS)", "m.tenant_id, m.aggregate_id")

    /**
     * The update-only tag-CAS write of a rebuild: writes over the row matching all four fields of [SnapshotTag] at no
     * lower version and never inserts.
     */
    val rewrite = """
        UPDATE $snapshot AS stored SET version = ?, schema_fingerprint = ?, state = ?::jsonb, owner_id = ?,
            space_id = ?, deleted = ?, first_event_time = ?, last_event_time = ?, access = ?::jsonb,
            operator = ?::jsonb, first_operator = ?::jsonb, schedules = ?::jsonb, state_revision = ?, claim_epoch = ?,
            stale_version = CASE WHEN stored.stale_version > ? THEN stored.stale_version ELSE ? END
        WHERE tenant_id = ? AND aggregate_id = ? AND version = ? AND claim_epoch = ? AND schema_fingerprint = ?
            AND stale_version IS NOT DISTINCT FROM ? AND ? >= version
    """.trimIndent()

    /** Marks a row stale up to its own version. */
    val markStale = """
        UPDATE $snapshot SET stale_version = GREATEST(COALESCE(stale_version, 0), version)
        WHERE tenant_id = ? AND aggregate_id = ?
    """.trimIndent()

    /** Checks whether any row carries another state schema fingerprint after stripping `LeftOutFields` (` without `). */
    val outdated =
        "SELECT 1 FROM $snapshot WHERE split_part(schema_fingerprint, '${SnapshotRecord.WITHOUT}', 1) IS DISTINCT FROM ? LIMIT 1"

    private val keys =
        "SELECT tenant_id, aggregate_id, version, claim_epoch, schema_fingerprint, stale_version, " +
            "(claim_epoch <> ? OR stale_version IS NOT NULL) FROM $snapshot"

    /** The table's first keys, in key order, each with its tag when pending for a rebuild at an epoch. */
    private val keysFirst = "$keys ORDER BY tenant_id, aggregate_id LIMIT ?"

    /** The next keys of [keysFirst], after one. */
    private val keysAfter =
        "$keys WHERE (tenant_id, aggregate_id) > (?, ?) ORDER BY tenant_id, aggregate_id LIMIT ?"

    /**
     * One step of the scan for [type]'s pending snapshots at [epoch] ([PendingSnapshots.scan]) on [connection]: the
     * next [limit] keys after [after], in a transaction of its own.
     *
     * It reads them along the primary key, so no more rows than it asks for. The planner would rather read and sort the
     * whole of a table of up to some tens of thousands of rows when they do not lie in key order; every such plan sorts,
     * so the transaction rules sorting out ([KEY_ORDER_ONLY]).
     */
    fun pendingStep(
        connection: Connection,
        type: AggregateType,
        epoch: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<PendingSnapshots.Key> = inTransaction(connection, readOnly = true) { bound ->
        bound.createStatement().use { it.execute(KEY_ORDER_ONLY) }
        bound.prepareStatement(if (after == null) keysFirst else keysAfter).use { query ->
            query.setInt(1, epoch)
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
                        val ref = type.ref(rows.getString(1), rows.getString(2))
                        val tag = if (rows.getBoolean(7)) {
                            SnapshotTag(
                                version = rows.getInt(3),
                                epoch = rows.getInt(4),
                                schemaFingerprint = rows.getString(5),
                                staleVersion = rows.getInt(6).takeUnless { rows.wasNull() },
                            )
                        } else {
                            null
                        }
                        add(PendingSnapshots.Key(ref, tag))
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
     * Inserts the first table record when none exists yet ([before] is null); returns whether it inserted.
     */
    private val insertTable = """
        INSERT INTO $TABLES (structure, $RECORD) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (structure) DO NOTHING
    """.trimIndent()

    /**
     * Whole-record compare-and-set over every known column of [TABLES]; unknown columns added by a later version stay
     * untouched.
     */
    private val replaceTable = """
        UPDATE $TABLES SET revision = ?, access_schema = ?, epoch = ?, rebuilding = ?, backfilled = ?, fill = ?,
            removed = ?, generation = ?, marks = ?
        WHERE structure = ? AND revision = ? AND access_schema = ? AND epoch = ? AND rebuilding = ?
            AND backfilled = ? AND fill = ? AND removed = ? AND generation = ? AND marks = ?
    """.trimIndent()

    /** Atomically replaces this table's record on [connection] when it matches [before]; returns whether it did. */
    fun replace(connection: Connection, before: SnapshotTable?, after: SnapshotTable): Boolean =
        if (before == null) {
            connection.prepareStatement(insertTable).use { insert ->
                insert.setString(1, base)
                PostgresSnapshotBindings.bindTable(insert, 2, after)
                insert.executeUpdate() == 1
            }
        } else {
            connection.prepareStatement(replaceTable).use { update ->
                PostgresSnapshotBindings.bindTable(update, 1, after)
                update.setString(10, base)
                PostgresSnapshotBindings.bindTable(update, 11, before)
                update.executeUpdate() == 1
            }
        }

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
        PostgresFormat.schema(connection, ddl, listOf(TABLES to FORMAT), REGISTRY)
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

        /** The columns of the owner's scope index ([ownerIndex]), led by the tenant and ended by the tie-breaker. */
        val OWNER_KEYS: List<String> = listOf("tenant_id", "owner_id", "aggregate_id")

        /** The columns of the space's scope index ([spaceIndex]), led by the tenant and ended by the tie-breaker. */
        val SPACE_KEYS: List<String> = listOf("tenant_id", "space_id", "aggregate_id")

        /** [OWNER_KEYS] as [ownerIndex] orders them ([ordered]). */
        val OWNER_INDEX_KEYS: String = ordered(OWNER_KEYS)

        /** [SPACE_KEYS] as [spaceIndex] orders them ([ordered]). */
        val SPACE_INDEX_KEYS: String = ordered(SPACE_KEYS)

        /**
         * The key expressions of an index over [columns], each in the order the query side sorts it ascending
         * ([me.ahoo.wow.postgres.query.PostgresSnapshotSqlCompiler.direction]): a scope column, which may hold `NULL`,
         * `NULLS FIRST`, and a column of [KEY], which may not, plainly. The planner matches a sort to an index by the
         * placement of `NULL`s too, whatever the column's constraint.
         */
        private fun ordered(columns: List<String>): String =
            columns.joinToString { if (it in KEY) it else "$it NULLS FIRST" }

        /**
         * The columns the table's own key and indexes lead with: the tenant, and the column after it. A query is
         * scoped to its tenant, so a sort by one of them reads in an index's order
         * ([me.ahoo.wow.postgres.query.PostgresSnapshotStorageAdapter]).
         */
        val INDEX_LEADS: Set<String> = listOf(KEY, OWNER_KEYS, SPACE_KEYS).flatMap { it.take(2) }.toSet()

        /** A row of [TABLES]: a table's record. */
        fun tableOf(row: ResultSet) = SnapshotTable(
            revision = row.getInt("revision"),
            accessSchema = row.getString("access_schema"),
            epoch = row.getInt("epoch"),
            rebuilding = row.getBoolean("rebuilding"),
            backfilled = row.getBoolean("backfilled"),
            fill = checkNotNull(WireNames.entryOf<SnapshotFill>(row.getString("fill"))) {
                // By its wire name; no case is added within 10.x (SnapshotFill), so one this version does not know is
                // refused, naming it.
                "A snapshot table's fill ${row.getString("fill")} is not one this version of Wow reads."
            },
            removed = row.getBoolean("removed"),
            generation = row.getInt("generation"),
            marks = row.getLong("marks"),
        )

        /** Outcome codes returned by [settleUnwritten] and [settleUnwrittenRows]. */
        const val OUTCOME_WRITTEN = 0
        const val OUTCOME_WRITTEN_PENDING = 1
        const val OUTCOME_REFUSED_PENDING = 2

        /** Has the transaction read in an index's order whatever the planner's costs ([pendingStep]). */
        const val KEY_ORDER_ONLY = "SET LOCAL enable_sort = off"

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
            "claim_epoch" to "integer",
            "stale_version" to "integer",
        )

        const val PREFIX = "wow_snapshot"

        /** The parameters of one snapshot's row. */
        const val ROW_PARAMETERS = 17

        /** How many snapshots one statement saves at most: under the protocol's 65,535 parameters. */
        const val MAX_ROWS = 1_000

        private const val ROW = "(?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?)"

        private const val TYPED_ROW = "(?::text, ?::text, ?::integer, ?::text, ?::jsonb, ?::text, ?::text, " +
            "?::boolean, ?::bigint, ?::bigint, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?::integer, ?::integer, " +
            "?::integer)"

        private const val ARRAY_PARAMS = "?::text[], ?::text[], ?::integer[], ?::text[], ?::jsonb[], ?::text[], " +
            "?::text[], ?::boolean[], ?::bigint[], ?::bigint[], ?::jsonb[], ?::jsonb[], ?::jsonb[], ?::jsonb[], " +
            "?::integer[], ?::integer[], ?::integer[]"

        /** The columns a save writes, in the order of its parameters. */
        private const val SAVED = "tenant_id, aggregate_id, version, schema_fingerprint, state, owner_id, space_id, " +
            "deleted, first_event_time, last_event_time, access, operator, first_operator, schedules, state_revision, " +
            "claim_epoch, stale_version"

        /** Fast-path save guard: higher version, same or higher state revision, and same or higher claim epoch. */
        private const val SAVE_GUARD =
            "excluded.version > stored.version AND excluded.state_revision >= stored.state_revision " +
                "AND excluded.claim_epoch >= stored.claim_epoch"

        /** Settle-path save predicate: higher version and same or higher state revision. */
        private const val SETTLE_SAVE =
            "m.version > m.old_version AND m.state_revision >= m.old_state_revision"

        /** The records of the snapshot tables' claimed revisions and epochs. */
        const val TABLES = "wow_snapshot_table"

        /** The registry of the snapshot tables: each table's claim, access schema, epoch, fill, generation, and marks. */
        val REGISTRY: List<String> = listOf(
            """
            CREATE TABLE IF NOT EXISTS $TABLES (
                structure text COLLATE "C" CONSTRAINT "${TABLES}__pkey" PRIMARY KEY,
                revision integer NOT NULL,
                access_schema text NOT NULL DEFAULT '',
                epoch integer NOT NULL DEFAULT 1,
                rebuilding boolean NOT NULL,
                backfilled boolean NOT NULL,
                fill text NOT NULL,
                removed boolean NOT NULL DEFAULT false,
                generation integer NOT NULL DEFAULT 1,
                marks bigint NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )

        /** The columns of a table's record, as [tableOf] reads them. */
        private const val RECORD =
            "revision, access_schema, epoch, rebuilding, backfilled, fill, removed, generation, marks"
    }
}

/** The store's own: these lines moved from it, and an operator's filter names it. */
private val logger = LoggerFactory.getLogger(PostgresSnapshotStore::class.java)
