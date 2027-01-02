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

package me.ahoo.wow.spi.access

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.StringWriter
import java.math.BigInteger

/**
 * An aggregate's access attributes as every record stores them (a stream, a snapshot, a published state event): by
 * name, a single attribute's value or null, a multiple one's values as a list, sorted and distinct; each value a
 * `String` (an enum by its JSON name), a `Long` or a `Boolean`. A record has this one form whatever wrote or read it,
 * so two records hold the same attributes exactly when their maps are equal.
 *
 * A stream's attributes, and a published state event's, also hold the built-in ones, [OWNER] and [SPACE], from the
 * scope after the commit: they follow a transfer as the declared ones follow the state. A snapshot's hold the declared
 * ones only; its owner and space are fields of their own.
 *
 * **Adjacent-minor format rule**: within the same `wow_format`, stored attribute values remain locked to `String`,
 * `Long`, `Boolean` and arrays of those scalars; never persist floating-point numbers, objects or new value kinds.
 */
@InternalWowApi
object AccessValues {
    /** The built-in attribute of the aggregate's owner. */
    const val OWNER: String = "owner"

    /** The built-in attribute of the aggregate's space. */
    const val SPACE: String = "space"

    /**
     * Maximum UTF-8 byte length of any access attribute string value (single, each element of a multiple attribute,
     * and the built-in [OWNER] and [SPACE]). Checked at commit time so every store enforces the same limit (#7802).
     */
    const val MAX_VALUE_BYTES: Int = 2048

    private const val MAX_UTF8_BYTES_PER_CHAR = 3

    private val BUILT_IN = setOf(OWNER, SPACE)

    private val ORDER: Comparator<Any> = compareBy<Any> { rank(it) }.thenComparator { left, right ->
        @Suppress("UNCHECKED_CAST") // Values of one rank are of one comparable class.
        (left as Comparable<Any>).compareTo(right)
    }

    /**
     * The attributes [node], a JSON object of them, holds, in this form: an integral number as a `Long`, an array as
     * its distinct values in order; null when [node] is absent or JSON null. An integral number outside the 64-bit
     * `Long` range is refused with an [IllegalArgumentException] naming the attribute, never quoting the value.
     */
    fun of(node: JsonNode?): Map<String, Any?>? {
        if (node == null || node.isNull || node.isMissingNode) {
            return null
        }
        return node.traverse(ObjectReadContext.empty()).use(::readRoot)
    }

    /**
     * [values], attributes a store's driver decoded (a number of any integral class up to `Long`, a collection of
     * values), in this form.
     */
    fun normalized(values: Map<String, *>): Map<String, Any?> {
        val access = LinkedHashMap<String, Any?>(values.size * 2)
        values.forEach { (name, value) ->
            access[name] = when (value) {
                null -> null
                is Collection<*> -> value.filterNotNull().map { scalarOf(name, it) }.distinct().sortedWith(ORDER)
                else -> scalarOf(name, value)
            }
        }
        return access
    }

    /** The attributes [text], the JSON text of an object of them, holds; null for null text. */
    fun parse(text: String?): Map<String, Any?>? {
        if (text == null || text == "null") {
            return null
        }
        if (text == "{}") {
            return emptyMap()
        }
        return WowJson.mapper.createParser(text).use(::readRoot)
    }

    /** [access] as a JSON object. */
    fun json(access: Map<String, Any?>): ObjectNode =
        WowJson.mapper.createObjectNode().also { writeEntries(access, NodeSink(it)) }

    /** [access] as JSON text, streamed directly without building an intermediate [ObjectNode] tree. */
    fun text(access: Map<String, Any?>): String {
        if (access.isEmpty()) {
            return "{}"
        }
        val writer = StringWriter(access.size * ENTRY_ESTIMATE_CHARS)
        WowJson.mapper.createGenerator(writer).use { gen ->
            gen.writeStartObject()
            writeEntries(access, GeneratorSink(gen))
            gen.writeEndObject()
        }
        return writer.toString()
    }

    private fun writeEntries(access: Map<String, Any?>, sink: EntrySink) {
        access.forEach { (name, value) ->
            when (value) {
                null -> sink.writeNull(name)
                is String -> sink.writeString(name, value)
                is Long -> sink.writeLong(name, value)
                is Boolean -> sink.writeBoolean(name, value)
                is Int -> sink.writeLong(name, value.toLong())
                is Short -> sink.writeLong(name, value.toLong())
                is Byte -> sink.writeLong(name, value.toLong())
                is BigInteger -> sink.writeBigInteger(name, value)
                is List<*> -> sink.writeList(name, value)
                else -> sink.writeOther(name, value)
            }
        }
    }

