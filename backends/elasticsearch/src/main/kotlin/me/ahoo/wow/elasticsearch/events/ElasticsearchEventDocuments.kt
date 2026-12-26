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

package me.ahoo.wow.elasticsearch.events

import me.ahoo.wow.elasticsearch.ElasticsearchAccessPresence
import me.ahoo.wow.elasticsearch.ElasticsearchOperators
import me.ahoo.wow.elasticsearch.renamePath
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * The stream document of the events index: each field of the `events` model under its stored `snake_case` name
 * ([PHYSICAL]), the operator `{id, tenant_id, acted_elsewhere}` or null, each event `{name, revision, body}` as
 * the sink is handed it: its current name and revision, its body as Wow's JSON, whose numbers Elasticsearch keeps exactly
 * in `_source`; the aggregate's access attributes with [ElasticsearchEventIndex.ACCESS_VERSION], the version they are of,
 * which a record holding them names. A document of a stream not stamped has neither, and its record's `access` is
 * null. The position, causation, headers, state and transport of a commit are not part of it.
 */
internal object ElasticsearchEventDocuments {
    const val AGGREGATE_ID = "aggregate_id"
    const val TENANT_ID = "tenant_id"
    const val VERSION = "version"
    const val COMMIT_TIME = "commit_time"
    const val COMMAND_ID = "command_id"
    const val REQUEST_ID = "request_id"
    const val COMMAND_TYPE = "command_type"
    const val OWNER_ID = "owner_id"
    const val SPACE_ID = "space_id"
    const val OPERATOR = "operator"
    const val ACCESS = "access"
    const val EVENTS = "events"

    /** The stored name of each top-level field of a stream record, in the record's order. */
    val PHYSICAL: Map<String, String> = linkedMapOf(
        EventStreamFields.AGGREGATE_ID to AGGREGATE_ID,
        EventStreamFields.TENANT_ID to TENANT_ID,
        EventStreamFields.VERSION to VERSION,
        EventStreamFields.COMMIT_TIME to COMMIT_TIME,
        EventStreamFields.COMMAND_ID to COMMAND_ID,
        EventStreamFields.REQUEST_ID to REQUEST_ID,
        EventStreamFields.COMMAND_TYPE to COMMAND_TYPE,
        EventStreamFields.OWNER_ID to OWNER_ID,
        EventStreamFields.SPACE_ID to SPACE_ID,
        EventStreamFields.OPERATOR to OPERATOR,
        EventStreamFields.ACCESS to ACCESS,
        EventStreamFields.EVENTS to EVENTS,
    )

    /** The record field of each stored top-level field. */
    val LOGICAL: Map<String, String> = PHYSICAL.entries.associate { (logical, physical) -> physical to logical }

    /** The stored fields [stamped] reads. */
    val STAMPED: List<String> = listOf(
        ACCESS,
        ElasticsearchEventIndex.ACCESS_VERSION,
        ElasticsearchEventIndex.ACCESS_AS_OF_EPOCH,
    )

    private val LOGICAL_OPERATORS: Set<String> = setOf(EventStreamFields.OPERATOR)
    private val PHYSICAL_OPERATORS: Set<String> = setOf(OPERATOR)

    private val nodes: JsonNodeFactory = JsonNodeFactory.instance

