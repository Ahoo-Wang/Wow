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

package me.ahoo.wow.runtime.cluster

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import tools.jackson.core.JsonEncoding
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectWriteContext
import tools.jackson.core.util.ByteArrayBuilder
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper
import java.io.OutputStream

/**
 * Zero-tree streaming JSON codec for [ForwardCommand]: avoids building intermediate Jackson `JsonNode` DOM trees
 * on both the sender (emitting raw command body JSON directly into the generator) and the receiver (slicing raw UTF-8
 * body bytes out of the request buffer with [JsonParser.skipChildren] for direct POJO decoding), while preserving the
 * exact JSON wire format (#8637).
 */
internal class ForwardCodec(private val mapper: JsonMapper) {
    private val factory = mapper.tokenStreamFactory()
    private val subReader: ObjectReader = mapper.reader().without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val causationReader: ObjectReader = subReader.forType(Causation::class.java)
    private val operatorReader: ObjectReader = subReader.forType(Operator::class.java)
    private val replyToReader: ObjectReader = subReader.forType(ReplyTo::class.java)
    private val callerReader: ObjectReader = subReader.forType(CallerWire::class.java)
    private val targetReader: ObjectReader = subReader.forType(TargetScope::class.java)

    fun encode(message: ForwardCommand): ByteArray {
        val recycler = factory._getBufferRecycler()
        val buffer = ByteArrayBuilder(recycler)
        try {
            factory.createGenerator(ObjectWriteContext.empty(), buffer as OutputStream, JsonEncoding.UTF8).use { gen ->
                gen.writeStartObject()
                gen.writeNumberProperty("format", message.format)
                gen.writeName("command")
                writeCommandWire(gen, message.command)
                gen.writeName("transport")
                val transport = message.transport
                if (transport == null) {
                    gen.writeNull()
                } else {
                    TransportCodec.write(gen, transport)
                }
                gen.writeNumberProperty("deadline", message.deadline)
                gen.writeEndObject()
            }
            return buffer.toByteArray()
        } finally {
            buffer.release()
            recycler.releaseToPool()
        }
    }

    private fun writeCommandWire(gen: JsonGenerator, cmd: CommandWire) {
        gen.writeStartObject()
        gen.writeStringProperty("type", cmd.type)
        gen.writeStringProperty("id", cmd.id)
        gen.writeStringProperty("requestId", cmd.requestId)
        gen.writeName("ref")
        writeRef(gen, cmd.ref)
        gen.writeName("body")
        writeRawOrTreeBody(gen, cmd)
        writeNullableInt(gen, "expectedVersion", cmd.expectedVersion)
        gen.writeName("scope")
        writeScope(gen, cmd.scope)
        gen.writeName("headers")
        writeHeaders(gen, cmd.headers)
        writeNullableObject(gen, "causation", cmd.causation)
        writeNullableObject(gen, "operator", cmd.operator)
        writeNullableObject(gen, "replyTo", cmd.replyTo)
        writeNullableObject(gen, "caller", cmd.caller)
        writeNullableString(gen, "actingTenant", cmd.actingTenant)
        writeNullableObject(gen, "target", cmd.target)
        gen.writeBooleanProperty("relayed", cmd.relayed)
        gen.writeBooleanProperty("assigned", cmd.assigned)
        cmd.decidedAt?.let { gen.writeNumberProperty("decidedAt", it) }
        cmd.sourceAppendId?.let { gen.writeStringProperty("sourceAppendId", it) }
        gen.writeEndObject()
    }

    private fun writeRawOrTreeBody(gen: JsonGenerator, cmd: CommandWire) {
        val rawText = cmd.rawBodyText
        val rawBytes = cmd.rawBodyBytes
        when {
            rawText != null -> gen.writeRawValue(rawText)
            rawBytes != null -> gen.writeRawValue(String(rawBytes, Charsets.UTF_8))
            else -> mapper.writeTree(gen, cmd.body)
        }
    }

