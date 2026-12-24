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

package me.ahoo.wow.postgres.query

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.postgres.PostgresEventLogTables
import me.ahoo.wow.postgres.PostgresIdentifiers
import me.ahoo.wow.postgres.PostgresSchema
import me.ahoo.wow.postgres.autoCommitted
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.store.QueryIndexBuild
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.Ddl
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement
import javax.sql.DataSource

/**
 * A planned expression index: its physical [name], a managed one ([QueryIndexNames]: its stem, then the fingerprint of
 * its definition), its [table] (quoted) and the statement that builds it ([ddl]).
 */
@InternalWowApi
data class PostgresQueryIndex(val name: String, val table: String, val ddl: String)

/**
 * The expression indexes of an aggregate type's snapshot table. Each index the aggregate
 * declares in the Manifest becomes
 *
 * ```sql
 * CREATE INDEX CONCURRENTLY IF NOT EXISTS "<stem>__wq_<fingerprint>" ON "<table>" (tenant_id, <key> NULLS FIRST, ..., aggregate_id)
 *     WHERE NOT deleted
 * ```
 *
 * on that aggregate's own table, led by the tenant, which admission adds to every query, and partial on the snapshots
 * that are not deleted, its default scope. A key is a system column or the typed expression of a `state.*` path, exactly the text
 * the SQL compiler compares and sorts by ([PostgresSnapshotQueryExpressions.value], with the type of the binding the
 * query model compiles for it), so the planner matches the two. Each key is in the compiler's order
 * ([PostgresSnapshotSqlCompiler.direction]): `NULLS FIRST` ascending and `DESC NULLS LAST` descending, but a column
 * that holds no `NULL` (`aggregate_id`, `version`, `last_event_time`, …), which it orders plainly (`<col>` or
 * `<col> DESC`). The planner matches an order to an index by its `NULLS`
 * placement too, never by the column's constraint, so a NOT NULL column written `NULLS FIRST` would serve no sort by
 * it, in either direction. The name is [QueryIndexNames.managed]'s: as much of the table's name as fits and the
 * declared name, then the fingerprint, 63 characters at most, since PostgreSQL index names are unique per schema, not
 * per table.
 *
 * A B-tree index ends with the columns the compiler ends a snapshot sort with ([PostgresQueryLayout.SNAPSHOT]'s
 * tie-breakers but the tenant): `aggregate_id`, in the direction of the index's last key. The compiler ends a sort
 * with the tie-breaker in the direction of its last field ([me.ahoo.wow.query.backend.tieBreakerDirection]), so a sort
 * by the index's keys in their declared directions (or all reversed) is the index's order, forward or backward, with
 * no sort. The name carries the fingerprint of the definition ([QueryIndexNames]): a changed definition is
 * another index, built beside the one it replaces.
 *
 * An index of one key that holds many values (a multiple access attribute) is a GIN index of its `jsonb` node,
 * `USING gin ((<node>) jsonb_path_ops) WHERE NOT deleted`: it serves the containment `@>` the SQL compiler writes for
 * an equality, a membership and a containment of such a key, each value one `@>`. A GIN index takes no tenant;
 * the planner ANDs it with the scope's.
 *
 * The access attributes are indexed on the log tables too ([planLog]), for the `events` model's queries under an
 * access policy: the same keys, partial on the key holding a value.
 */
@InternalWowApi
object PostgresQueryIndexes {
    private val log = LoggerFactory.getLogger(PostgresQueryIndexes::class.java)

