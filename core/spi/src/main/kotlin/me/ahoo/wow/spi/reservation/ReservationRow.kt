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

package me.ahoo.wow.spi.reservation

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendIds
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * One attempt's hold of a key: its [id], which its commit names ([me.ahoo.wow.spi.log.KeyChanges.hold]), the aggregate
 * [owner] it reserves for, the [requestId] a taker looks up in the log, the [version] its stream commits at if it
 * commits at all, the source of its command ([sourceAppendId], [me.ahoo.wow.spi.log.EventStreamRecord.sourceAppendId];
 * null when it has none), which a taker voids the request under, and when it expires ([expiresAt], epoch milliseconds by
 * the clock of the node that wrote it). One attempt's keys share a hold.
 */
@InternalWowApi
@Poko
class ReservationHold(
    val id: String,
    val owner: AggregateRef,
    val requestId: String,
    val version: Int,
    val sourceAppendId: String?,
    val expiresAt: Long = 0,
) {
    init {
        require(id.isNotBlank()) { "A hold's id is not blank." }
        require(requestId.isNotBlank()) { "A hold's request id is not blank." }
        require(version > ReservationRow.IMPORTED) { "An attempt commits at version 1 or later, not $version." }
        require(sourceAppendId == null || sourceAppendId.isNotBlank()) { "A hold's sourceAppendId is never blank." }
    }

    /** This hold, expiring at [time]. */
    fun until(time: Long): ReservationHold =
        ReservationHold(id, owner, requestId, version, sourceAppendId, time)
}

/**
 * The row of one key, as its [text] says: [conf], the aggregate a commit gave it to, and the [holds] of the attempts
 * that reserved it and may commit with it:
 *
 * ```json
 * {"conf":{"tenantId":"t","id":"A","version":3},
 *  "holds":[{"id":"…","tenantId":"t","aggregateId":"A","requestId":"r","version":4,"expiresAt":1790000000000}]}
 * ```
 *
 * A hold of a command a timer sent also has a `sourceAppendId`, left out when it has none.
 *
 * `conf` is left out when no commit is known to hold the key, `holds` when it is empty; a row with neither is none. The
 * aggregates are of the type of its scope. A change is made in the JSON as it was read, so members this version does not
 * know stay, the row's and each kept hold's; and it answers the whole text to write, which [ReservationStore.replace]
 * takes only while the row is still [text].
 *
 * A text this version cannot read is refused by the row's scope and the member it lacks, never by what it holds.
 */
