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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Ddl
import java.sql.Connection

/**
 * The format versions of stored structures: one row per structure (a log or a snapshot table) in
 * [TABLE], recorded by the table, not by each row. `createSchema` claims its structure's version before creating it:
 * the first claim records it, a structure recorded under another version is refused, and so is a table that exists
 * without a record (Wow did not record its layout), so this version of Wow never reads or writes a layout it does not
 * know. Nothing is converted from one version to another.
 *
 * **Adjacent-minor schema rules**:
 * - **Additive columns within a format**: a column added within the same `wow_format` must allow `NULL` or define a
 *   default, be added with `ALTER TABLE ... ADD COLUMN IF NOT EXISTS`, and be declared in the store's schema
 *   statements so [PostgresKeys.additive] creates and validates it. Never change an existing column's type or
 *   collation, tighten a `NOT NULL` or `CHECK` constraint, or alter a `PRIMARY KEY` or `UNIQUE` key within the same
 *   `wow_format`—any such change requires incrementing `wow_format` and rolling out in two minors.
 * - **Indexes and new tables**: a newer minor may add a new table or a new non-unique index under a distinct name
 *   (built `CONCURRENTLY` on live tables), but must never rename, alter or drop an existing index that older minors
 *   validate at startup.
 */
@InternalWowApi
object PostgresFormat {
    /** The table of format versions, shared by every structure in the database. */
    const val TABLE = "wow_format"

    /**
     * Records [structure], the table about to be created, at [version] when it has no version yet; answers whether it
     * did not yet exist as a table before this step. Fails when it is recorded at another version, or when the table
     * already exists without a record.
     */
    internal fun claimStructure(connection: Connection, structure: String, version: Int): Boolean {
        PostgresSchema.execute(connection, listOf(FORMAT_TABLE))
        val exists = tableOrMissing(connection, structure)
        val stored = recorded(connection, structure) ?: run {
            // The record is written before the table is created, so a table without one is not of a layout Wow recorded.
            check(!exists) { unrecorded(structure) }
            connection.prepareStatement(
                "INSERT INTO $TABLE (structure, version) VALUES (?, ?) ON CONFLICT (structure) DO NOTHING",
            ).use { insert ->
                insert.setString(1, structure)
                insert.setInt(2, version)
                insert.executeUpdate()
            }
            checkNotNull(recorded(connection, structure))
        }
        checkVersion(structure, stored, version)
        return !exists
    }

    /**
     * Makes sure of [structures] (each a table and its format version), made by [statements], as [ddl] says
     * ([ensure]): under `auto`, reads the catalog first and skips the table's schema lock when every structure is
     * recorded at its version and nothing [statements] make is missing (running only [create], when given, under
     * [CREATION_LOCK]); otherwise creating them claims them, runs [statements] through [PostgresSchema.execute], then
     * [create], in one transaction ([creating]); validating checks that each is recorded at its version and exists
     * ([validate]), and that `wow_format` and the tables have the keys, columns, defaults, `CHECK` constraints and
     * indexes [statements] declare ([PostgresKeys.check]): `auto` validates what it created or found too. Under
     * [Ddl.NONE] it checks the formats alone ([validateRegistered]); a log table's version and request unique keys are
     * checked before its first append or void ([PostgresLogCatalog.requireKeys]).
     *
     * Answers whether each structure's format is checked for good, always under a ddl that checks: a caller that
     * remembers what it made sure of remembers only then. Under `none` a structure that does not exist yet is not: a
     * later version of Wow may make it in another format.
     */
    fun schema(
        connection: Connection,
        ddl: Ddl,
        structures: List<Pair<String, Int>>,
        statements: List<String>,
        wait: PostgresSchema.LockWait = PostgresSchema.LockWait.DEFAULT,
        create: () -> Unit = NO_CREATE,
    ): Boolean = schemaCreated(
        connection,
        ddl,
        structures,
        statements,
        wait,
        create = if (create === NO_CREATE) null else { _ -> create() },
    )

    /**
     * [schema], telling [create] which of [structures] did not exist before [statements] ran (inside [creating]'s
     * advisory lock), so callers can tell a newly created table from an already-existing one whose registry row is
     * being re-recorded (#8765).
     */
    internal fun schemaCreated(
        connection: Connection,
        ddl: Ddl,
        structures: List<Pair<String, Int>>,
        statements: List<String>,
        wait: PostgresSchema.LockWait = PostgresSchema.LockWait.DEFAULT,
        create: ((created: Set<String>) -> Unit)? = null,
    ): Boolean {
        if (!ddl.checks) return validateRegistered(connection, ddl, structures).size == structures.size
        ensure(
            ddl,
            structures.joinToString { it.first },
            create = {
                if (isCurrent(connection, structures, statements)) {
                    if (create != null) {
                        underCreationLock(connection, structures.first().first, wait) {
                            create(emptySet())
                        }
                    }
                } else {
                    creating(connection, structures.first().first, wait) {
                        val created = structures.mapNotNullTo(HashSet()) { (structure, version) ->
                            structure.takeIf { claimStructure(connection, structure, version) }
                        }
                        PostgresSchema.execute(connection, statements)
                        create?.invoke(created)
                    }
                }
            },
        ) {
            val exists = structures.map { (structure, version) -> validate(connection, structure, version) }.all { it }
            if (exists) {
                PostgresKeys.check(connection, listOf(FORMAT_TABLE) + statements)
            }
            exists
        }
        return true
    }

