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

import java.sql.Connection
import java.sql.SQLException

/**
 * The shape of a store's tables as its schema statements make them, compared with the catalog: each column a
 * `CREATE TABLE` declares, by its type, its collation, whether it is `NOT NULL` and its default expression, each
 * `CHECK` constraint it declares, by its definition (under whatever name), and each index a `CREATE INDEX`
 * makes, by its whole definition (`pg_get_indexdef`: its uniqueness, method, columns, their collations and operator
 * classes, and its predicate). The stores depend on each: a key column of another collation orders a cursor's pages,
 * and compares its keys, otherwise than the code reads them; a nullable column the code writes as never null, a
 * missing or different column default (such as the ledger's `revision` or the snapshot registry's `removed` and
 * `generation`, which inserts omit), or an index of another predicate, answers or writes otherwise than the code
 * expects. `CREATE TABLE IF NOT EXISTS` leaves a table that exists as it is, so a table made by hand, or changed
 * since, would pass unseen; [check] refuses it.
 *
 * The reference is the statements themselves: they are run again, in a transaction that is always rolled back, on
 * temporary tables of the same names ([reference]), and the catalog compares the two, so the comparison reads what
 * PostgreSQL makes of the statements, never a parse of their text. A temporary table takes no lock on the store's
 * tables, and needs only the `TEMPORARY` privilege, which PostgreSQL grants to every role by default.
 *
 * By design, the comparison checks what Wow's statements declare rather than forbidding additions:
 * - **Extra columns** the table has beyond what the statements declare are not compared, so a rolling upgrade or
 *   rollback within a format (where a newer version added an additive column) and operator-added auxiliary columns do
 *   not refuse startup.
 * - **Extra `CHECK` constraints** beyond those the statements declare pass for the same reason: a newer version within
 *   a format, or an operator on an auxiliary column, may add one without breaking older nodes.
 * - **Unique keys** are checked by [PostgresKeys] as sets of key columns (in any order, under whatever name they were
 *   restored, with no predicate or expression), because uniqueness enforcement and `ON CONFLICT` index inference depend
 *   only on the set of key columns.
 * - **Whether a table is `UNLOGGED`** is not compared, the reference being temporary: the one store whose table must be
 *   checks it ([me.ahoo.wow.postgres.subscription.PostgresDatabaseLife]).
 * - **`wow_format` itself** is included by [PostgresFormat.schema], so its primary key and columns are checked beside
 *   the store's own tables.
 */
