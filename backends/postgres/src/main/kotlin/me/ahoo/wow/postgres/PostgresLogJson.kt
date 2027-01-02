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

import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.ObjectWriteContext
import java.io.StringWriter

/**
 * Streaming reader over PostgreSQL stored `events` and `headers` JSON text backed by [WowJson]'s token stream factory:
 * avoids `JsonNode` tree allocation while preserving exact raw number lexemes (such as `2.50` or `1.25e-8`) and
 * compacting insignificant whitespace inserted by PostgreSQL `jsonb::text`.
 */
internal object PostgresLogJson {
    private const val ENVELOPE_NESTING_DEPTH = 2
    private const val INITIAL_BODY_CAPACITY = 64

    private val factory = WowJson.mapper.tokenStreamFactory().let { base ->
        val constraints = base.streamReadConstraints()
        base.rebuild()
            .streamReadConstraints(
                constraints.rebuild()
                    // Stored `events` wraps each body in `[{"body":...}]` (+2 nesting levels), and committed
                    // PostgreSQL `headers`/`events` columns carry no 50k-name or string-length cap.
                    .maxNestingDepth(constraints.maxNestingDepth + ENVELOPE_NESTING_DEPTH)
                    .maxNameLength(Int.MAX_VALUE)
                    .maxStringLength(Int.MAX_VALUE)
                    .build(),
            )
            .build()
    }

    fun readEvents(text: String): List<EventRecord> = parse(text) { parser ->
        require(parser.nextToken() == JsonToken.START_ARRAY) { "Expected JSON array for stored events." }
        var token = parser.nextToken()
        if (token == JsonToken.END_ARRAY) {
            expectEnd(parser)
            return@parse emptyList()
        }
        val events = ArrayList<EventRecord>()
        while (token != JsonToken.END_ARRAY) {
            require(token == JsonToken.START_OBJECT) { "Expected JSON object for stored event, got $token." }
            events += readEvent(parser)
            token = parser.nextToken()
        }
        expectEnd(parser)
        events
    }

    fun readStringMap(text: String): Map<String, String> = parse(text) { parser ->
        require(parser.nextToken() == JsonToken.START_OBJECT) { "Expected JSON object for stored headers." }
        var token = parser.nextToken()
        if (token == JsonToken.END_OBJECT) {
            expectEnd(parser)
            return@parse emptyMap()
        }
        val values = LinkedHashMap<String, String>()
        while (token == JsonToken.PROPERTY_NAME) {
            val key = parser.currentName()
            require(parser.nextToken() == JsonToken.VALUE_STRING) {
                "Expected JSON string value for stored header '$key'."
            }
            values[key] = parser.string
            token = parser.nextToken()
        }
        require(token == JsonToken.END_OBJECT) { "Expected end of stored headers object, got $token." }
        expectEnd(parser)
        values
    }

    private fun readEvent(parser: JsonParser): EventRecord {
        var name: String? = null
        var revision: Int? = null
        var body: String? = null
        var token = parser.nextToken()
        while (token == JsonToken.PROPERTY_NAME) {
            val field = parser.currentName()
            val valueToken = requireNotNull(parser.nextToken()) { "Unexpected end of JSON after field '$field'." }
            when (field) {
                "name" -> {
                    require(valueToken == JsonToken.VALUE_STRING) { "Stored event 'name' must be a JSON string." }
                    name = parser.string
                }

                "revision" -> {
                    require(valueToken == JsonToken.VALUE_NUMBER_INT) {
                        "Stored event 'revision' must be a JSON integer."
                    }
                    revision = parser.intValue
                }

                "body" -> body = readRawValue(parser, valueToken)
                else -> parser.skipChildren()
            }
            token = parser.nextToken()
        }
        require(token == JsonToken.END_OBJECT) { "Expected end of stored event object, got $token." }
        return EventRecord(
            name = requireNotNull(name) { "Stored event JSON is missing 'name'." },
            revision = requireNotNull(revision) { "Stored event JSON is missing 'revision'." },
            body = requireNotNull(body) { "Stored event JSON is missing 'body'." },
        )
    }

    private fun readRawValue(parser: JsonParser, token: JsonToken): String = when (token) {
        JsonToken.VALUE_NULL -> "null"
        JsonToken.VALUE_TRUE -> "true"
        JsonToken.VALUE_FALSE -> "false"
        JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT -> parser.string
        JsonToken.START_OBJECT, JsonToken.START_ARRAY, JsonToken.VALUE_STRING -> writeCompactValue(parser, token)
        else -> throw IllegalArgumentException("Unexpected JSON token $token for stored event body.")
    }

    private fun writeCompactValue(parser: JsonParser, token: JsonToken): String {
        val writer = StringWriter(INITIAL_BODY_CAPACITY)
        factory.createGenerator(ObjectWriteContext.empty(), writer).use { gen ->
            copyValue(parser, token, gen)
        }
        return writer.toString()
    }

    private fun copyValue(parser: JsonParser, token: JsonToken?, gen: JsonGenerator) {
        when (token) {
            JsonToken.START_OBJECT -> {
                gen.writeStartObject()
                var next = parser.nextToken()
                while (next == JsonToken.PROPERTY_NAME) {
                    gen.writeName(parser.currentName())
                    copyValue(parser, parser.nextToken(), gen)
                    next = parser.nextToken()
                }
                require(next == JsonToken.END_OBJECT) { "Expected end of event body object, got $next." }
                gen.writeEndObject()
            }

            JsonToken.START_ARRAY -> {
                gen.writeStartArray()
                var next = parser.nextToken()
                while (next != JsonToken.END_ARRAY) {
                    copyValue(parser, next, gen)
                    next = parser.nextToken()
                }
                gen.writeEndArray()
            }

            JsonToken.VALUE_STRING -> gen.writeString(parser.stringCharacters, parser.stringOffset, parser.stringLength)
            JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT ->
                gen.writeNumber(parser.stringCharacters, parser.stringOffset, parser.stringLength)

            JsonToken.VALUE_TRUE -> gen.writeBoolean(true)
            JsonToken.VALUE_FALSE -> gen.writeBoolean(false)
            JsonToken.VALUE_NULL -> gen.writeNull()
            else -> throw IllegalArgumentException("Unexpected JSON token $token in event body.")
        }
    }

    private fun expectEnd(parser: JsonParser) {
        require(parser.nextToken() == null) { "Unexpected trailing JSON content." }
    }

    private inline fun <T> parse(text: String, block: (JsonParser) -> T): T = try {
        factory.createParser(ObjectReadContext.empty(), text).use(block)
    } catch (failure: JacksonException) {
        throw IllegalArgumentException(failure.originalMessage ?: "Invalid stored JSON.", failure)
    }
}
