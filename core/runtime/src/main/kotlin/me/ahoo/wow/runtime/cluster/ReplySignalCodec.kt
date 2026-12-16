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
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.spi.json.WowEnums
import tools.jackson.core.JsonEncoding
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.ObjectWriteContext
import tools.jackson.core.io.SerializedString
import tools.jackson.core.util.ByteArrayBuilder
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper
import java.io.OutputStream
import java.math.BigDecimal

/**
 * Direct streaming JSON codec for [ForwardReply] and [WaitSignal] (single and batch), eliminating Jackson's
 * Kotlin-reflection creator and intermediate `JsonNode` trees while preserving exact wire compatibility (#8637).
 */
internal class ReplySignalCodec(mapper: JsonMapper) {
    private val writer = ReplySignalWriter(mapper)
    private val reader = ReplySignalReader(mapper.tokenStreamFactory())

    fun encodeReply(reply: ForwardReply): ByteArray = writer.encodeReply(reply)

    fun encodeSignal(signal: WaitSignal): ByteArray = writer.encodeSignal(signal)

    fun encodeSignals(signals: List<WaitSignal>): ByteArray = writer.encodeSignals(signals)

    fun decodeReply(bytes: ByteArray): ForwardReply = reader.decodeReply(bytes)

    fun decodeSignal(bytes: ByteArray): WaitSignal = reader.decodeSignal(bytes)

    fun decodeSignals(bytes: ByteArray): List<WaitSignal> = reader.decodeSignals(bytes)
}

private class ReplySignalWriter(private val mapper: JsonMapper) {
    private val factory = mapper.tokenStreamFactory()

    fun encodeReply(reply: ForwardReply): ByteArray = encodeWith(reply, ::writeReply)

    fun encodeSignal(signal: WaitSignal): ByteArray = encodeWith(signal, ::writeSignal)

    fun encodeSignals(signals: List<WaitSignal>): ByteArray = encodeWith(signals, ::writeSignals)

    private fun <T> encodeWith(value: T, write: (JsonGenerator, T) -> Unit): ByteArray {
        val recycler = factory._getBufferRecycler()
        val buffer = ByteArrayBuilder(recycler)
        try {
            factory.createGenerator(ObjectWriteContext.empty(), buffer as OutputStream, JsonEncoding.UTF8).use { gen ->
                write(gen, value)
            }
            return buffer.toByteArray()
        } finally {
            buffer.release()
            recycler.releaseToPool()
        }
    }

    private fun writeReply(gen: JsonGenerator, reply: ForwardReply) {
        gen.writeStartObject()
        gen.writeName(FIELD_FORMAT)
        gen.writeNumber(reply.format)
        gen.writeName(FIELD_RESULT)
        val result = reply.result
        if (result == null) gen.writeNull() else writeCommandResult(gen, result)
        gen.writeName(FIELD_REACHED)
        gen.writeStartArray()
        for (item in reply.reached) {
            writeCommandResult(gen, item)
        }
        gen.writeEndArray()
        gen.writeName(FIELD_REFUSED)
        writeNullableString(gen, reply.refused)
        gen.writeEndObject()
    }

    private fun writeSignals(gen: JsonGenerator, signals: List<WaitSignal>) {
        gen.writeStartArray()
        for (signal in signals) {
            writeSignal(gen, signal)
        }
        gen.writeEndArray()
    }

    private fun writeSignal(gen: JsonGenerator, signal: WaitSignal) {
        gen.writeStartObject()
        gen.writeName(FIELD_FORMAT)
        gen.writeNumber(signal.format)
        gen.writeName(FIELD_WAIT_ID)
        gen.writeString(signal.waitId)
        gen.writeName(FIELD_RESULT)
        writeCommandResult(gen, signal.result)
        gen.writeEndObject()
    }

