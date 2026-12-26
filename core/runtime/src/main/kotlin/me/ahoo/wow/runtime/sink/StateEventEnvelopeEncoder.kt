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

package me.ahoo.wow.runtime.sink

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.wire.WaitWire
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.toWire
import tools.jackson.core.JsonEncoding
import tools.jackson.core.JsonGenerator
import tools.jackson.core.io.SerializedString
import tools.jackson.core.util.ByteArrayBuilder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectWriter
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct UTF-8 streaming encoder for [StateEventRecord] topic messages, producing bytes, keys, headers and partitions
 * identical to [me.ahoo.wow.spi.transport.EnvelopeCodec.placed] without intermediate wire DTOs, `ObjectNode` trees for
 * access attributes, or per-record header maps.
 */
internal class StateEventEnvelopeEncoder(private val partitions: Int) {
    private val partitionsText: String = partitions.toString()

    @Volatile
    private var primaryMeta: TypeMeta? = null
    private val extraMeta = ConcurrentHashMap<AggregateType, TypeMeta>()

    /** Encodes [record] as a placed [TopicMessage] for its partition among [partitions]. */
    fun placed(record: StateEventRecord): TopicMessage {
        val ref = record.ref
        val meta = metaOf(ref.type)
        val refKey = ref.toString()
        val value = encodeBytes(record, meta, refKey)
        return TopicMessage.of(
            refKey,
            value,
            meta.headers,
            Partitioner.partitionOf(ref, partitions),
        )
    }

    private fun metaOf(type: AggregateType): TypeMeta {
        val cached = primaryMeta
        if (cached != null && cached.type == type) {
            return cached
        }
        val meta = extraMeta[type] ?: extraMeta.computeIfAbsent(type) { buildMeta(it) }
        if (cached == null) {
            primaryMeta = meta
        }
        return meta
    }

    private fun buildMeta(type: AggregateType): TypeMeta {
        val typeName = type.toString()
        val headers = mapOf(
            EnvelopeHeaders.FORMAT to FORMAT_TEXT,
            EnvelopeHeaders.KIND to EnvelopeKind.STATE_EVENT.wire,
            EnvelopeHeaders.TYPE to typeName,
            EnvelopeHeaders.PARTITIONS to partitionsText,
        )
        return TypeMeta(
            type = type,
            typeSerialized = SerializedString(typeName),
            contextSerialized = SerializedString(type.context),
            nameSerialized = SerializedString(type.name),
            headers = headers,
        )
    }

    private fun encodeBytes(record: StateEventRecord, meta: TypeMeta, refKey: String): ByteArray {
        val recycler = FACTORY._getBufferRecycler()
        val buffer = ByteArrayBuilder(recycler)
        try {
            FACTORY.createGenerator(buffer as OutputStream, JsonEncoding.UTF8).use { gen ->
                writeEnvelope(gen, record, meta, refKey)
            }
            return buffer.toByteArray()
        } finally {
            buffer.release()
            recycler.releaseToPool()
        }
    }

    private fun writeEnvelope(gen: JsonGenerator, record: StateEventRecord, meta: TypeMeta, refKey: String) {
        gen.writeStartObject()
        gen.writeName(FIELD_FORMAT)
        gen.writeNumber(Envelope.FORMAT)
        gen.writeName(FIELD_KIND)
        gen.writeString(VALUE_STATE_EVENT)
        gen.writeName(FIELD_ID)
        gen.writeString("$refKey@${record.version}")
        gen.writeName(FIELD_TYPE)
        gen.writeString(meta.typeSerialized)
        gen.writeName(FIELD_PAYLOAD)
        writePayload(gen, record, meta)
        gen.writeName(FIELD_TRANSPORT)
        writeTransport(gen, record.transport)
        gen.writeEndObject()
    }