    private interface EntrySink {
        fun writeNull(name: String)
        fun writeString(name: String, value: String)
        fun writeLong(name: String, value: Long)
        fun writeBoolean(name: String, value: Boolean)
        fun writeBigInteger(name: String, value: BigInteger)
        fun writeOther(name: String, value: Any)
        fun startArray(name: String)
        fun addString(value: String)
        fun addLong(value: Long)
        fun addBoolean(value: Boolean)
        fun endArray()

        fun writeList(name: String, values: List<*>) {
            startArray(name)
            values.forEach { element ->
                when (element) {
                    is String -> addString(element)
                    is Long -> addLong(element)
                    is Boolean -> addBoolean(element)
                    else -> throw IllegalArgumentException(
                        "An access value is a String, a Long or a Boolean, not ${element?.javaClass?.name}.",
                    )
                }
            }
            endArray()
        }
    }

    private class NodeSink(private val node: ObjectNode) : EntrySink {
        private var array: ArrayNode? = null

        override fun writeNull(name: String) { node.putNull(name) }
        override fun writeString(name: String, value: String) { node.put(name, value) }
        override fun writeLong(name: String, value: Long) { node.put(name, value) }
        override fun writeBoolean(name: String, value: Boolean) { node.put(name, value) }
        override fun writeBigInteger(name: String, value: BigInteger) { node.put(name, value) }
        override fun writeOther(name: String, value: Any) {
            node.set(name, WowJson.mapper.valueToTree<JsonNode>(value))
        }
        override fun startArray(name: String) { array = node.putArray(name) }
        override fun addString(value: String) { array!!.add(value) }
        override fun addLong(value: Long) { array!!.add(value) }
        override fun addBoolean(value: Boolean) { array!!.add(value) }
        override fun endArray() { array = null }
    }

    private class GeneratorSink(private val gen: JsonGenerator) : EntrySink {
        override fun writeNull(name: String) { gen.writeNullProperty(name) }
        override fun writeString(name: String, value: String) { gen.writeStringProperty(name, value) }
        override fun writeLong(name: String, value: Long) { gen.writeNumberProperty(name, value) }
        override fun writeBoolean(name: String, value: Boolean) { gen.writeBooleanProperty(name, value) }
        override fun writeBigInteger(name: String, value: BigInteger) { gen.writeNumberProperty(name, value) }
        override fun writeOther(name: String, value: Any) { gen.writePOJOProperty(name, value) }
        override fun startArray(name: String) {
            gen.writeName(name)
            gen.writeStartArray()
        }
        override fun addString(value: String) { gen.writeString(value) }
        override fun addLong(value: Long) { gen.writeNumber(value) }
        override fun addBoolean(value: Boolean) { gen.writeBoolean(value) }
        override fun endArray() { gen.writeEndArray() }
    }

    /**
     * The attributes of a stream: the built-in ones of [scope], then [declared], the declared ones in this form; what
     * a commit records, and what a stamp writes over the earlier streams. Fails with an [IllegalArgumentException]
     * naming the attribute if any string value exceeds [MAX_VALUE_BYTES] UTF-8 bytes.
     */
    fun ofStream(declared: Map<String, Any?>, scope: Scope): Map<String, Any?> =
        LinkedHashMap<String, Any?>((declared.size + BUILT_IN.size) * 2).apply {
            put(OWNER, scope.ownerId)
            put(SPACE, scope.spaceId)
            putAll(declared)
            checkLengths(this)
        }

    /**
     * Fails with an [IllegalArgumentException] naming the attribute if any string value in [access] (single or in a
     * multiple attribute's collection) exceeds [MAX_VALUE_BYTES] UTF-8 bytes. Never quotes the value.
     */
    fun checkLengths(access: Map<String, Any?>) {
        access.forEach { (name, value) ->
            when (value) {
                is String -> checkString(name, value)
                is Collection<*> -> value.forEach { if (it is String) checkString(name, it) }
            }
        }
    }

    private fun checkString(name: String, value: String) {
        if (value.length <= MAX_VALUE_BYTES / MAX_UTF8_BYTES_PER_CHAR) {
            return
        }
        val bytes = value.toByteArray(Charsets.UTF_8).size
        require(bytes <= MAX_VALUE_BYTES) {
            "The access attribute $name has a value of $bytes UTF-8 bytes; at most $MAX_VALUE_BYTES bytes are allowed."
        }
    }

