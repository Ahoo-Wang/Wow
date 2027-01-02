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

package me.ahoo.wow.postgres.timer

import me.ahoo.wow.postgres.PostgresIdentifiers
import me.ahoo.wow.spi.timer.Timers
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/**
 * The timer tables of one context: one per aggregate type, `wow_timer__<context>__<aggregate>`,
 * created on the type's first timer and recorded in a registry ([REGISTRY], shared by every context), which the reads
 * across types ([due], [parked]) union. The column layout is part of the format, version [FORMAT]: a table per
 * aggregate type, its owner's aggregate the table's; the owner in three columns; the rule and the slot; and the slot's
 * due time (`slot_due_at`), kept apart from `due_at`, which a claim or a retry moves. The timers are a view rebuilt
 * from the log.
 *
 * One row per timer, keyed by its owner's tenant and id and `key`; `timer_id` is the timer's id; `source_request_id` and
 * `source_append_id` are the request and the append of the commit that set it, from which its command takes its request
 * id and by which its target tells a repeat of it from a command of another history: no row is without them, and a row
 * that is refuses its read, naming the column; the rule is JSON text (`{type, ...}`, as Wow's JSON writes it) and the slot a
 * counter from 1. The target takes four columns; the body is the command's JSON as text, given back as written; the
 * causation is two nullable columns, both null or both set; the operator is three nullable columns,
 * `operator_id`, `operator_tenant_id` and `operator_acted_elsewhere`; the scope the command is sent in is two nullable
 * columns, `owner_id` and `space_id`. A partial index on `(partition, due_at, timer_id)` of the PENDING, FIRING and
 * PARKING (claimed) timers serves the due read, each table's branch of it, and one on the target of the PARKING and
 * PARKED timers serves a retry or skip.
 */
