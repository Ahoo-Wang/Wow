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

@file:JvmName("ReadRecords")

package me.ahoo.wow.spi.json.query

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.read.CommittedEvent
import me.ahoo.wow.api.read.EventStream
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.StrictReads
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** [node] as [type]: the node itself when it is one (an `ObjectNode`, a `JsonNode`), else decoded by `WowJson`. */
@InternalWowApi
fun <T : Any> decode(node: JsonNode, type: Class<T>): T =
    if (type.isInstance(node)) type.cast(node) else WowJson.mapper.treeToValue(node, type)

/**
 * This snapshot query record (`SnapshotQueryRecords.kt`) of [type], its state decoded as [stateType]. A field the
 * record lacks fails with an [IllegalStateException]; one of another JSON kind than [toRecord] writes is never coerced
 * ([StrictReads]): it fails with an [IllegalArgumentException] naming the field and the kind, never the value.
 */
@InternalWowApi
fun <S : Any> ObjectNode.toSnapshot(type: AggregateType, stateType: Class<S>): Snapshot<S> = Snapshot.of(
    ref = type.ref(text(SnapshotFields.TENANT_ID), text(SnapshotFields.AGGREGATE_ID)),
    version = int(SnapshotFields.VERSION),
    scope = scope(SnapshotFields.OWNER_ID, SnapshotFields.SPACE_ID),
    access = AccessValues.of(get(SnapshotFields.ACCESS)).orEmpty(),
    deleted = booleanOf(SnapshotFields.DELETED, present(SnapshotFields.DELETED)),
    operator = operator(SnapshotFields.OPERATOR),
    firstEventTime = long(SnapshotFields.FIRST_EVENT_TIME),
    lastEventTime = long(SnapshotFields.LAST_EVENT_TIME),
    state = decode(present(SnapshotFields.STATE), stateType),
    firstOperator = operator(SnapshotFields.FIRST_OPERATOR),
    schedules = schedules(),
)

/**
 * This snapshot as the record a snapshot query returns and a state read answers: the
 * [SnapshotFields] in their order, an absent owner, space or operator as `null`, and the state tree under
 * [SnapshotFields.STATE]; [toSnapshot] reads it back.
 */
@InternalWowApi
fun Snapshot<JsonNode>.toRecord(): ObjectNode = WowJson.mapper.createObjectNode().apply {
    put(SnapshotFields.TENANT_ID, ref.tenantId)
    put(SnapshotFields.AGGREGATE_ID, ref.id)
    put(SnapshotFields.VERSION, version)
    put(SnapshotFields.OWNER_ID, scope.ownerId)
    put(SnapshotFields.SPACE_ID, scope.spaceId)
    put(SnapshotFields.DELETED, deleted)
    set(SnapshotFields.ACCESS, AccessValues.json(access))
    put(SnapshotFields.FIRST_EVENT_TIME, firstEventTime)
    put(SnapshotFields.LAST_EVENT_TIME, lastEventTime)
    set(SnapshotFields.OPERATOR, operator.toRecordValue())
    set(SnapshotFields.FIRST_OPERATOR, firstOperator.toRecordValue())
    putObject(SnapshotFields.SCHEDULES).also { rules ->
        schedules.forEach { (key, rule) -> rules.set(key, WowJson.mapper.valueToTree<JsonNode>(rule)) }
    }
    set(SnapshotFields.STATE, state)
}

/** This operator as a record's operator field: `{id, tenantId, actedElsewhere}`, or JSON null when absent. */
@InternalWowApi
fun Operator?.toRecordValue(): JsonNode = if (this == null) {
    WowJson.mapper.nullNode()
} else {
    WowJson.mapper.createObjectNode()
        .put(OperatorFields.ID, id)
        .put(OperatorFields.TENANT_ID, tenantId)
        .put(OperatorFields.ACTED_ELSEWHERE, actedElsewhere)
}

/**
 * This events query record (`EventQueryGateways.kt`) of [type], each event's body decoded as the class [eventType]
 * gives its name and revision, an [ObjectNode] when it gives none. A body masked whole, an event the node's
 * Manifest does not know, stays the JSON `null` it was answered as (a `NullNode`). So does a schedule's event read
 * into its class ([ScheduleSet]) whose `command` was masked whole, a command whose schema the node does not hold: the
 * class holds a command, so the event is answered with no body, as an event masked whole is. Read as a tree (an
 * [ObjectNode], when [eventType] gives no class), it keeps its body, the masked `command` null in it.
 *
 * A field the record lacks, or one of another JSON kind, fails as [toSnapshot]'s does.
 */