    private fun writeRef(gen: JsonGenerator, ref: AggregateRef) {
        gen.writeStartObject()
        gen.writeName("type")
        gen.writeStartObject()
        gen.writeStringProperty("context", ref.type.context)
        gen.writeStringProperty("name", ref.type.name)
        gen.writeEndObject()
        gen.writeStringProperty("tenantId", ref.tenantId)
        gen.writeName("id")
        if (ref.isAssigned) gen.writeString(ref.id) else gen.writeNull()
        gen.writeEndObject()
    }

    private fun writeScope(gen: JsonGenerator, scope: Scope) {
        gen.writeStartObject()
        writeNullableString(gen, "ownerId", scope.ownerId)
        writeNullableString(gen, "spaceId", scope.spaceId)
        gen.writeEndObject()
    }

    private fun writeHeaders(gen: JsonGenerator, headers: Map<String, String>) {
        gen.writeStartObject()
        if (headers.isNotEmpty()) {
            for ((k, v) in headers) {
                gen.writeStringProperty(k, v)
            }
        }
        gen.writeEndObject()
    }

    private fun writeNullableInt(gen: JsonGenerator, name: String, value: Int?) {
        if (value == null) gen.writeNullProperty(name) else gen.writeNumberProperty(name, value)
    }

    private fun writeNullableString(gen: JsonGenerator, name: String, value: String?) {
        if (value == null) gen.writeNullProperty(name) else gen.writeStringProperty(name, value)
    }

    private fun writeNullableObject(gen: JsonGenerator, name: String, value: Any?) {
        if (value == null) {
            gen.writeNullProperty(name)
        } else {
            gen.writeName(name)
            mapper.writeValue(gen, value)
        }
    }

    fun decode(bytes: ByteArray): ForwardCommand {
        // Non-UTF-8 BOM or exotic encoding falls back cleanly to Jackson's standard mapper.
        if (hasBom(bytes)) {
            return mapper.readValue(bytes, ForwardCommand::class.java)
        }
        mapper.createParser(bytes).use { parser ->
            val first = parser.nextToken()
            requireRootObject(parser, first)
            val parsed = parseForwardObject(parser, bytes)
            if (parser.nextToken() != null) {
                throw MismatchedInputException.from(
                    parser,
                    ForwardCommand::class.java,
                    "Unexpected trailing content after ForwardCommand.",
                )
            }
            return parsed
        }
    }

    private fun requireRootObject(parser: JsonParser, first: JsonToken?) {
        if (first != JsonToken.START_OBJECT) {
            val message = if (first == null) "Empty forward body." else "Expected a JSON object for ForwardCommand."
            throw MismatchedInputException.from(parser, ForwardCommand::class.java, message)
        }
    }

