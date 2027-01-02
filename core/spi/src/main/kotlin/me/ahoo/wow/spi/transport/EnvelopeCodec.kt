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

package me.ahoo.wow.spi.transport

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.databind.JsonNode

/**
 * Reads and writes [Envelope]s as the JSON value of a topic's message, with Wow's
 * mapper ([WowJson]): every number of a payload or a state keeps its exact value and scale, one of negative
 * scale as the integer it is, and the modules are fixed, so the wire form does not depend on what a host brings.
 *
 * - **Value**: `{"format":1,"kind":"state-event","id":…,"type":…,"payload":{…},"transport":{…}}`; `transport` is
 *   null when there is none, and holds the `wait` context and the `trace`, in the one form of a transport
 *   ([me.ahoo.wow.spi.log.TransportCodec]). The keys a commit reserved and released are no part of a message: they
 *   stay in the context's log ([me.ahoo.wow.spi.log.EventStreamRecord.keyChanges]).
 * - **Reading**: unknown fields are ignored at every level, and a hop's stage this version does not know reads as
 *   [me.ahoo.wow.api.result.Stage.UNKNOWN] ([WowJson.readerBuilder]), so this version reads what the next minor one
 *   writes; a format other than [Envelope.FORMAT], or a kind this version does not know, is refused with an
 *   [IllegalArgumentException].
 * - **State events**: [stateEvent] and [stateEventOf] turn a [StateEventRecord] into the envelope of kind
 *   [EnvelopeKind.STATE_EVENT] and back: `id` is `ref@version`, `type` the aggregate type, `payload`
 *   `{ref, version, commandId, requestId, commandType, commitTime, appendId, events, state, scope, deleted, access,
 *   accessVersion, accessEpoch, causation, headers, operator, imported}` (`imported` only when true; `access` in its stored form,
 *   [AccessValues], or null when not stamped; `accessVersion` the version it is of, null with it; `accessEpoch` the
 *   claim epoch it is of, 0 when unclaimed; `appendId` the commit's, without which a payload is refused by that name,
 *   [me.ahoo.wow.spi.log.EventStreamRecord.appendId]) with each event
 *   `{name, revision, body}`, and `index`, its stored position in the commit, only when an earlier event of the commit
 *   was retired, and the state `{version, schemaFingerprint, state}` or null.
 * - **Placement**: [placed] is where a message's partition comes from: the log's [Partitioner] over the partitions of a
 *   log, the publishing context's for a state event, the target's for a command. A receipt alone goes to the partition
 *   its command's `replyTo` names, which the sender's log gave the saga's aggregate the same way.
 * - **Adjacent-minor topic writer rules**:
 *   - Every Kafka record produced by Wow must carry the `wow-format` and `wow-kind` headers ([EnvelopeHeaders]) and a
 *     valid, parseable [AggregateRef] message key so older minors can recognize an undecodable or newer-format record
 *     as a Wow envelope and park it per aggregate rather than stalling the partition.
 *   - Command bodies are validated strictly and refuse unknown properties (`unknown-property`): adding a field to an
 *     existing command requires upgrading receiving/consuming nodes before senders write the new field. Any new
 *     command or receipt metadata must degrade safely when omitted by an older minor relaying the message.
 */
@InternalWowApi
object EnvelopeCodec {
    private val mapper = WowJson.mapper

    /** [envelope] as the bytes of a message value. */
    fun encode(envelope: Envelope): ByteArray = mapper.writeValueAsBytes(
        EnvelopeWire(
            format = envelope.format,
            kind = envelope.kind.wire,
            id = envelope.id,
            type = envelope.type,
            payload = envelope.payload,
            transport = envelope.transport,
        ),
    )

    /** The envelope [bytes] hold, as a node of the minor version before reads a newer one's ([WowJson.reader]). */
    fun decode(bytes: ByteArray): Envelope {
        val tree = WowJson.reader.readTree(bytes)
        require(tree.isObject) { "An envelope is a JSON object." }
        tree[FORMAT]?.takeIf { it.isIntegralNumber }?.longValue()?.let { format ->
            require(format == Envelope.FORMAT.toLong()) {
                "Envelope format $format is not the format ${Envelope.FORMAT} this version reads."
            }
        }
        tree[KIND]?.takeIf { it.isString }?.stringValue()?.let { kind ->
            requireNotNull(EnvelopeKind.of(kind)) { "Unknown envelope kind $kind." }
        }
        val wire = WowJson.reader.treeToValue(tree, EnvelopeWire::class.java)
        require(wire.format == Envelope.FORMAT) {
            "Envelope format ${wire.format} is not the format ${Envelope.FORMAT} this version reads."
        }
        val kind = requireNotNull(EnvelopeKind.of(wire.kind)) { "Unknown envelope kind ${wire.kind}." }
        return Envelope(kind, wire.id, wire.type, wire.payload, wire.transport, wire.format)
    }