@InternalWowApi
fun ObjectNode.toEventStream(type: AggregateType, eventType: (name: String, revision: Int) -> Class<*>?): EventStream =
    EventStream.of(
        ref = type.ref(text(EventStreamFields.TENANT_ID), text(EventStreamFields.AGGREGATE_ID)),
        version = int(EventStreamFields.VERSION),
        commitTime = long(EventStreamFields.COMMIT_TIME),
        commandId = text(EventStreamFields.COMMAND_ID),
        requestId = text(EventStreamFields.REQUEST_ID),
        commandType = text(EventStreamFields.COMMAND_TYPE),
        scope = scope(EventStreamFields.OWNER_ID, EventStreamFields.SPACE_ID),
        operator = operator(EventStreamFields.OPERATOR),
        events = events().map { event ->
            val name = event.text(EventFields.NAME)
            val revision = event.int(EventFields.REVISION)
            val bodyType = eventType(name, revision) ?: ObjectNode::class.java
            val stored = event.get(EventFields.BODY)
            val maskedWhole = stored != null && (stored.isNull || commandMaskedWhole(bodyType, stored))
            CommittedEvent.of(
                name = name,
                revision = revision,
                body = if (maskedWhole) {
                    WowJson.mapper.nullNode()
                } else {
                    decode(event.present(EventFields.BODY), bodyType)
                },
            )
        },
    )

/** Whether [body], read into [bodyType], is a schedule's whose class cannot hold its command, masked whole. */
private fun commandMaskedWhole(bodyType: Class<*>, body: JsonNode): Boolean =
    bodyType == ScheduleSet::class.java && body.get(SCHEDULED_COMMAND)?.isNull == true

private const val SCHEDULED_COMMAND = "command"

/** What names a schedule's rule in a refusal: its key is the domain's text, which no message quotes. */
private const val SCHEDULE_RULE = "${SnapshotFields.SCHEDULES}.<key>"

/** This record's [field]; null when it is absent or JSON null. */
private fun ObjectNode.held(field: String): JsonNode? = get(field)?.takeUnless { it.isNull }

private fun ObjectNode.present(field: String): JsonNode = held(field)
    ?: throw IllegalStateException("A typed row needs the field $field: query it through dynamic().")

private fun ObjectNode.text(field: String): String = stringOf(field, present(field))

private fun ObjectNode.optionalText(field: String): String? = held(field)?.let { stringOf(field, it) }

private fun ObjectNode.int(field: String): Int =
    StrictReads.intOf(present(field)) { kind -> refuse(field, "int", kind) }

private fun ObjectNode.long(field: String): Long =
    StrictReads.longOf(present(field)) { kind -> refuse(field, "long", kind) }

private fun ObjectNode.scope(owner: String, space: String): Scope = Scope(optionalText(owner), optionalText(space))

/** The events of this record, each an object; one that is not is refused by its place, `events[0]`. */
private fun ObjectNode.events(): List<ObjectNode> {
    val field = EventStreamFields.EVENTS
    val events = StrictReads.arrayOf(present(field)) { kind -> refuse(field, "array", kind) }
    return events.mapIndexed { at, event -> objectOf("$field[$at]", event) }
}

private fun ObjectNode.schedules(): Map<String, ScheduleRule> {
    val rules = held(SnapshotFields.SCHEDULES) ?: return emptyMap()
    return objectOf(SnapshotFields.SCHEDULES, rules).properties().associate { (key, rule) ->
        key to WowJson.mapper.treeToValue(objectOf(SCHEDULE_RULE, rule), ScheduleRule::class.java)
    }
}

private fun ObjectNode.operator(field: String): Operator? {
    val operator = objectOf(field, held(field) ?: return null)
    return Operator.of(
        operator.text(OperatorFields.ID),
        operator.text(OperatorFields.TENANT_ID),
        operator.held(OperatorFields.ACTED_ELSEWHERE)?.let { booleanOf(OperatorFields.ACTED_ELSEWHERE, it) } ?: false,
    )
}

private fun stringOf(field: String, value: JsonNode): String =
    StrictReads.stringOf(value) { kind -> refuse(field, "string", kind) }

private fun booleanOf(field: String, value: JsonNode): Boolean =
    StrictReads.booleanOf(value) { kind -> refuse(field, "boolean", kind) }

private fun objectOf(field: String, value: JsonNode): ObjectNode =
    StrictReads.objectOf(value) { kind -> refuse(field, "object", kind) }

/** Fails for [field], read as [target], that holds a value of [kind] ([StrictReads.kindOf]): it quotes no value. */
private fun refuse(field: String, target: String, kind: String): Nothing =
    throw IllegalArgumentException("A typed row cannot read the field $field as $target, given JSON $kind.")
