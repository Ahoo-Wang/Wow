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

package me.ahoo.wow.spi.log

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.spi.json.WowEnums
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.core.JsonEncoding
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.ObjectWriteContext
import tools.jackson.core.io.SerializedString
import tools.jackson.core.util.ByteArrayBuilder
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.module.SimpleModule
import java.io.OutputStream

/**
 * The one form of a [Transport]: the runtime encodes it once, the log
 * stores the bytes as they are, and the Kafka envelope and the cluster channel embed the same JSON object.
 *
 * `{"wait":{"waitId","origin":{"node","service"},"remaining":[{"stage","context","subscription"}],
 * "deadline"},"reservations":[{"namespace","key","system"}],"trace":{…},"releases":[…]}`: an absent wait, empty lists
 * and an empty trace are left out, and so is a key's `system` when false. The bytes are UTF-8 JSON. A reader ignores the fields it does not know,
 * so the next minor version may add one within format 1 (a defaulted member is never written as `null`, and a removal
 * or meaning change takes two minors), and reads a hop's stage it does not know as
 * [me.ahoo.wow.api.result.Stage.UNKNOWN] ([WowJson.readerBuilder]), which is dropped by subscriptions and wait hops so
 * a wait on a new stage times out until every node knows it — never a wrong answer (#8637); a backend never reads
 * the bytes, so a field it does not know reaches the runtime that reads the entry unchanged.
 *
 * The wait context is the wire record every Wow wire carries it as ([me.ahoo.wow.api.wire.WaitWire]), so its form is
 * defined once. Its origin names the node by service and node id alone, never its internal address (#7856).
 *
 * [WowJson]'s mapper writes and reads a [Transport] in this form wherever a message embeds one ([module]).
 *
 * It carries no format mark of its own: it is never stored or sent alone, and each container it is in carries one. A
 * log entry's bytes are a row of a log table or collection whose layout is claimed in `wow_format`
 * (`PostgresFormat`, `MongoFormat`), and the memory log keeps them in no store; a topic message's are inside an
 * [me.ahoo.wow.spi.transport.Envelope] of its format, whatever its kind; a forwarded command's
 * are inside the cluster channel's `ForwardCommand` of its format. A new shape of this JSON is a new format of each.
 */
@InternalWowApi
object TransportCodec {
    private val EMPTY_TRANSPORT = Transport()

    private const val OPEN_BRACE = '{'.code.toByte()
    private const val CLOSE_BRACE = '}'.code.toByte()

    private val FIELD_WAIT = SerializedString("wait")
    private val FIELD_WAIT_ID = SerializedString("waitId")
    private val FIELD_ORIGIN = SerializedString("origin")
    private val FIELD_NODE = SerializedString("node")
    private val FIELD_SERVICE = SerializedString("service")
    private val FIELD_REMAINING = SerializedString("remaining")
    private val FIELD_DEADLINE = SerializedString("deadline")
    private val FIELD_STAGE = SerializedString("stage")
    private val FIELD_CONTEXT = SerializedString("context")
    private val FIELD_SUBSCRIPTION = SerializedString("subscription")
    private val FIELD_RESERVATIONS = SerializedString("reservations")
    private val FIELD_TRACE = SerializedString("trace")
    private val FIELD_RELEASES = SerializedString("releases")
    private val FIELD_NAMESPACE = SerializedString("namespace")
    private val FIELD_KEY = SerializedString("key")
    private val FIELD_SYSTEM = SerializedString("system")

    private val STAGE_NAMES: Array<SerializedString> =
        Array(Stage.entries.size) { SerializedString(WireNames.of(Stage.entries[it])) }

    /** [transport] as the bytes a log stores. */
    fun encode(transport: Transport): ByteArray {
        if (transport.isEmpty()) {
            return byteArrayOf(OPEN_BRACE, CLOSE_BRACE)
        }
        val factory = WowJson.mapper.tokenStreamFactory()
        val recycler = factory._getBufferRecycler()
        val buffer = ByteArrayBuilder(recycler)
        try {
            factory.createGenerator(ObjectWriteContext.empty(), buffer as OutputStream, JsonEncoding.UTF8).use { gen ->
                write(gen, transport)
            }
            return buffer.toByteArray()
        } finally {
            buffer.release()
            recycler.releaseToPool()
        }
    }

