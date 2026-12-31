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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * Converts a V10 stream back into the 9.x stream [StreamConverter] would have read it from, for the rollback export:
 * the map read backwards, for the event types 9.x already had.
 *
 * - **Aggregate.** The 9.x aggregate the map imports into the stream's V10 type; a type no 9.x aggregate maps to, or
 *   that two map to, has no way back.
 * - **Events.** Each event by the mapping whose V10 name and revision are the event's: renamed to the 9.x name at the
 *   9.x revision ([revisionFor]: the mapping's `fromRevision`, else the latest revision of that name the 9.x store
 *   holds, else 9.x's default), its renamed top-level fields given their 9.x names back. Revisions are versions
 *   ([NineXRevisions]): of two mappings that reach the event, the one of the later `fromRevision` takes it. The tags
 *   event's access attributes go back into its `tags`, by their 9.x keys, each value as 9.x stored it, a string; an
 *   attribute without a value as no key ([TagValues.stringsOf]). A lifecycle event that comes right after an event
 *   whose mapping composes it ([EventMapping.lifecycle]) is left out when its payload is exactly what `lifecycle.fields`
 *   builds from that event; any other unmapped lifecycle event, and any event the map reaches at another revision (V10
 *   moved its shape on with `@Upgrade`) or not at all, is a V10-only type: 9.x cannot read it, and the stream has no way
 *   back. Nor has a stream the map would read back as another one: with a field that has no 9.x name (it bears the name
 *   of a 9.x field the map renames, or would go back as the `tags` of the tags event), with an access attribute its
 *   `tags` do not give back as it is, with an event whose 9.x revisions other mappings take, or with one that lacks the
 *   lifecycle event its mapping composes with it.
 * - **Command.** The 9.x name of the stream's command type, by the map; a command the map does not name keeps its V10
 *   name in the `upstream_name` header, which 9.x only records.
 * - **Identity, scope and headers.** The version, command id, request id and commit time are kept; the owner and space
 *   go back to the stream's own fields (blank when none); the correlation id becomes `trace_id`, the command id
 *   `upstream_id`, the operator's id `command_operator`, and the headers the map keeps get their 9.x keys back.
 * - **Ids.** 9.x needs an id per stream and per event, which V10 does not record: the stream id is derived from the
 *   stream's ref and version, the same on every run, and its events are numbered after it.
 */
internal class StreamReverter(
    private val plan: MigrationPlan,
    private val revisionsOf: (NineXAggregate, String) -> List<String>
) {
    private val byTarget: Map<AggregateType, List<AggregatePlan>> = plan.aggregates.values.groupBy { it.target }
    private val headers: Map<String, String> = plan.map.headers.entries.associate { (from, to) -> to to from }

    /** The 9.x aggregate the V10 [type] goes back to; null when no 9.x aggregate maps to it, or several do. */
    fun aggregateOf(type: AggregateType): AggregatePlan? = byTarget[type]?.singleOrNull()

    /**
     * Why [record] cannot go back to 9.x: each V10-only type it holds, by name, and what of its other events would read
     * back as something else, by the names the map gives and never by a value; empty when it can.
     */
    fun problemsOf(record: EventStreamRecord): List<String> {
        val type = record.ref.type
        val candidates = byTarget[type].orEmpty()
        if (candidates.size != 1) {
            return listOf(
                if (candidates.isEmpty()) {
                    "the V10 aggregate $type has no 9.x aggregate in the map"
                } else {
                    "the V10 aggregate $type is mapped from several 9.x aggregates ${candidates.map { it.source }}"
                },
            )
        }
        val events = mappedEventsOf(candidates.single(), record.events)
        val problems = events.flatMap { problemsOf(type, it) }
        // A lifecycle event refused above is the one its event lacks: what is lacking is said only when none is.
        return problems.ifEmpty { events.mapNotNull { uncomposedProblem(type, it) } }.distinct()
    }

    private fun problemsOf(type: AggregateType, mapped: MappedEvent): List<String> {
        val subject = subjectOf(type, mapped.event)
        val reverted = mapped.reverted ?: return listOf("$subject has no 9.x event in the map")
        val decimals = NineXBson.unrepresentableDecimals(reverted.stored).map { (path, reason) ->
            val field = if (path.isEmpty()) "" else " at $path"
            "$subject holds a decimal$field that BSON Decimal128 cannot hold exactly ($reason)"
        }
        val (from, event) = reverted.mapping.from to mapped.event
        val unrevised = "has no 9.x revision of $from that maps back to ${event.name}@${event.revision}"
            .takeIf { reverted.revision == null }
        return (listOfNotNull(unrevised) + reverted.refused).map { "$subject $it" } + decimals
    }

    /** Why [mapped] would read back with a lifecycle event V10 did not commit; null when it would not. */
    private fun uncomposedProblem(type: AggregateType, mapped: MappedEvent): String? {
        val mapping = mapped.reverted?.mapping ?: return null
        val lifecycle = mapping.lifecycle
        if (lifecycle == null || mapped.composed) return null
        return "${subjectOf(type, mapped.event)} has no ${lifecycle.to} right after it, which the map composes with " +
            "its 9.x event ${mapping.from}"
    }

    private fun subjectOf(type: AggregateType, event: EventRecord): String =
        "the V10 event ${event.name}@${event.revision} of $type"

    /** [record] as the 9.x stream it goes back to; a [MigrationException] when [problemsOf] finds a problem. */
    fun revert(record: EventStreamRecord): NineXStream {
        problemsOf(record).firstOrNull()?.let { throw MigrationException("${record.ref} v${record.version}: $it.") }
        val aggregate = checkNotNull(aggregateOf(record.ref.type))
        val id = streamIdOf(record)
        val header = buildMap {
            record.headers.forEach { (name, value) -> headers[name]?.let { put(it, value) } }
            record.causation?.let { put(NineXHeaders.TRACE_ID, it.correlationId) }
            put(NineXHeaders.UPSTREAM_ID, record.commandId)
            put(NineXHeaders.UPSTREAM_NAME, commandOf(aggregate, record.commandType))
            record.operator?.let { put(NineXOperators.HEADER, it.id) }
        }
        return NineXStream(
            id = id,
            aggregate = aggregate.source,
            aggregateId = NineXAggregateId(record.ref.id, record.ref.tenantId),
            ownerId = record.scope.ownerId.orEmpty(),
            spaceId = record.scope.spaceId.orEmpty(),
            commandId = record.commandId,
            requestId = record.requestId,
            version = record.version,
            header = header,
            events = mappedEventsOf(aggregate, record.events).mapIndexed { index, mapped ->
                val reverted = checkNotNull(mapped.reverted)
                NineXEvent(
                    id = "$id-${index + 1}",
                    name = reverted.mapping.from,
                    revision = checkNotNull(reverted.revision),
                    body = reverted.body,
                )
            },
            createTime = record.commitTime,
        )
    }

    /** [events] by their mappings, a lifecycle event composed with the event before it left out. */
    private fun mappedEventsOf(aggregate: AggregatePlan, events: List<EventRecord>): List<MappedEvent> {
        val result = ArrayList<MappedEvent>(events.size)
        var index = 0
        while (index < events.size) {
            val event = events[index]
            val mapping = eventOf(aggregate, event)
            val reverted = if (mapping == null) null else reverted(aggregate, event, mapping)
            val next = events.getOrNull(index + 1)
            val composed = reverted != null && next != null && isComposedLifecycle(reverted, next)
            result += MappedEvent(event, reverted, composed)
            index += if (composed) 2 else 1
        }
        return result
    }

    /**
     * Whether [next] is the exact lifecycle event the mapping of the event before it, [reverted], composes with it: the
     * same system event at revision 1 whose JSON payload equals what `lifecycle.fields` builds from the 9.x payload.
     */
    private fun isComposedLifecycle(reverted: Reverted, next: EventRecord): Boolean {
        val lifecycle = reverted.mapping.lifecycle ?: return false
        if (next.name != lifecycle.to || next.revision != 1) return false
        val expected = expectedLifecycleBody(lifecycle, reverted.body) ?: return false
        return WowJson.mapper.readTree(next.body) == expected
    }

    private fun expectedLifecycleBody(lifecycle: LifecycleMapping, nineXBody: JsonNode): ObjectNode? {
        val expected = WowJson.mapper.createObjectNode()
        if (lifecycle.fields.isEmpty()) return expected
        if (nineXBody !is ObjectNode) return null
        for ((from, to) in lifecycle.fields) {
            val value = nineXBody.get(from) ?: return null
            if (value.isNull) return null
            expected.set(to, value)
        }
        return expected
    }

    private fun eventOf(aggregate: AggregatePlan, event: EventRecord): EventMapping? =
        aggregate.mapping.events.filter { mapping ->
            mapping.to?.let(aggregate::fullName) == event.name && mapping.toRevision == event.revision
        }.maxWithOrNull(LATEST_MAPPING)

    private fun commandOf(aggregate: AggregatePlan, commandType: String): String =
        aggregate.mapping.commands.lastOrNull { aggregate.fullName(it.to) == commandType }?.from ?: commandType

    /**
     * The 9.x revision an event goes back at by [mapping]: its own; for a mapping of any, the latest the 9.x store holds
     * of the name ([NineXRevisions]), 9.x's default when it holds none, but for those a mapping of that exact revision
     * reads ([AggregatePlan.eventOf]); null when none is left.
     */
    private fun revisionFor(aggregate: AggregatePlan, mapping: EventMapping): String? = mapping.fromRevision
        ?: revisionsOf(aggregate.source, mapping.from).ifEmpty { listOf(NineXStream.DEFAULT_REVISION) }
            .filter { aggregate.eventOf(mapping.from, it) == mapping }
            .maxWithOrNull(NineXRevisions)

    /**
     * [event]'s payload as the 9.x one [mapping] converts into it: each field under its 9.x name and, for the tags
     * event, each access attribute it sets in the `tags` it was read from. A field the conversion never writes is
     * refused and left out, in whatever order the payload holds it: one named as a 9.x field the map renames, which
     * would read back under the new name, over the field that has it; and one that would go back as the `tags` of the
     * tags event. So is an attribute the conversion would not read back from those `tags` as it is ([readsBack]). A
     * payload that is no JSON object goes back as stored, but not the tags event's.
     */
    private fun reverted(aggregate: AggregatePlan, event: EventRecord, mapping: EventMapping): Reverted {
        val stored = WowJson.mapper.readTree(event.body)
        val revision = revisionFor(aggregate, mapping)
        if (stored !is ObjectNode) {
            val reason = "has a non-object payload (${stored.nodeType}), which 9.x's tags event does not hold"
            return Reverted(mapping, revision, stored, stored, listOf(reason).filter { mapping.tags })
        }
        val refused = ArrayList<String>()
        val names = mapping.fields.entries.associate { (from, to) -> to to from }
        val keys = aggregate.mapping.tags.filter { mapping.tags && it.written }.associate { it.to!! to it.key }
        val body = WowJson.mapper.createObjectNode()
        val tags = WowJson.mapper.createObjectNode()
        stored.properties().forEach { (name, value) ->
            val key = keys[name]
            val nineXName = names[name] ?: name.takeUnless { it in mapping.fields }
            when {
                key != null -> TagValues.stringsOf(value).takeIf { it.isNotEmpty() }?.let { values ->
                    tags.putArray(key).apply { values.forEach(::add) }
                }

                nineXName == null -> refused.add(
                    "holds the field $name, but 9.x's $name is its field ${mapping.fields[name]} in the map",
                )

                mapping.tags && nineXName == TAGS ->
                    refused.add("holds the field $name, which would go back as 9.x's $TAGS, where the event's tags go")

                else -> body.set(nineXName, value)
            }
        }
        if (mapping.tags) {
            body.set(TAGS, tags)
        }
        keys.filterNot { (name, key) -> readsBack(aggregate, name, NineXTags.of(tags)?.get(key), stored) }
            .mapTo(refused) { (name) ->
                "does not hold the access attribute $name as 9.x's $TAGS would give it back: it lacks it, holds it in " +
                    "another type or too long, or lists a value twice or a null"
            }
        return Reverted(mapping, revision, stored, body, refused)
    }

    /** Whether the conversion ([StreamConverter]) makes [values], a 9.x tag's, the attribute [name] as [stored] has it. */
    private fun readsBack(aggregate: AggregatePlan, name: String, values: List<String>?, stored: ObjectNode): Boolean {
        val attribute = aggregate.accessOf(name) ?: return false
        return try {
            // Read as text, as [stored] was: a number's node says how it was made.
            stored.get(name) == WowJson.mapper.readTree(TagValues.nodeOf(attribute, values).toString())
        } catch (_: TagValueException) {
            false
        }
    }

    /**
     * A V10 payload as [stored], and as the 9.x [body] it goes back as by [mapping] at [revision], null when there is
     * none, without the fields [refused], each by why.
     */
    private class Reverted(
        val mapping: EventMapping,
        val revision: String?,
        val stored: JsonNode,
        val body: JsonNode,
        val refused: List<String>,
    )

    /**
     * A V10 [event] and what it goes back as, null [reverted] when the map names no 9.x event for it; [composed] when
     * the lifecycle event its mapping composes with it follows it.
     */
    private class MappedEvent(val event: EventRecord, val reverted: Reverted?, val composed: Boolean)

    companion object {
        /** Of the mappings that reach one V10 event, the later: one of a given `fromRevision`, then the later of it. */
        private val LATEST_MAPPING: Comparator<EventMapping> = compareBy<EventMapping> { it.fromRevision != null }
            .thenBy(nullsFirst(NineXRevisions)) { it.fromRevision }

        /** The 9.x stream id of [record]: derived from its ref and version, so every run writes the same one. */
        fun streamIdOf(record: EventStreamRecord): String =
            UUID.nameUUIDFromBytes("${record.ref}@${record.version}".toByteArray()).toString().replace("-", "")
    }
}
