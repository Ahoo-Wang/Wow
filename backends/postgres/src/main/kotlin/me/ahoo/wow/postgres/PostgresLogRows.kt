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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import tools.jackson.core.io.JsonStringEncoder
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.util.HexFormat

/**
 * The rows of a context's log on PostgreSQL: a stream's columns as an append binds them ([bindStream]), and the stream
 * or entry a read gives back ([streamOf], [entryOf]). The events are one JSON array and the headers one JSON object,
 * so the log can be queried in place.
 */
internal class PostgresLogRows(private val context: String) {
    /** Binds [stream] and [transport] to [statement] from parameter [first] on: one per [AggregateLogTable.COLUMNS]. */
    fun bindStream(statement: PreparedStatement, first: Int, stream: EventStreamRecord, transport: ByteArray?) {
        var index = first
        statement.setString(index++, stream.ref.tenantId)
        statement.setString(index++, stream.ref.id)
        statement.setInt(index++, stream.version)
        statement.setString(index++, stream.commandId)
        statement.setString(index++, stream.requestId)
        statement.setString(index++, stream.commandType)
        statement.setLong(index++, stream.commitTime)
        statement.setString(index++, encodeEvents(stream.events))
        statement.setNullableString(index++, stream.scope.ownerId)
        statement.setNullableString(index++, stream.scope.spaceId)
        statement.setNullableString(index++, stream.causation?.correlationId)
        statement.setNullableString(index++, stream.causation?.causationId)
        statement.setString(index++, encodeHeaders(stream.headers))
        statement.setNullableString(index++, stream.keyChanges?.text)
        statement.setBytes(index++, transport)
        val operator = stream.operator
        statement.setNullableString(index++, operator?.id)
        statement.setNullableString(index++, operator?.tenantId)
        if (operator == null) {
            statement.setNull(index++, Types.BOOLEAN)
        } else {
            statement.setBoolean(index++, operator.actedElsewhere)
        }
        statement.setNullableString(index++, stream.access?.let(PostgresLogAccessColumn::text))
        stream.accessVersion?.let { statement.setInt(index++, it) } ?: statement.setNull(index++, Types.INTEGER)
        if (stream.accessVersion != null || stream.accessEpoch > 0) {
            statement.setInt(index++, stream.accessEpoch)
        } else {
            statement.setNull(index++, Types.INTEGER)
        }
        statement.setString(index, stream.appendId)
    }

    /**
     * Binds [group]'s streams to [statement] from parameter [first] on as arrays, one per [AggregateLogTable.COLUMNS],
     * in the group's order ([PostgresEventLogTables.appendGroupAcrossArrays]); the transports as hex text, which the
     * statement decodes: the driver binds no array of `bytea` given as objects.
     */
    fun bindStreamArrays(statement: PreparedStatement, connection: Connection, first: Int, group: List<Append>) {
        val columns = StreamColumnArrays(group.size)
        for (i in group.indices) {
            columns.fill(i, group[i])
        }
        columns.bind(statement, connection, first)
    }

    private class StreamColumnArrays(size: Int) {
        private val tenantIds = arrayOfNulls<String>(size)
        private val aggregateIds = arrayOfNulls<String>(size)
        private val versions = arrayOfNulls<Int>(size)
        private val commandIds = arrayOfNulls<String>(size)
        private val requestIds = arrayOfNulls<String>(size)
        private val commandTypes = arrayOfNulls<String>(size)
        private val commitTimes = arrayOfNulls<Long>(size)
        private val events = arrayOfNulls<String>(size)
        private val ownerIds = arrayOfNulls<String>(size)
        private val spaceIds = arrayOfNulls<String>(size)
        private val correlationIds = arrayOfNulls<String>(size)
        private val causationIds = arrayOfNulls<String>(size)
        private val headers = arrayOfNulls<String>(size)
        private val keyChanges = arrayOfNulls<String>(size)
        private val transports = arrayOfNulls<String>(size)
        private val operatorIds = arrayOfNulls<String>(size)
        private val operatorTenantIds = arrayOfNulls<String>(size)
        private val operatorActedElsewhere = arrayOfNulls<Boolean>(size)
        private val accesses = arrayOfNulls<String>(size)
        private val accessVersions = arrayOfNulls<Int>(size)
        private val accessEpochs = arrayOfNulls<Int>(size)
        private val appendIds = arrayOfNulls<String>(size)