    private fun parseForwardObject(parser: JsonParser, bytes: ByteArray): ForwardCommand {
        var format = ForwardCommand.FORMAT
        var command: CommandWire? = null
        var transport: Transport? = null
        var deadline = 0L
        var hasDeadline = false
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "format" -> format = readStrictInt(parser, ForwardCommand::class.java, "format")
                "command" -> command = readCommandWire(parser, bytes)
                "transport" ->
                    transport = if (parser.currentToken() == JsonToken.VALUE_NULL) null else TransportCodec.read(parser)
                "deadline" -> {
                    deadline = readStrictLong(parser, ForwardCommand::class.java, "deadline")
                    hasDeadline = true
                }

                else -> parser.skipChildren()
            }
        }
        val requiredCommand = command ?: throw missing(parser, ForwardCommand::class.java, "command")
        if (!hasDeadline) {
            throw missing(parser, ForwardCommand::class.java, "deadline")
        }
        return ForwardCommand(format = format, command = requiredCommand, transport = transport, deadline = deadline)
    }

    private fun readCommandWire(parser: JsonParser, bytes: ByteArray): CommandWire {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, ForwardCommand::class.java, "command", CommandWire::class.java)
        }
        val state = CommandWireBuilder()
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            readCommandField(parser, bytes, field, state)
        }
        return state.build(parser)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun readCommandField(parser: JsonParser, bytes: ByteArray, field: String, state: CommandWireBuilder) {
        when (field) {
            "type" -> state.type = readStrictString(parser, CommandWire::class.java, "type")
            "id" -> state.id = readStrictString(parser, CommandWire::class.java, "id")
            "requestId" -> state.requestId = readStrictString(parser, CommandWire::class.java, "requestId")
            "ref" -> state.ref = readAggregateRef(parser)
            "body" -> readBody(parser, bytes, state)
            "expectedVersion" -> state.expectedVersion = readNullableInt(parser, "expectedVersion")
            "scope" -> state.scope = readScope(parser)
            "headers" -> state.headers = readHeaders(parser)
            "causation" -> state.causation = readNullable(parser, causationReader)
            "operator" -> state.operator = readNullable(parser, operatorReader)
            "replyTo" -> state.replyTo = readNullable(parser, replyToReader)
            "caller" -> state.caller = readNullable(parser, callerReader)
            "actingTenant" -> state.actingTenant = readNullableString(parser, "actingTenant")
            "target" -> state.target = readNullable(parser, targetReader)
            "relayed" -> state.relayed = readStrictBoolean(parser, "relayed")
            "assigned" -> state.assigned = readStrictBoolean(parser, "assigned")
            "decidedAt" -> state.decidedAt = readNullableLong(parser, "decidedAt")
            "sourceAppendId" -> state.sourceAppendId = readNullableString(parser, "sourceAppendId")
            else -> parser.skipChildren()
        }
    }

    private fun readBody(parser: JsonParser, bytes: ByteArray, state: CommandWireBuilder) {
        state.hasBody = true
        val token = parser.currentToken()
        if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
            val openByte = if (token == JsonToken.START_OBJECT) OPEN_BRACE else OPEN_BRACKET
            val closeByte = if (token == JsonToken.START_OBJECT) CLOSE_BRACE else CLOSE_BRACKET
            val start = parser.currentTokenLocation().byteOffset.toInt()
            parser.skipChildren()
            val end = parser.currentTokenLocation().byteOffset.toInt() + 1
            if (isValidSlice(bytes, start, end, openByte, closeByte)) {
                state.rawBodyBytes = bytes.copyOfRange(start, end)
                state.bodyNode = null
                return
            }
            // Fallback if offsets ever disagree with buffer layout.
            state.bodyNode = subReader.readTree(bytes.copyOfRange(start.coerceAtLeast(0), bytes.size))
            state.rawBodyBytes = null
            return
        }
        state.bodyNode = subReader.readTree(parser)
        state.rawBodyBytes = null
    }

    private fun readAggregateRef(parser: JsonParser): AggregateRef {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandWire::class.java, "ref", AggregateRef::class.java)
        }
        var context: String? = null
        var name: String? = null
        var tenantId: String? = null
        var id: String = AggregateRef.UNASSIGNED
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "type" -> {
                    val pair = readAggregateType(parser)
                    context = pair.first
                    name = pair.second
                }

                "tenantId" -> tenantId = readStrictString(parser, AggregateRef::class.java, "tenantId")
                "id" -> id = readRefId(parser)
                else -> parser.skipChildren()
            }
        }
        val c = requireField(parser, AggregateRef::class.java, "context", context)
        val n = requireField(parser, AggregateRef::class.java, "name", name)
        val t = requireField(parser, AggregateRef::class.java, "tenantId", tenantId)
        return try {
            AggregateType(c, n).ref(t, id)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, AggregateRef::class.java, invalid.message)
        }
    }

    private fun readAggregateType(parser: JsonParser): Pair<String, String> {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, AggregateRef::class.java, "type", AggregateType::class.java)
        }
        var context: String? = null
        var name: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "context" -> context = readStrictString(parser, AggregateType::class.java, "context")
                "name" -> name = readStrictString(parser, AggregateType::class.java, "name")
                else -> parser.skipChildren()
            }
        }
        return requireField(parser, AggregateType::class.java, "context", context) to
            requireField(parser, AggregateType::class.java, "name", name)
    }

    private fun readRefId(parser: JsonParser): String {
        if (parser.currentToken() == JsonToken.VALUE_NULL) {
            return AggregateRef.UNASSIGNED
        }
        val value = readStrictString(parser, AggregateRef::class.java, "id")
        if (value == AggregateRef.UNASSIGNED) {
            throw MismatchedInputException.from(
                parser,
                AggregateRef::class.java,
                "An aggregate ref's id is never ${AggregateRef.UNASSIGNED}: one not assigned is null.",
            )
        }
        return value
    }

    private fun readScope(parser: JsonParser): Scope {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandWire::class.java, "scope", Scope::class.java)
        }
        var ownerId: String? = null
        var spaceId: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "ownerId" -> ownerId = readNullableString(parser, "ownerId", Scope::class.java)
                "spaceId" -> spaceId = readNullableString(parser, "spaceId", Scope::class.java)
                else -> parser.skipChildren()
            }
        }
        if (ownerId == null && spaceId == null) {
            return Scope.NONE
        }
        return try {
            Scope(ownerId, spaceId)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, Scope::class.java, invalid.message)
        }
    }

    private fun readHeaders(parser: JsonParser): Map<String, String> {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandWire::class.java, "headers", Map::class.java)
        }
        var result: LinkedHashMap<String, String>? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val key = parser.currentName()
            parser.nextToken()
            val value = readStrictString(parser, Map::class.java, key)
            val map = result ?: LinkedHashMap<String, String>(4).also { result = it }
            map[key] = value
        }
        return result ?: emptyMap()
    }

    private fun <T : Any> readNullable(parser: JsonParser, reader: ObjectReader): T? {
        if (parser.currentToken() == JsonToken.VALUE_NULL) {
            return null
        }
        return reader.readValue(parser)
    }

    private fun readStrictInt(parser: JsonParser, owner: Class<*>, field: String): Int {
        if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            throw mismatch(parser, owner, field, Int::class.java)
        }
        return parser.intValue
    }

    private fun readStrictLong(parser: JsonParser, owner: Class<*>, field: String): Long {
        if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            throw mismatch(parser, owner, field, Long::class.java)
        }
        return parser.longValue
    }

    private fun readStrictString(parser: JsonParser, owner: Class<*>, field: String): String {
        if (parser.currentToken() != JsonToken.VALUE_STRING) {
            throw mismatch(parser, owner, field, String::class.java)
        }
        return parser.string
    }

    private fun readStrictBoolean(parser: JsonParser, field: String): Boolean = when (parser.currentToken()) {
        JsonToken.VALUE_TRUE -> true
        JsonToken.VALUE_FALSE -> false
        else -> throw mismatch(parser, CommandWire::class.java, field, Boolean::class.java)
    }

    private fun readNullableInt(parser: JsonParser, field: String): Int? =
        if (parser.currentToken() == JsonToken.VALUE_NULL) {
            null
        } else {
            readStrictInt(parser, CommandWire::class.java, field)
        }

    private fun readNullableLong(parser: JsonParser, field: String): Long? =
        if (parser.currentToken() == JsonToken.VALUE_NULL) {
            null
        } else {
            readStrictLong(parser, CommandWire::class.java, field)
        }

    private fun readNullableString(
        parser: JsonParser,
        field: String,
        owner: Class<*> = CommandWire::class.java,
    ): String? =
        if (parser.currentToken() == JsonToken.VALUE_NULL) null else readStrictString(parser, owner, field)

    private fun mismatch(parser: JsonParser, owner: Class<*>, field: String, target: Class<*>): MismatchedInputException =
        MismatchedInputException.from(parser, target, "Cannot read $field as ${target.simpleName}.").apply {
            prependPath(owner, field)
        }

    private fun <T : Any> requireField(parser: JsonParser, owner: Class<*>, field: String, value: T?): T =
        value ?: throw missing(parser, owner, field)

    private fun missing(parser: JsonParser, owner: Class<*>, field: String): MismatchedInputException =
        MismatchedInputException.from(parser, owner, "Missing required field $field.").apply {
            prependPath(owner, field)
        }

    private class CommandWireBuilder {
        var type: String? = null
        var id: String? = null
        var requestId: String? = null
        var ref: AggregateRef? = null
        var hasBody: Boolean = false
        var bodyNode: JsonNode? = null
        var rawBodyBytes: ByteArray? = null
        var expectedVersion: Int? = null
        var scope: Scope = Scope.NONE
        var headers: Map<String, String> = emptyMap()
        var causation: Causation? = null
        var operator: Operator? = null
        var replyTo: ReplyTo? = null
        var caller: CallerWire? = null
        var actingTenant: String? = null
        var target: TargetScope? = null
        var relayed: Boolean = false
        var assigned: Boolean = false
        var decidedAt: Long? = null
        var sourceAppendId: String? = null

        fun build(parser: JsonParser): CommandWire {
            val requiredType = requireValue(parser, "type", type)
            val requiredId = requireValue(parser, "id", id)
            val requiredRequestId = requireValue(parser, "requestId", requestId)
            val requiredRef = requireValue(parser, "ref", ref)
            if (!hasBody) {
                throw missingField(parser, "body")
            }
            val raw = rawBodyBytes
            return if (raw != null) {
                CommandWire.fromRawBytes(
                    type = requiredType,
                    id = requiredId,
                    requestId = requiredRequestId,
                    ref = requiredRef,
                    rawBodyBytes = raw,
                    expectedVersion = expectedVersion,
                    scope = scope,
                    headers = headers,
                    causation = causation,
                    operator = operator,
                    replyTo = replyTo,
                    caller = caller,
                    actingTenant = actingTenant,
                    target = target,
                    relayed = relayed,
                    assigned = assigned,
                    decidedAt = decidedAt,
                    sourceAppendId = sourceAppendId,
                )
            } else {
                CommandWire(
                    type = requiredType,
                    id = requiredId,
                    requestId = requiredRequestId,
                    ref = requiredRef,
                    body = checkNotNull(bodyNode),
                    expectedVersion = expectedVersion,
                    scope = scope,
                    headers = headers,
                    causation = causation,
                    operator = operator,
                    replyTo = replyTo,
                    caller = caller,
                    actingTenant = actingTenant,
                    target = target,
                    relayed = relayed,
                    assigned = assigned,
                    decidedAt = decidedAt,
                    sourceAppendId = sourceAppendId,
                )
            }
        }

        private fun <T : Any> requireValue(parser: JsonParser, field: String, value: T?): T =
            value ?: throw missingField(parser, field)

        private fun missingField(parser: JsonParser, field: String): MismatchedInputException =
            MismatchedInputException.from(parser, CommandWire::class.java, "Missing required field $field.").apply {
                prependPath(CommandWire::class.java, field)
            }
    }

    private companion object {
        const val OPEN_BRACE = '{'.code.toByte()
        const val CLOSE_BRACE = '}'.code.toByte()
        const val OPEN_BRACKET = '['.code.toByte()
        const val CLOSE_BRACKET = ']'.code.toByte()

        fun isValidSlice(bytes: ByteArray, start: Int, end: Int, openByte: Byte, closeByte: Byte): Boolean =
            start >= 0 && end in (start + 1)..bytes.size && bytes[start] == openByte && bytes[end - 1] == closeByte

        fun hasBom(bytes: ByteArray): Boolean =
            bytes.size >= 2 && (
                (bytes[0] == 0xEF.toByte() && bytes.size >= 3 && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) ||
                    (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) ||
                    (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
                )
    }
}