internal object PostgresShape {
    private val CREATE_TABLE = Regex(
        """^(\s*)CREATE\s+(?:UNLOGGED\s+)?TABLE\s+IF\s+NOT\s+EXISTS\s+("[^"]+"|[\w.]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val CONCURRENTLY = Regex("""\bINDEX\s+CONCURRENTLY\b""", RegexOption.IGNORE_CASE)

    /**
     * The schema an index's definition qualifies its table with: the store's, or `pg_temp` for a temporary one, as
     * `pg_get_indexdef` writes it (`CREATE [UNIQUE] INDEX <name> ON [ONLY] [<schema>.]<table> USING …`).
     */
    private val QUALIFIED_TABLE = Regex(""" ON (ONLY )?(?:"(?:[^"]|"")+"|[a-z_][a-z0-9_$]*)\.(?=\S+ USING )""")

    /**
     * The schema a `nextval` default qualifies its sequence with: the store's (when shadowed by the temporary table's
     * own sequence during [reference]), or `pg_temp`, as `pg_get_expr` writes it
     * (`nextval('[<schema>.]<sequence>'::regclass)`).
     */
    private val QUALIFIED_NEXTVAL =
        Regex("""\bnextval\('(?:"(?:[^"]|"")+"|[a-z_][a-z0-9_$]*)\.(?=[^']+'::regclass\))""")

    /** A default of literal `NULL` (with or without its type cast), equivalent to declaring no default. */
    private val NULL_DEFAULT = Regex("""^NULL(?:::(?:"(?:[^"]|"")+"|[a-z0-9_ .\[\]()])+)?$""", RegexOption.IGNORE_CASE)

    /**
     * An integer literal cast to an integer type (`'0'::bigint`, `0::bigint`, `'-1'::integer`), which PostgreSQL's
     * `pg_get_expr` writes differently from an uncast integer literal (`0`) even though the default is the same value.
     */
    private val INTEGER_CAST = Regex("""^'?(-?\d+)'?::(?:bigint|integer|smallint)$""", RegexOption.IGNORE_CASE)

    /** A boolean literal cast to `boolean` (`'false'::boolean`, `'true'::boolean`). */
    private val BOOLEAN_CAST = Regex("""^'?(true|false)'?::boolean$""", RegexOption.IGNORE_CASE)

    /** The SQLSTATE of a privilege the role lacks. */
    private const val INSUFFICIENT_PRIVILEGE = "42501"

    /**
     * A column as the catalog reads it: its type with its modifier, its collation ("" for none), `NOT NULL`, and its
     * normalized default expression (null for none or literal `NULL`).
     */
    data class Column(val type: String, val collation: String, val notNull: Boolean, val default: String? = null) {
        override fun toString(): String = buildString {
            append(type)
            if (collation.isNotEmpty()) append(" COLLATE \"").append(collation).append('"')
            if (notNull) append(" NOT NULL")
            if (default != null) append(" DEFAULT ").append(default)
        }
    }

    /**
     * Refuses, naming every difference and the fix, a table of [statements] whose columns or indexes differ from the
     * ones the statements make. Each table and index is to exist already: [PostgresKeys.check] refuses a missing one
     * first.
     */
    fun check(connection: Connection, statements: List<String>) {
        val differences = differences(connection, statements)
        check(differences.isEmpty()) {
            "The tables differ from the schema this version of Wow makes and relies on: " +
                "${differences.joinToString("; ")}. Restore them as Wow's schema creates them, or start from an " +
                "empty store."
        }
    }

    /** What differs between the tables of [statements] and what the statements make, one line each. */
    fun differences(connection: Connection, statements: List<String>): List<String> {
        val tables = statements.mapNotNull { CREATE_TABLE.find(it)?.groupValues?.get(2) }
        if (tables.isEmpty()) {
            return emptyList()
        }
        val tableNames = tables.mapTo(HashSet(), PostgresSchema::unquoted)
        // Only what is made on a table these statements create is made again: anything else would name the store's.
        val made = statements.filter { PostgresSchema.unquoted(PostgresSchema.target(it).table) in tableNames }
        val indexes = PostgresKeys.indexes(made).map { it.name }
        // The store's tables and indexes are resolved before the temporary ones of the same names hide them.
        val stored = (tables + indexes).associateWith { relation(connection, it) }
        return reference(connection, made) {
            tables.flatMap { table ->
                val reference = temporary(connection, table)
                val actualChecks = checks(connection, stored[table])
                columnDifferences(table, columns(connection, stored[table]), columns(connection, reference)) +
                    (checks(connection, reference) - actualChecks)
                        .map { "${PostgresSchema.unquoted(table)} lacks $it" }
            } + indexes.mapNotNull { index ->
                val declared = definition(connection, temporary(connection, index))
                indexDifference(index, definition(connection, stored[index]), declared)
            }
        }
    }

    private fun columnDifferences(
        table: String,
        actual: Map<String, Column>,
        declared: Map<String, Column>,
    ): List<String> =
        declared.mapNotNull { (name, column) ->
            val found = actual[name]
            when {
                found == null -> "${PostgresSchema.unquoted(table)} lacks the column $name ($column)"
                found != column -> "${PostgresSchema.unquoted(table)}.$name is $found, where Wow's schema makes $column"
                else -> null
            }
        }

    private fun indexDifference(index: String, actual: String?, declared: String?): String? = when {
        declared == null || actual == declared -> null
        actual == null -> "${PostgresSchema.unquoted(index)} does not exist; Wow's schema makes $declared"
        else -> "${PostgresSchema.unquoted(index)} is $actual, where Wow's schema makes $declared"
    }

    /**
     * Runs [statements] on temporary tables of their names (a `CREATE TABLE IF NOT EXISTS` becomes a `CREATE TEMP
     * TABLE`, which every later statement then names first) and returns [block]'s answer, read meanwhile; the
     * transaction, or the savepoint within the caller's, is rolled back either way, so nothing of it stays.
     */
    private fun <T> reference(connection: Connection, statements: List<String>, block: () -> T): T {
        val original = connection.autoCommit
        connection.autoCommit = false
        val savepoint = if (original) null else connection.setSavepoint()
        var primary: Throwable? = null
        try {
            try {
                val current = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT current_setting('search_path')").use { rows ->
                        if (rows.next()) rows.getString(1) else null
                    }
                }
                connection.prepareStatement("SELECT set_config('search_path', ?, true)").use { setPath ->
                    setPath.setString(1, localSearchPath(current))
                    setPath.executeQuery().close()
                }
                connection.createStatement().use { statement ->
                    statements.forEach { statement.execute(temporaryOf(it)) }
                }
            } catch (denied: SQLException) {
                throw if (denied.sqlState == INSUFFICIENT_PRIVILEGE) {
                    IllegalStateException(
                        "Checking the tables against the schema this version of Wow makes runs its statements on " +
                            "temporary tables, which the store's role may not create: grant it TEMPORARY on the " +
                            "database (GRANT TEMPORARY ON DATABASE <database> TO <role>).",
                        denied,
                    )
                } else {
                    denied
                }
            }
            return block()
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (savepoint == null) {
                finishTransaction(connection, committed = false, original = original, primary = primary)
            } else {
                runCleanup(primary) { connection.rollback(savepoint) }
            }
        }
    }

    /**
     * [statement] made on temporary tables: a table is created as a temporary one (whose name resolves first, ahead
     * of the store's), and an index is built at once, never `CONCURRENTLY`, which a transaction cannot run.
     */
    private fun temporaryOf(statement: String): String =
        CREATE_TABLE.replace(statement) { "${it.groupValues[1]}CREATE TEMP TABLE ${it.groupValues[2]}" }
            .replace(CONCURRENTLY, "INDEX")

    /** The relation [name] resolves to, a table or an index, or null when there is none. */
    private fun relation(connection: Connection, name: String): Long? =
        connection.prepareStatement("SELECT to_regclass(?)::oid").use { query ->
            query.setString(1, name)
            query.executeQuery().use { rows ->
                if (rows.next()) rows.getLong(1).takeUnless { rows.wasNull() } else null
            }
        }

    /** The temporary relation [name], made by [reference]. */
    private fun temporary(connection: Connection, name: String): Long? =
        relation(connection, "pg_temp.${if (name.startsWith('"')) name else name.lowercase()}")

    /** The columns of the table [oid] by name; none when it does not exist. */
    private fun columns(connection: Connection, oid: Long?): Map<String, Column> {
        oid ?: return emptyMap()
        return connection.prepareStatement(
            """
            SELECT a.attname, format_type(a.atttypid, a.atttypmod), coalesce(c.collname, ''), a.attnotnull,
                pg_get_expr(d.adbin, d.adrelid)
            FROM pg_attribute a
            LEFT JOIN pg_collation c ON c.oid = a.attcollation
            LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum AND a.atthasdef
            WHERE a.attrelid = ?::oid AND a.attnum > 0 AND NOT a.attisdropped
            """.trimIndent(),
        ).use { query ->
            query.setLong(1, oid)
            query.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        put(
                            rows.getString(1),
                            Column(
                                rows.getString(2),
                                rows.getString(3),
                                rows.getBoolean(4),
                                normalizeDefault(rows.getString(5)),
                            ),
                        )
                    }
                }
            }
        }
    }

    /**
     * Normalizes a column default as `pg_get_expr` writes it: a literal `NULL` default is equivalent to none, integer
     * and boolean literal casts (`'0'::bigint`, `'false'::boolean`) normalize to their bare literals (`0`, `false`),
     * and a schema qualifying a `nextval` sequence (which differs between the store's schema and `pg_temp`) is
     * stripped.
     */
    internal fun normalizeDefault(expression: String?): String? {
        val trimmed = expression?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (NULL_DEFAULT.matches(trimmed)) return null
        INTEGER_CAST.matchEntire(trimmed)?.let { return it.groupValues[1] }
        BOOLEAN_CAST.matchEntire(trimmed)?.let { return it.groupValues[1].lowercase() }
        return trimmed.replace(QUALIFIED_NEXTVAL, "nextval('")
    }

    /** The `CHECK` constraints of the table [oid] as `pg_get_constraintdef` writes them, whatever their names. */
    private fun checks(connection: Connection, oid: Long?): Set<String> {
        oid ?: return emptySet()
        return connection.prepareStatement(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = ?::oid AND contype = 'c'",
        ).use { query ->
            query.setLong(1, oid)
            query.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) add(rows.getString(1))
                }
            }
        }
    }

    /**
     * The definition of the index [oid] (`pg_get_indexdef`) without the schema of its table, which differs between the
     * store's and the temporary one; null when it does not exist.
     */
    private fun definition(connection: Connection, oid: Long?): String? {
        oid ?: return null
        return connection.prepareStatement("SELECT pg_get_indexdef(?::oid)").use { query ->
            query.setLong(1, oid)
            query.executeQuery().use { rows ->
                if (!rows.next()) return null
                rows.getString(1)?.replace(QUALIFIED_TABLE, " ON $1")
            }
        }
    }

    /**
     * Puts `pg_temp` ahead of every other schema in [current] (`search_path`) so unqualified `CREATE INDEX` and
     * `ALTER TABLE` statements in [reference] always target the temporary tables, even on hardened databases whose
     * `search_path` places `pg_temp` after the application schema (e.g. `public, pg_temp`).
     */
    internal fun localSearchPath(current: String?): String {
        val rest = splitSearchPath(current).filterNot { entry ->
            val name = PostgresSchema.unquoted(entry)
            name.equals("pg_temp", ignoreCase = true) || name.startsWith("pg_temp_", ignoreCase = true)
        }
        return (listOf("pg_temp") + rest).joinToString(", ")
    }

    private fun splitSearchPath(searchPath: String?): List<String> {
        if (searchPath.isNullOrBlank()) return emptyList()
        val entries = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        var index = 0
        while (index < searchPath.length) {
            val ch = searchPath[index]
            if (ch == '"') {
                current.append(ch)
                if (quoted && index + 1 < searchPath.length && searchPath[index + 1] == '"') {
                    current.append('"')
                    index++
                } else {
                    quoted = !quoted
                }
            } else if (ch == ',' && !quoted) {
                current.toString().trim().takeIf { it.isNotEmpty() }?.let(entries::add)
                current.setLength(0)
            } else {
                current.append(ch)
            }
            index++
        }
        current.toString().trim().takeIf { it.isNotEmpty() }?.let(entries::add)
        return entries
    }
}