    /**
     * The indexes of [plan] on the snapshot table of [aggregate] in [context], keyed by the expressions of its keys'
     * physical fields. Fails on a key with many values (an array): a B-tree indexes one.
     */
    fun plan(context: String, aggregate: String, plan: QueryIndexPlan): List<PostgresQueryIndex> {
        val tables = PostgresSnapshotTables(context, aggregate)
        // The columns the compiler ends a snapshot sort with, but the tenant, which leads every index already.
        val tieBreakers = PostgresQueryLayout.SNAPSHOT.tieBreakers
            .filterNot { (field, _) -> field == PostgresQueryLayout.SNAPSHOT.tenant }
            .map { (_, column) -> column }
        return plan(tables.base, tables.snapshot, plan, PostgresSnapshotQueryExpressions, tieBreakers) { "NOT deleted" }
    }

    /**
     * The indexes of [plan], the access attributes of [aggregate] in [context], on its log table, keyed as the
     * `events` model's SQL compiler reads them ([PostgresEventQueryExpressions]) and each partial on its key holding a
     * value (`WHERE <key> IS NOT NULL`) rather than on the snapshots not deleted: a stream not stamped, or of an
     * aggregate without an owner or a space, adds nothing to an index, and every comparison an access policy makes but
     * `isNull` implies the key holds one: `isNull` reads the table. No tie-breaker ends them: they narrow the streams an access policy lets a reader see,
     * and are not read for an order, which for an `events` query ends with the stream key (tenant, aggregate, version).
     */
    fun planLog(context: String, aggregate: String, plan: QueryIndexPlan): List<PostgresQueryIndex> {
        val table = PostgresEventLogTables(context).aggregate(aggregate)
        return plan(
            table.base,
            table.log,
            plan,
            PostgresEventQueryExpressions,
            emptyList()
        ) { key -> "$key IS NOT NULL" }
    }

    private fun plan(
        base: String,
        table: String,
        plan: QueryIndexPlan,
        expressions: PostgresQueryExpressions,
        tieBreakers: List<String>,
        predicate: (key: String) -> String,
    ): List<PostgresQueryIndex> = plan.indexes.map { index ->
        val many = index.keys.singleOrNull()?.takeIf { it.cardinality == QueryCardinality.MANY }
        val (columns, first) = if (many != null) {
            val node = expressions.node(many.physicalField)
            "USING gin ($node jsonb_path_ops)" to node
        } else {
            val keys = index.keys.map { key(index, it, expressions) }
            // Each key in the compiler's order: NULLS FIRST ascending / DESC NULLS LAST descending, but a NOT NULL
            // column, which it orders plainly (<col> or <col> DESC), as the index must for the planner to match. Ended
            // by the tie-breakers (NOT NULL columns) in the last key's direction: a sort by the keys in their declared
            // directions (or all reversed) is the index's order, forward or backward.
            val tieDirection = index.keys.last().direction
            val columns = index.keys.zip(keys) { key, expression ->
                column(expression, key.direction, expressions.notNull(key.physicalField))
            } + tieBreakers.filterNot { it in keys }.map { column ->
                column(column, tieDirection, notNull = true)
            }
            "(tenant_id, ${columns.joinToString(", ")})" to keys.first()
        }
        val definition = "$table $columns WHERE ${predicate(first)}"
        val name = QueryIndexNames.managed(base, PostgresIdentifiers.part(index.name), definition, index.name)
        PostgresQueryIndex(
            name,
            table,
            "CREATE INDEX CONCURRENTLY IF NOT EXISTS ${quoteIdentifier(name)} ON $definition"
        )
    }

    private fun key(index: QueryIndexPlan.Index, key: QueryIndexPlan.Key, expressions: PostgresQueryExpressions): String {
        require(key.cardinality == QueryCardinality.SINGLE) {
            "Index [${index.name}] has the key [${key.field.path}], which holds many values: a B-tree indexes one, " +
                "and a GIN index holds that key alone."
        }
        val type = PostgresQueryType.require(key.storageTypes, key.field)
        val expression = expressions.value(key.physicalField, type)
        return if (expression in expressions.COLUMNS.values) expression else "($expression)"
    }

