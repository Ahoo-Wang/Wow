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
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.ObjectWriteContext
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamWriteConstraints
import tools.jackson.core.io.JsonStringEncoder
import tools.jackson.core.json.JsonFactory
import tools.jackson.core.json.JsonWriteFeature
import java.io.StringWriter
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
            statement.setInt(index, stream.accessEpoch)
        } else {
            statement.setNull(index, Types.INTEGER)
        }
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
            statement.setArray(index, connection.createArrayOf("int4", accessEpochs))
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
            return reading(text) { parser ->
                require(parser.currentToken() == JsonToken.START_OBJECT) { "Stored headers are not a JSON object." }
                val values = LinkedHashMap<String, String>()
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    val name = parser.currentName()
                    require(parser.nextToken() == JsonToken.VALUE_STRING) { "A stored header is not a JSON string." }
                    values[name] = parser.string
                }
                values
            }
        }

        /**
         * Decodes the `events` JSON array in one pass, without building a `JsonNode` tree: each event's `body` is
         * copied token by token as compact JSON ([compact]), its numbers exactly as stored.
         */
        fun decodeEvents(text: String): List<EventRecord> {
            if (text == "[]") return emptyList()
            return reading(text) { parser ->
                require(parser.currentToken() == JsonToken.START_ARRAY) { "Stored events are not a JSON array." }
                val events = ArrayList<EventRecord>()
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    events += eventOf(parser)
                }
                events
            }
        }

        private fun eventOf(parser: JsonParser): EventRecord {
            require(parser.currentToken() == JsonToken.START_OBJECT) { "A stored event is not a JSON object." }
            var name: String? = null
            var revision: Int? = null
            var body: String? = null
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                val field = parser.currentName()
                val token = parser.nextToken()
                when (field) {
                    "name" -> {
                        require(token == JsonToken.VALUE_STRING) { "A stored event's 'name' is not a JSON string." }
                        name = parser.string
                    }
                    "revision" -> {
                        require(token == JsonToken.VALUE_NUMBER_INT) { "A stored event's 'revision' is no integer." }
                        revision = parser.intValue
                    }
                    "body" -> body = compact(parser)
                    else -> parser.skipChildren()
                }
            }
            return EventRecord(
                name = requireNotNull(name) { "Stored event JSON is missing 'name'." },
                revision = requireNotNull(revision) { "Stored event JSON is missing 'revision'." },
                body = requireNotNull(body) { "Stored event JSON is missing 'body'." },
            )
        }

        /**
         * The value [parser] is at as compact JSON, without the spaces `jsonb` prints after `:` and `,`. A number is
         * written as the text it was read from, so its scale, exponent and sign stay (`19.50`, `1E+3`, `-0`).
         */
        private fun compact(parser: JsonParser): String {
            val out = StringWriter()
            STORED_JSON.createGenerator(ObjectWriteContext.empty(), out).use { generator ->
                var depth = 0
                do {
                    if (depth > 0) parser.nextToken()
                    val token = parser.currentToken()
                    if (token.isNumeric) {
                        generator.writeNumber(parser.string)
                    } else {
                        generator.copyCurrentEvent(parser)
                    }
                    if (token.isStructStart) depth++
                    if (token.isStructEnd) depth--
                } while (depth > 0)
            }
            return out.toString()
        }

        /**
         * What [read] takes from [text], from its first token on, with nothing after it. A failure names the place
         * alone and has no cause: Jackson's own message quotes the stored text, which may hold a secret.
         */
        private inline fun <T> reading(text: String, read: (JsonParser) -> T): T = try {
            STORED_JSON.createParser(ObjectReadContext.empty(), text).use { parser ->
                parser.nextToken()
                val value = read(parser)
                require(parser.nextToken() == null) { "Stored JSON has trailing content." }
                value
            }
        } catch (malformed: JacksonException) {
            throw IllegalArgumentException("Stored JSON is malformed at character ${malformed.location?.charOffset}.")
        }
    }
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

/**
 * Reads and writes the stored events and headers: Wow's own factory without its limits, for what is stored must stay
 * readable whatever its size or depth, and with control characters escaped in lower case, as `jsonb` prints them.
 */
private val STORED_JSON: JsonFactory = WowJson.mapper.tokenStreamFactory().rebuild()
    .streamReadConstraints(
        StreamReadConstraints.builder()
            .maxNestingDepth(Int.MAX_VALUE)
            .maxNumberLength(Int.MAX_VALUE)
            .maxStringLength(Int.MAX_VALUE)
            .maxNameLength(Int.MAX_VALUE)
            .build(),
    )
    .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(Int.MAX_VALUE).build())
    .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
    .build()