    /** The transport [bytes] hold, as a node of the minor version before reads a newer one's: a stage it does not know is `UNKNOWN`. */
    fun decode(bytes: ByteArray): Transport {
        if (bytes.size == 2 && bytes[0] == OPEN_BRACE && bytes[1] == CLOSE_BRACE) {
            return EMPTY_TRANSPORT
        }
        WowJson.reader.tokenStreamFactory().createParser(ObjectReadContext.empty(), bytes).use { parser ->
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw MismatchedInputException.from(
                    parser,
                    Transport::class.java,
                    "Expected a JSON object for Transport.",
                )
            }
            val transport = read(parser)
            if (parser.nextToken() != null) {
                throw MismatchedInputException.from(
                    parser,
                    Transport::class.java,
                    "Unexpected trailing content after Transport.",
                )
            }
            return transport
        }
    }

    /** Writes [transport] directly into [gen] with zero intermediate wire DTO allocation. */
    fun write(gen: JsonGenerator, transport: Transport) {
        gen.writeStartObject()
        transport.wait?.let { wait ->
            gen.writeName(FIELD_WAIT)
            writeWait(gen, wait)
        }
        if (transport.reservations.isNotEmpty()) {
            gen.writeName(FIELD_RESERVATIONS)
            writeKeys(gen, transport.reservations)
        }
        if (transport.trace.isNotEmpty()) {
            gen.writeName(FIELD_TRACE)
            writeTrace(gen, transport.trace)
        }
        if (transport.releases.isNotEmpty()) {
            gen.writeName(FIELD_RELEASES)
            writeKeys(gen, transport.releases)
        }
        gen.writeEndObject()
    }

    /** Reads a [Transport] object positioned at `START_OBJECT`, ignoring unknown fields and tolerating unknown stages. */
    fun read(parser: JsonParser): Transport {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw MismatchedInputException.from(parser, Transport::class.java, "Expected a JSON object for Transport.")
        }
        var wait: WaitContext? = null
        var reservations: List<ReservationKey> = emptyList()
        var trace: Map<String, String> = emptyMap()
        var releases: List<ReservationKey> = emptyList()
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "wait" -> wait = if (parser.currentToken() == JsonToken.VALUE_NULL) null else readWait(parser)
                "reservations" -> reservations = readKeys(parser, "reservations")
                "trace" -> trace = readTrace(parser)
                "releases" -> releases = readKeys(parser, "releases")
                else -> parser.skipChildren()
            }
        }
        val hasEntries = reservations.isNotEmpty() || trace.isNotEmpty() || releases.isNotEmpty()
        if (wait == null && !hasEntries) {
            return EMPTY_TRANSPORT
        }
        return Transport(wait = wait, reservations = reservations, trace = trace, releases = releases)
    }

    /** Writes and reads a [Transport] directly on the token stream: part of every mapper [WowJson] builds. */
    internal val module: SimpleModule = SimpleModule("wow-transport")
        .addSerializer(Transport::class.java, Writer)
        .addDeserializer(Transport::class.java, Reader)

    private object Writer : ValueSerializer<Transport>() {
        override fun serialize(value: Transport, gen: JsonGenerator, ctxt: SerializationContext) {
            write(gen, value)
        }
    }

    private object Reader : ValueDeserializer<Transport>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Transport = read(p)
    }

    private fun Transport.isEmpty(): Boolean =
        wait == null && reservations.isEmpty() && trace.isEmpty() && releases.isEmpty()

    private fun writeWait(gen: JsonGenerator, wait: WaitContext) {
        gen.writeStartObject()
        gen.writeName(FIELD_WAIT_ID)
        gen.writeString(wait.waitId)
        gen.writeName(FIELD_ORIGIN)
        gen.writeStartObject()
        gen.writeName(FIELD_NODE)
        gen.writeString(wait.origin.node)
        gen.writeName(FIELD_SERVICE)
        gen.writeString(wait.origin.service)
        gen.writeEndObject()
        gen.writeName(FIELD_REMAINING)
        gen.writeStartArray()
        for (hop in wait.remaining) {
            writeHop(gen, hop)
        }
        gen.writeEndArray()
        gen.writeName(FIELD_DEADLINE)
        gen.writeNumber(wait.deadline)
        gen.writeEndObject()
    }

    private fun writeHop(gen: JsonGenerator, hop: Hop) {
        gen.writeStartObject()
        gen.writeName(FIELD_STAGE)
        gen.writeString(STAGE_NAMES[hop.stage.ordinal])
        gen.writeName(FIELD_CONTEXT)
        writeNullableString(gen, hop.context)
        gen.writeName(FIELD_SUBSCRIPTION)
        writeNullableString(gen, hop.subscription)
        gen.writeEndObject()
    }

    private fun writeKeys(gen: JsonGenerator, keys: List<ReservationKey>) {
        gen.writeStartArray()
        for (key in keys) {
            gen.writeStartObject()
            gen.writeName(FIELD_NAMESPACE)
            gen.writeString(key.namespace)
            gen.writeName(FIELD_KEY)
            gen.writeString(key.key)
            if (key.system) {
                gen.writeName(FIELD_SYSTEM)
                gen.writeBoolean(true)
            }
            gen.writeEndObject()
        }
        gen.writeEndArray()
    }

    private fun writeTrace(gen: JsonGenerator, trace: Map<String, String>) {
        gen.writeStartObject()
        for ((k, v) in trace) {
            gen.writeStringProperty(k, v)
        }
        gen.writeEndObject()
    }

    private fun writeNullableString(gen: JsonGenerator, value: String?) {
        if (value == null) gen.writeNull() else gen.writeString(value)
    }

    private fun readWait(parser: JsonParser): WaitContext {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, Transport::class.java, "wait", WaitContext::class.java)
        }
        var waitId: String? = null
        var origin: Origin? = null
        var remaining: List<Hop>? = null
        var deadline = 0L
        var hasDeadline = false
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "waitId" -> waitId = readStrictString(parser, WaitContext::class.java, "waitId")
                "origin" -> origin = readOrigin(parser)
                "remaining" -> remaining = readHops(parser)
                "deadline" -> {
                    deadline = readStrictLong(parser, WaitContext::class.java, "deadline")
                    hasDeadline = true
                }

                else -> parser.skipChildren()
            }
        }
        val requiredWaitId = requireField(parser, WaitContext::class.java, "waitId", waitId)
        val requiredOrigin = requireField(parser, WaitContext::class.java, "origin", origin)
        val requiredRemaining = requireField(parser, WaitContext::class.java, "remaining", remaining)
        requirePresent(parser, WaitContext::class.java, "deadline", hasDeadline)
        return try {
            WaitContext(requiredWaitId, requiredOrigin, requiredRemaining, deadline)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, WaitContext::class.java, invalid.message)
        }
    }

    private fun readOrigin(parser: JsonParser): Origin {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, WaitContext::class.java, "origin", Origin::class.java)
        }
        var node: String? = null
        var service: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "node" -> node = readStrictString(parser, Origin::class.java, "node")
                "service" -> service = readStrictString(parser, Origin::class.java, "service")
                else -> parser.skipChildren()
            }
        }
        val requiredNode = requireField(parser, Origin::class.java, "node", node)
        val requiredService = requireField(parser, Origin::class.java, "service", service)
        return try {
            Origin(requiredService, requiredNode)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, Origin::class.java, invalid.message)
        }
    }

    private fun readHops(parser: JsonParser): List<Hop> {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw mismatch(parser, WaitContext::class.java, "remaining", List::class.java)
        }
        var result: ArrayList<Hop>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val hop = readHop(parser)
            val list = result ?: ArrayList<Hop>(2).also { result = it }
            list.add(hop)
        }
        return result ?: emptyList()
    }

    private fun readHop(parser: JsonParser): Hop {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, WaitContext::class.java, "remaining", Hop::class.java)
        }
        var stage: Stage? = null
        var context: String? = null
        var subscription: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "stage" -> stage = readTolerantStage(parser)
                "context" -> context = readNullableString(parser, Hop::class.java, "context")
                "subscription" -> subscription = readNullableString(parser, Hop::class.java, "subscription")
                else -> parser.skipChildren()
            }
        }
        val requiredStage = requireField(parser, Hop::class.java, "stage", stage)
        return try {
            Hop(requiredStage, context, subscription)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, Hop::class.java, invalid.message)
        }
    }

    private fun readTolerantStage(parser: JsonParser): Stage =
        WowEnums.tolerantStage(readStrictString(parser, Hop::class.java, "stage"))

    private fun readKeys(parser: JsonParser, field: String): List<ReservationKey> {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw mismatch(parser, Transport::class.java, field, List::class.java)
        }
        var result: ArrayList<ReservationKey>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val key = readKey(parser, field)
            val list = result ?: ArrayList<ReservationKey>(2).also { result = it }
            list.add(key)
        }
        return result ?: emptyList()
    }

    private fun readKey(parser: JsonParser, parentField: String): ReservationKey {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, Transport::class.java, parentField, ReservationKey::class.java)
        }
        var namespace: String? = null
        var key: String? = null
        var system = false
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "namespace" -> namespace = readStrictString(parser, ReservationKey::class.java, "namespace")
                "key" -> key = readStrictString(parser, ReservationKey::class.java, "key")
                "system" -> system = readStrictBoolean(parser, ReservationKey::class.java, "system")
                else -> parser.skipChildren()
            }
        }
        val requiredNamespace = requireField(parser, ReservationKey::class.java, "namespace", namespace)
        val requiredKey = requireField(parser, ReservationKey::class.java, "key", key)
        return try {
            ReservationKey(requiredNamespace, requiredKey, system)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, ReservationKey::class.java, invalid.message)
        }
    }

    private fun readTrace(parser: JsonParser): Map<String, String> {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, Transport::class.java, "trace", Map::class.java)
        }
        var result: LinkedHashMap<String, String>? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val k = parser.currentName()
            parser.nextToken()
            val v = readStrictString(parser, Map::class.java, k)
            val map = result ?: LinkedHashMap<String, String>(4).also { result = it }
            map[k] = v
        }
        return result ?: emptyMap()
    }

    private fun readStrictString(parser: JsonParser, owner: Class<*>, field: String): String {
        if (parser.currentToken() != JsonToken.VALUE_STRING) {
            throw mismatch(parser, owner, field, String::class.java)
        }
        return parser.string
    }

    private fun readNullableString(parser: JsonParser, owner: Class<*>, field: String): String? =
        if (parser.currentToken() == JsonToken.VALUE_NULL) null else readStrictString(parser, owner, field)

    private fun readStrictLong(parser: JsonParser, owner: Class<*>, field: String): Long {
        if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            throw mismatch(parser, owner, field, Long::class.java)
        }
        return parser.longValue
    }

    private fun readStrictBoolean(parser: JsonParser, owner: Class<*>, field: String): Boolean =
        when (parser.currentToken()) {
            JsonToken.VALUE_TRUE -> true
            JsonToken.VALUE_FALSE -> false
            else -> throw mismatch(parser, owner, field, Boolean::class.java)
        }

    private fun <T : Any> requireField(parser: JsonParser, owner: Class<*>, field: String, value: T?): T =
        value ?: throw missing(parser, owner, field)

    private fun requirePresent(parser: JsonParser, owner: Class<*>, field: String, present: Boolean) {
        if (!present) {
            throw missing(parser, owner, field)
        }
    }

    private fun missing(parser: JsonParser, owner: Class<*>, field: String): MismatchedInputException =
        MismatchedInputException.from(parser, owner, "Missing required field $field.").apply {
            prependPath(owner, field)
        }

    private fun mismatch(parser: JsonParser, owner: Class<*>, field: String, target: Class<*>): MismatchedInputException =
        MismatchedInputException.from(parser, target, "Cannot read $field as ${target.simpleName}.").apply {
            prependPath(owner, field)
        }
}
