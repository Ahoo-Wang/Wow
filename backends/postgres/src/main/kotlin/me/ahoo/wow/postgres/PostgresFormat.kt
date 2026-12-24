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
     * Records [structure], the table about to be created, at [version] when it has no version yet. Fails when it is
     * recorded at another version, or when the table already exists without a record.
     */
    fun claim(connection: Connection, structure: String, version: Int) {
        claimStructure(connection, structure, version)
    }

    /** [claim], returning whether [structure] did not yet exist as a table before this step. */
    private fun claimStructure(connection: Connection, structure: String, version: Int): Boolean {
        PostgresSchema.execute(connection, listOf(FORMAT_TABLE))
        val exists = tableOrMissing(connection, structure)
        val stored = recorded(connection, structure) ?: run {
            // The record is written before the table is created, so a table without one is not of a layout Wow recorded.
            check(!exists) {
                "$structure exists without a format record: Wow did not record its layout, so it is not read. " +
                    "Drop it, or restore its record with it."
            }
            connection.prepareStatement(
                "INSERT INTO $TABLE (structure, version) VALUES (?, ?) ON CONFLICT (structure) DO NOTHING",
            ).use { insert ->
                insert.setString(1, structure)
                insert.setInt(2, version)
                insert.executeUpdate()
            }
            checkNotNull(recorded(connection, structure))
        }
        check(stored == version) {
            "$structure is stored in format $stored; this version of Wow reads format $version. " +
                "Open it with the version of Wow that wrote it, or start from an empty store."
        }
        return !exists
    }

    /**
     * Makes sure of [structures] (each a table and its format version), made by [statements], as [ddl] says
     * ([ensure]): under `auto`, reads the catalog first and skips the table's schema lock when every structure is
     * recorded at its version and nothing [statements] make is missing (running only [create], when given, under
     * [CREATION_LOCK]); otherwise creating them claims them, runs [statements] through [PostgresSchema.execute], then
     * [create], in one transaction ([creating]); validating checks that each is recorded at its version and exists
     * ([validate]), and that `wow_format` and the tables have the keys, columns, defaults, `CHECK` constraints and
     * indexes [statements] declare ([PostgresKeys.check]): `auto` validates what it created or found too.
     */
    fun schema(
        connection: Connection,
        ddl: Ddl,
        structures: List<Pair<String, Int>>,
        statements: List<String>,
        wait: PostgresSchema.LockWait = PostgresSchema.LockWait.DEFAULT,
        create: () -> Unit = NO_CREATE,
    ) = schemaCreated(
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
    ) {
        if (!ddl.checks) {
            checkRecorded(connection, structures)
            return
        }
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
     * Checks that each of [structures] that has a record in [TABLE] is recorded at its expected format version: used
     * under [Ddl.NONE] so skipping DDL never lets this version read or write a structure recorded in an unsupported
     * format, while still allowing structures that do not yet exist or were created without [TABLE]. Returns the
     * structure names whose format record was present and matched.
     */
    internal fun checkRecorded(connection: Connection, structures: List<Pair<String, Int>>): Set<String> {
        if (structures.isEmpty() || !tableOrMissing(connection, TABLE)) return emptySet()
        val stored = recordedAll(connection, structures.map { it.first })
        val verified = HashSet<String>(stored.size)
        for ((structure, version) in structures) {
            val actual = stored[structure] ?: continue
            check(actual == version) {
                "$structure is stored in format $actual; this version of Wow reads format $version. " +
                    "Open it with the version of Wow that wrote it, or start from an empty store."
            }
            verified.add(structure)
        }
        return verified
    }

    /**
     * Checks dynamically discovered registry [structures] (name to expected format version): under a [ddl] that checks,
     * refuses any existing table lacking a format record or any structure recorded at another version; under
     * [Ddl.NONE], refuses any structure recorded at another version. Returns the structure names whose format record
     * was present and matched so callers can cache them.
     */
    internal fun validateRegistered(
        connection: Connection,
        ddl: Ddl,
        structures: List<Pair<String, Int>>,
    ): Set<String> {
        if (structures.isEmpty()) return emptySet()
        if (!ddl.checks) return checkRecorded(connection, structures)
        val stored = if (tableOrMissing(connection, TABLE)) {
            recordedAll(connection, structures.map { it.first })
        } else {
            emptyMap()
        }
        val verified = HashSet<String>(stored.size)
        for ((structure, version) in structures) {
            val actual = stored[structure] ?: if (tableOrMissing(connection, structure)) {
                // Re-read wow_format after observing the table so a concurrent schema-creation transaction that
                // committed both between recordedAll and tableOrMissing is not mistaken for an unrecorded table.
                val reread = if (tableOrMissing(connection, TABLE)) recorded(connection, structure) else null
                checkNotNull(reread) {
                    "$structure exists without a format record: Wow did not record its layout, so it is not read. " +
                        "Drop it, or restore its record with it."
                }
            } else {
                continue
            }
            check(actual == version) {
                "$structure is stored in format $actual; this version of Wow reads format $version. " +
                    "Open it with the version of Wow that wrote it, or start from an empty store."
            }
            verified.add(structure)
        }
        return verified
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
            check(!exists) {
                "$structure exists without a format record: Wow did not record its layout, so it is not read. " +
                    "Drop it, or restore its record with it."
            }
            return false
        }
        check(stored == version) {
            "$structure is stored in format $stored; this version of Wow reads format $version. " +
                "Open it with the version of Wow that wrote it, or start from an empty store."
        }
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

    /** Whether [name] exists in the current schema as a table; refuses when another kind of relation holds the name. */
    private fun tableOrMissing(connection: Connection, name: String): Boolean {
        val kind = relationKind(connection, name) ?: return false
        check(kind in PostgresSchema.Kind.TABLE.relkinds) {
            "$name exists as ${PostgresSchema.describeKind(kind)}, not a table: Wow cannot use it."
        }
        return true
    }

    /** The `pg_class.relkind` of [name] in the current schema (so an ungranted relation is not hidden), or null. */
    private fun relationKind(connection: Connection, name: String): String? =
        connection.prepareStatement(
            "SELECT c.relkind::text FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = current_schema() AND c.relname = ?",
        ).use { query ->
            query.setString(1, name)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }

    /** Whether [table] exists in the current schema (from `pg_class`, so an ungranted table is not hidden). */
    internal fun tableExists(connection: Connection, table: String): Boolean =
        connection.prepareStatement(
            "SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = current_schema() AND c.relname = ? AND c.relkind IN ('r', 'p')",
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { it.next() }
        }
}