        fun fill(i: Int, append: Append) {
            val stream = append.stream
            val ref = stream.ref
            tenantIds[i] = ref.tenantId
            aggregateIds[i] = ref.id
            versions[i] = stream.version
            commandIds[i] = stream.commandId
            requestIds[i] = stream.requestId
            commandTypes[i] = stream.commandType
            commitTimes[i] = stream.commitTime
            events[i] = encodeEvents(stream.events)
            ownerIds[i] = stream.scope.ownerId
            spaceIds[i] = stream.scope.spaceId
            stream.causation?.let {
                correlationIds[i] = it.correlationId
                causationIds[i] = it.causationId
            }
            headers[i] = encodeHeaders(stream.headers)
            keyChanges[i] = stream.keyChanges?.text
            transports[i] = append.transport?.let(HEX::formatHex)
            stream.operator?.let {
                operatorIds[i] = it.id
                operatorTenantIds[i] = it.tenantId
                operatorActedElsewhere[i] = it.actedElsewhere
            }
            accesses[i] = stream.access?.let(PostgresLogAccessColumn::text)
            accessVersions[i] = stream.accessVersion
            accessEpochs[i] = stream.accessEpoch.takeIf { it > 0 || stream.accessVersion != null }
            appendIds[i] = stream.appendId
        }

        fun bind(statement: PreparedStatement, connection: Connection, first: Int) {
            var index = first
            statement.setArray(index++, connection.createArrayOf("text", tenantIds))
            statement.setArray(index++, connection.createArrayOf("text", aggregateIds))
            statement.setArray(index++, connection.createArrayOf("int4", versions))
            statement.setArray(index++, connection.createArrayOf("text", commandIds))
            statement.setArray(index++, connection.createArrayOf("text", requestIds))
            statement.setArray(index++, connection.createArrayOf("text", commandTypes))
            statement.setArray(index++, connection.createArrayOf("int8", commitTimes))
            statement.setArray(index++, connection.createArrayOf("text", events))
            statement.setArray(index++, connection.createArrayOf("text", ownerIds))
            statement.setArray(index++, connection.createArrayOf("text", spaceIds))
            statement.setArray(index++, connection.createArrayOf("text", correlationIds))
            statement.setArray(index++, connection.createArrayOf("text", causationIds))
            statement.setArray(index++, connection.createArrayOf("text", headers))
            statement.setArray(index++, connection.createArrayOf("text", keyChanges))
            // As hex text, decoded in the statement: a bytea array is not one the driver binds as the statement reads it.
            statement.setArray(index++, connection.createArrayOf("text", transports))
            statement.setArray(index++, connection.createArrayOf("text", operatorIds))
            statement.setArray(index++, connection.createArrayOf("text", operatorTenantIds))
            statement.setArray(index++, connection.createArrayOf("bool", operatorActedElsewhere))
            statement.setArray(index++, connection.createArrayOf("text", accesses))
            statement.setArray(index++, connection.createArrayOf("int4", accessVersions))
            statement.setArray(index++, connection.createArrayOf("int4", accessEpochs))
            statement.setArray(index, connection.createArrayOf("text", appendIds))
        }
    }

    fun entryOf(partition: Int, aggregate: String, row: ResultSet) = LogEntry(
        LogPosition(partition, row.getLong("sequence")),
        streamOf(aggregate, row),
        row.getBytes("transport"),
    )