    private fun column(expression: String, direction: Sort.Direction, notNull: Boolean): String = when {
        notNull && direction == Sort.Direction.ASC -> expression
        notNull -> "$expression DESC"
        direction == Sort.Direction.ASC -> "$expression NULLS FIRST"
        else -> "$expression DESC NULLS LAST"
    }

    /** The log table of [aggregate] in [context], quoted: the table [planLog]'s indexes are on. */
    fun logTable(context: String, aggregate: String): String = PostgresEventLogTables(context).aggregate(aggregate).log

    /**
     * The class of the advisory lock that one table's index builds and drops take ([exclusively]), the high half of a
     * one-bigint key whose low half is the table's OID: a key space of its own beside the schema steps'
     * ([PostgresSchema.TABLE_LOCK_CLASS], a two-int key), so a build, however long, holds back no node's schema step of
     * the table, its start or its first write; and one key per table, whatever its name or schema.
     */
    const val BUILD_LOCK_CLASS: Int = 0x776f7769

    /** The key of [table]'s build lock: [BUILD_LOCK_CLASS], then the table's OID (0 for a table that does not exist). */
    private const val BUILD_LOCK_KEY = "((?::bigint << 32) | COALESCE(to_regclass(?)::oid::bigint, 0))"

    /**
     * Manages [indexes], those planned on [table], as [mode] says (the stores' contract,
     * [me.ahoo.wow.query.store.SnapshotStoreQueries]): under `auto` builds each missing or invalid one, never one that
     * is valid or whose build runs, and answers what it built and what it then found. One it could not build because
     * another session holds the table's build lock is answered as building, by that session.
     */
    internal fun manage(
        dataSource: DataSource,
        mode: Ddl,
        table: String,
        indexes: List<PostgresQueryIndex>,
    ): QueryIndexReport {
        if (!mode.checks) return QueryIndexReport.NONE
        return dataSource.autoCommitted(durable = false) { connection ->
            val before = found(connection, table)
            val pending = indexes.filter { before.valid[it.name] != true && it.name !in before.builds }
            if (!mode.creates || pending.isEmpty()) return@autoCommitted report(indexes, before, emptyList(), before)
            val created = build(connection, table, pending)
            val after = found(connection, table)
            // The table's build lock kept this call from what is neither built nor building: its holder builds or drops.
            val held = if (created == null) {
                pending.filter { it.name !in after.builds && after.valid[it.name] != true }
            } else {
                emptyList()
            }
            val holder = if (held.isEmpty()) null else holder(connection, table)
            val waiting = held.map { QueryIndexBuild(it.name, holder, null, null, null) }
            report(indexes, before, created.orEmpty(), after, waiting)
        }
    }

    /** [indexes], those planned on [table], and the managed indexes of [table] they do not name, as they stand. */
    internal fun inspect(
        dataSource: DataSource,
        mode: Ddl,
        table: String,
        indexes: List<PostgresQueryIndex>,
    ): QueryIndexReport {
        if (!mode.checks) return QueryIndexReport.NONE
        return dataSource.autoCommitted(durable = false) { connection ->
            found(connection, table).let { report(indexes, it, emptyList(), it) }
        }
    }

    /**
     * Under `auto`, once every one of [indexes] is valid and no build runs on [table], drops each managed index of
     * [table] they do not name, `CONCURRENTLY`: no read or write of the table waits for it. What it drops is decided
     * under the table's build lock, which no build or drop of another session holds then. Answers the names dropped.
     */
    internal fun dropUnplanned(
        dataSource: DataSource,
        mode: Ddl,
        table: String,
        indexes: List<PostgresQueryIndex>,
    ): List<String> {
        if (!mode.creates) return emptyList()
        val planned = indexes.mapTo(HashSet()) { it.name }
        return dataSource.autoCommitted(durable = false) { connection ->
            exclusively(connection, table) {
                val found = found(connection, table)
                if (indexes.any { found.valid[it.name] != true } || found.builds.isNotEmpty()) {
                    return@exclusively emptyList()
                }
                found.valid.keys.filter { QueryIndexNames.isManaged(it) && it !in planned }.sorted().onEach { name ->
                    log.info("Dropping the query index {} on {}, which the plan no longer names.", name, table)
                    concurrently(connection, table) { statement ->
                        statement.execute("DROP INDEX CONCURRENTLY IF EXISTS ${quoteIdentifier(name)}")
                    }
                }
            }.orEmpty()
        }
    }

