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

package me.ahoo.wow.elasticsearch.snapshot

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.ElasticsearchAccessPresence
import me.ahoo.wow.elasticsearch.ElasticsearchOperators
import me.ahoo.wow.elasticsearch.UnknownStoredValues
import me.ahoo.wow.elasticsearch.renamePath
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveDecision
import me.ahoo.wow.spi.snapshot.SnapshotTag
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.InvalidTypeIdException
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * The snapshot document of the Elasticsearch snapshot index: each field of the snapshot record under its stored
 * `snake_case` name ([PHYSICAL]), at the top level: the state as the object `state`, the access attributes as an
 * object of them, the operators as `{id, tenant_id, acted_elsewhere}` or null, the schedules as an array of
 * `{key, rule}` in the snapshot's order, a rule as Wow's JSON `{type, ...}`; beside them the store's own fields, which
 * no record shows: the state's schema fingerprint, its state revision and, when it is marked stale, the version it was
 * marked at.
 *
 * The state is written and read as Wow's JSON: its numbers keep their exact value and form, since Elasticsearch keeps
 * the `_source` it was given.
 */
internal object ElasticsearchSnapshotDocuments {
    const val TENANT_ID = "tenant_id"
    const val AGGREGATE_ID = "aggregate_id"
    const val VERSION = "version"
    const val OWNER_ID = "owner_id"
    const val SPACE_ID = "space_id"
    const val DELETED = "deleted"
    const val ACCESS = "access"
    const val FIRST_EVENT_TIME = "first_event_time"
    const val LAST_EVENT_TIME = "last_event_time"
    const val OPERATOR = "operator"
    const val FIRST_OPERATOR = "first_operator"
    const val SCHEDULES = "schedules"
    const val STATE = "state"
    const val SCHEMA_FINGERPRINT = "schema_fingerprint"
    const val STATE_REVISION = "state_revision"
    const val CLAIM_EPOCH = "claim_epoch"
    const val STALE_VERSION = "stale_version"

    /** What an entry of [SCHEDULES] holds: the schedule's key, and its rule. */
    const val SCHEDULE_KEY = "key"
    const val SCHEDULE_RULE = "rule"

    /** The stored name of each top-level field of a snapshot record, in the record's order (`SnapshotRecord.toQueryRecord()`). */
    val PHYSICAL: Map<String, String> = linkedMapOf(
        SnapshotFields.TENANT_ID to TENANT_ID,
        SnapshotFields.AGGREGATE_ID to AGGREGATE_ID,
        SnapshotFields.VERSION to VERSION,
        SnapshotFields.OWNER_ID to OWNER_ID,
        SnapshotFields.SPACE_ID to SPACE_ID,
        SnapshotFields.DELETED to DELETED,
        SnapshotFields.ACCESS to ACCESS,
        SnapshotFields.FIRST_EVENT_TIME to FIRST_EVENT_TIME,
        SnapshotFields.LAST_EVENT_TIME to LAST_EVENT_TIME,
        SnapshotFields.OPERATOR to OPERATOR,
        SnapshotFields.FIRST_OPERATOR to FIRST_OPERATOR,
        SnapshotFields.SCHEDULES to SCHEDULES,
        SnapshotFields.STATE to STATE,
    )

    /** The record field of each stored top-level field. */
    val LOGICAL: Map<String, String> = PHYSICAL.entries.associate { (logical, physical) -> physical to logical }

    private val LOGICAL_OPERATORS: Set<String> = setOf(SnapshotFields.OPERATOR, SnapshotFields.FIRST_OPERATOR)
    private val PHYSICAL_OPERATORS: Set<String> = setOf(OPERATOR, FIRST_OPERATOR)

    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    private val reader = WowJson.readerBuilder().build()

    /** The schedule values of a later version this JVM's Elasticsearch snapshot stores read, each warned of once. */
    internal val unknown = UnknownStoredValues("the snapshots")