    /**
     * Whether [headers] mark a Wow envelope, of any format or kind: a positive integer `wow-format` or a non-blank
     * `wow-kind` ([EnvelopeHeaders]). A record carrying either was written by a Wow producer even when its value is
     * empty (a tombstone) or in a newer format that is not JSON.
     */
    fun hasEnvelopeHeader(headers: Map<String, String>): Boolean =
        formatHeaderOf(headers) != null || kindHeaderOf(headers) != null

    /**
     * Checks [headers] before decoding the value: refuses a `wow-format` other than [Envelope.FORMAT] and a `wow-kind`
     * this version does not know or that differs from [expectedKind] with an [IllegalArgumentException]. Absent headers
     * are left to [decode] on the value.
     */
    fun checkHeaders(headers: Map<String, String>, expectedKind: EnvelopeKind) {
        formatHeaderOf(headers)?.let { format ->
            require(format == Envelope.FORMAT) {
                "Envelope format $format is not the format ${Envelope.FORMAT} this version reads."
            }
        }
        kindHeaderOf(headers)?.let { raw ->
            val kind = requireNotNull(EnvelopeKind.of(raw)) { "Unknown envelope kind $raw." }
            require(kind == expectedKind) { "It holds a $kind, not a $expectedKind." }
        }
    }

    private fun formatHeaderOf(headers: Map<String, String>): Int? =
        headers[EnvelopeHeaders.FORMAT]?.toIntOrNull()?.takeIf { it >= 1 }

    private fun kindHeaderOf(headers: Map<String, String>): String? =
        headers[EnvelopeHeaders.KIND]?.takeIf { it.isNotBlank() }

    /**
     * Whether the message value [value] is an envelope at all, of any format or kind: a JSON object with an integer
     * `format` and a text `kind`. A value that is not was written by another producer, such as a 9.x service on a
     * topic of the same name, and no Wow version reads it; an envelope of another format or kind is one a later version
     * may.
     */
    @InternalWowApi
    @Suppress("TooGenericExceptionCaught") // Whatever is no JSON is no envelope.
    fun isEnvelope(value: ByteArray): Boolean = try {
        val tree = mapper.readTree(value)
        tree.isObject && tree[FORMAT]?.isIntegralNumber == true && tree[KIND]?.isString == true
    } catch (_: Exception) {
        false
    }

    /** The headers of a message holding [envelope] ([EnvelopeHeaders]). */
    fun headers(envelope: Envelope): Map<String, String> = mapOf(
        EnvelopeHeaders.FORMAT to envelope.format.toString(),
        EnvelopeHeaders.KIND to envelope.kind.wire,
        EnvelopeHeaders.TYPE to envelope.type,
    )

    /**
     * The message of [envelope], of the aggregate [lane]: keyed by it, in the partition a log of [partitions] gives it
     * ([Partitioner.partitionOf]). It carries no `wow-partitions` header, unlike a state event's: its reader knows the
     * count.
     */
    fun placed(lane: AggregateRef, envelope: Envelope, partitions: Int): TopicMessage =
        TopicMessage(lane.toString(), encode(envelope), Partitioner.partitionOf(lane, partitions), headers(envelope))

    /**
     * The message of [record] as Wow publishes it to a state topic: keyed by its aggregate ref, in the partition its
     * context's log of [partitions] gives its aggregate ([Partitioner.partitionOf]), naming that count
     * (`wow-partitions`, [EnvelopeHeaders.PARTITIONS]), the placement a reader takes it at. Its value is the bytes of
     * [stateEvent]'s envelope, written from the record at once rather than through the envelope's JSON tree.
     */
    fun placed(record: StateEventRecord, partitions: Int): TopicMessage {
        val type = record.ref.type.toString()
        val value = mapper.writeValueAsBytes(
            StateEventEnvelopeWire(
                format = Envelope.FORMAT,
                kind = EnvelopeKind.STATE_EVENT.wire,
                id = record.id,
                type = type,
                payload = wireOf(record),
                transport = record.transport,
            ),
        )
        val headers = mapOf(
            EnvelopeHeaders.FORMAT to Envelope.FORMAT.toString(),
            EnvelopeHeaders.KIND to EnvelopeKind.STATE_EVENT.wire,
            EnvelopeHeaders.TYPE to type,
            EnvelopeHeaders.PARTITIONS to partitions.toString(),
        )
        return TopicMessage(record.ref.toString(), value, Partitioner.partitionOf(record.ref, partitions), headers)
    }

