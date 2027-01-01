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

import me.ahoo.wow.api.aggregate.AggregateIdLimits.utf8Length
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * Converts a 9.x stream into the V10 stream the import appends (step 2):
 *
 * - **Identity.** The ref is the mapped aggregate type with the 9.x tenant and aggregate id; the version, command id,
 *   request id (the command id when 9.x recorded none) and commit time (the 9.x `createTime`) are kept. The 9.x stream
 *   id has no V10 field.
 * - **Append.** The [EventStreamRecord.appendId] is derived from the stream's 9.x identity alone ([appendIdOf]), so a
 *   run started again, a second conversion for a check and a rewritten request id ([InstanceAppends]) all name one
 *   append, and a snapshot of an import goes with the log of the next one of the same store.
 * - **Scope.** The 9.x owner and space, blank read as none, narrowed by the V10 aggregate's ownership
 *   (a `TENANT` aggregate records no owner). A stream that transfers the owner or the space carries the new one, as V10
 *   records the scope after the commit: by the lifecycle transfers it writes, mapped or composed
 *   ([EventMapping.lifecycle]), so a state rebuilt from the events has the scope the stream records.
 * - **Operator.** The 9.x `command_operator` header ([NineXOperators]).
 * - **Causation.** The correlation id is the 9.x `trace_id` (the chain's root command), the command id when it has
 *   none. A root command's stream is caused by its command, as V10 records it; a derived command's stream records only
 *   the chain's root in 9.x, so its causation id is the root too.
 * - **Command type.** The mapped V10 name of the 9.x `upstream_name`.
 * - **Headers.** Only those the map lists, renamed; framework headers and wait plans are dropped. The stream's commit
 *   time is the 9.x `createTime`, when it occurred, and the time it is written is the import's ([clock]), kept as
 *   `wow.commit.written-at` ([EventStreamRecord.WRITTEN_AT]) when the two differ, as V10 keeps it for any commit whose
 *   time is earlier than its writing: a timer the stream sets, a subscription's start at an instant and the lag
 *   count from when it was written.
 * - **Events.** Each event by its mapping: renamed to its full V10 name at the mapped revision, its top-level fields
 *   renamed as listed, its payload otherwise as stored (numbers exact); a retired event is written as stored under
 *   its retired name, which the V10 aggregate skips when it loads; a dropped event is left out. A mapping's
 *   [lifecycle][EventMapping.lifecycle] event follows its event, its payload the listed 9.x fields renamed; a 9.x
 *   payload without one fails the stream, naming the event's position.
 *
 * - **Tags.** A stream's tags reach V10 as the map says, or the stream fails as the check fails the store
 *   ([tagsProblem]): the tail checks only the map's targets ([MappingCheck.mapProblems]), so a key 9.x began to write since is never dropped unsaid.
 *
 * - **Texts.** Kept as they are. A stream with one the target does not keep, or cannot index ([MigrationPlan.keepsNul]),
 *   or whose owner or space is longer than V10 takes in any store ([AccessValues.MAX_VALUE_BYTES]), fails, naming each:
 *   the log would refuse it half-way through the import, or V10 its instance's snapshot and next command after it.
 *   [DecodeCheck] lists such streams before it starts.
 *
 * Every failure is a [MigrationException] naming the stream: the mapping check passed, so one means the store changed
 * since, or a stream is malformed. A stream of an aggregate id V10 refuses ([RefusedIds]) fails too, naming the entry
 * that excludes it.
 */
internal class StreamConverter(
    private val plan: MigrationPlan,
    private val onDroppedHeader: (String, String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The headers the map lists, renamed, and when the stream is written ([clock]) when that is after it occurred. */
    private fun headersOf(aggregate: AggregatePlan, stream: NineXStream): Map<String, String> {
        val mapped = aggregate.headers.mapNotNull { (from, to) -> stream.header[from]?.let { to to it } }.toMap()
        val writtenAt = clock()
        return if (writtenAt == stream.createTime) mapped else mapped + (EventStreamRecord.WRITTEN_AT to "$writtenAt")
    }

    /** The append the import writes [stream] by: a name-based UUID of its 9.x aggregate, instance, version and id. */
    private fun appendIdOf(stream: NineXStream): String = DerivedIds.uuidOf(
        DerivedIds.encoded(
            "migrate-append",
            stream.aggregate.context,
            stream.aggregate.name,
            stream.aggregateId.tenantId,
            stream.aggregateId.id,
            stream.version.toString(),
            stream.id,
        ),
    )

    /** The V10 stream the import appends for [stream]. */
    fun convert(stream: NineXStream): EventStreamRecord = converted(stream).first

    /**
     * [convert]'s stream, and the events of [stream], each with the V10 records it holds of it: none for an event the
     * map drops, and the mapped event then its lifecycle event for one composed with it.
     */
    fun converted(stream: NineXStream): Pair<EventStreamRecord, List<Pair<NineXEvent, List<EventRecord>>>> {
        val aggregate = plan.of(stream.aggregate)
        val subject = subjectOf(stream)
        val ref = refOf(stream)
        refuseTenant(aggregate, stream, subject)
        val commandType = aggregate.commandTypeOf(stream.commandName)
            ?: throw MigrationException("$subject: the 9.x command ${stream.commandName} has no mapping.")
        val converted = eventsOf(aggregate, stream, subject)
        val events = converted.flatMap { it.second }
        if (events.isEmpty()) {
            // The mapping check counts such streams and fails before the import.
            throw MigrationException(
                "$subject: every event of the stream is dropped, so its version would be empty; map them with " +
                    "retire to a name in the aggregate's retiredEvents instead.",
            )
        }
        val tenantId = stream.aggregateId.tenantId
        val recorded = aggregate.ownership.scopeOf(scopeOf(stream, events))
        val scope = aggregate.importedScope(stream.aggregateId.id, recorded)
        refuseOwner(aggregate, stream, scope, subject)
        val filled = mapOf(FILLED_OWNER_HEADER to MissingOwner.AGGREGATE_ID.wire).takeIf { aggregate.fills(recorded) }
        val correlationId = stream.header[NineXHeaders.TRACE_ID]?.takeIf { it.isNotBlank() } ?: stream.commandId
        val record = EventStreamRecord(
            ref = ref,
            version = stream.version,
            commandId = stream.commandId,
            requestId = stream.requestId.ifBlank { stream.commandId },
            commandType = commandType,
            commitTime = stream.createTime,
            events = events,
            scope = scope,
            causation = Causation(correlationId, correlationId),
            headers = headersOf(aggregate, stream) + filled.orEmpty(),
            operator = NineXOperators.operatorOf(stream.header, tenantId),
            appendId = appendIdOf(stream),
        )
        if (!plan.keepsNul) refuseNul(stream, record, converted, subject)
        refuseLong(aggregate, stream, record, converted, subject)
        stream.header.keys.filterNot { it in aggregate.headers || NineXHeaders.isFramework(it) }
            .sorted()
            .forEach { onDroppedHeader(subject, it) }
        return record to converted
    }

    /**
     * Fails [stream], which [subject] names, when its [record] holds U+0000 where PostgreSQL's log has a `text` or a
     * `jsonb` column: in a payload of its [converted] events, or in a field of its own; its id too, which the import
     * writes into a request id another instance holds ([InstanceAppends]). Each is named by where the 9.x stream holds
     * it, a header by its name of today ([NineXHeaders.canonical]), and never by its value. The headers the map keeps
     * are written as JSON text, which holds the escape.
     */
    private fun refuseNul(
        stream: NineXStream,
        record: EventStreamRecord,
        converted: List<Pair<NineXEvent, List<EventRecord>>>,
        subject: String,
    ) {
        val fields = listOf(
            "_id" to stream.id,
            "commandId" to stream.commandId,
            "requestId" to stream.requestId,
            // Not one an ownership leaves out, or a transfer among the events replaces.
            "ownerId" to stream.ownerId.takeIf { it == record.scope.ownerId },
            "spaceId" to stream.spaceId.takeIf { it == record.scope.spaceId },
            "header.${NineXHeaders.TRACE_ID}" to stream.header[NineXHeaders.TRACE_ID],
            "header.${NineXOperators.HEADER}" to stream.header[NineXOperators.HEADER],
        ).filter { (_, text) -> text != null && NineXBson.NUL in text }.map { it.first }
        val payloads = converted.flatMapIndexed { position, (event, records) ->
            if (records.none { NineXBson.holdsNul(it.body) }) {
                emptyList()
            } else {
                NineXBson.textsHoldingNul(event.body)
                    .map { path -> "event $position (${event.name}) ${RefusedIds.shown(path)}" }
            }
        }
        if (fields.isNotEmpty() || payloads.isNotEmpty()) {
            throw MigrationException(
                "$subject: PostgreSQL keeps no text holding \\u0000, and this stream's holds it in " +
                    "${(fields + payloads).joinToString()}; $MEND_TEXT or exclude it with ${exclusionOf(stream)}.",
            )
        }
    }

    /**
     * Fails [stream], which [subject] names, when the owner or the space V10 records of it is longer than
     * [AccessValues.MAX_VALUE_BYTES], which V10 takes in no store, or, for PostgreSQL ([MigrationPlan.keepsNul]), when
     * its [record] fills a row of an index of the log or snapshots past [MAX_INDEXED]. Each such index leads with the
     * tenant, then holds one more of its ids: the request id with the stream's id, as [InstanceAppends] writes it when
     * another instance holds it (the counter it may add fits in the room [MAX_INDEXED] leaves), and the owner and the
     * space. The fields are named with their lengths, and never with their values. PostgreSQL compresses a long text
     * first, by what it holds, so a row that would have fitted is refused too.
     */
    private fun refuseLong(
        aggregate: AggregatePlan,
        stream: NineXStream,
        record: EventStreamRecord,
        converted: List<Pair<NineXEvent, List<EventRecord>>>,
        subject: String,
    ) {
        val ownerField = scopeField(aggregate, converted, Lifecycle.OWNER_TRANSFERRED, "ownerId")
        val spaceField = scopeField(aggregate, converted, Lifecycle.SPACE_TRANSFERRED, "spaceId")
        val scope = listOf(ownerField to record.scope.ownerId.orEmpty(), spaceField to record.scope.spaceId.orEmpty())
        val overlong = scope.filter { (_, text) -> utf8Length(text) > AccessValues.MAX_VALUE_BYTES }
        if (plan.keepsNul) {
            if (overlong.isEmpty()) return
            throw MigrationException(
                "$subject: V10 takes no owner or space longer than ${AccessValues.MAX_VALUE_BYTES} bytes in any " +
                    "store, and this stream's are longer: ${sized(overlong)}; $MEND_TEXT or exclude it with " +
                    "${exclusionOf(stream)}.",
            )
        }
        val tenant = "tenantId" to record.ref.tenantId
        val request = if (stream.requestId.isBlank()) "commandId" else "requestId"
        val rows = listOf(
            listOf(tenant, "aggregateId" to record.ref.id),
            listOf(tenant, request to record.requestId, "_id" to stream.id),
        ) + scope.map { listOf(tenant, it) }
        val long = rows.filter { row -> row.sumOf { (_, text) -> utf8Length(text) } > MAX_INDEXED }.flatten() + overlong
        if (long.isNotEmpty()) {
            throw MigrationException(
                "$subject: PostgreSQL's indexes take no row longer than $INDEX_ROW bytes, so a stream's texts in one " +
                    "are at most $MAX_INDEXED bytes together, an owner or a space ${AccessValues.MAX_VALUE_BYTES} " +
                    "alone, and this one's are longer: ${sized(long.distinct())}; $MEND_TEXT or exclude it with " +
                    "${exclusionOf(stream)}.",
            )
        }
    }

    /** Each of [fields] with its length in bytes, and never its value. */
    private fun sized(fields: List<Pair<String, String>>): String =
        fields.joinToString { (field, text) -> "$field (${utf8Length(text)} bytes)" }

    /**
     * Where [v10Field] of the stream's final scope came from: the stream's own field, or the 9.x event and payload
     * field whose [lifecycle] transfer last set it, named as [refuseNul] names event fields.
     */
    private fun scopeField(
        aggregate: AggregatePlan,
        converted: List<Pair<NineXEvent, List<EventRecord>>>,
        lifecycle: String,
        v10Field: String,
    ): String {
        var source = v10Field
        converted.forEachIndexed { position, (event, records) ->
            val mapping = aggregate.eventOf(event.name, event.revision)
            records.forEachIndexed { index, record ->
                if (record.name == lifecycle && field(record, v10Field) != null) {
                    val fields = if (index == 1) mapping?.lifecycle?.fields else mapping?.fields
                    val nineXField = fields?.entries?.firstOrNull { it.value == v10Field }?.key ?: v10Field
                    source = "event $position (${event.name}) ${RefusedIds.shown(nineXField)}"
                }
            }
        }
        return source
    }

    /**
     * Fails [stream], which [subject] names, when it records [scope] but [aggregate]'s id is its owner's and V10
     * records another one ([AggregatePlan.ownedAsRecorded]): its owner could not reach it. The mapping check lists such
     * streams and fails before the import.
     */
    private fun refuseOwner(aggregate: AggregatePlan, stream: NineXStream, scope: Scope, subject: String) {
        if (aggregate.ownedAsRecorded(stream.aggregateId.id, scope)) {
            return
        }
        val fill = if (scope.ownerId == null) MISSING_OWNER_WAY else ""
        throw MigrationException(
            "$subject: ${aggregate.target}'s id is its owner's, but the stream records ${ownerText(scope.ownerId)}; " +
                "set its ownerId to its aggregate id in the 9.x store,$fill or exclude it with ${exclusionOf(stream)}.",
        )
    }

    /**
     * Fails [stream], which [subject] names, when [aggregate]'s V10 type is fixed to another tenant than the stream's
     * ([AggregatePlan.fixedTenant]): V10 would serve it to no caller. The mapping check lists such instances and fails
     * before the import.
     */
    private fun refuseTenant(aggregate: AggregatePlan, stream: NineXStream, subject: String) {
        val fixed = aggregate.fixedTenant ?: return
        if (stream.aggregateId.tenantId == fixed) {
            return
        }
        throw MigrationException(
            "$subject: the tenant of ${aggregate.target} is fixed to ${RefusedIds.quoted(fixed)} (tenants), but the " +
                "stream is in ${RefusedIds.quoted(stream.aggregateId.tenantId)}, where V10 serves it to no caller; fix " +
                "the tenant to the one it is in, in the host and in tenants, or exclude it with ${exclusionOf(stream)}.",
        )
    }

    /**
     * The V10 aggregate of [stream], which every read and write of it names: fails, naming the entry that excludes it,
     * when V10 refuses its aggregate id or its blank tenant, or the target does not keep its tenant's text.
     */
    fun refOf(stream: NineXStream): AggregateRef {
        val (id, tenantId) = stream.aggregateId
        val reason = RefusedIds.reasonOf(id)?.let { "V10 refuses its aggregate id ($it);" }
            ?: "it records no tenant, which V10 refuses;".takeIf { tenantId.isBlank() }
            ?: "its tenantId holds \\u0000, which PostgreSQL keeps in no text; $MEND_TEXT or"
                .takeIf { !plan.keepsNul && NineXBson.NUL in tenantId }
            ?: return plan.of(stream.aggregate).target.ref(tenantId, id)
        throw MigrationException("${subjectOf(stream)}: $reason exclude it with ${exclusionOf(stream)}.")
    }

    /** The entry of the map's `excluded` that leaves [stream]'s instance out, for a person to copy. */
    private fun exclusionOf(stream: NineXStream): String =
        "{\"aggregate\": \"${stream.aggregate}\", \"stream\": " +
            "${RefusedIds.quoted(RefusedIds.nameOf(stream.aggregateId.id))}, \"reason\": \"…\"}"

    /** [stream] as a message names it, its ids shown safely ([RefusedIds.shown]). */
    fun subjectOf(stream: NineXStream): String =
        RefusedIds.shown("9.x stream ${stream.id} (${stream.aggregate}/${stream.aggregateId} v${stream.version})")

    private fun eventsOf(
        aggregate: AggregatePlan,
        stream: NineXStream,
        subject: String,
    ): List<Pair<NineXEvent, List<EventRecord>>> =
        stream.events.mapIndexed { position, event ->
            val mapping = aggregate.eventOf(event.name, event.revision)
                ?: throw MigrationException("$subject: the 9.x event ${event.name}@${event.revision} has no mapping.")
            val at = "$subject, event $position"
            tagsProblem(aggregate, event, mapping)?.let { throw MigrationException("$at (${event.name}): $it.") }
            val to = mapping.to ?: return@mapIndexed event to emptyList()
            requireLifecycleFields(to, mapping, event, at)
            val payload = if (mapping.tags) tagged(event, mapping, aggregate, at) else payload(event, mapping, at)
            event to listOfNotNull(
                EventRecord(aggregate.fullName(to), mapping.toRevision, payload),
                mapping.lifecycle?.let { lifecycle -> lifecycleOf(lifecycle, event, "$subject, event $position") },
            )
        }

    /**
     * Refuses [event] mapped straight to the lifecycle event [to] when a 9.x field [mapping] renames to a field the
     * lifecycle event reads is missing or null in its payload, as a composed one is refused ([lifecycleOf]): V10 could
     * not read it (#10033).
     */
    private fun requireLifecycleFields(to: String, mapping: EventMapping, event: NineXEvent, at: String) {
        LifecycleMapping.REQUIRED[to].orEmpty().forEach { field ->
            val from = mapping.fields.entries.first { it.value == field }.key
            lifecycleField(event, from) { "$at (${event.name}): its payload $it, which $to takes as $field." }
        }
    }

    /**
     * The value of [event]'s field [from], refused with [message] when it is missing or a JSON null: Jackson answers a
     * `NullNode` for `"from": null`, which no lifecycle event can read. [message] takes what is wrong with the field.
     */
    private inline fun lifecycleField(event: NineXEvent, from: String, message: (String) -> String): JsonNode {
        val value = event.body.get(from) ?: throw MigrationException(message("has no $from"))
        if (value.isNull) throw MigrationException(message("holds null as $from"))
        return value
    }

    /**
     * The [lifecycle] event composed with [event]: its payload the listed fields of [event]'s, renamed, each refused
     * when it is missing or null.
     */
    private fun lifecycleOf(lifecycle: LifecycleMapping, event: NineXEvent, at: String): EventRecord {
        val payload = WowJson.mapper.createObjectNode()
        lifecycle.fields.forEach { (from, to) ->
            val value = lifecycleField(event, from) {
                "$at (${event.name}): its payload $it, which the lifecycle event ${lifecycle.to} takes as $to."
            }
            payload.set(to, value)
        }
        return EventRecord(lifecycle.to, 1, WowJson.mapper.writeValueAsString(payload))
    }

    /**
     * The payload of 9.x's tags [event] ([EventMapping.tags]): its fields but `tags`, renamed, and one field per applied
     * tag key of the aggregate, named as its access attribute, holding the key's values as the attribute does
     * ([TagValues]), none when the event holds no such key: 9.x replaced the whole map.
     */
    private fun tagged(event: NineXEvent, mapping: EventMapping, aggregate: AggregatePlan, at: String): String {
        requireObject(event, at, "which its tags are read from")
        val written = aggregate.mapping.tags.filter { it.written }
        val payload = renamed(event, mapping, at, written.associate { it.to!! to it.key })
        val tags = NineXTags.of(event.body.get(TAGS))
        written.forEach { tag ->
            val name = tag.to!!
            val attribute = aggregate.accessOf(name) ?: throw MigrationException(
                "$at (${event.name}): the 9.x tag ${tag.key} maps to $name, which ${aggregate.target} does not declare " +
                    "as an access attribute.",
            )
            val value = try {
                TagValues.nodeOf(attribute, tags?.get(tag.key))
            } catch (failure: TagValueException) {
                throw MigrationException("$at (${event.name}): the 9.x tag ${tag.key} ${failure.message}.")
            }
            payload.set(name, value)
        }
        return WowJson.mapper.writeValueAsString(payload)
    }

    /**
     * Why [event]'s tags, the `tags` object it holds, would be lost unsaid, by the rules the check refuses the store
     * with ([MappingCheck]): a dropped event holding tags while
     * the aggregate writes attributes; a key of an event mapped with `"tags": true`, or of a dropped one, that has no
     * tag mapping, or is mapped as derived, since the conversion writes the applied keys alone, and of a dropped event
     * none; 9.x's tags event mapped without `"tags": true`. Null when none is, or it holds none: another event keeps
     * its `tags` object as a field of its payload, unread.
     */
    private fun tagsProblem(aggregate: AggregatePlan, event: NineXEvent, mapping: EventMapping): String? {
        val tags = event.body.get(TAGS)?.takeIf { it.isObject } ?: return null
        val written = aggregate.mapping.tags.filter { it.written }
        return when {
            mapping.drop && written.isNotEmpty() ->
                "the event writes tags and is dropped, so the attributes ${written.map { it.to }} would be lost: map " +
                    "it to the V10 event that sets them, with \"tags\": true"

            mapping.tags || mapping.drop -> tags.propertyNames().asSequence().firstNotNullOfOrNull {
                keyProblem(aggregate, it)
            }

            event.name == MapDrafter.TAGS_EVENT ->
                "9.x's tags event is mapped without \"tags\": true, so its tags would not reach the V10 attributes"

            else -> null
        }
    }

    /** Why the 9.x tag [key] an event holds would be dropped unsaid; null when the map writes or leaves it out. */
    private fun keyProblem(aggregate: AggregatePlan, key: String): String? {
        val tag = aggregate.mapping.tagOf(key)
        return when {
            tag == null ->
                "the 9.x tag key $key has no tag mapping: map it to the V10 access attribute it becomes, or leave it " +
                    "out with a reason"

            tag.to != null && tag.source == TagSource.DERIVED ->
                "the 9.x tag key $key is mapped as ${TagSource.DERIVED}, but the tags event wrote it: map it as " +
                    "${TagSource.BOTH} or ${TagSource.APPLIED}"

            else -> null
        }
    }

    private fun requireObject(event: NineXEvent, at: String, reason: String) {
        if (event.body is ObjectNode) return
        throw MigrationException(
            "$at (${event.name}): its payload is no JSON object (${event.body.nodeType}), $reason; drop the event in " +
                "the map, correct it in the 9.x store, or exclude the instance.",
        )
    }

    /** [event]'s payload as V10 holds it. MongoDB's log stores an object alone, so any other value is refused for it. */
    private fun payload(event: NineXEvent, mapping: EventMapping, at: String): String {
        if (plan.keepsNul) requireObject(event, at, "and V10's log on MongoDB stores no other")
        if (mapping.fields.isEmpty() || event.body !is ObjectNode) {
            return WowJson.mapper.writeValueAsString(event.body)
        }
        return WowJson.mapper.writeValueAsString(renamed(event, mapping, at))
    }

    /**
     * [event]'s payload fields but the tags, renamed by [mapping]. A rename onto a field the payload also holds fails
     * the stream, naming both, in whatever order the payload holds them: one value would overwrite the other. So does a
     * field that becomes one of the [tagged] attributes (the attribute to the 9.x tag key written as it), which the
     * tags event writes whether it holds the key or not.
     */
    private fun renamed(
        event: NineXEvent,
        mapping: EventMapping,
        at: String,
        tagged: Map<String, String> = emptyMap(),
    ): ObjectNode {
        val renamed = WowJson.mapper.createObjectNode()
        val names = mutableMapOf<String, String>()
        event.body.properties().forEach { (name, value) ->
            if (name == TAGS && mapping.tags) {
                return@forEach
            }
            val to = mapping.fields[name] ?: name
            tagged[to]?.let { key ->
                throw MigrationException(
                    "$at (${event.name}): the 9.x field $name and the 9.x tag $key both become $to, and one would " +
                        "overwrite the other.",
                )
            }
            names.put(to, name)?.let { other ->
                throw MigrationException(
                    "$at (${event.name}): the 9.x fields ${listOf(other, name).sorted().joinToString(" and ")} both " +
                        "become $to, and one would overwrite the other.",
                )
            }
            renamed.set(to, value)
        }
        return renamed
    }

    /** The 9.x scope of [stream], moved by an owner or space transfer among its converted [events]. */
    private fun scopeOf(stream: NineXStream, events: List<EventRecord>): Scope {
        var ownerId = stream.ownerId.ifBlank { null }
        var spaceId = stream.spaceId.ifBlank { null }
        events.forEach { event ->
            when (event.name) {
                Lifecycle.OWNER_TRANSFERRED -> ownerId = field(event, "ownerId") ?: ownerId
                Lifecycle.SPACE_TRANSFERRED -> spaceId = field(event, "spaceId") ?: spaceId
            }
        }
        return Scope(ownerId, spaceId)
    }

    private fun field(event: EventRecord, name: String): String? =
        WowJson.mapper.readTree(event.body).get(name)?.takeIf { it.isString }?.stringValue()?.ifBlank { null }
}

/** What mends a 9.x text the target cannot hold, but for leaving its instance out. */
private const val MEND_TEXT = "correct it in the 9.x store, in the instance's streams and its snapshot,"

/** The most bytes a row of a PostgreSQL index takes, a third of its page: a longer one is `SQLSTATE 54000`. */
private const val INDEX_ROW = 2704

/**
 * The most bytes of a stream's texts, in UTF-8, in one row of an index of PostgreSQL's: [INDEX_ROW] less 104 bytes, room
 * for the row's header, its padding, a version, and the `#<n>` a rewritten request id may end with ([InstanceAppends]).
 * V10's own ids fit: admission takes 256 characters of each, 768 bytes at most.
 */
internal const val MAX_INDEXED = 2600

/** The field of 9.x's tags event that holds the tags: `ResourceTagsApplied.tags`. */
internal const val TAGS = "tags"
