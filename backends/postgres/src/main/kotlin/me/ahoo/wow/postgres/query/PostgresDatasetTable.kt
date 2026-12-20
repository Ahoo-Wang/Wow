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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import java.time.Duration

/** The family of a PostgreSQL column's type: what decides its capabilities, SQL comparison and JSON output. */
internal enum class PostgresDatasetTypeFamily {
    STRING,
    INTEGER,
    FLOAT,
    DECIMAL,
    BOOLEAN,
    DATE,
    TIMESTAMP,

    /** `text[]` / `varchar[]` / `bpchar[]`, the one array a dataset column may be: several strings per record. */
    STRING_ARRAY,

    /** Any other PostgreSQL type a dataset column does not support. */
    UNSUPPORTED,
}

/** What `pg_catalog` proves about whether a dataset column holds NULL. */
internal enum class PostgresDatasetNullability {
    /** A table's (or a partitioned table's) `NOT NULL` column, which PostgreSQL enforces: never NULL. */
    NOT_NULL,

    /** A column the catalog declares nullable: a table's or a foreign table's without `NOT NULL`. */
    NULLABLE,

    /**
     * A column whose NULLs the catalog does not prove either way: every column of a view or a materialized view, which
     * record no `NOT NULL`, a foreign table's `NOT NULL` column, which PostgreSQL does not enforce, and a table's
     * `NOT NULL` column that does not hold for every row a read returns (a foreign descendant, a descendant without
     * it, an unvalidated not-null constraint, #9993). It may hold NULL, while a declaration that it holds none, or a
     * key on it, is the dataset author's to make.
     */
    UNPROVEN,
    ;

    companion object {
        /**
         * The nullability of a column of a relation of kind [relkind] whose `attnotnull` is [notNull], [unenforced]
         * when that `NOT NULL` does not hold for every row a read of the relation returns.
         */
        fun of(relkind: Char, notNull: Boolean, unenforced: Boolean = false): PostgresDatasetNullability = when {
            relkind == 'v' || relkind == 'm' -> UNPROVEN
            !notNull -> NULLABLE
            relkind == 'f' || unenforced -> UNPROVEN
            else -> NOT_NULL
        }
    }
}

/** One column of a PostgreSQL dataset table or view, as read from `pg_attribute` and `pg_type`. */
internal data class PostgresDatasetColumn(
    val name: String,
    val typeName: String,
    val nullability: PostgresDatasetNullability,
    val isEnum: Boolean = false,
) {
    val family: PostgresDatasetTypeFamily = familyOf(typeName, isEnum)

    /** Whether the column may hold NULL: every column but one the catalog proves `NOT NULL`. */
    val mayHoldNull: Boolean
        get() = nullability != PostgresDatasetNullability.NOT_NULL

    val quoted: String = quotePostgresIdentifier(name)

    /** Whether the column holds several strings per record. */
    val array: Boolean
        get() = family == PostgresDatasetTypeFamily.STRING_ARRAY

    /** Whether the column stores instants natively (`date`, `timestamp`, `timestamptz`). */
    val temporal: Boolean
        get() = family == PostgresDatasetTypeFamily.DATE || family == PostgresDatasetTypeFamily.TIMESTAMP

    /** Whether values of this column are numbers (`integer`, `float`, `decimal`). */
    val numeric: Boolean
        get() = family == PostgresDatasetTypeFamily.INTEGER ||
            family == PostgresDatasetTypeFamily.FLOAT ||
            family == PostgresDatasetTypeFamily.DECIMAL

    /**
     * The column expression used for comparisons, sorts and text operations: strings compare by code point
     * (`COLLATE "C"`), `uuid`/enums/padded chars cast to `text` first, and temporal columns normalize to UTC
     * `timestamptz`.
     */
    val compared: String
        get() = when (family) {
            PostgresDatasetTypeFamily.STRING -> if (typeName == "text" || typeName == "varchar") {
                "($quoted COLLATE \"C\")"
            } else {
                "($quoted::text COLLATE \"C\")"
            }
            PostgresDatasetTypeFamily.DATE -> "(($quoted::timestamp) AT TIME ZONE 'UTC')"
            PostgresDatasetTypeFamily.TIMESTAMP -> if (typeName == "timestamptz") {
                quoted
            } else {
                "($quoted AT TIME ZONE 'UTC')"
            }
            else -> quoted
        }

    /** The `timestamptz` instant expression for date bucketing and differences. */
    val instant: String
        get() = when (family) {
            PostgresDatasetTypeFamily.DATE -> "(($quoted::timestamp) AT TIME ZONE 'UTC')"
            PostgresDatasetTypeFamily.TIMESTAMP -> if (typeName == "timestamptz") {
                quoted
            } else {
                "($quoted AT TIME ZONE 'UTC')"
            }
            else -> throw QueryExecutionException("Column [$name] of type [$typeName] is not a temporal column.")
        }

    companion object {
        private val STRING_TYPES = setOf("text", "varchar", "bpchar", "name", "citext", "uuid")
        private val INTEGER_TYPES = setOf("int2", "int4", "int8")
        private val FLOAT_TYPES = setOf("float4", "float8")
        private val TIMESTAMP_TYPES = setOf("timestamp", "timestamptz")
        private val STRING_ARRAY_TYPES = setOf("_text", "_varchar", "_bpchar")

        fun familyOf(typeName: String, isEnum: Boolean): PostgresDatasetTypeFamily = when {
            isEnum || typeName in STRING_TYPES -> PostgresDatasetTypeFamily.STRING
            typeName in INTEGER_TYPES -> PostgresDatasetTypeFamily.INTEGER
            typeName in FLOAT_TYPES -> PostgresDatasetTypeFamily.FLOAT
            typeName == "numeric" -> PostgresDatasetTypeFamily.DECIMAL
            typeName == "bool" -> PostgresDatasetTypeFamily.BOOLEAN
            typeName == "date" -> PostgresDatasetTypeFamily.DATE
            typeName in TIMESTAMP_TYPES -> PostgresDatasetTypeFamily.TIMESTAMP
            typeName in STRING_ARRAY_TYPES -> PostgresDatasetTypeFamily.STRING_ARRAY
            else -> PostgresDatasetTypeFamily.UNSUPPORTED
        }
    }
}