    /** The envelope of [record]. */
    fun stateEvent(record: StateEventRecord): Envelope = Envelope(
        kind = EnvelopeKind.STATE_EVENT,
        id = record.id,
        type = record.ref.type.toString(),
        payload = mapper.valueToTree(wireOf(record)),
        transport = record.transport,
    )

    /** The payload of [record], refused when it names no append: no reader takes one without it ([stateEventOf]). */
    private fun wireOf(record: StateEventRecord): StateEventWire {
        AppendIds.require(record.appendId) { "The state event of ${record.id}" }
        return StateEventWire(
            ref = record.ref,
            version = record.version,
            commandId = record.commandId,
            requestId = record.requestId,
            commandType = record.commandType,
            commitTime = record.commitTime,
            appendId = record.appendId,
            events = record.events,
            state = record.state,
            scope = record.scope,
            deleted = record.deleted,
            access = record.access?.let(AccessValues::json),
            accessVersion = record.accessVersion,
            accessEpoch = record.accessEpoch,
            causation = record.causation,
            headers = record.headers,
            operator = record.operator,
            imported = record.imported,
        )
    }

    /**
     * The record [envelope] holds, with the envelope's transport. A payload whose `appendId` is missing, blank or not a
     * text is refused by that name, and so is an envelope whose `type` or `id` is not its record's, as [stateEvent]
     * writes them: with an [IllegalArgumentException] that quotes neither, each being whatever text the producer wrote.
     */
    fun stateEventOf(envelope: Envelope): StateEventRecord {
        require(envelope.kind == EnvelopeKind.STATE_EVENT) { "A ${envelope.kind} envelope holds no state event." }
        // Checked on the JSON tree before databinding so a missing, null, blank or non-text value is always refused
        // with IllegalArgumentException naming appendId rather than a Jackson coercion error.
        val appendIdNode = envelope.payload[APPEND_ID]
        val appendId = appendIdNode?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() }
        requireNotNull(appendId) {
            "The state event names no append: its $APPEND_ID is missing, blank or not a text."
        }
        val wire = WowJson.reader.treeToValue(envelope.payload, StateEventWire::class.java)
        val record = StateEventRecord(
            ref = wire.ref,
            version = wire.version,
            commandId = wire.commandId,
            requestId = wire.requestId,
            commandType = wire.commandType,
            commitTime = wire.commitTime,
            events = wire.events,
            state = wire.state,
            scope = wire.scope,
            deleted = wire.deleted,
            access = AccessValues.of(wire.access),
            causation = wire.causation,
            headers = wire.headers,
            operator = wire.operator,
            transport = envelope.transport,
            imported = wire.imported,
            accessVersion = wire.accessVersion,
            accessEpoch = wire.accessEpoch,
            appendId = appendId,
        )
        require(envelope.type == record.ref.type.toString()) {
            "The envelope's type is not that of the state event it holds, ${record.ref.type}."
        }
        require(envelope.id == record.id) {
            "The envelope's id is not that of the state event it holds, ${record.id}."
        }
        return record
    }

    /** The record the message value [bytes] hold. */
    fun stateEventOf(bytes: ByteArray): StateEventRecord = stateEventOf(decode(bytes))

    private const val FORMAT = "format"
    private const val KIND = "kind"
    private const val APPEND_ID = "appendId"

    private data class EnvelopeWire(
        val format: Int,
        val kind: String,
        val id: String,
        val type: String,
        val payload: JsonNode,
        val transport: Transport? = null,
    )

    /** [EnvelopeWire] with the state event's payload as itself, for writing: the same fields, in order. */
    private data class StateEventEnvelopeWire(
        val format: Int,
        val kind: String,
        val id: String,
        val type: String,
        val payload: StateEventWire,
        val transport: Transport? = null,
    )

    private data class StateEventWire(
        val ref: AggregateRef,
        val version: Int,
        val commandId: String,
        val requestId: String,
        val commandType: String,
        val commitTime: Long,
        // Null only as read, so that [stateEventOf] itself refuses a payload that lacks it.
        val appendId: String?,
        val events: List<StateEventPayload>,
        val state: PublishedState? = null,
        val scope: Scope = Scope.NONE,
        val deleted: Boolean = false,
        val access: JsonNode? = null,
        val accessVersion: Int? = null,
        val accessEpoch: Int = 0,
        val causation: Causation? = null,
        val headers: Map<String, String> = emptyMap(),
        val operator: Operator? = null,
        // Written only when true (a 9.x commit imported by migrate-data), so normal 10.0 commits omit it and read back as false.
        @field:JsonInclude(JsonInclude.Include.NON_DEFAULT) val imported: Boolean = false,
    )
}