    /**
     * Builds [pending] on [table], one at a time, holding the table's build lock ([exclusively]); null when another
     * session holds it, which builds or drops on the table now: that work is never waited for. Each is checked again
     * under the lock (a node that started meanwhile may have built it), and an invalid one, which a build that ended
     * before it finished left, is dropped first. Answers the names it built.
     */
    private fun build(connection: Connection, table: String, pending: List<PostgresQueryIndex>): List<String>? =
        exclusively(connection, table) {
            pending.filter { index ->
                if (found(connection, table).valid[index.name] == true) return@filter false
                log.info("Creating the query index {} on {}.", index.name, table)
                concurrently(connection, table) { statement ->
                    if (found(connection, table).valid[index.name] == false) {
                        statement.execute("DROP INDEX CONCURRENTLY IF EXISTS ${quoteIdentifier(index.name)}")
                    }
                    statement.execute(index.ddl)
                }
                true
            }.map { it.name }
        }

    /**
     * Runs [block] holding [table]'s build lock, a session lock asked for once and never waited for: null when another
     * session holds it, a node's build or drop of the table, or a session's that outlived its node and still builds.
     */
    private fun <T> exclusively(connection: Connection, table: String, block: () -> T): T? {
        if (!buildLock(connection, "pg_try_advisory_lock", table)) return null
        val result = try {
            block()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            runCatching { buildLock(connection, "pg_advisory_unlock", table) }.exceptionOrNull()
                ?.let(failure::addSuppressed)
            throw failure
        }
        buildLock(connection, "pg_advisory_unlock", table)
        return result
    }

    private fun buildLock(connection: Connection, function: String, table: String): Boolean =
        connection.prepareStatement("SELECT $function($BUILD_LOCK_KEY)").use { query ->
            query.setInt(1, BUILD_LOCK_CLASS)
            query.setString(2, table)
            query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }

    /** The session that holds [table]'s build lock, as `pid <n>`; null when none does any more. */
    private fun holder(connection: Connection, table: String): String? =
        connection.prepareStatement(
            "SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND granted AND objsubid = 1 " +
                "AND ((classid::bigint << 32) | objid::bigint) = $BUILD_LOCK_KEY",
        ).use { query ->
            query.setInt(1, BUILD_LOCK_CLASS)
            query.setString(2, table)
            query.executeQuery().use { rows -> if (rows.next()) "pid ${rows.getInt(1)}" else null }
        }

    /**
     * Runs [action], a step `CONCURRENTLY` on [table], with no lock or statement timeout of the session: it never
     * queues the table's reads and writes, and waits for the transactions before it however long they last, as a build
     * of a large table does. The session's own settings come back after it. A step PostgreSQL ends to break a deadlock
     * is tried again ([PostgresSchema.retrying]).
     */
    private fun concurrently(connection: Connection, table: String, action: (Statement) -> Unit) {
        val settings = UNBOUNDED.associateWith { setting(connection, it, null) }
        PostgresSchema.retrying(connection, table, PostgresSchema.LockWait.DEFAULT) {
            try {
                UNBOUNDED.forEach { setting(connection, it, "0") }
                connection.createStatement().use(action)
            } finally {
                settings.forEach { (name, value) -> setting(connection, name, value) }
            }
        }
    }