    /**
     * Makes sure of the structure [missing] names under a [ddl] that checks: [create]s it, which is idempotent, when
     * the ddl creates, then [validate]s it, which answers whether it exists; one that does not is refused, naming it.
     */
    private fun ensure(ddl: Ddl, missing: String, create: () -> Unit, validate: () -> Boolean) {
        if (ddl.creates) create()
        check(validate()) {
            if (ddl.creates) {
                "$missing does not exist after its creation."
            } else {
                "$missing does not exist, and the store only validates its schema (ddl validate): create it first, " +
                    "with ddl auto once or the migration tool."
            }
        }
    }

    /**
     * Whether every structure in [structures] exists and is recorded in [TABLE] at its expected version, and nothing
     * any statement in [statements] makes is missing: read from the catalog before taking the table's schema lock so a
     * current schema never waits on [PostgresSchema.locked] (#8519).
     */
    private fun isCurrent(
        connection: Connection,
        structures: List<Pair<String, Int>>,
        statements: List<String>,
    ): Boolean =
        structures.all { (structure, version) -> validate(connection, structure, version) } &&
            statements.none { PostgresSchema.missing(connection, it) }

    /**
     * Checks [structures] (name to expected format version), those a registry lists among them, before a store reads or
     * writes them: one recorded at another version is refused under every [ddl], so skipping DDL never lets this
     * version read or write a format it does not know, and an existing table without a record is refused under a ddl
     * that checks. Looks up [TABLE] across `current_schemas(false)` and each structure across `search_path` ([found],
     * via `to_regclass`), matching the unqualified statements that run on [connection] (#11070); when more than one
     * schema on `search_path` holds [TABLE], refuses any structure whose own schema's [TABLE] is shadowed by an earlier
     * schema's [TABLE], while still allowing standard multi-service paths such as `"$user", public` where every
     * resolved table shares the active [TABLE]'s schema. Returns the structures the caller need not check again: those
     * whose record was present and matched, and under [Ddl.NONE], whose schema is someone else's, the tables that exist
     * without one. Wow records a table's format in the transaction that creates it, so such a table is not its own and
     * gets no record later. A structure that does not exist yet is not among them: it may be made in another format.
     */
    internal fun validateRegistered(
        connection: Connection,
        ddl: Ddl,
        structures: List<Pair<String, Int>>,
    ): Set<String> {
        if (structures.isEmpty()) return emptySet()
        val format = formatTableOnPath(connection)
        val stored = if (format != PathFormat.ABSENT) {
            recordedAll(connection, structures.map { it.first })
        } else {
            emptyMap()
        }
        val verified = HashSet<String>(stored.size)
        for ((structure, version) in structures) {
            checkUnshadowed(connection, format, structure)
            val actual = stored[structure] ?: if (found(connection, structure)) {
                // Re-read wow_format after observing the table so a concurrent schema-creation transaction that
                // committed both between recordedAll and found is not mistaken for an unrecorded table.
                val rereadFormat = formatTableOnPath(connection)
                checkUnshadowed(connection, rereadFormat, structure)
                val reread = if (rereadFormat != PathFormat.ABSENT) recorded(connection, structure) else null
                reread ?: version.also {
                    check(!ddl.checks) { unrecorded(structure) }
                }
            } else {
                continue
            }
            checkVersion(structure, actual, version)
            verified.add(structure)
        }
        return verified
    }

    /** The refusal of [structure], a table that exists without a record in [TABLE]. */
    private fun unrecorded(structure: String): String =
        "$structure exists without a format record: Wow did not record its layout, so it is not read. " +
            "Drop it, or restore its record with it."

    private fun checkVersion(structure: String, stored: Int, version: Int) = check(stored == version) {
        "$structure is stored in format $stored; this version of Wow reads format $version. " +
            "Open it with the version of Wow that wrote it, or start from an empty store."
    }

