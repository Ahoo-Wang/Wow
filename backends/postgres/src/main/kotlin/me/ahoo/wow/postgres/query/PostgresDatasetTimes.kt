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

import me.ahoo.wow.query.backend.parseIsoInstantOrNull
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryViolation
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.sql.ResultSet
import java.sql.SQLException
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Single source of truth for PostgreSQL dataset temporal reads, cursor positions, and pgjdbc infinity sentinels
 * (#10810, #11163).
 *
 * PostgreSQL's `date`, `timestamp`, and `timestamptz` columns can store `'infinity'` and `'-infinity'`. pgjdbc returns
 * them as [LocalDate.MAX]/[LocalDate.MIN], [LocalDateTime.MAX]/[LocalDateTime.MIN], and
 * [OffsetDateTime.MAX]/[OffsetDateTime.MIN] in both text and binary transfer. This object maps all three consistently
 * to [INFINITY] and [NEGATIVE_INFINITY], and translates pgjdbc [DateTimeException] read failures (such as BC leap days)
 * into named [QueryExecutionException]s.
 */
internal object PostgresDatasetTimes {
    const val INFINITY: String = "infinity"
    const val NEGATIVE_INFINITY: String = "-infinity"

    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    fun textOf(value: LocalDate): String = when (value) {
        LocalDate.MAX -> INFINITY
        LocalDate.MIN -> NEGATIVE_INFINITY
        else -> value.atStartOfDay(ZoneOffset.UTC).toInstant().toString()
    }

    fun textOf(value: LocalDateTime): String = when (value) {
        LocalDateTime.MAX -> INFINITY
        LocalDateTime.MIN -> NEGATIVE_INFINITY
        else -> value.toInstant(ZoneOffset.UTC).toString()
    }

    fun textOf(value: OffsetDateTime): String = when (value) {
        OffsetDateTime.MAX -> INFINITY
        OffsetDateTime.MIN -> NEGATIVE_INFINITY
        else -> value.toInstant().toString()
    }

    /** Reads a `date`, `timestamp`, or `timestamptz` [column] value from [row] into a JSON string or null node. */
    fun read(row: ResultSet, column: PostgresDatasetColumn): JsonNode {
        val text = readSafely(column) {
            when (column.family) {
                PostgresDatasetTypeFamily.DATE -> row.getObject(column.name, LocalDate::class.java)?.let(::textOf)
                PostgresDatasetTypeFamily.TIMESTAMP -> if (column.typeName == "timestamptz") {
                    row.getObject(column.name, OffsetDateTime::class.java)?.let(::textOf)
                } else {
                    row.getObject(column.name, LocalDateTime::class.java)?.let(::textOf)
                }
                else -> throw QueryExecutionException(
                    "Column [${column.name}] of type [${column.typeName}] is not a temporal column.",
                )
            }
        }
        return text?.let(nodes::stringNode) ?: nodes.nullNode()
    }

    /** Reads a temporal cursor sort key at [alias] from [row], refusing finite times before pgjdbc's earliest bound. */
    fun readPosition(row: ResultSet, alias: String, column: PostgresDatasetColumn): String? =
        readSafely(column) { row.getObject(alias, OffsetDateTime::class.java) }?.let { time ->
            when (time) {
                OffsetDateTime.MAX -> INFINITY
                OffsetDateTime.MIN -> NEGATIVE_INFINITY
                else -> time.toInstant().also { instant ->
                    if (instant < SqlParameter.TimestampTz.EARLIEST) {
                        throw QueryExecutionException(
                            "Query result [${column.name}] is before the earliest timestamp the driver can bind.",
                        )
                    }
                }.toString()
            }
        }

    /** Converts a cursor position token into a bindable [SqlParameter.TimestampTz], or rejects as invalid-cursor. */
    fun parameterOf(value: Any): SqlParameter.TimestampTz = when (value) {
        INFINITY -> SqlParameter.TimestampTz.INFINITY
        NEGATIVE_INFINITY -> SqlParameter.TimestampTz.NEGATIVE_INFINITY
        is String -> parseIsoInstantOrNull(value)?.let(SqlParameter.TimestampTz::ofOrNull)
            ?: throw QueryViolation.InvalidCursor.rejection()
        else -> throw QueryViolation.InvalidCursor.rejection()
    }

    private inline fun <T> readSafely(column: PostgresDatasetColumn, block: () -> T): T = try {
        block()
    } catch (error: DateTimeException) {
        throw unreadableTime(column, error)
    } catch (error: SQLException) {
        if (hasDateTimeCause(error)) throw unreadableTime(column, error)
        throw error
    }

    private fun hasDateTimeCause(error: Throwable): Boolean {
        var current: Throwable? = error.cause
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current is DateTimeException) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun unreadableTime(column: PostgresDatasetColumn, cause: Throwable): QueryExecutionException =
        QueryExecutionException(
            "Query result [${column.name}] holds a time the PostgreSQL driver cannot read.",
            cause,
        )

    private const val MAX_CAUSE_DEPTH = 16
}