    private fun writeCommandResult(gen: JsonGenerator, result: CommandResult) {
        gen.writeStartObject()
        gen.writeName(FIELD_FORMAT)
        gen.writeNumber(result.format)
        gen.writeName(FIELD_COMMAND_ID)
        gen.writeString(result.commandId)
        gen.writeName(FIELD_REQUEST_ID)
        gen.writeString(result.requestId)
        gen.writeName(FIELD_CORRELATION_ID)
        gen.writeString(result.correlationId)
        gen.writeName(FIELD_REF)
        writeRef(gen, result.ref)
        gen.writeName(FIELD_HOP)
        writeHop(gen, result.hop)
        gen.writeName(FIELD_FUNCTION)
        writeFunction(gen, result.function)
        gen.writeName(FIELD_STATUS)
        gen.writeString(STATUS_NAMES[result.status.ordinal])
        gen.writeName(FIELD_VERSION)
        val version = result.version
        if (version == null) gen.writeNull() else gen.writeNumber(version)
        gen.writeName(FIELD_DUPLICATE)
        gen.writeBoolean(result.duplicate)
        gen.writeName(FIELD_ERROR)
        val error = result.error
        if (error == null) gen.writeNull() else writeError(gen, error)
        gen.writeName(FIELD_RESULTS)
        writeAnyMap(gen, result.results)
        gen.writeName(FIELD_DERIVED)
        writeStringList(gen, result.derived)
        gen.writeName(FIELD_SIGNAL_TIME)
        gen.writeNumber(result.signalTime)
        gen.writeName(FIELD_TRANSFORMED_FROM)
        val transformedFrom = result.transformedFrom
        if (transformedFrom == null) gen.writeNull() else writeTransformedFrom(gen, transformedFrom)
        gen.writeName(FIELD_CHAIN_ENDED)
        gen.writeBoolean(result.chainEnded)
        gen.writeName(FIELD_PENDING)
        writeHopList(gen, result.pending)
        gen.writeEndObject()
    }

