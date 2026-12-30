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

import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.Closing
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * One value bound to a `?` of a compiled statement. Every value of a query is bound, never written into the SQL
 * text; the text holds only the compiler's own words, the table's name and path segments checked against
 * [PostgresSnapshotQueryExpressions.SEGMENT].
 */
internal sealed interface SqlParameter {
    fun bind(statement: PreparedStatement, index: Int)

    data class Text(val value: String?) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) =
            if (value == null) statement.setNull(index, Types.VARCHAR) else statement.setString(index, value)
    }

    data class Numeric(val value: BigDecimal?) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) =
            if (value == null) statement.setNull(index, Types.NUMERIC) else statement.setBigDecimal(index, value)
    }

    /** A double, the operand of a computed value: the statement casts it (`?::float8`). */
    data class Float8(val value: Double) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) = statement.setDouble(index, value)
    }

    data class Int8(val value: Long?) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) =
            if (value == null) statement.setNull(index, Types.BIGINT) else statement.setLong(index, value)
    }

    data class Bool(val value: Boolean?) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) =
            if (value == null) statement.setNull(index, Types.BOOLEAN) else statement.setBoolean(index, value)
    }

    /**
     * A UTC timestamp with time zone (`timestamptz`) that pgjdbc binds accurately: either a finite instant in
     * [EARLIEST]..[LATEST] at PostgreSQL's microsecond resolution, or PostgreSQL's [INFINITY] / [NEGATIVE_INFINITY].
     */
    @ConsistentCopyVisibility
    data class TimestampTz private constructor(val value: OffsetDateTime) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) = statement.setObject(index, value)

        companion object {
            /** 4713-01-01 BC UTC: pgjdbc binds any earlier finite [OffsetDateTime] as `-infinity`. */
            val EARLIEST: Instant = Instant.parse("-4712-01-01T00:00:00Z")

            /** 294276-12-31 23:59:59.999999 UTC: PostgreSQL's last finite `timestamptz`. */
            val LATEST: Instant = Instant.parse("+294276-12-31T23:59:59.999999Z")

            val INFINITY = TimestampTz(OffsetDateTime.MAX)
            val NEGATIVE_INFINITY = TimestampTz(OffsetDateTime.MIN)

            /**
             * [instant] truncated down to PostgreSQL's microsecond resolution, or `null` when it falls outside
             * [EARLIEST]..[LATEST]. Truncating first prevents pgjdbc from rounding a sub-microsecond fraction half up
             * into the next microsecond (or past [LATEST]), and avoids `DateTimeException` on extreme instants.
             */
            fun ofOrNull(instant: Instant): TimestampTz? =
                instant.truncatedTo(ChronoUnit.MICROS).takeIf { it in EARLIEST..LATEST }
                    ?.let { TimestampTz(OffsetDateTime.ofInstant(it, ZoneOffset.UTC)) }
        }
    }

    /** A JSON text; the statement casts it (`?::jsonb`). */
    data class Json(val value: String) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) = statement.setString(index, value)
    }

    /** An SQL array of [elementType] (`text`, `numeric`, `int8`, `bool`); JSON texts are `text`, cast `?::jsonb[]`. */
    data class Array(val elementType: String, val values: List<Any>) : SqlParameter {
        override fun bind(statement: PreparedStatement, index: Int) =
            statement.setArray(index, statement.connection.createArrayOf(elementType, values.toTypedArray()))
    }
}

/** A compiled statement: its text and the values of its `?`s, in order. */
internal class SqlStatement(val sql: String, val parameters: List<SqlParameter>) {
    fun prepare(connection: Connection): PreparedStatement = connection.prepareStatement(sql).also { statement ->
        Closing.onFailure(listOf(statement)) {
            parameters.forEachIndexed { index, parameter -> parameter.bind(statement, index + 1) }
        }
    }

    /** Every row as [map] reads it, the driver fetching [fetchSize] of them at a time when given. */
    fun <T> list(connection: Connection, fetchSize: Int? = null, map: (ResultSet) -> T): List<T> =
        prepare(connection).use { prepared ->
            fetchSize?.let { prepared.fetchSize = it }
            prepared.executeQuery().use { rows ->
                val result = ArrayList<T>()
                while (rows.next()) result += map(rows)
                result
            }
        }

    /** The number its one row holds. */
    fun count(connection: Connection): Long = prepare(connection).use { prepared ->
        prepared.executeQuery().use { rows ->
            rows.next()
            rows.getLong(1)
        }
    }

    override fun toString(): String = sql
}

/** Collects the values of a statement as its text is written, left to right. */
internal class SqlParameters {
    val values = ArrayList<SqlParameter>()

    /** Binds [parameter] and returns its placeholder. */
    fun bind(parameter: SqlParameter): String {
        values += parameter
        return "?"
    }

    /**
     * The statement of [sql] with the values bound so far, refused here, before any request, as the storage's limit
     * ([QueryViolation.StorageUnsupported]) where PostgreSQL would fail it:
     * - more than [MAX_BIND_PARAMETERS] values, the most the protocol numbers: a long `in` or `contains-all` of a
     *   collection binds one value per operand;
     * - a text holding a NUL, which PostgreSQL's text cannot hold (22P05). A filter's operand never reaches here with
     *   one ([PostgresFilterCompiler] answers it without binding it, #7594); a value the store would have to answer
     *   with one, a group's `missingKey`, or a cursor's position, which no page of this store holds, does.
     */
    fun statement(sql: String): SqlStatement {
        if (values.size > MAX_BIND_PARAMETERS) {
            throw QueryViolation.StorageUnsupported(
                "a statement of ${values.size} values, past the $MAX_BIND_PARAMETERS PostgreSQL binds to one",
            ).rejection()
        }
        if (values.any(SqlParameter::holdsNul)) {
            throw QueryViolation.StorageUnsupported("a text holding a NUL, which PostgreSQL's text cannot hold")
                .rejection()
        }
        return SqlStatement(sql, values.toList())
    }

    companion object {
        /** The most values one statement binds: the protocol numbers them in 16 bits. */
        const val MAX_BIND_PARAMETERS: Int = 65_535
    }
}

/** Whether this value is a text, or an array of texts, holding a NUL. */
private fun SqlParameter.holdsNul(): Boolean = when (this) {
    is SqlParameter.Text -> value?.contains('\u0000') == true
    is SqlParameter.Array -> values.any { it is String && it.contains('\u0000') }
    else -> false
}