    fun streamOf(aggregate: String, row: ResultSet) = EventStreamRecord(
        ref = AggregateType(context, aggregate).ref(row.getString("tenant_id"), row.getString("aggregate_id")),
        version = row.getInt("version"),
        commandId = row.getString("command_id"),
        requestId = row.getString("request_id"),
        commandType = row.getString("command_type"),
        commitTime = row.getLong("commit_time"),
        events = decodeEvents(row.getString("events")),
        scope = Scope(row.getString("owner_id"), row.getString("space_id")),
        causation = row.getString("correlation_id")?.let { Causation(it, row.getString("causation_id")) },
        headers = decodeStrings(row.getString("headers")),
        operator = row.getString("operator_id")?.let {
            Operator(it, row.getString("operator_tenant_id"), row.getBoolean("operator_acted_elsewhere"))
        },
        access = PostgresLogAccessColumn.of(row.getString("access")),
        accessVersion = row.getInt("access_version").takeUnless { row.wasNull() },
        keyChanges = row.getString("key_changes")?.let(KeyChanges::ofText),
        accessEpoch = row.getInt("access_as_of_epoch"),
        appendId = AppendIds.stored(row.getString("append_id"), "append_id") {
            "The stream of $context.$aggregate/${row.getString("tenant_id")}/" +
                "${row.getString("aggregate_id")}@${row.getInt("version")}"
        },
    )