    private fun writeRef(gen: JsonGenerator, ref: AggregateRef) {
        gen.writeStartObject()
        gen.writeName(FIELD_TYPE)
        gen.writeStartObject()
        gen.writeName(FIELD_CONTEXT)
        gen.writeString(ref.type.context)
        gen.writeName(FIELD_NAME)
        gen.writeString(ref.type.name)
        gen.writeEndObject()
        gen.writeName(FIELD_TENANT_ID)
        gen.writeString(ref.tenantId)
        gen.writeName(FIELD_ID)
        if (ref.isAssigned) gen.writeString(ref.id) else gen.writeNull()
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

    private fun writeHopList(gen: JsonGenerator, hops: List<Hop>) {
        gen.writeStartArray()
        for (hop in hops) {
            writeHop(gen, hop)
        }
        gen.writeEndArray()
    }

    private fun writeFunction(gen: JsonGenerator, function: FunctionInfo) {
        gen.writeStartObject()
        gen.writeName(FIELD_KIND)
        gen.writeString(KIND_NAMES[function.kind.ordinal])
        gen.writeName(FIELD_CONTEXT)
        gen.writeString(function.context)
        gen.writeName(FIELD_PROCESSOR)
        gen.writeString(function.processor)
        gen.writeName(FIELD_NAME)
        gen.writeString(function.name)
        gen.writeEndObject()
    }

    private fun writeError(gen: JsonGenerator, error: ErrorInfo) {
        gen.writeStartObject()
        gen.writeName(FIELD_CODE)
        gen.writeString(error.code)
        gen.writeName(FIELD_MESSAGE)
        gen.writeString(error.message)
        gen.writeName(FIELD_VIOLATIONS)
        gen.writeStartArray()
        for (violation in error.violations) {
            gen.writeStartObject()
            gen.writeName(FIELD_PATH)
            gen.writeString(violation.path)
            gen.writeName(FIELD_CODE)
            gen.writeString(violation.code)
            gen.writeName(FIELD_MESSAGE)
            gen.writeString(violation.message)
            gen.writeEndObject()
        }
        gen.writeEndArray()
        gen.writeName(FIELD_EXTENSIONS)
        writeAnyMap(gen, error.extensions)
        gen.writeEndObject()
    }

    private fun writeTransformedFrom(gen: JsonGenerator, from: TransformedFrom) {
        gen.writeStartObject()
        gen.writeName(FIELD_COMMAND)
        gen.writeString(from.command)
        gen.writeName(FIELD_AGGREGATE_ID)
        writeNullableString(gen, from.aggregateId)
        gen.writeEndObject()
    }

    private fun writeStringList(gen: JsonGenerator, values: List<String>) {
        gen.writeStartArray()
        for (value in values) {
            gen.writeString(value)
        }
        gen.writeEndArray()
    }

    private fun writeAnyMap(gen: JsonGenerator, values: Map<String, Any?>) {
        gen.writeStartObject()
        if (values.isNotEmpty()) {
            for ((k, v) in values) {
                gen.writeName(k)
                writeAnyValue(gen, v)
            }
        }
        gen.writeEndObject()
    }

    private fun writeAnyValue(gen: JsonGenerator, value: Any?) {
        when (value) {
            null -> gen.writeNull()
            is String -> gen.writeString(value)
            is Int -> gen.writeNumber(value)
            is Long -> gen.writeNumber(value)
            is Boolean -> gen.writeBoolean(value)
            is BigDecimal -> gen.writeNumber(value)
            else -> mapper.writeValue(gen, value)
        }
    }

    private fun writeNullableString(gen: JsonGenerator, value: String?) {
        if (value == null) gen.writeNull() else gen.writeString(value)
    }

    private companion object {
        val FIELD_FORMAT = SerializedString("format")
        val FIELD_RESULT = SerializedString("result")
        val FIELD_REACHED = SerializedString("reached")
        val FIELD_REFUSED = SerializedString("refused")
        val FIELD_WAIT_ID = SerializedString("waitId")
        val FIELD_COMMAND_ID = SerializedString("commandId")
        val FIELD_REQUEST_ID = SerializedString("requestId")
        val FIELD_CORRELATION_ID = SerializedString("correlationId")
        val FIELD_REF = SerializedString("ref")
        val FIELD_TYPE = SerializedString("type")
        val FIELD_CONTEXT = SerializedString("context")
        val FIELD_NAME = SerializedString("name")
        val FIELD_TENANT_ID = SerializedString("tenantId")
        val FIELD_ID = SerializedString("id")
        val FIELD_HOP = SerializedString("hop")
        val FIELD_STAGE = SerializedString("stage")
        val FIELD_SUBSCRIPTION = SerializedString("subscription")
        val FIELD_FUNCTION = SerializedString("function")
        val FIELD_KIND = SerializedString("kind")
        val FIELD_PROCESSOR = SerializedString("processor")
        val FIELD_STATUS = SerializedString("status")
        val FIELD_VERSION = SerializedString("version")
        val FIELD_DUPLICATE = SerializedString("duplicate")
        val FIELD_ERROR = SerializedString("error")
        val FIELD_CODE = SerializedString("code")
        val FIELD_MESSAGE = SerializedString("message")
        val FIELD_VIOLATIONS = SerializedString("violations")
        val FIELD_PATH = SerializedString("path")
        val FIELD_EXTENSIONS = SerializedString("extensions")
        val FIELD_RESULTS = SerializedString("results")
        val FIELD_DERIVED = SerializedString("derived")
        val FIELD_SIGNAL_TIME = SerializedString("signalTime")
        val FIELD_TRANSFORMED_FROM = SerializedString("transformedFrom")
        val FIELD_COMMAND = SerializedString("command")
        val FIELD_AGGREGATE_ID = SerializedString("aggregateId")
        val FIELD_CHAIN_ENDED = SerializedString("chainEnded")
        val FIELD_PENDING = SerializedString("pending")

        val STATUS_NAMES: Array<SerializedString> = Array(CommandResult.Status.entries.size) {
            SerializedString(WireNames.of(CommandResult.Status.entries[it]))
        }
        val STAGE_NAMES: Array<SerializedString> = Array(Stage.entries.size) {
            SerializedString(WireNames.of(Stage.entries[it]))
        }
        val KIND_NAMES: Array<SerializedString> = Array(FunctionKind.entries.size) {
            SerializedString(WireNames.of(FunctionKind.entries[it]))
        }
    }
}

private class ReplySignalReader(private val factory: tools.jackson.core.TokenStreamFactory) {
    fun decodeReply(bytes: ByteArray): ForwardReply =
        factory.createParser(ObjectReadContext.empty(), bytes).use { parser ->
            requireRootObject(parser, ForwardReply::class.java)
            val reply = readReply(parser)
            requireNoTrailing(parser, ForwardReply::class.java)
            reply
        }