/** A PostgreSQL table, view, materialized view, or foreign table as `pg_catalog` describes it. */
internal class PostgresDatasetTable(
    val schema: String,
    val name: String,
    columns: List<PostgresDatasetColumn>,
) {
    val columns: Map<String, PostgresDatasetColumn> = columns.associateBy(PostgresDatasetColumn::name)

    /** `"schema"."table"`, quoted. */
    val qualifiedName: String = "${quotePostgresIdentifier(schema)}.${quotePostgresIdentifier(name)}"

    /** The column [name], which the compiled schema bound; a missing one means the relation changed under it. */
    fun column(name: String): PostgresDatasetColumn =
        columns[name] ?: throw QueryExecutionException("Column [$name] is not in table [$schema.${this.name}].")

    /**
     * An alias distinct from every column of this relation and every [taken] name, so an internal column never
     * collides with a declared field.
     */
    fun ownName(name: String, taken: Set<String> = emptySet()): String =
        generateSequence(name) { "_$it" }.first { it !in columns && it !in taken }

    override fun toString(): String = "PostgresDatasetTable($schema.$name)"
}

/** Raised when a dataset's table or view does not exist in `pg_catalog`. */
internal class PostgresTableMissingException(val schema: String, val table: String) :
    RuntimeException("PostgreSQL relation [$schema.$table] does not exist.") {
    fun unavailable(): QuerySchemaUnavailableException = QuerySchemaUnavailableException(message ?: toString(), this)
}

/**
 * A PostgreSQL relation's metadata, [load]ed from `pg_catalog` at most once per [ttl].
 *
 * Callers finding no fresh metadata share one in-flight load; failed loads are not cached so subsequent reads after
 * DDL changes recover immediately, and cancelling the leading caller leaves the load to any waiter.
 */
internal class PostgresDatasetTableMetadata(
    private val ttl: Duration,
    private val clock: () -> Long = System::nanoTime,
    private val load: suspend () -> PostgresDatasetTable,
) {
    @Volatile
    private var cached: Pair<PostgresDatasetTable, Long>? = null

    private var loading: CompletableDeferred<PostgresDatasetTable?>? = null

    /** The relation metadata, reloaded once [ttl] has elapsed since the previous load. */
    suspend fun table(): PostgresDatasetTable {
        while (true) {
            val (pending, leads) = synchronized(this) {
                fresh()?.let { return it }
                val running = loading
                if (running != null) {
                    running to false
                } else {
                    CompletableDeferred<PostgresDatasetTable?>().also { loading = it } to true
                }
            }
            (if (leads) lead(pending) else pending.await())?.let { return it }
        }
    }

    private fun fresh(): PostgresDatasetTable? =
        cached?.takeIf { (_, readAt) -> clock() - readAt < ttl.toNanos() }?.first

    @Suppress("TooGenericExceptionCaught")
    private suspend fun lead(pending: CompletableDeferred<PostgresDatasetTable?>): PostgresDatasetTable {
        try {
            val table = load().also { cached = it to clock() }
            settle(pending) { it.complete(table) }
            return table
        } catch (cancelled: CancellationException) {
            settle(pending) { it.complete(null) }
            throw cancelled
        } catch (failure: Throwable) {
            settle(pending) { it.completeExceptionally(failure) }
            throw failure
        }
    }

    private inline fun settle(
        pending: CompletableDeferred<PostgresDatasetTable?>,
        end: (CompletableDeferred<PostgresDatasetTable?>) -> Unit,
    ) {
        synchronized(this) { loading = null }
        end(pending)
    }
}

/** Double-quotes a PostgreSQL identifier, escaping embedded double quotes and rejecting NUL characters. */
internal fun quotePostgresIdentifier(identifier: String): String {
    require(identifier.isNotEmpty() && '\u0000' !in identifier) {
        "Invalid PostgreSQL identifier [$identifier]."
    }
    return "\"" + identifier.replace("\"", "\"\"") + "\""
}