    private fun writePayload(gen: JsonGenerator, record: StateEventRecord, meta: TypeMeta) {
        gen.writeStartObject()
        gen.writeName(FIELD_REF)
        writeRef(gen, record, meta)
        gen.writeName(FIELD_VERSION)
        gen.writeNumber(record.version)
        gen.writeName(FIELD_COMMAND_ID)
        gen.writeString(record.commandId)
        gen.writeName(FIELD_REQUEST_ID)
        gen.writeString(record.requestId)
        gen.writeName(FIELD_COMMAND_TYPE)
        gen.writeString(record.commandType)
        gen.writeName(FIELD_COMMIT_TIME)
        gen.writeNumber(record.commitTime)
        gen.writeName(FIELD_EVENTS)
        writeEvents(gen, record.events)
        gen.writeName(FIELD_STATE)
        writeState(gen, record.state)
        gen.writeName(FIELD_SCOPE)
        writeScope(gen, record.scope)
        gen.writeName(FIELD_DELETED)
        gen.writeBoolean(record.deleted)
        gen.writeName(FIELD_ACCESS)
        val access = record.access
        if (access == null) gen.writeNull() else writeAccess(gen, access)
        gen.writeName(FIELD_ACCESS_VERSION)
        val accessVersion = record.accessVersion
        if (accessVersion == null) gen.writeNull() else gen.writeNumber(accessVersion)
        gen.writeName(FIELD_ACCESS_EPOCH)
        gen.writeNumber(record.accessEpoch)
        gen.writeName(FIELD_CAUSATION)
        writeCausation(gen, record.causation)
        gen.writeName(FIELD_HEADERS)
        writeStringMap(gen, record.headers)
        gen.writeName(FIELD_OPERATOR)
        writeOperator(gen, record.operator)
        if (record.imported) {
            gen.writeName(FIELD_IMPORTED)
            gen.writeBoolean(true)
        }
        gen.writeEndObject()
    }

    private fun writeRef(gen: JsonGenerator, record: StateEventRecord, meta: TypeMeta) {
        val ref = record.ref
        gen.writeStartObject()
        gen.writeName(FIELD_TYPE)
        gen.writeStartObject()
        gen.writeName(FIELD_CONTEXT)
        gen.writeString(meta.contextSerialized)
        gen.writeName(FIELD_NAME)
        gen.writeString(meta.nameSerialized)
        gen.writeEndObject()
        gen.writeName(FIELD_TENANT_ID)
        gen.writeString(ref.tenantId)
        gen.writeName(FIELD_ID)
        if (ref.isAssigned) gen.writeString(ref.id) else gen.writeNull()
        gen.writeEndObject()
    }

    private fun writeEvents(gen: JsonGenerator, events: List<StateEventPayload>) {
        gen.writeStartArray()
        for (i in events.indices) {
            val event = events[i]
            gen.writeStartObject()
            gen.writeName(FIELD_NAME)
            gen.writeString(event.name)
            gen.writeName(FIELD_REVISION)
            gen.writeNumber(event.revision)
            gen.writeName(FIELD_BODY)
            val bodyText = event.bodyText
            if (bodyText != null) gen.writeRawValue(bodyText) else NODE_WRITER.writeValue(gen, event.body)
            val index = event.index
            if (index != null) {
                gen.writeName(FIELD_INDEX)
                gen.writeNumber(index)
            }
            gen.writeEndObject()
        }
        gen.writeEndArray()
    }

    private fun writeState(gen: JsonGenerator, state: PublishedState?) {
        if (state == null) {
            gen.writeNull()
            return
        }
        gen.writeStartObject()
        gen.writeName(FIELD_VERSION)
        gen.writeNumber(state.version)
        gen.writeName(FIELD_SCHEMA_FINGERPRINT)
        gen.writeString(state.schemaFingerprint)
        gen.writeName(FIELD_STATE)
        val stateText = state.stateText
        if (stateText != null) gen.writeRawValue(stateText) else NODE_WRITER.writeValue(gen, state.state)
        gen.writeEndObject()
    }

    private fun writeScope(gen: JsonGenerator, scope: Scope) {
        gen.writeStartObject()
        gen.writeName(FIELD_OWNER_ID)
        writeNullableString(gen, scope.ownerId)
        gen.writeName(FIELD_SPACE_ID)
        writeNullableString(gen, scope.spaceId)
        gen.writeEndObject()
    }

    private fun writeAccess(gen: JsonGenerator, access: Map<String, Any?>) {
        gen.writeStartObject()
        for ((name, value) in access) {
            gen.writeName(name)
            when (value) {
                null -> gen.writeNull()
                is String -> gen.writeString(value)
                is Long -> gen.writeNumber(value)
                is Boolean -> gen.writeBoolean(value)
                is List<*> -> writeAccessList(gen, value)
                else -> ANY_WRITER.writeValue(gen, value)
            }
        }
        gen.writeEndObject()
    }

    private fun writeAccessList(gen: JsonGenerator, values: List<*>) {
        gen.writeStartArray()
        for (i in values.indices) {
            when (val element = values[i]) {
                is String -> gen.writeString(element)
                is Long -> gen.writeNumber(element)
                is Boolean -> gen.writeBoolean(element)
                else -> throw IllegalArgumentException(
                    "An access value is a String, a Long or a Boolean, not ${element?.javaClass?.name}.",
                )
            }
        }
        gen.writeEndArray()
    }

    private fun writeCausation(gen: JsonGenerator, causation: Causation?) {
        if (causation == null) {
            gen.writeNull()
            return
        }
        gen.writeStartObject()
        gen.writeName(FIELD_CORRELATION_ID)
        gen.writeString(causation.correlationId)
        gen.writeName(FIELD_CAUSATION_ID)
        gen.writeString(causation.causationId)
        gen.writeEndObject()
    }