    internal companion object {
        /**
         * Events as one JSON array of `{name, revision, body}`, `body` as the events query model and the Elasticsearch
         * events index name an event's data; each body is already valid JSON and is streamed raw without tree parsing,
         * preserving exact decimals (such as `2.50`) and avoiding intermediate `JsonNode` allocations.
         */
        fun encodeEvents(events: List<EventRecord>): String {
            if (events.isEmpty()) return "[]"
            val encoder = JsonStringEncoder.getInstance()
            var capacity = 2
            for (i in events.indices) {
                val event = events[i]
                capacity += 36 + event.name.length + event.body.length
            }
            val out = StringBuilder(capacity)
            out.append('[')
            for (i in events.indices) {
                if (i > 0) out.append(',')
                val event = events[i]
                out.append("""{"name":"""")
                encoder.quoteAsString(event.name, out)
                out.append("""","revision":""")
                out.append(event.revision)
                out.append(""","body":""")
                out.append(event.body)
                out.append('}')
            }
            out.append(']')
            return out.toString()
        }

        /** Headers as one JSON object of strings, fast-pathing the common empty map with zero allocations. */
        fun encodeHeaders(headers: Map<String, String>): String {
            if (headers.isEmpty()) return "{}"
            val encoder = JsonStringEncoder.getInstance()
            val out = StringBuilder(2 + headers.size * 32)
            out.append('{')
            var first = true
            for ((key, value) in headers) {
                if (!first) out.append(',')
                first = false
                out.append('"')
                encoder.quoteAsString(key, out)
                out.append("""":"""")
                encoder.quoteAsString(value, out)
                out.append('"')
            }
            out.append('}')
            return out.toString()
        }

        /** A JSON object of strings, such as the headers, decoded in one pass without building a tree. */
        fun decodeStrings(text: String): Map<String, String> {
            if (text == "{}") return emptyMap()
            return LogJsonScanner(text).readStringMap()
        }

        /**
         * Decodes the `events` JSON array in one pass, slicing each event's raw `body` JSON directly out of [text]
         * without building a `JsonNode` tree or re-serializing it; numbers keep their exact representation as stored.
         */
        fun decodeEvents(text: String): List<EventRecord> {
            if (text == "[]") return emptyList()
            return LogJsonScanner(text).readEvents()
        }
    }
}

/**
 * Single-pass RFC 8259 scanner over stored `events` and `headers` JSON text: avoids `JsonNode` tree allocation,
 * re-serialization, and Jackson `RecyclerPool` contention while preserving exact raw `body` JSON slices.
 */
private class LogJsonScanner(private val text: String) {
    private val length: Int = text.length
    private var pos: Int = 0

    fun readEvents(): List<EventRecord> {
        skipWhitespace()
        expect('[')
        skipWhitespace()
        if (peek() == ']') {
            pos++
            expectEnd()
            return emptyList()
        }
        val events = ArrayList<EventRecord>()
        while (true) {
            events += readEvent()
            skipWhitespace()
            if (peek() == ',') {
                pos++
                skipWhitespace()
            } else {
                expect(']')
                expectEnd()
                return events
            }
        }
    }

    private fun readEvent(): EventRecord {
        expect('{')
        skipWhitespace()
        var name: String? = null
        var revision: Int? = null
        var body: String? = null
        if (peek() != '}') {
            while (true) {
                val field = readString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                when (field) {
                    "name" -> name = readString()
                    "revision" -> revision = readInt()
                    "body" -> body = readRawValue()
                    else -> skipValue()
                }
                skipWhitespace()
                if (peek() == ',') {
                    pos++
                    skipWhitespace()
                } else {
                    break
                }
            }
        }
        expect('}')
        return EventRecord(
            name = requireNotNull(name) { "Stored event JSON is missing 'name'." },
            revision = requireNotNull(revision) { "Stored event JSON is missing 'revision'." },
            body = requireNotNull(body) { "Stored event JSON is missing 'body'." },
        )
    }

    fun readStringMap(): Map<String, String> {
        skipWhitespace()
        expect('{')
        skipWhitespace()
        if (peek() == '}') {
            pos++
            expectEnd()
            return emptyMap()
        }
        val values = LinkedHashMap<String, String>()
        while (true) {
            val key = readString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            values[key] = readString()
            skipWhitespace()
            if (peek() == ',') {
                pos++
                skipWhitespace()
            } else {
                expect('}')
                expectEnd()
                return values
            }
        }
    }

    private fun readRawValue(): String {
        if (pos >= length) invalid("Unexpected end of JSON")
        val c = text[pos]
        if (c == '{' || c == '[') return readCompactContainer()
        val start = pos
        skipValue()
        return text.substring(start, pos)
    }

    /**
     * Reads a JSON object or array while stripping insignificant whitespace outside string literals (such as the spaces
     * PostgreSQL `jsonb::text` inserts after `:` and `,`), so decoded `body` strings match compact JSON produced by
     * Jackson. Allocates no [StringBuilder] when the container is already compact.
     */
    private fun readCompactContainer(): String {
        val start = pos
        var depth = 0
        var compact: StringBuilder? = null
        var copyFrom = start
        while (pos < length) {
            when (text[pos]) {
                '"' -> skipString()
                '{', '[' -> {
                    depth++
                    pos++
                }
                '}', ']' -> {
                    depth--
                    pos++
                    if (depth == 0) {
                        val out = compact ?: return text.substring(start, pos)
                        out.append(text, copyFrom, pos)
                        return out.toString()
                    }
                }
                ' ', '\t', '\n', '\r' -> {
                    val out = compact ?: StringBuilder(64).also { compact = it }
                    out.append(text, copyFrom, pos)
                    pos++
                    while (pos < length && isWhitespace(text[pos])) pos++
                    copyFrom = pos
                }
                else -> pos++
            }
        }
        invalid("Unterminated JSON container")
    }

    private fun skipValue() {
        if (pos >= length) invalid("Unexpected end of JSON")
        when (text[pos]) {
            '{', '[' -> skipContainer()
            '"' -> skipString()
            't' -> expectLiteral("true")
            'f' -> expectLiteral("false")
            'n' -> expectLiteral("null")
            '-', in '0'..'9' -> skipNumber()
            else -> invalid("Unexpected JSON token '${text[pos]}'")
        }
    }

    private fun skipContainer() {
        var depth = 0
        while (pos < length) {
            when (text[pos]) {
                '"' -> skipString()
                '{', '[' -> {
                    depth++
                    pos++
                }
                '}', ']' -> {
                    depth--
                    pos++
                    if (depth == 0) return
                }
                else -> pos++
            }
        }
        invalid("Unterminated JSON container")
    }

    private fun skipString() {
        pos++
        while (pos < length) {
            val c = text[pos++]
            if (c == '"') return
            if (c == '\\') {
                if (pos >= length) invalid("Unterminated string escape")
                pos++
            }
        }
        invalid("Unterminated JSON string")
    }

    private fun skipNumber() {
        if (pos < length && text[pos] == '-') pos++
        consumeDigits()
        if (pos < length && text[pos] == '.') {
            pos++
            consumeDigits()
        }
        if (pos < length && (text[pos] == 'e' || text[pos] == 'E')) {
            pos++
            if (pos < length && (text[pos] == '+' || text[pos] == '-')) pos++
            consumeDigits()
        }
    }

    private fun consumeDigits() {
        val start = pos
        while (pos < length && text[pos] in '0'..'9') pos++
        if (pos == start) invalid("Expected digits in JSON number")
    }

    private fun readString(): String {
        expect('"')
        val start = pos
        while (pos < length) {
            val c = text[pos]
            if (c == '"') {
                val plain = text.substring(start, pos)
                pos++
                return plain
            }
            if (c == '\\') {
                return readEscapedString(start)
            }
            pos++
        }
        invalid("Unterminated JSON string")
    }

    private fun readEscapedString(start: Int): String {
        val out = StringBuilder(pos - start + 16)
        out.append(text, start, pos)
        while (pos < length) {
            val c = text[pos++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (pos >= length) invalid("Unterminated string escape")
                    out.append(readEscapeChar())
                }
                else -> out.append(c)
            }
        }
        invalid("Unterminated JSON string")
    }

    private fun readEscapeChar(): Char = when (val escaped = text[pos++]) {
        '"', '\\', '/' -> escaped
        'b' -> '\b'
        'f' -> '\u000C'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> readUnicodeEscape()
        else -> invalid("Invalid JSON escape '\\$escaped'")
    }

    private fun readUnicodeEscape(): Char {
        if (pos + 4 > length) invalid("Truncated unicode escape")
        var code = 0
        repeat(4) {
            code = (code shl 4) or hexDigit(text[pos++])
        }
        return code.toChar()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> invalid("Invalid hex digit '$c'")
    }

    private fun readInt(): Int {
        val start = pos
        val negative = pos < length && text[pos] == '-'
        if (negative) pos++
        val digitsStart = pos
        var value = 0L
        while (pos < length) {
            val c = text[pos]
            if (c !in '0'..'9') break
            value = value * 10 + (c - '0')
            if (value > Int.MAX_VALUE.toLong() + 1) invalid("Integer overflow at $start")
            pos++
        }
        if (pos == digitsStart) invalid("Expected integer at $start")
        val signed = if (negative) -value else value
        if (signed < Int.MIN_VALUE || signed > Int.MAX_VALUE) invalid("Integer overflow at $start")
        return signed.toInt()
    }

    private fun expectLiteral(literal: String) {
        if (!text.regionMatches(pos, literal, 0, literal.length)) invalid("Expected '$literal'")
        pos += literal.length
    }

    private fun expect(expected: Char) {
        if (pos >= length || text[pos] != expected) invalid("Expected '$expected'")
        pos++
    }

    private fun expectEnd() {
        skipWhitespace()
        if (pos != length) invalid("Unexpected trailing JSON content")
    }

    private fun peek(): Char = if (pos < length) text[pos] else '\u0000'

    private fun skipWhitespace() {
        while (pos < length && isWhitespace(text[pos])) pos++
    }

    private fun isWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'

    private fun invalid(message: String): Nothing = throw IllegalArgumentException("$message at index $pos.")
}

internal fun PreparedStatement.setNullableString(index: Int, value: String?) {
    if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
}

internal fun <T> ResultSet.map(row: (ResultSet) -> T): List<T> {
    val values = ArrayList<T>()
    while (next()) {
        values += row(this)
    }
    return values
}

/** The transports' hex, as the array append binds them and its statement decodes them. */
private val HEX: HexFormat = HexFormat.of()