    /**
     * Whether [structure] exists, recorded at [version]; refuses one recorded at another version, and a table that
     * exists without a record.
     */
    fun validate(connection: Connection, structure: String, version: Int): Boolean {
        // Check table existence before wow_format: schema creation claims wow_format and creates the table in one
        // atomic transaction (under CREATION_LOCK), so reading exists first guarantees an autocommit reader can never
        // observe a missing format record before a concurrent commit and then observe the created table after it.
        val exists = tableOrMissing(connection, structure)
        val stored = if (tableOrMissing(connection, TABLE)) recorded(connection, structure) else null
        if (stored == null) {
            check(!exists) { unrecorded(structure) }
            return false
        }
        checkVersion(structure, stored, version)
        return exists
    }

    /**
     * Runs [block], which claims and creates structures, in one transaction under an advisory lock, so that nodes and
     * threads creating one structure at once neither race its format record nor `CREATE TABLE IF NOT EXISTS` (which
     * can fail on a concurrent create). Rolls back whatever [block] did when it fails, and leaves [connection] in the
     * autocommit mode it found it in. Each lock it waits for, the advisory one and [table]'s, it waits
     * for at most [wait]'s timeout, and tries again as [PostgresSchema.retrying] says. It holds [table]'s
     * schema lock meanwhile ([PostgresSchema.locked]), taken before the transaction opens.
     */
    internal fun <T> creating(
        connection: Connection,
        table: String,
        wait: PostgresSchema.LockWait = PostgresSchema.LockWait.DEFAULT,
        block: () -> T,
    ): T = PostgresTimeouts.ddl(connection) {
        PostgresSchema.retrying(connection, table, wait) {
            PostgresSchema.locked(connection, table, wait) {
                inCreationTransaction(connection, wait, block)
            }
        }
    }

    /**
     * Runs [block] in one transaction under [CREATION_LOCK] without taking [table]'s schema lock
     * ([PostgresSchema.locked]): used when the catalog already holds the tables and indexes and only a store's
     * side-record (a registry row, partition counters) needs the creation lock (#8519).
     */
    private fun <T> underCreationLock(
        connection: Connection,
        table: String,
        wait: PostgresSchema.LockWait,
        block: () -> T,
    ): T = PostgresTimeouts.ddl(connection) {
        PostgresSchema.retrying(connection, table, wait) {
            inCreationTransaction(connection, wait, block)
        }
    }

    private fun <T> inCreationTransaction(
        connection: Connection,
        wait: PostgresSchema.LockWait,
        block: () -> T,
    ): T = inTransaction(connection) { bound ->
        PostgresSchema.boundLockWaits(bound, wait)
        bound.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { lock ->
            lock.setLong(1, CREATION_LOCK)
            lock.executeQuery().close()
        }
        block()
    }

    /** Sentinel default for [schema]'s `create` callback so a no-op skips [underCreationLock] on a current schema. */
    private val NO_CREATE: () -> Unit = {}

    /** The format records' table. */
    private const val FORMAT_TABLE =
        "CREATE TABLE IF NOT EXISTS $TABLE (structure text COLLATE \"C\" CONSTRAINT \"${TABLE}__pkey\" PRIMARY KEY, version integer NOT NULL)"

    /** The key of the advisory lock [creating] takes. */
    internal const val CREATION_LOCK = 0x776f775f666d74L