    /** [path], a logical path of the snapshot model, where the document stores it. */
    fun physical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, PHYSICAL, LOGICAL_OPERATORS, ElasticsearchOperators.PHYSICAL)

    /** [path], a path of the document, as the logical path it stores. */
    fun logical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, LOGICAL, PHYSICAL_OPERATORS, ElasticsearchOperators.LOGICAL)

    /**
     * The document a write of [snapshot] leaves in place of [stored], or as a new one: a stale mark of a version above
     * [snapshot]'s stays, else an incomplete snapshot ([SnapshotRecord.incomplete]) is marked stale at its own version,
     * and a complete one is not marked.
     */
    fun written(snapshot: SnapshotRecord, stored: ObjectNode? = null): ObjectNode = document(
        snapshot,
        SnapshotSaveDecision.staleAfterWrite(stored?.let(::staleVersionOf), snapshot),
    )

    /** The document of [snapshot], marked stale at [staleVersion] when it is given. */
    fun document(snapshot: SnapshotRecord, staleVersion: Int? = null): ObjectNode = nodes.objectNode().apply {
        put(TENANT_ID, snapshot.ref.tenantId)
        put(AGGREGATE_ID, snapshot.ref.id)
        put(VERSION, snapshot.version)
        put(OWNER_ID, snapshot.scope.ownerId)
        put(SPACE_ID, snapshot.scope.spaceId)
        put(DELETED, snapshot.deleted)
        set(ACCESS, AccessValues.json(snapshot.access))
        set(ElasticsearchAccessPresence.FIELD, ElasticsearchAccessPresence.json(snapshot.access))
        set(ElasticsearchAccessPresence.NULL_FIELD, ElasticsearchAccessPresence.nullsJson(snapshot.access))
        put(FIRST_EVENT_TIME, snapshot.firstEventTime)
        put(LAST_EVENT_TIME, snapshot.lastEventTime)
        set(OPERATOR, ElasticsearchOperators.document(snapshot.operator))
        set(FIRST_OPERATOR, ElasticsearchOperators.document(snapshot.firstOperator))
        set(
            SCHEDULES,
            nodes.arrayNode().also { entries ->
                snapshot.schedules.forEach { (key, rule) ->
                    entries.addObject()
                        .put(SCHEDULE_KEY, key)
                        .set(SCHEDULE_RULE, WowJson.mapper.valueToTree<JsonNode>(rule))
                }
            },
        )
        set(STATE, WowJson.mapper.readTree(snapshot.state))
        put(SCHEMA_FINGERPRINT, snapshot.schemaFingerprint)
        put(STATE_REVISION, snapshot.stateRevision)
        put(CLAIM_EPOCH, snapshot.epoch)
        staleVersion?.let { put(STALE_VERSION, it) }
    }

    /**
     * The snapshot of [type] that [document] holds, or null when this version of Wow cannot read its schedules (a later
     * version's rule or misfire, or a layout other than this one's): warned of once per value without quoting raw rule
     * text, and skipped whole so the caller replays from the log instead of poisoning a batch or overwriting the
     * schedule.
     */
    fun snapshot(type: AggregateType, document: ObjectNode): SnapshotRecord? {
        val schedules = schedulesOf(document) ?: return null
        return snapshotOf(type, document, schedules)
    }

    /**
     * The snapshot of [type] that [document] holds for [ElasticsearchSnapshotStore.newest]: tolerates unreadable
     * schedules from a later version of Wow (defaulting them to empty) so a restored log is still caught against
     * `ref`, `version`, `lastEventTime`, `scope` and `operator` (#10329).
     */
    fun newestSnapshot(type: AggregateType, document: ObjectNode): SnapshotRecord =
        snapshotOf(type, document, schedulesOf(document).orEmpty())

    private fun snapshotOf(
        type: AggregateType,
        document: ObjectNode,
        schedules: Map<String, ScheduleRule>,
    ): SnapshotRecord = SnapshotRecord(
        ref = type.ref(document.path(TENANT_ID).stringValue(), document.path(AGGREGATE_ID).stringValue()),
        version = document.path(VERSION).intValue(),
        schemaFingerprint = document.path(SCHEMA_FINGERPRINT).stringValue(),
        state = WowJson.mapper.writeValueAsString(document.path(STATE)),
        scope = Scope(document.textOrNull(OWNER_ID), document.textOrNull(SPACE_ID)),
        deleted = document.path(DELETED).booleanValue(),
        firstEventTime = document.path(FIRST_EVENT_TIME).longValue(),
        lastEventTime = document.path(LAST_EVENT_TIME).longValue(),
        // A document that holds no access attributes reads as one with none.
        access = AccessValues.of(document.get(ACCESS)).orEmpty(),
        operator = ElasticsearchOperators.of(document.path(OPERATOR)),
        firstOperator = ElasticsearchOperators.of(document.path(FIRST_OPERATOR)),
        schedules = schedules,
        stateRevision = stateRevisionOf(document),
        epoch = claimEpochOf(document),
        staleVersion = staleVersionOf(document),
    )

    /**
     * The rules [document]'s schedules hold by their keys, in the stored order; null, and warned of, when they cannot be
     * read. A document without the field holds none. One whose field is not an array (the object of rules by key a
     * release candidate stored) is unreadable, never empty: read as empty, its schedules would be gone at the next save.
     */
    private fun schedulesOf(document: ObjectNode): Map<String, ScheduleRule>? {
        val entries = document.get(SCHEDULES) ?: return emptyMap()
        if (!entries.isArray) return unreadable(SCHEDULES, "${entries.nodeType}, not an array")
        val rules = LinkedHashMap<String, ScheduleRule>()
        for (entry in entries) {
            val key = entry.path(SCHEDULE_KEY)
            if (!key.isString) return unreadable("$SCHEDULES.$SCHEDULE_KEY", "${key.nodeType}, not a string")
            val rule = entry.path(SCHEDULE_RULE)
            if (!rule.isObject) return unreadable("$SCHEDULES.$SCHEDULE_RULE", "${rule.nodeType}, not an object")
            rules[key.stringValue()] = try {
                // The rule alone, so that a failure's path names the rule's field and not the entry it is in.
                reader.treeToValue(rule, ScheduleRule::class.java)
            } catch (failure: JacksonException) {
                val (field, value) = unreadableSchedule(failure)
                return unreadable(field, value)
            }
        }
        return rules
    }

    /** Warns that [field] of the schedules holds [value], which this version cannot read; always null. */
    private fun unreadable(field: String, value: String): Nothing? {
        unknown.warn(field, value)
        return null
    }

    /**
     * The field and value of a stored snapshot's schedules that [failure] says this version cannot read, for WARN logs
     * without quoting raw rule text: a later version's rule type (`schedules.type`), an unknown enumeration value
     * (`schedules.misfire`), or the exception's simple name.
     */
    fun unreadableSchedule(failure: JacksonException): Pair<String, String> = when (failure) {
        is InvalidTypeIdException -> "$SCHEDULES.type" to failure.typeId.toString()
        is InvalidFormatException -> {
            val path = failure.path.joinToString(".") { it.propertyName ?: "${it.index}" }
            val field = if (path.isEmpty()) SCHEDULES else "$SCHEDULES.$path"
            val value = if (failure.targetType?.isEnum == true) "${failure.value}" else failure.javaClass.simpleName
            field to value
        }
        else -> SCHEDULES to failure.javaClass.simpleName
    }

    /** The version of the snapshot [document] holds. */
    fun versionOf(document: ObjectNode): Int = document.path(VERSION).intValue()

    /** The state revision of the snapshot [document] holds, which every snapshot document of the format names. */
    fun stateRevisionOf(document: ObjectNode): Int =
        checkNotNull(document.get(STATE_REVISION)?.takeIf { it.isNumber }) {
            "A snapshot document names its $STATE_REVISION; this one does not: ${document.path(AGGREGATE_ID)}."
        }.intValue()

    /** The claim epoch of the snapshot [document] holds, which every snapshot document of the format names. */
    fun claimEpochOf(document: ObjectNode): Int =
        checkNotNull(document.get(CLAIM_EPOCH)?.takeIf { it.isNumber }) {
            "A snapshot document names its $CLAIM_EPOCH; this one does not: ${document.path(AGGREGATE_ID)}."
        }.intValue()

    /** The version [document] is marked stale at, or null when it is not marked. */
    fun staleVersionOf(document: ObjectNode): Int? = document.path(STALE_VERSION).takeIf { it.isNumber }?.intValue()

    /** The compare-and-set tag of the snapshot [document] holds. */
    fun tagOf(document: ObjectNode): SnapshotTag = SnapshotTag(
        version = versionOf(document),
        epoch = claimEpochOf(document),
        schemaFingerprint = document.path(SCHEMA_FINGERPRINT).stringValue(),
        staleVersion = staleVersionOf(document),
    )

    /**
     * The snapshot record [document] holds, the shape of `SnapshotRecord.toQueryRecord()`: each record field the
     * document holds, in the record's order, without the store's own fields, the schedules as the object of each rule by
     * its key. A field a source filter left out is absent.
     */
    fun record(document: ObjectNode): ObjectNode = nodes.objectNode().apply {
        PHYSICAL.forEach { (logical, physical) ->
            val value = document.get(physical) ?: return@forEach
            when (logical) {
                SnapshotFields.OPERATOR, SnapshotFields.FIRST_OPERATOR ->
                    set(logical, ElasticsearchOperators.record(value))
                SnapshotFields.SCHEDULES -> set(logical, schedulesRecord(value))
                else -> set(logical, value)
            }
        }
    }

    /** The rules of [stored], the array of `{key, rule}`, as the object of each by its key, in the stored order. */
    private fun schedulesRecord(stored: JsonNode): JsonNode =
        if (stored.isArray) {
            nodes.objectNode().also { rules ->
                stored.forEach { rules.set(it.path(SCHEDULE_KEY).stringValue(), it.path(SCHEDULE_RULE)) }
            }
        } else {
            stored
        }

    private fun ObjectNode.textOrNull(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()
}