internal class PostgresTimerTables(private val context: String) {
    /** The registry's statements and the registry itself. */
    fun ddl(): List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $REGISTRY (
            context text COLLATE "C" NOT NULL,
            aggregate text COLLATE "C" NOT NULL,
            timer_table text COLLATE "C" NOT NULL CONSTRAINT "${REGISTRY}__timer_table_key" UNIQUE,
            CONSTRAINT "${REGISTRY}__pkey" PRIMARY KEY (context, aggregate)
        )
        """.trimIndent(),
    )

    /** The table of [aggregate]'s timers. */
    fun aggregate(aggregate: String): AggregateTimerTable =
        AggregateTimerTable(aggregate, PostgresIdentifiers.of(PREFIX, context, aggregate))

    /** Records a table: context, aggregate, table. */
    val register = "INSERT INTO $REGISTRY (context, aggregate, timer_table) VALUES (?, ?, ?) ON CONFLICT DO NOTHING"

    /** Who holds a table name: context, aggregate. */
    val holder = "SELECT context, aggregate FROM $REGISTRY WHERE timer_table = ?"

    /** The aggregates of the context that have timer tables. */
    val registered = "SELECT aggregate FROM $REGISTRY WHERE context = ? ORDER BY aggregate"

    /** The prefix passed to [unregistered] to narrow the scan of `pg_class` to tables of [context]. */
    val scanPrefix: String = PostgresIdentifiers.scanPrefix(PREFIX, context)

    /** Whether [tableName] has the shape of a timer table of [context]. */
    fun matchesContext(tableName: String): Boolean = PostgresIdentifiers.matchesContext(PREFIX, context, tableName)

    /**
     * Existing timer tables in the current schema whose name begins with [scanPrefix] and that no row of [REGISTRY]
     * lists (for any context): filtered by [matchesContext] to catch lost registry rows at startup (#8748). Child
     * partitions (`relispartition`) of operator-partitioned tables are excluded.
     */
    val unregistered = "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
        "WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p') AND NOT c.relispartition " +
        "AND starts_with(c.relname, ?) " +
        "AND NOT EXISTS (SELECT 1 FROM $REGISTRY r WHERE r.timer_table = c.relname) ORDER BY c.relname"

    /**
     * Refuses startup when any timer table of [context] exists in the current schema without a record in
     * `wow_timer_aggregate`, naming every such table (#8748): without its record, `due` and `parked` would never read
     * it.
     */
    fun checkUnregistered(connection: Connection) {
        val missing = connection.prepareStatement(unregistered).use { query ->
            query.setString(1, scanPrefix)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val name = rows.getString(1)
                        if (matchesContext(name)) {
                            add(name)
                        }
                    }
                }
            }
        }
        check(missing.isEmpty()) {
            "The timer store of $context found timer table(s) not listed in $REGISTRY: " +
                "${missing.joinToString(", ")}. Their timers would not be read as due or parked. Restore a complete " +
                "backup, which holds $REGISTRY with its tables, or drop unused table(s)."
        }
    }

    /**
     * The due timers across [tables], in one statement: how many tables the registry holds for the context that are
     * not yet in [tables] (`unseen`, on every row, and on one row with no timer when none is due), and the first
     * `limit` due timers of each partition, merged by due time from each table's first `limit` of each partition, each
     * partition's read over its table's partial index. Each timer's `branch` is the index of its table in [tables]. A
     * non-zero `unseen` tells the store to read the registry again.
     * Parameters: the context, the table names in [tables] (a `text[]`), then per table the partitions (an
     * `integer[]`), until, limit; then limit.
     */
    fun due(tables: List<AggregateTimerTable>): String = unioned(tables, perPartition = true) { table ->
        "SELECT due.* FROM unnest(?::integer[]) AS owned(partition) CROSS JOIN LATERAL (SELECT $COLUMNS " +
            "FROM ${table.table} WHERE partition = owned.partition AND status IN ('pending', 'firing', 'parking') " +
            "AND due_at <= ? ORDER BY due_at, timer_id LIMIT ?) AS due"
    }

    /**
     * The due timers of one partition across [tables] after a timer read last, in due order, as [due] reads them: the
     * store's read on past the timers it skipped, whose rule it cannot read, in a partition whose page they filled
     * ([PostgresTimerStore.due]). Only that case runs it. Parameters: the context, then per table the partition, until,
     * the due time and the timer id read last, limit; then limit.
     */
    fun dueAfter(tables: List<AggregateTimerTable>): String = unioned(tables) { table ->
        "SELECT $COLUMNS FROM ${table.table} WHERE partition = ? AND status IN ('pending', 'firing', 'parking') " +
            "AND due_at <= ? AND (due_at, timer_id) > (?, ?) ORDER BY due_at, timer_id LIMIT ?"
    }

    /**
     * The PARKING and PARKED timers of a target across [tables], as [due] reads them. Parameters: the context, then
     * per table the target's context, aggregate, tenant and id; then the limit.
     */
    fun parked(tables: List<AggregateTimerTable>): String = unioned(tables) { table ->
        "SELECT $COLUMNS FROM ${table.table} WHERE target_context = ? AND target_aggregate = ? " +
            "AND target_tenant_id = ? AND target_id = ? AND status IN ('parking', 'parked')"
    }

    /**
     * [branch] over every table of [tables], merged by due time: the first `limit` rows, or, [perPartition], the first
     * `limit` of each partition.
     */
    private fun unioned(
        tables: List<AggregateTimerTable>,
        perPartition: Boolean = false,
        branch: (AggregateTimerTable) -> String,
    ): String {
        if (tables.isEmpty()) {
            // No table to read: only the unseen count, on one row with no timer.
            return "SELECT count(*) AS unseen, NULL::integer AS branch, NULL::text AS timer_id FROM $REGISTRY " +
                "WHERE context = ? AND NOT (timer_table = ANY(?::text[]))"
        }
        val branches = tables.withIndex().joinToString(" UNION ALL ") { (index, table) ->
            "(SELECT $index AS branch, * FROM (${branch(table)}) AS timers)"
        }
        val merged = if (perPartition) {
            "SELECT * FROM (SELECT *, row_number() OVER (PARTITION BY partition ORDER BY due_at, timer_id) " +
                "AS partition_rank FROM ($branches) AS merged) AS ranked WHERE partition_rank <= ?"
        } else {
            "SELECT * FROM ($branches) AS merged ORDER BY due_at, timer_id LIMIT ?"
        }
        return "SELECT counter.unseen, timer.* FROM (SELECT count(*) AS unseen FROM $REGISTRY " +
            "WHERE context = ? AND NOT (timer_table = ANY(?::text[]))) AS counter LEFT JOIN LATERAL ($merged) " +
            "AS timer ON true ORDER BY timer.due_at, timer.timer_id"
    }

    companion object {
        /**
         * The version of this layout: every text column of a key or an index (the key, the due index's tie-breaker,
         * the parked index's target, the registry) compares by code point (`COLLATE "C"`) whatever the database's
         * default.
         */
        const val FORMAT = 1
        const val PREFIX = "wow_timer"

        /** The registry of timer tables, shared by every context. */
        const val REGISTRY = "wow_timer_aggregate"
        const val OWNER = "aggregate_tenant_id = ? AND aggregate_id = ?"

        const val COLUMNS = "aggregate_tenant_id, aggregate_id, key, timer_id, version, partition, rule, slot, due_at, " +
            "target_context, target_aggregate, target_tenant_id, target_id, command_type, body, source_request_id, " +
            "source_append_id, correlation_id, causation_id, headers, status, attempts, outcome, operator_id, operator_tenant_id, " +
            "operator_acted_elsewhere, owner_id, space_id, slot_due_at, skipped, expire_from"
    }
}

/** The timer table of one aggregate type, [base] its name, and its statements by owner. */
internal class AggregateTimerTable(val aggregate: String, val base: String) {
    val table = "\"$base\""
    val primaryKey: String = PostgresIdentifiers.limited(base, "pkey")
    private val dueIndex = PostgresIdentifiers.limited(base, "due")
    private val parkedIndex = PostgresIdentifiers.limited(base, "parked")

    /** The index of the due timers, which each branch of the due read uses. */
    val due: String get() = dueIndex

    /** The index of the parked timers, which each branch of the parked read uses. */
    val parked: String get() = parkedIndex

    fun ddl(): List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $table (
            aggregate_tenant_id text COLLATE "C" NOT NULL,
            aggregate_id text COLLATE "C" NOT NULL,
            key text COLLATE "C" NOT NULL,
            timer_id text COLLATE "C" NOT NULL,
            version integer NOT NULL,
            partition integer NOT NULL,
            rule text NOT NULL,
            slot bigint NOT NULL,
            due_at bigint NOT NULL,
            slot_due_at bigint NOT NULL,
            target_context text COLLATE "C" NOT NULL,
            target_aggregate text COLLATE "C" NOT NULL,
            target_tenant_id text COLLATE "C" NOT NULL,
            target_id text COLLATE "C" NOT NULL,
            command_type text NOT NULL,
            body text NOT NULL,
            source_request_id text NOT NULL,
            source_append_id text NOT NULL,
            correlation_id text,
            causation_id text,
            headers text NOT NULL,
            status text NOT NULL,
            attempts integer NOT NULL,
            outcome text,
            operator_id text,
            operator_tenant_id text,
            operator_acted_elsewhere boolean,
            owner_id text,
            space_id text,
            skipped bigint NOT NULL,
            expire_from bigint,
            CONSTRAINT "$primaryKey" PRIMARY KEY (aggregate_tenant_id, aggregate_id, key)
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS \"$dueIndex\" ON $table (partition, due_at, timer_id) " +
            "WHERE status IN ('pending', 'firing', 'parking')",
        "CREATE INDEX IF NOT EXISTS \"$parkedIndex\" ON $table " +
            "(target_context, target_aggregate, target_tenant_id, target_id) WHERE status IN ('parking', 'parked')",
    )

    /**
     * Writes a timer, PENDING, unless the row holds the same timer or a later version. The conflict update locks the
     * row and re-checks its condition against the latest committed row, so concurrent writes of one key keep the
     * latest version. Parameters: the [PostgresTimerTables.COLUMNS] up to `headers`, then the operator, the scope, the
     * slot's due time and the skipped slots.
     */
    val put = """
        INSERT INTO $table AS held (${PostgresTimerTables.COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
            ?, ?, ?, ?, ?, ?, ?, ?, 'pending', 0, NULL, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (aggregate_tenant_id, aggregate_id, key) DO UPDATE
        SET timer_id = excluded.timer_id, version = excluded.version, partition = excluded.partition,
            rule = excluded.rule, slot = excluded.slot, due_at = excluded.due_at, target_context = excluded.target_context,
            target_aggregate = excluded.target_aggregate, target_tenant_id = excluded.target_tenant_id,
            target_id = excluded.target_id, command_type = excluded.command_type, body = excluded.body,
            source_request_id = excluded.source_request_id, source_append_id = excluded.source_append_id,
            correlation_id = excluded.correlation_id, causation_id = excluded.causation_id,
            headers = excluded.headers, status = 'pending', attempts = 0, outcome = NULL,
            operator_id = excluded.operator_id, operator_tenant_id = excluded.operator_tenant_id,
            operator_acted_elsewhere = excluded.operator_acted_elsewhere, owner_id = excluded.owner_id,
            space_id = excluded.space_id, slot_due_at = excluded.slot_due_at,
            skipped = excluded.skipped, expire_from = excluded.expire_from
        WHERE held.timer_id <> excluded.timer_id AND held.version <= excluded.version
    """.trimIndent()

    /** Parameters: version, the owner's two columns, key, version. */
    val cancel = "UPDATE $table SET status = 'cancelled', version = greatest(version, ?) " +
        "WHERE ${PostgresTimerTables.OWNER} AND key = ? AND status IN ('pending', 'firing', 'parking', 'parked') " +
        "AND version <= ?"

    /** Parameters: version, the owner's two columns, version. */
    val cancelAll = "UPDATE $table SET status = 'cancelled', version = greatest(version, ?) " +
        "WHERE ${PostgresTimerTables.OWNER} AND status IN ('pending', 'firing', 'parking', 'parked') AND version <= ?"

    /** Parameters: the owner's two columns, key. */
    val find = "SELECT ${PostgresTimerTables.COLUMNS} FROM $table WHERE ${PostgresTimerTables.OWNER} AND key = ?"

    /**
     * Parameters: the next status, slot, slot's due at, skipped slots, due at, attempts, outcome and expire-from; then
     * the owner's two columns, key, timer id, status, slot, slot's due at, attempts and due at the row must still hold.
     */
    val settle = "UPDATE $table SET status = ?, slot = ?, slot_due_at = ?, skipped = ?, due_at = ?, attempts = ?, " +
        "outcome = ?, expire_from = ? " +
        "WHERE ${PostgresTimerTables.OWNER} AND key = ? AND timer_id = ? AND status = ? AND slot = ? " +
        "AND slot_due_at = ? AND attempts = ? AND due_at = ?"
}

/**
 * The text in the [column] of [row], a timer of [type]'s table, that names the commit that set its schedule
 * ([Timers.stored]): a row without it is refused by the column's name. It is read as the column's own type: a
 * number, in a table an operator made with a column of another type, is refused, never turned into a text.
 */
internal fun sourceOf(row: ResultSet, type: String, column: String): String =
    Timers.stored(row.getObject(column), column) { "The timer ${row.getString("timer_id")} of $type" }

internal fun PreparedStatement.setNullableLong(index: Int, value: Long?) {
    if (value == null) setNull(index, Types.BIGINT) else setLong(index, value)
}