    /** [path], a logical path of the `events` model, where the document stores it. */
    fun physical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, PHYSICAL, LOGICAL_OPERATORS, ElasticsearchOperators.PHYSICAL)

    /** [path], a path of the document, as the logical path it stores. */
    fun logical(path: QueryPathTemplate): QueryPathTemplate =
        renamePath(path, LOGICAL, PHYSICAL_OPERATORS, ElasticsearchOperators.LOGICAL)

    /** The document of [record]'s stream. */
    fun document(record: StateEventRecord): ObjectNode = nodes.objectNode().apply {
        put(AGGREGATE_ID, record.ref.id)
        put(TENANT_ID, record.ref.tenantId)
        put(VERSION, record.version)
        put(COMMIT_TIME, record.commitTime)
        put(COMMAND_ID, record.commandId)
        put(REQUEST_ID, record.requestId)
        put(COMMAND_TYPE, record.commandType)
        put(OWNER_ID, record.scope.ownerId)
        put(SPACE_ID, record.scope.spaceId)
        set(OPERATOR, ElasticsearchOperators.document(record.operator))
        record.access?.let { access ->
            val version = checkNotNull(record.accessVersion) {
                "${record.id} holds access attributes without the version they are of."
            }
            stamp(this, access, version, record.accessEpoch)
        }
        val events = putArray(EVENTS)
        record.events.forEach { event ->
            events.addObject()
                .put(EventFields.NAME, event.name)
                .put(EventFields.REVISION, event.revision)
                .set(EventFields.BODY, event.body)
        }
    }

    /** Writes [access], as of ([version], [epoch]), into [document] in place of those it holds; the rest stays. */
    fun stamp(document: ObjectNode, access: Map<String, Any?>, version: Int, epoch: Int = 0) {
        document.set(ACCESS, AccessValues.json(access))
        document.set(ElasticsearchAccessPresence.FIELD, ElasticsearchAccessPresence.json(access))
        document.set(ElasticsearchAccessPresence.NULL_FIELD, ElasticsearchAccessPresence.nullsJson(access))
        document.put(ElasticsearchEventIndex.ACCESS_VERSION, version)
        document.put(ElasticsearchEventIndex.ACCESS_AS_OF_EPOCH, epoch)
    }

    /** The access attributes a stream holds, the version they are of, and its claim epoch: none, of one not stamped. */
    class Stamped(val access: Map<String, Any?>?, val asOf: Int?, val epoch: Int = 0) {
        /**
         * Whether the stream is still to be stamped with [access] as of ([version], [epoch]):
         * - it holds no stamp (`asOf == null`);
         * - `(asOf, this.epoch) < (version, epoch)` lexicographically (always writes even when attributes are equal,
         *   so `access_as_of_epoch` advances);
         * - `(asOf, this.epoch) == (version, epoch)` and `this.access != access`.
         */
        fun owes(access: Map<String, Any?>, version: Int, epoch: Int): Boolean {
            if (asOf == null) return true
            if (asOf != version) return asOf < version
            if (this.epoch != epoch) return this.epoch < epoch
            return this.access != access
        }

        /** Whether these attributes are strictly after ([version], [epoch]) in lexicographical order. */
        fun isAfter(version: Int, epoch: Int): Boolean =
            asOf != null && (asOf > version || (asOf == version && this.epoch > epoch))

        /**
         * Whether the documents up to one that holds [held], or that tells nothing of them (null), still owe these
         * attributes, those of the record at [version]: as [owes] tells, but for those of its own commit at the same
         * epoch, which changed nothing when they are equal.
         */
        fun owes(held: Stamped?, version: Int): Boolean {
            if (access == null || asOf == null) return false
            return held == null || (
                held.owes(access, asOf, epoch) &&
                    (asOf > version || held.epoch != epoch || held.access != access)
                )
        }

        /**
         * Whether the document of the record at [version], [there] already, still owes these attributes: when it holds
         * none or those of an earlier `(version, epoch)` pair. Of its own version and epoch it keeps those it holds: a
         * walk may have stamped it since the record was read.
         */
        fun owesOwn(there: Stamped, version: Int): Boolean =
            (there.asOf == null || isAfter(version, there.epoch)) && owes(there, version)
    }

    /**
     * The attributes the document of [record] is to hold: the record's, or, when that document was [there] already,
     * those of the latest `(asOf, epoch)` pair among them, the ones it holds and those [before] it.
     */
    fun latestOf(record: StateEventRecord, there: Stamped?, before: Stamped?): Stamped {
        val ownVersion = record.accessVersion ?: record.version
        val ownEpoch = record.accessEpoch
        val later = if (there == null) emptyList() else listOfNotNull(there, before)
        return later.filter { it.isAfter(ownVersion, ownEpoch) }
            .maxWithOrNull(compareBy<Stamped> { checkNotNull(it.asOf) }.thenBy { it.epoch })
            ?: Stamped(record.access, record.accessVersion, record.accessEpoch)
    }

    /** What [document], or its part of [STAMPED], holds. */
    fun stamped(document: ObjectNode): Stamped = Stamped(
        AccessValues.of(document.get(ACCESS)),
        document.get(ElasticsearchEventIndex.ACCESS_VERSION)?.intValue(),
        document.get(ElasticsearchEventIndex.ACCESS_AS_OF_EPOCH)?.intValue() ?: 0,
    )

    /** The stream record [source] holds: each record field it holds, in the record's order. */
    fun record(source: ObjectNode): ObjectNode = nodes.objectNode().apply {
        PHYSICAL.forEach { (logical, physical) ->
            val value = source.get(physical)
            when {
                value != null -> set(
                    logical,
                    if (logical == EventStreamFields.OPERATOR) ElasticsearchOperators.record(value) else value,
                )
                // A stream not stamped.
                logical == EventStreamFields.ACCESS -> putNull(logical)
            }
        }
    }
}
