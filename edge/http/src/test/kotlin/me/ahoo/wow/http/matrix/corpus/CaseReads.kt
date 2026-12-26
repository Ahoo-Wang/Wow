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

package me.ahoo.wow.http.matrix.corpus

import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.http.matrix.shapes.Shapes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Instant

/** A payload a node stores a case's class in: its event's name in the log, none of a state's, and where its note is. */
internal enum class Payload(val event: String?, val note: String) {
    STATE(null, "/note"),
    EVENT("${Shapes.CONTEXT}.${Shapes.AGGREGATE}.${Shapes.EVENT}", "/note"),

    /** The event of a schedule, which holds the command it is to send: the one place a command's body is read. */
    SCHEDULE(Schedules.SCHEDULE_SET, "/command/note"),
}

/**
 * What a node that starts with [manifest] stores, answers and publishes of the instances of [subject], each by the
 * calls the node itself makes. The Manifest is the case's own but in the falsification, which moves its marks.
 */
internal class CaseReads(private val subject: AcceptedCase, manifest: Manifest = subject.manifest) {
    private val masks = PayloadMasks(manifest)

    /** The payloads the case's class stands in: a write-only property is a command's alone. */
    val payloads: List<Payload> =
        if (subject.isCommand) listOf(Payload.SCHEDULE) else listOf(Payload.STATE, Payload.EVENT)

    /** The JSON the log holds of [instance] in [payload]. */
    fun stored(payload: Payload, instance: CorpusInstance): String = StateJson.mapper.writeValueAsString(
        if (payload == Payload.SCHEDULE) scheduleOf(instance) else instance.value,
    )

    /** [payload] of [instance] as a read answers it, with the `DISPLAY` values or not ([reveals]). */
    fun read(payload: Payload, instance: CorpusInstance, reveals: Boolean): JsonNode {
        val body = WowJson.mapper.readTree(stored(payload, instance)).deepCopy()
        val event = payload.event ?: return masks.state(Shapes.TYPE, body, reveals)
        return masks.event(Shapes.TYPE, event, REVISION, body, reveals)
    }

    /**
     * Whether a sink publishes the text of [payload] itself, unmasked, since the masks prove that the class's own JSON
     * holds nothing they would change.
     */
    fun conforms(payload: Payload, reveals: Boolean): Boolean {
        val type = if (payload == Payload.SCHEDULE) ScheduleSet::class.java else subject.type
        val event = payload.event ?: return masks.stateConforms(Shapes.TYPE, reveals, type, StateJson.mapper)
        return masks.eventConforms(Shapes.TYPE, event, reveals, type, StateJson.mapper)
    }

    /** [payload] of [instance] as the masks of a sink change it; null where they change nothing. */
    fun changed(payload: Payload, instance: CorpusInstance, reveals: Boolean): JsonNode? {
        val event = payload.event
        val mask = if (event == null) {
            masks.stateMaskOf(Shapes.TYPE, reveals)
        } else {
            masks.eventMaskOf(Shapes.TYPE, event, reveals)
        }
        return mask?.invoke(WowJson.mapper.readTree(stored(payload, instance)))
    }

    /** The bytes a sink publishes of [instance], as text: the record's envelope, then its message's value. */
    fun published(instance: CorpusInstance, reveals: Boolean): List<String> {
        val record = StateEventRecord.of(
            ref = REF,
            version = VERSION,
            commandId = "c-1",
            requestId = "r-1",
            commandType = COMMAND_TYPE,
            commitTime = COMMIT_TIME,
            events = payloads.mapNotNull { payload -> payload.event?.let { eventOf(it, payload, instance, reveals) } },
            state = if (Payload.STATE in payloads) stateOf(instance, reveals) else null,
        )
        return listOf(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(record)), EnvelopeCodec.message(record).value)
            .map { it.decodeToString() }
    }

    private fun stateOf(instance: CorpusInstance, reveals: Boolean): PublishedState {
        val masked = writtenAnew(Payload.STATE, instance, reveals)
            ?: return PublishedState.ofText(VERSION, FINGERPRINT, stored(Payload.STATE, instance))
        return PublishedState.of(VERSION, FINGERPRINT, masked)
    }

    private fun eventOf(
        name: String,
        payload: Payload,
        instance: CorpusInstance,
        reveals: Boolean,
    ): StateEventPayload {
        val masked = writtenAnew(payload, instance, reveals)
            ?: return StateEventPayload.ofText(name, REVISION, stored(payload, instance))
        return StateEventPayload.of(name, REVISION, masked)
    }

    /** What a sink writes in place of the stored text: null where it conforms, or where the masks change nothing. */
    private fun writtenAnew(payload: Payload, instance: CorpusInstance, reveals: Boolean): JsonNode? =
        if (conforms(payload, reveals)) null else changed(payload, instance, reveals)

    private fun scheduleOf(instance: CorpusInstance): ScheduleSet = ScheduleSet.of(
        key = "corpus",
        rule = ScheduleRule.at(Instant.EPOCH),
        target = REF,
        commandType = COMMAND_TYPE,
        command = CommandBodyJson.tree(instance.value) as ObjectNode,
    )

    private companion object {
        const val COMMAND_TYPE = "${Shapes.CONTEXT}.${Shapes.AGGREGATE}.${CorpusManifest.COMMAND}"
        const val FINGERPRINT = "corpus"
        const val VERSION = 1
        const val REVISION = 1
        const val COMMIT_TIME = 1L
        val REF = Shapes.TYPE.ref(Shapes.TENANT, Shapes.ID)
    }
}