    /** Sets the session's [name] to [value] when given (`set_config`, not local to a transaction); its value then. */
    private fun setting(connection: Connection, name: String, value: String?): String =
        connection.prepareStatement(
            if (value == null) "SELECT current_setting(?)" else "SELECT set_config(?, ?, false)",
        ).use { query ->
            query.setString(1, name)
            value?.let { query.setString(2, it) }
            query.executeQuery().use { rows ->
                rows.next()
                rows.getString(1)
            }
        }

    /** The session's timeouts a step `CONCURRENTLY` runs without. */
    private val UNBOUNDED = listOf("lock_timeout", "statement_timeout")

    /** What [table] holds: each index by name, valid or not, and each build that runs, with its progress. */
    private class Found(val valid: Map<String, Boolean>, val builds: Map<String, QueryIndexBuild>)

    /**
     * The indexes of [table], valid (a build that ended before it finished leaves one invalid) or not, and the builds
     * that run, read from `pg_stat_progress_create_index`: by whom (the backend's pid), in which phase, and how far.
     */
    private fun found(connection: Connection, table: String): Found {
        val valid = HashMap<String, Boolean>()
        val builds = HashMap<String, QueryIndexBuild>()
        connection.prepareStatement(
            "SELECT c.relname, i.indisvalid, p.pid, p.phase, p.blocks_done, p.blocks_total, p.tuples_done, " +
                "p.tuples_total FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid " +
                "LEFT JOIN pg_stat_progress_create_index p ON p.index_relid = i.indexrelid " +
                "WHERE i.indrelid = to_regclass(?)",
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rows ->
                while (rows.next()) {
                    val name = rows.getString(NAME)
                    valid[name] = rows.getBoolean(VALID)
                    buildOf(name, rows)?.let { builds[name] = it }
                }
            }
        }
        return Found(valid, builds)
    }

    /** The build of [name] the row reads, if one runs: its blocks, or its tuples where it counts no block. */
    private fun buildOf(name: String, rows: ResultSet): QueryIndexBuild? {
        val pid = rows.getInt(PID).takeUnless { rows.wasNull() } ?: return null
        val blocks = rows.getLong(BLOCKS_TOTAL)
        val (done, total) = if (blocks > 0) {
            rows.getLong(BLOCKS_DONE) to blocks
        } else {
            rows.getLong(TUPLES_DONE) to rows.getLong(TUPLES_TOTAL).takeIf { it > 0 }
        }
        return QueryIndexBuild(name, "pid $pid", rows.getString(PHASE), done, total)
    }

    /**
     * The report of [indexes]: what [before] held missing or invalid (not building), what this call [created], and,
     * as [after] holds them, the builds of planned indexes that run, with those [held] back by another session's build
     * lock, and the managed indexes the plan does not name. A build of one the plan does not name is only unplanned:
     * it is another plan's, and no reason for this one to wait.
     */
    private fun report(
        indexes: List<PostgresQueryIndex>,
        before: Found,
        created: List<String>,
        after: Found,
        held: List<QueryIndexBuild> = emptyList(),
    ): QueryIndexReport {
        val planned = indexes.mapTo(LinkedHashSet()) { it.name }
        return QueryIndexReport(
            created = created,
            missing = indexes.filter { it.name !in before.valid }.map { it.name },
            invalid = indexes.filter { before.valid[it.name] == false && it.name !in before.builds }.map { it.name },
            building = planned.mapNotNull { after.builds[it] } + held,
            unplanned = after.valid.keys.filter { QueryIndexNames.isManaged(it) && it !in planned }.sorted(),
        )
    }

    private const val NAME = 1
    private const val VALID = 2
    private const val PID = 3
    private const val PHASE = 4
    private const val BLOCKS_DONE = 5
    private const val BLOCKS_TOTAL = 6
    private const val TUPLES_DONE = 7
    private const val TUPLES_TOTAL = 8

    /** Quotes [identifier] for PostgreSQL DDL, doubling any embedded double quotes. */
    internal fun quoteIdentifier(identifier: String): String = "\"${identifier.replace("\"", "\"\"")}\""
}