@InternalWowApi
class ReservationRow private constructor(
    val text: String,
    private val json: ObjectNode,
    val conf: Conf?,
    val holds: List<ReservationHold>,
) {
    /** The aggregate [owner] a key belongs to, by its commit at [version], or by an import at [IMPORTED]. */
    @InternalWowApi
    @Poko
    class Conf(val owner: AggregateRef, val version: Int)

    /** Whether the key is still held at [now]: one that a commit holds never expires, one of holds with its last. */
    fun isLive(now: Long): Boolean = conf != null || holds.any { now < it.expiresAt }

    /** The row once [hold] joins it, and [standing], an earlier hold of the same aggregate, is made its `conf`. */
    fun reserved(hold: ReservationHold, standing: ReservationHold? = null): String {
        val holder = standing?.let { settledFor(it.owner, it.version) }
        return requireNotNull(edited(holder ?: conf, hold) { holder == null || it.isAfter(holder) })
    }

    /** The row [hold] takes over, whose other requests were voided: its own hold and those [keeps] keeps. */
    fun taken(hold: ReservationHold, keeps: (ReservationHold) -> Boolean = { false }): String =
        requireNotNull(edited(null, hold, keeps))

    /**
     * The row of [owner]'s commit at [version]: its `conf`, or a later one of its own; the holds of other aggregates go,
     * and its own up to that version.
     */
    fun confirmed(owner: AggregateRef, version: Int): String {
        val holder = settledFor(owner, version)
        return requireNotNull(edited(holder) { it.isAfter(holder) })
    }

    /** The row once [owner]'s commit at [version] gave the key up: its `conf` and holds up to that version go. */
    fun released(owner: AggregateRef, version: Int): String? =
        edited(conf?.takeUnless { it.owner == owner && it.version <= version }) {
            it.owner != owner || it.version > version
        }

    /** The row without the hold [id]. */
    fun abandoned(id: String): String? = edited(conf) { it.id != id }

    /** The row, held by none but [owner]'s own attempts, once an import gives the key to [owner]: the holds stay. */
    fun imported(owner: AggregateRef): String = requireNotNull(edited(Conf(owner, IMPORTED)) { true })

    private fun settledFor(owner: AggregateRef, version: Int): Conf =
        Conf(owner, maxOf(version, conf?.takeIf { it.owner == owner }?.version ?: version))

    /** The text of this row with [conf], the holds [kept] and then [added]: [text] when that is as it is, null for none. */
    private fun edited(conf: Conf?, added: ReservationHold? = null, kept: (ReservationHold) -> Boolean): String? {
        val nodes = json.path(HOLDS)
        val left = holds.indices.filter { kept(holds[it]) }.map(nodes::get)
        if (conf == this.conf && added == null && left.size == holds.size) return text
        if (conf == null && added == null && left.isEmpty()) return null
        val row = json.deepCopy()
        val before = row.remove(CONF)
        row.remove(HOLDS)
        if (conf != null) row.set(CONF, if (conf == this.conf) before else nodeOf(conf))
        if (left.isNotEmpty() || added != null) {
            row.putArray(HOLDS).apply {
                left.forEach(::add)
                added?.let { add(nodeOf(it)) }
            }
        }
        return WowJson.mapper.writeValueAsString(row)
    }

    override fun toString(): String = "ReservationRow(conf=$conf, holds=$holds)"

    @InternalWowApi
    companion object {
        /** The version of a key no commit of the log took: one imported from 9.x, or given to a test. */
        const val IMPORTED: Int = 0

        private const val CONF = "conf"
        private const val HOLDS = "holds"
        private const val ID = "id"
        private const val TENANT_ID = "tenantId"
        private const val AGGREGATE_ID = "aggregateId"
        private const val REQUEST_ID = "requestId"
        private const val VERSION = "version"
        private const val EXPIRES_AT = "expiresAt"
        private const val SOURCE_APPEND_ID = "sourceAppendId"

        /** The first row of a key: [hold] alone. */
        fun first(hold: ReservationHold): String = WowJson.mapper.writeValueAsString(
            WowJson.mapper.createObjectNode().apply { putArray(HOLDS).add(nodeOf(hold)) },
        )

        /** The first row of a key an import gives to [owner]. */
        fun imported(owner: AggregateRef): String = WowJson.mapper.writeValueAsString(
            WowJson.mapper.createObjectNode().apply { set(CONF, nodeOf(Conf(owner, IMPORTED))) },
        )

        /** The row [text] of a key in [scope]. Fails when this version cannot read it. */
        fun of(scope: ReservationScope, text: String): ReservationRow {
            val json = try {
                WowJson.mapper.readTree(text)
            } catch (_: JacksonException) {
                // Without its cause, whose message may quote the row.
                refuse(scope, "is no JSON")
            }
            if (json !is ObjectNode) refuse(scope, "is no JSON object")
            val conf = json.get(CONF)?.let { node ->
                Member(scope, node, CONF).run { Conf(owner(ID), version(IMPORTED)) }
            }
            val nodes = json.get(HOLDS)
            if (nodes != null && !nodes.isArray) refuse(scope, "has `holds` that are no array")
            val holds = (0 until (nodes?.size() ?: 0)).map { at ->
                Member(scope, nodes!!.get(at), "$HOLDS[$at]").run {
                    val version = version(IMPORTED + 1)
                    ReservationHold(
                        string(ID),
                        owner(AGGREGATE_ID),
                        string(REQUEST_ID),
                        version,
                        sourceAppendId(),
                        expiresAt(),
                    )
                }
            }
            if (conf == null && holds.isEmpty()) refuse(scope, "has neither `$CONF` nor `$HOLDS`")
            return ReservationRow(text, json, conf, holds)
        }

        private fun ReservationHold.isAfter(conf: Conf) = owner == conf.owner && version > conf.version

        private fun nodeOf(conf: Conf): ObjectNode = WowJson.mapper.createObjectNode()
            .put(TENANT_ID, conf.owner.tenantId)
            .put(ID, conf.owner.id)
            .put(VERSION, conf.version)

        private fun nodeOf(hold: ReservationHold): ObjectNode = WowJson.mapper.createObjectNode()
            .put(ID, hold.id)
            .put(TENANT_ID, hold.owner.tenantId)
            .put(AGGREGATE_ID, hold.owner.id)
            .put(REQUEST_ID, hold.requestId)
            .put(VERSION, hold.version)
            .put(EXPIRES_AT, hold.expiresAt)
            .apply { hold.sourceAppendId?.let { put(SOURCE_APPEND_ID, it) } }

        private fun refuse(scope: ReservationScope, problem: String): Nothing = throw IllegalStateException(
            "The row of a reserved key in $scope $problem, which this version cannot read: another version of Wow, or " +
                "something else, wrote it.",
        )

        /** The member [name] of a row in [scope], its fields read as they were written, nothing coerced. */
        private class Member(
            private val scope: ReservationScope,
            private val node: JsonNode,
            private val name: String,
        ) {
            fun string(field: String): String =
                value(field, JsonNode::isString).stringValue().ifBlank { refuse(scope, "has a blank `$name.$field`") }

            fun version(least: Int): Int =
                value(VERSION) { it.isIntegralNumber && it.canConvertToInt() && it.intValue() >= least }.intValue()

            /** Null when the hold has none, or a JSON null; anything else that is no id is refused by its name. */
            fun sourceAppendId(): String? {
                val stored = node.get(SOURCE_APPEND_ID)?.takeUnless(JsonNode::isNull)
                return AppendIds.storedSource(
                    if (stored?.isString == true) stored.stringValue() else stored,
                    SOURCE_APPEND_ID
                ) {
                    "The `$name` of a reserved key in $scope"
                }
            }

            fun expiresAt(): Long = value(EXPIRES_AT) { it.isIntegralNumber && it.canConvertToLong() }.longValue()

            fun owner(field: String): AggregateRef = scope.type.ref(string(TENANT_ID), string(field))

            private fun value(field: String, fits: (JsonNode) -> Boolean): JsonNode =
                node.get(field)?.takeIf(fits) ?: refuse(scope, "has no `$name.$field` it can take")
        }
    }
}