    fun decodeSignal(bytes: ByteArray): WaitSignal =
        factory.createParser(ObjectReadContext.empty(), bytes).use { parser ->
            requireRootObject(parser, WaitSignal::class.java)
            val signal = readSignal(parser)
            requireNoTrailing(parser, WaitSignal::class.java)
            signal
        }

    fun decodeSignals(bytes: ByteArray): List<WaitSignal> =
        factory.createParser(ObjectReadContext.empty(), bytes).use { parser ->
            val signals = when (parser.nextToken()) {
                JsonToken.START_ARRAY -> readSignalArray(parser)
                JsonToken.START_OBJECT -> listOf(readSignal(parser))
                else -> throw MismatchedInputException.from(
                    parser,
                    WaitSignal::class.java,
                    "Expected a WaitSignal object or JSON array.",
                )
            }
            requireNoTrailing(parser, WaitSignal::class.java)
            signals
        }

    private fun requireRootObject(parser: JsonParser, target: Class<*>) {
        if (parser.nextToken() != JsonToken.START_OBJECT) {
            throw MismatchedInputException.from(parser, target, "Expected a JSON object for ${target.simpleName}.")
        }
    }

    private fun requireNoTrailing(parser: JsonParser, target: Class<*>) {
        if (parser.nextToken() != null) {
            throw MismatchedInputException.from(
                parser,
                target,
                "Unexpected trailing content after ${target.simpleName}.",
            )
        }
    }