    private fun recorded(connection: Connection, structure: String): Int? =
        connection.prepareStatement("SELECT version FROM $TABLE WHERE structure = ?").use { query ->
            query.setString(1, structure)
            query.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else null }
        }

    private fun recordedAll(connection: Connection, structures: Collection<String>): Map<String, Int> {
        val unique = structures.distinct()
        if (unique.isEmpty()) return emptyMap()
        if (unique.size == 1) {
            val only = unique.single()
            return recorded(connection, only)?.let { mapOf(only to it) } ?: emptyMap()
        }
        val placeholders = unique.joinToString(", ") { "?" }
        return connection.prepareStatement("SELECT structure, version FROM $TABLE WHERE structure IN ($placeholders)")
            .use { query ->
                unique.forEachIndexed { index, name -> query.setString(index + 1, name) }
                query.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) {
                            put(rows.getString(1), rows.getInt(2))
                        }
                    }
                }
            }
    }

    private enum class PathFormat { ABSENT, SINGLE, MULTIPLE }

    /**
     * How many [TABLE] relations exist across `current_schemas(false)` on [connection]: none ([PathFormat.ABSENT]),
     * one verified table ([PathFormat.SINGLE], requiring no shadowing checks), or more than one ([PathFormat.MULTIPLE],
     * after verifying the active [TABLE] is a table).
     */
    private fun formatTableOnPath(connection: Connection): PathFormat {
        val kinds = connection.prepareStatement(KINDS_ON_SEARCH_PATH).use { query ->
            query.setString(1, TABLE)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(rows.getString(1))
                    }
                }
            }
        }
        return when (kinds.size) {
            0 -> PathFormat.ABSENT
            1 -> {
                isTable(TABLE, kinds.single())
                PathFormat.SINGLE
            }
            else -> {
                found(connection, TABLE)
                PathFormat.MULTIPLE
            }
        }
    }

    /**
     * When [format] is [PathFormat.MULTIPLE], refuses [structure] if its resolved schema holds a [TABLE] distinct from
     * the active `to_regclass('wow_format')` (so an earlier schema's [TABLE] can never silently shadow a later schema's
     * format record).
     */
    private fun checkUnshadowed(connection: Connection, format: PathFormat, structure: String) {
        if (format != PathFormat.MULTIPLE) return
        connection.prepareStatement(SHADOWED_FORMAT).use { query ->
            query.setString(1, structure)
            query.executeQuery().use { rows ->
                if (rows.next()) {
                    val tableSchema = rows.getString(1)
                    val activeSchema = rows.getString(2)
                    error(
                        "$structure is in schema $tableSchema, whose $TABLE is shadowed by $activeSchema.$TABLE on " +
                            "search_path: point currentSchema or search_path at the schema holding this service's " +
                            "tables (do not drop $TABLE).",
                    )
                }
            }
        }
    }

    /** Whether a statement naming [name] finds it as a table, in any schema of the search path. */
    private fun found(connection: Connection, name: String): Boolean =
        isTable(name, relationKind(connection, name, KIND_ON_PATH))

    /** Whether [name] exists in the current schema as a table; refuses when another kind of relation holds the name. */
    private fun tableOrMissing(connection: Connection, name: String): Boolean =
        isTable(name, relationKind(connection, name, KIND_IN_CURRENT_SCHEMA))

    private fun isTable(name: String, kind: String?): Boolean {
        if (kind == null) return false
        check(kind in PostgresSchema.Kind.TABLE.relkinds) {
            "$name exists as ${PostgresSchema.describeKind(kind)}, not a table: Wow cannot use it."
        }
        return true
    }

    /** The `pg_class.relkind` of [name] as [sql] looks for it (so an ungranted relation is not hidden), or null. */
    private fun relationKind(connection: Connection, name: String, sql: String): String? =
        connection.prepareStatement(sql).use { query ->
            query.setString(1, name)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }

    private const val KIND_IN_CURRENT_SCHEMA =
        "SELECT c.relkind::text FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
            "WHERE n.nspname = current_schema() AND c.relname = ?"

    /** `starts_with`, not `LIKE`: the names' `_` would be a wildcard. */
    private const val RECORDED_IN_CURRENT_SCHEMA =
        "SELECT f.structure FROM $TABLE f JOIN pg_class c ON c.relname = f.structure " +
            "JOIN pg_namespace n ON n.oid = c.relnamespace " +
            "WHERE n.nspname = current_schema() AND starts_with(f.structure, ?) ORDER BY f.structure"

    private const val KIND_ON_PATH = "SELECT c.relkind::text FROM pg_class c WHERE c.oid = to_regclass(?)"

    private const val KINDS_ON_SEARCH_PATH =
        "SELECT c.relkind::text FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
            "WHERE c.relname = ? AND n.nspname = ANY(current_schemas(false))"

    private const val SHADOWED_FORMAT =
        "SELECT n.nspname, a.nspname FROM pg_class s " +
            "JOIN pg_class f ON f.relnamespace = s.relnamespace AND f.relname = '$TABLE' " +
            "JOIN pg_namespace n ON n.oid = s.relnamespace " +
            "JOIN pg_class active ON active.oid = to_regclass('$TABLE') " +
            "JOIN pg_namespace a ON a.oid = active.relnamespace " +
            "WHERE s.oid = to_regclass(?) AND f.oid <> active.oid"

    /**
     * Whether [table] exists in the current schema as a table; another kind of relation of the name is not refused, as
     * [tableOrMissing] refuses it, but is no table.
     */
    internal fun tableExists(connection: Connection, table: String): Boolean =
        relationKind(connection, table, KIND_IN_CURRENT_SCHEMA) in PostgresSchema.Kind.TABLE.relkinds

    /**
     * The structures recorded in [TABLE] whose names start with [prefix] and that the current schema holds a relation
     * of, by name. One recorded whose table was dropped, a retired type's, is left out: there is nothing to check, and
     * nothing to create again. The relation's kind is not looked at, so that one that is no table is refused by whoever
     * checks the structure ([schema]).
     */
    internal fun recordedTables(connection: Connection, prefix: String): List<String> =
        connection.prepareStatement(RECORDED_IN_CURRENT_SCHEMA).use { query ->
            query.setString(1, prefix)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(rows.getString(1))
                    }
                }
            }
        }

    /** Whether a statement on [connection] that names [table], quoted, finds it, wherever its search path has it. */
    internal fun finds(connection: Connection, table: String): Boolean =
        connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { query ->
            query.setString(1, table)
            query.executeQuery().use { it.next() && it.getBoolean(1) }
        }
}
