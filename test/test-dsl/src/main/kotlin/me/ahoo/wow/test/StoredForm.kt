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

package me.ahoo.wow.test

import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.spi.log.EventRecord
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import java.math.BigDecimal
import java.util.Arrays

/**
 * JSON as PostgreSQL's `jsonb` gives it back (#10418), in which a specification reads its events and states back
 * whatever store the service runs on: an object's keys in `jsonb`'s own order ([KEYS]), and a number of negative scale as
 * its digits. The rest is as written. `PostgresJsonbFormTest` holds the order to a real server.
 */
internal class StoredForm(private val codec: EventCodec) {
    /** [record] with its body as the log gives it back. */
    fun of(record: EventRecord): EventRecord = EventRecord(record.name, record.revision, of(record.body))

    /** The JSON [text] as the store gives it back. */
    fun of(text: String): String = codec.mapper.createParser(text).use { parser ->
        parser.nextToken()
        valueOf(parser)
    }

    private fun valueOf(parser: JsonParser): String = when (parser.currentToken()) {
        JsonToken.START_OBJECT -> {
            val fields = LinkedHashMap<String, String>()
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                val name = parser.currentName()
                parser.nextToken()
                fields[name] = valueOf(parser)
            }
            fields.entries.sortedWith(compareBy(KEYS) { it.key })
                .joinToString(",", "{", "}") { (name, value) -> "${codec.mapper.writeValueAsString(name)}:$value" }
        }

        JsonToken.START_ARRAY -> buildList {
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                add(valueOf(parser))
            }
        }.joinToString(",", "[", "]")

        JsonToken.VALUE_STRING -> codec.mapper.writeValueAsString(parser.string)
        // Its text, not its value: a double's sign of zero is as written.
        JsonToken.VALUE_NUMBER_FLOAT -> digitsOf(parser.string)
        else -> parser.string
    }

    /** [number] without the exponent of a negative scale, unless no store holds its digits. */
    private fun digitsOf(number: String): String {
        val decimal = BigDecimal(number)
        val isWhole = decimal.scale() < 0 && decimal.precision().toLong() - decimal.scale() <= MAX_DIGITS
        return if (isWhole) decimal.toPlainString() else number
    }

    internal companion object {
        /** The digits before the point PostgreSQL's `numeric` holds at most. */
        private const val MAX_DIGITS = 131_072L

        /**
         * The order `jsonb` keeps an object's keys in (`lengthCompareJsonbStringValue`): the shorter by its UTF-8 bytes
         * first, those of one length by the bytes, unsigned.
         */
        val KEYS: Comparator<String> = Comparator { left, right ->
            val one = left.toByteArray()
            val other = right.toByteArray()
            if (one.size == other.size) Arrays.compareUnsigned(one, other) else one.size.compareTo(other.size)
        }
    }
}