    private fun readReply(parser: JsonParser): ForwardReply {
        var format = ForwardReply.FORMAT
        var result: CommandResult? = null
        var reached: List<CommandResult> = emptyList()
        var refused: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "format" -> format = readStrictInt(parser, ForwardReply::class.java, "format")
                "result" ->
                    result = if (parser.currentToken() == JsonToken.VALUE_NULL) null else readCommandResult(parser)
                "reached" -> reached = readCommandResultList(parser)
                "refused" -> refused = readNullableString(parser, ForwardReply::class.java, "refused")
                else -> parser.skipChildren()
            }
        }
        return try {
            ForwardReply(format = format, result = result, reached = reached, refused = refused)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, ForwardReply::class.java, invalid.message)
        }
    }

    private fun readSignalArray(parser: JsonParser): List<WaitSignal> {
        var result: ArrayList<WaitSignal>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.START_OBJECT) {
                throw MismatchedInputException.from(parser, WaitSignal::class.java, "Expected a WaitSignal object.")
            }
            val list = result ?: ArrayList<WaitSignal>(4).also { result = it }
            list.add(readSignal(parser))
        }
        return result ?: emptyList()
    }

    private fun readSignal(parser: JsonParser): WaitSignal {
        var format = WaitSignal.FORMAT
        var waitId: String? = null
        var result: CommandResult? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "format" -> format = readStrictInt(parser, WaitSignal::class.java, "format")
                "waitId" -> waitId = readStrictString(parser, WaitSignal::class.java, "waitId")
                "result" -> result = readCommandResult(parser)
                else -> parser.skipChildren()
            }
        }
        val requiredWaitId = requireField(parser, WaitSignal::class.java, "waitId", waitId)
        val requiredResult = requireField(parser, WaitSignal::class.java, "result", result)
        return try {
            WaitSignal(format = format, waitId = requiredWaitId, result = requiredResult)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, WaitSignal::class.java, invalid.message)
        }
    }

    private fun readCommandResultList(parser: JsonParser): List<CommandResult> {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw mismatch(parser, ForwardReply::class.java, "reached", List::class.java)
        }
        var result: ArrayList<CommandResult>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val item = readCommandResult(parser)
            val list = result ?: ArrayList<CommandResult>(2).also { result = it }
            list.add(item)
        }
        return result ?: emptyList()
    }

    private fun readCommandResult(parser: JsonParser): CommandResult {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw MismatchedInputException.from(parser, CommandResult::class.java, "Expected a CommandResult object.")
        }
        val state = CommandResultBuilder()
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            readCommandResultField(parser, field, state)
        }
        return state.build(parser)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun readCommandResultField(parser: JsonParser, field: String, state: CommandResultBuilder) {
        when (field) {
            "format" -> state.format = readStrictInt(parser, CommandResult::class.java, "format")
            "commandId" -> state.commandId = readStrictString(parser, CommandResult::class.java, "commandId")
            "requestId" -> state.requestId = readStrictString(parser, CommandResult::class.java, "requestId")
            "correlationId" -> state.correlationId = readStrictString(parser, CommandResult::class.java, "correlationId")
            "ref" -> state.ref = readAggregateRef(parser)
            "hop" -> state.hop = readHop(parser)
            "function" -> state.function = readFunction(parser)
            "status" -> state.status = readTolerantStatus(parser)
            "version" -> state.version = readNullableInt(parser, "version")
            "duplicate" -> state.duplicate = readStrictBoolean(parser, "duplicate")
            "error" -> state.error = if (parser.currentToken() == JsonToken.VALUE_NULL) null else readError(parser)
            "results" -> state.results = readResultsMap(parser)
            "derived" -> state.derived = readStringList(parser)
            "signalTime" -> {
                state.signalTime = readStrictLong(parser, CommandResult::class.java, "signalTime")
                state.hasSignalTime = true
            }

            "transformedFrom" ->
                state.transformedFrom =
                    if (parser.currentToken() == JsonToken.VALUE_NULL) null else readTransformedFrom(parser)

            "chainEnded" -> state.chainEnded = readStrictBoolean(parser, "chainEnded")
            "pending" -> state.pending = readHopList(parser)
            else -> parser.skipChildren()
        }
    }

    private fun readAggregateRef(parser: JsonParser): AggregateRef {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandResult::class.java, "ref", AggregateRef::class.java)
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

    private fun readHop(parser: JsonParser): Hop {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw MismatchedInputException.from(parser, Hop::class.java, "Expected a Hop object.")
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

    private fun readHopList(parser: JsonParser): List<Hop> {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw mismatch(parser, CommandResult::class.java, "pending", List::class.java)
        }
        var result: ArrayList<Hop>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val hop = readHop(parser)
            val list = result ?: ArrayList<Hop>(2).also { result = it }
            list.add(hop)
        }
        return result ?: emptyList()
    }

    private fun readFunction(parser: JsonParser): FunctionInfo {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandResult::class.java, "function", FunctionInfo::class.java)
        }
        var kind: FunctionKind? = null
        var context: String? = null
        var processor: String? = null
        var name: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "kind" -> kind = readTolerantKind(parser)
                "context" -> context = readStrictString(parser, FunctionInfo::class.java, "context")
                "processor" -> processor = readStrictString(parser, FunctionInfo::class.java, "processor")
                "name" -> name = readStrictString(parser, FunctionInfo::class.java, "name")
                else -> parser.skipChildren()
            }
        }
        val requiredKind = requireField(parser, FunctionInfo::class.java, "kind", kind)
        val requiredContext = requireField(parser, FunctionInfo::class.java, "context", context)
        val requiredProcessor = requireField(parser, FunctionInfo::class.java, "processor", processor)
        val requiredName = requireField(parser, FunctionInfo::class.java, "name", name)
        return try {
            FunctionInfo(requiredKind, requiredContext, requiredProcessor, requiredName)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, FunctionInfo::class.java, invalid.message)
        }
    }

    private fun readError(parser: JsonParser): ErrorInfo {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandResult::class.java, "error", ErrorInfo::class.java)
        }
        var code: String? = null
        var message: String? = null
        var violations: List<Violation> = emptyList()
        var extensions: Map<String, Any?> = emptyMap()
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "code" -> code = readStrictString(parser, ErrorInfo::class.java, "code")
                "message" -> message = readStrictString(parser, ErrorInfo::class.java, "message")
                "violations" -> violations = readViolations(parser)
                "extensions" -> extensions = readNullableAnyMap(parser, ErrorInfo::class.java, "extensions")
                else -> parser.skipChildren()
            }
        }
        val requiredCode = requireField(parser, ErrorInfo::class.java, "code", code)
        val requiredMessage = requireField(parser, ErrorInfo::class.java, "message", message)
        return try {
            ErrorInfo(requiredCode, requiredMessage, violations, extensions)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, ErrorInfo::class.java, invalid.message)
        }
    }

    private fun readViolations(parser: JsonParser): List<Violation> {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw mismatch(parser, ErrorInfo::class.java, "violations", List::class.java)
        }
        var result: ArrayList<Violation>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val violation = readViolation(parser)
            val list = result ?: ArrayList<Violation>(2).also { result = it }
            list.add(violation)
        }
        return result ?: emptyList()
    }

    private fun readViolation(parser: JsonParser): Violation {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, ErrorInfo::class.java, "violations", Violation::class.java)
        }
        var path: String? = null
        var code: String? = null
        var message: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "path" -> path = readStrictString(parser, Violation::class.java, "path")
                "code" -> code = readStrictString(parser, Violation::class.java, "code")
                "message" -> message = readStrictString(parser, Violation::class.java, "message")
                else -> parser.skipChildren()
            }
        }
        return Violation(
            requireField(parser, Violation::class.java, "path", path),
            requireField(parser, Violation::class.java, "code", code),
            requireField(parser, Violation::class.java, "message", message),
        )
    }

    private fun readTransformedFrom(parser: JsonParser): TransformedFrom {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandResult::class.java, "transformedFrom", TransformedFrom::class.java)
        }
        var command: String? = null
        var aggregateId: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName()
            parser.nextToken()
            when (field) {
                "command" -> command = readStrictString(parser, TransformedFrom::class.java, "command")
                "aggregateId" -> aggregateId = readNullableString(parser, TransformedFrom::class.java, "aggregateId")
                else -> parser.skipChildren()
            }
        }
        val requiredCommand = requireField(parser, TransformedFrom::class.java, "command", command)
        return try {
            TransformedFrom(requiredCommand, aggregateId)
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, TransformedFrom::class.java, invalid.message)
        }
    }

    private fun readStringList(parser: JsonParser): List<String> {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw mismatch(parser, CommandResult::class.java, "derived", List::class.java)
        }
        var result: ArrayList<String>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val value = readStrictString(parser, CommandResult::class.java, "derived")
            val list = result ?: ArrayList<String>(2).also { result = it }
            list.add(value)
        }
        return result ?: emptyList()
    }

    private fun readResultsMap(parser: JsonParser): Map<String, Any> {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, CommandResult::class.java, "results", Map::class.java)
        }
        var map: LinkedHashMap<String, Any>? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val key = parser.currentName()
            parser.nextToken()
            val value = readAnyValue(parser)
                ?: throw mismatch(parser, CommandResult::class.java, "results", Any::class.java)
            val target = map ?: LinkedHashMap<String, Any>(4).also { map = it }
            target[key] = value
        }
        return map ?: emptyMap()
    }

    private fun readNullableAnyMap(parser: JsonParser, owner: Class<*>, field: String): Map<String, Any?> {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw mismatch(parser, owner, field, Map::class.java)
        }
        var map: LinkedHashMap<String, Any?>? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val key = parser.currentName()
            parser.nextToken()
            val value = readAnyValue(parser)
            val target = map ?: LinkedHashMap<String, Any?>(4).also { map = it }
            target[key] = value
        }
        return map ?: emptyMap()
    }

    private fun readAnyList(parser: JsonParser): List<Any?> {
        var list: ArrayList<Any?>? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val value = readAnyValue(parser)
            val target = list ?: ArrayList<Any?>(4).also { list = it }
            target.add(value)
        }
        return list ?: emptyList()
    }

    private fun readAnyValue(parser: JsonParser): Any? = when (parser.currentToken()) {
        JsonToken.VALUE_STRING -> parser.string
        JsonToken.VALUE_NUMBER_INT -> parser.numberValue
        JsonToken.VALUE_NUMBER_FLOAT -> parser.decimalValue
        JsonToken.VALUE_TRUE -> true
        JsonToken.VALUE_FALSE -> false
        JsonToken.VALUE_NULL -> null
        JsonToken.START_OBJECT -> readNullableAnyMap(parser, Map::class.java, "value")
        JsonToken.START_ARRAY -> readAnyList(parser)
        else -> throw MismatchedInputException.from(
            parser,
            Any::class.java,
            "Unexpected token ${parser.currentToken()}.",
        )
    }

    private fun readTolerantStatus(parser: JsonParser): CommandResult.Status =
        WowEnums.tolerantStatus(readStrictString(parser, CommandResult::class.java, "status"))

    private fun readTolerantStage(parser: JsonParser): Stage =
        WowEnums.tolerantStage(readStrictString(parser, Hop::class.java, "stage"))

    private fun readTolerantKind(parser: JsonParser): FunctionKind =
        WowEnums.tolerantFunctionKind(readStrictString(parser, FunctionInfo::class.java, "kind"))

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
        else -> throw mismatch(parser, CommandResult::class.java, field, Boolean::class.java)
    }

    private fun readNullableInt(parser: JsonParser, field: String): Int? =
        if (parser.currentToken() == JsonToken.VALUE_NULL) {
            null
        } else {
            readStrictInt(parser, CommandResult::class.java, field)
        }

    private fun readNullableString(parser: JsonParser, owner: Class<*>, field: String): String? =
        if (parser.currentToken() == JsonToken.VALUE_NULL) null else readStrictString(parser, owner, field)

    private fun <T : Any> requireField(parser: JsonParser, owner: Class<*>, field: String, value: T?): T =
        value ?: throw missing(parser, owner, field)

    private fun missing(parser: JsonParser, owner: Class<*>, field: String): MismatchedInputException =
        MismatchedInputException.from(parser, owner, "Missing required field $field.").apply {
            prependPath(owner, field)
        }

    private fun mismatch(parser: JsonParser, owner: Class<*>, field: String, target: Class<*>): MismatchedInputException =
        MismatchedInputException.from(parser, target, "Cannot read $field as ${target.simpleName}.").apply {
            prependPath(owner, field)
        }

    private class CommandResultBuilder {
        var format: Int = CommandResult.FORMAT
        var commandId: String? = null
        var requestId: String? = null
        var correlationId: String? = null
        var ref: AggregateRef? = null
        var hop: Hop? = null
        var function: FunctionInfo? = null
        var status: CommandResult.Status? = null
        var version: Int? = null
        var duplicate: Boolean = false
        var error: ErrorInfo? = null
        var results: Map<String, Any> = emptyMap()
        var derived: List<String> = emptyList()
        var signalTime: Long = 0L
        var hasSignalTime: Boolean = false
        var transformedFrom: TransformedFrom? = null
        var chainEnded: Boolean = false
        var pending: List<Hop> = emptyList()

        fun build(parser: JsonParser): CommandResult {
            val requiredCommandId = requireValue(parser, "commandId", commandId)
            val requiredRequestId = requireValue(parser, "requestId", requestId)
            val requiredCorrelationId = requireValue(parser, "correlationId", correlationId)
            val requiredRef = requireValue(parser, "ref", ref)
            val requiredHop = requireValue(parser, "hop", hop)
            val requiredFunction = requireValue(parser, "function", function)
            val requiredStatus = requireValue(parser, "status", status)
            if (!hasSignalTime) {
                throw missingField(parser, "signalTime")
            }
            return try {
                CommandResult(
                    format = format,
                    commandId = requiredCommandId,
                    requestId = requiredRequestId,
                    correlationId = requiredCorrelationId,
                    ref = requiredRef,
                    hop = requiredHop,
                    function = requiredFunction,
                    status = requiredStatus,
                    version = version,
                    duplicate = duplicate,
                    error = error,
                    results = results,
                    derived = derived,
                    signalTime = signalTime,
                    transformedFrom = transformedFrom,
                    chainEnded = chainEnded,
                    pending = pending,
                )
            } catch (invalid: IllegalArgumentException) {
                throw MismatchedInputException.from(parser, CommandResult::class.java, invalid.message)
            }
        }

        private fun <T : Any> requireValue(parser: JsonParser, field: String, value: T?): T =
            value ?: throw missingField(parser, field)

        private fun missingField(parser: JsonParser, field: String): MismatchedInputException =
            MismatchedInputException.from(parser, CommandResult::class.java, "Missing required field $field.").apply {
                prependPath(CommandResult::class.java, field)
            }
    }
}