    private fun writeOperator(gen: JsonGenerator, operator: Operator?) {
        if (operator == null) {
            gen.writeNull()
            return
        }
        gen.writeStartObject()
        gen.writeName(FIELD_ID)
        gen.writeString(operator.id)
        gen.writeName(FIELD_TENANT_ID)
        gen.writeString(operator.tenantId)
        gen.writeName(FIELD_ACTED_ELSEWHERE)
        gen.writeBoolean(operator.actedElsewhere)
        gen.writeEndObject()
    }

    private fun writeTransport(gen: JsonGenerator, transport: Transport?) {
        if (transport == null) {
            gen.writeNull()
            return
        }
        gen.writeStartObject()
        transport.wait?.let { wait ->
            gen.writeName(FIELD_WAIT)
            WAIT_WRITER.writeValue(gen, wait.toWire())
        }
        if (transport.trace.isNotEmpty()) {
            gen.writeName(FIELD_TRACE)
            writeStringMap(gen, transport.trace)
        }
        gen.writeEndObject()
    }

    private fun writeStringMap(gen: JsonGenerator, values: Map<String, String>) {
        gen.writeStartObject()
        for ((name, value) in values) {
            gen.writeName(name)
            gen.writeString(value)
        }
        gen.writeEndObject()
    }

    private fun writeNullableString(gen: JsonGenerator, value: String?) {
        if (value == null) gen.writeNull() else gen.writeString(value)
    }

    private class TypeMeta(
        val type: AggregateType,
        val typeSerialized: SerializedString,
        val contextSerialized: SerializedString,
        val nameSerialized: SerializedString,
        val headers: Map<String, String>,
    )

    private companion object {
        val MAPPER = WowJson.mapper
        val FACTORY = MAPPER.tokenStreamFactory()
        val NODE_WRITER: ObjectWriter = MAPPER.writerFor(JsonNode::class.java)
        val WAIT_WRITER: ObjectWriter = MAPPER.writerFor(WaitWire::class.java)
        val ANY_WRITER: ObjectWriter = MAPPER.writer()

        val FORMAT_TEXT: String = Envelope.FORMAT.toString()
        val VALUE_STATE_EVENT = SerializedString(EnvelopeKind.STATE_EVENT.wire)

        val FIELD_FORMAT = SerializedString("format")
        val FIELD_KIND = SerializedString("kind")
        val FIELD_ID = SerializedString("id")
        val FIELD_TYPE = SerializedString("type")
        val FIELD_PAYLOAD = SerializedString("payload")
        val FIELD_TRANSPORT = SerializedString("transport")
        val FIELD_REF = SerializedString("ref")
        val FIELD_CONTEXT = SerializedString("context")
        val FIELD_NAME = SerializedString("name")
        val FIELD_TENANT_ID = SerializedString("tenantId")
        val FIELD_VERSION = SerializedString("version")
        val FIELD_COMMAND_ID = SerializedString("commandId")
        val FIELD_REQUEST_ID = SerializedString("requestId")
        val FIELD_COMMAND_TYPE = SerializedString("commandType")
        val FIELD_COMMIT_TIME = SerializedString("commitTime")
        val FIELD_EVENTS = SerializedString("events")
        val FIELD_REVISION = SerializedString("revision")
        val FIELD_BODY = SerializedString("body")
        val FIELD_INDEX = SerializedString("index")
        val FIELD_STATE = SerializedString("state")
        val FIELD_SCHEMA_FINGERPRINT = SerializedString("schemaFingerprint")
        val FIELD_SCOPE = SerializedString("scope")
        val FIELD_OWNER_ID = SerializedString("ownerId")
        val FIELD_SPACE_ID = SerializedString("spaceId")
        val FIELD_DELETED = SerializedString("deleted")
        val FIELD_ACCESS = SerializedString("access")
        val FIELD_ACCESS_VERSION = SerializedString("accessVersion")
        val FIELD_ACCESS_EPOCH = SerializedString("accessEpoch")
        val FIELD_CAUSATION = SerializedString("causation")
        val FIELD_CORRELATION_ID = SerializedString("correlationId")
        val FIELD_CAUSATION_ID = SerializedString("causationId")
        val FIELD_HEADERS = SerializedString("headers")
        val FIELD_OPERATOR = SerializedString("operator")
        val FIELD_ACTED_ELSEWHERE = SerializedString("actedElsewhere")
        val FIELD_IMPORTED = SerializedString("imported")
        val FIELD_WAIT = SerializedString("wait")
        val FIELD_TRACE = SerializedString("trace")
    }
}