    /** [access] without the built-in attributes: what a snapshot keeps. */
    fun declared(access: Map<String, Any?>): Map<String, Any?> {
        if (access.isEmpty()) {
            return emptyMap()
        }
        var count = 0
        for (key in access.keys) {
            if (key != OWNER && key != SPACE) {
                count++
            }
        }
        if (count == 0) {
            return emptyMap()
        }
        val result = LinkedHashMap<String, Any?>(count * 2)
        for ((key, value) in access) {
            if (key != OWNER && key != SPACE) {
                result[key] = value
            }
        }
        return result
    }

    /**
     * Whether the non-built-in keys of [access] equal [names] exactly, without allocating an intermediate filtered map.
     */
    fun hasDeclaredNames(access: Map<String, Any?>, names: Set<String>): Boolean {
        var matched = 0
        for (key in access.keys) {
            if (key == OWNER || key == SPACE) {
                continue
            }
            if (key !in names) {
                return false
            }
            matched++
        }
        return matched == names.size
    }

    private const val ENTRY_ESTIMATE_CHARS = 32

    private fun readRoot(parser: JsonParser): Map<String, Any?>? {
        val first = parser.nextToken() ?: return null
        if (first == JsonToken.VALUE_NULL) {
            return null
        }
        require(first == JsonToken.START_OBJECT) {
            "Access attributes are a JSON object, not ${tokenKind(first)}."
        }
        val values = LinkedHashMap<String, Any?>()
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val name = parser.currentName()
            val token = parser.nextToken()
            values[name] = readValue(name, parser, token)
        }
        return values
    }

    private fun readValue(name: String, parser: JsonParser, token: JsonToken?): Any? = when (token) {
        JsonToken.VALUE_NULL -> null
        JsonToken.START_ARRAY -> readArray(name, parser)
        else -> readScalar(name, parser, token)
    }

    private fun readArray(name: String, parser: JsonParser): List<Any> {
        var first: Any? = null
        var list: ArrayList<Any>? = null
        while (true) {
            val token = parser.nextToken()
            if (token == JsonToken.END_ARRAY) {
                break
            }
            if (token == JsonToken.VALUE_NULL) {
                continue
            }
            val scalar = readScalar(name, parser, token)
            if (first == null) {
                first = scalar
            } else {
                val items = list ?: ArrayList<Any>(4).also {
                    it.add(first)
                    list = it
                }
                items.add(scalar)
            }
        }
        val items = list ?: return if (first == null) emptyList() else listOf(first)
        return items.distinct().sortedWith(ORDER)
    }

    private fun readScalar(name: String, parser: JsonParser, token: JsonToken?): Any = when (token) {
        JsonToken.VALUE_STRING -> parser.string
        JsonToken.VALUE_NUMBER_INT ->
            if (parser.numberType == JsonParser.NumberType.BIG_INTEGER) {
                try {
                    parser.bigIntegerValue.longValueExact()
                } catch (_: ArithmeticException) {
                    throw outsideLong(name)
                }
            } else {
                parser.longValue
            }
        JsonToken.VALUE_TRUE -> true
        JsonToken.VALUE_FALSE -> false
        else -> throw IllegalArgumentException(
            "The access attribute $name holds a JSON ${tokenKind(token)}: " +
                "a string, an integer or a boolean is required.",
        )
    }

    private fun tokenKind(token: JsonToken?): String = when (token) {
        JsonToken.START_OBJECT -> "OBJECT"
        JsonToken.START_ARRAY -> "ARRAY"
        JsonToken.VALUE_NUMBER_FLOAT -> "NUMBER"
        JsonToken.VALUE_STRING -> "STRING"
        JsonToken.VALUE_TRUE, JsonToken.VALUE_FALSE -> "BOOLEAN"
        else -> token?.name ?: "MISSING"
    }

    private fun scalarOf(name: String, value: Any): Any = when (value) {
        is String, is Boolean -> value
        is Long -> value
        is Int, is Short, is Byte -> (value as Number).toLong()
        else -> throw IllegalArgumentException(
            "The access attribute $name holds a ${value.javaClass.name}: a string, an integer or a boolean is " +
                "required.",
        )
    }

    /**
     * The refusal of an integer outside 64-bit signed `Long`, shared by tree and text readers without quoting the
     * value.
     */
    private fun outsideLong(name: String): IllegalArgumentException = IllegalArgumentException(
        "The access attribute $name holds an integer outside 64-bit Long range: " +
            "a string, an integer or a boolean is required.",
    )

    private fun rank(value: Any): Int = when (value) {
        is Boolean -> 0
        is Long -> 1
        else -> 2
    }
}
