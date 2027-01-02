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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Re-stamps existing `_state` rows of a [ClickHouseSink] without touching `_state_events` or `_events` history.
 *
 * Each updated row keeps its committed `version` and every other stored column in [ClickHouseSinkSchema.STATE_COLUMNS]
 * verbatim, replacing only `access`, the version it is of (`access_as_of`), and its claim epoch (`access_as_of_epoch`).
 * What `_state` keeps of the rows of one commit is decided by `(access_as_of, access_as_of_epoch)`, not by the order
 * inserts arrive in ([ReplacingOrder]): a stamp of an earlier `(asOf, epoch)` pair that lands later loses on `FINAL`
 * and after merges, while a newer commit's row always wins.
 */
internal object ClickHouseAccessStamps {
    private const val AS_OF = "access_as_of"
    private const val AS_OF_EPOCH = "access_as_of_epoch"

    internal class StampedRow(val id: String, val access: String, val bytes: ByteArray)

    /** Verifies every stamp in [stamps] belongs to [type]. */
    fun validate(type: AggregateType, stamps: List<AccessStamp>) {
        val foreign = stamps.firstOrNull { it.ref.type != type }
        require(foreign == null) { "ClickHouseSink of $type cannot stamp ${foreign?.ref?.type}." }
    }

    /**
     * One group of rows a walk inserts together: [take] is handed each `_state` row read for it, and stamps the row by
     * its aggregate's [stamps]. A row that needs its stamp is kept as the bytes to insert and its tree is let go; a
     * non-empty group refuses a row that would push it past [maxBytes] (leaving that aggregate unread for the next
     * group) so the group fits in one insert, while an empty group always accepts one row so an oversized state still
     * makes progress.
     */
    internal class StampGroup(
        private val type: AggregateType,
        private val stamps: Map<AggregateRef, List<AccessStamp>>,
        private val maxBytes: Int,
    ) {
        /** Total encoded bytes currently queued in [rows]. */
        var bytes: Long = 0L
            private set

        /** The rows to insert, in the order they were read. */
        val rows: MutableList<StampedRow> = ArrayList()

        /** The aggregates whose row was accepted: the row is among [rows], or needs no stamp. */
        val read: MutableSet<AggregateRef> = HashSet()

        /** Takes [row], changing it in place when it needs its stamp; returns whether there is room for another. */
        fun take(row: ObjectNode): Boolean {
            val ref = refOf(type, row) ?: return true
            val stampedRow = stamped(ref, row, stamps[ref].orEmpty())
            if (stampedRow == null) {
                read += ref
                return true
            }
            if (rows.isNotEmpty() && bytes + stampedRow.bytes.size > maxBytes) {
                return false
            }
            read += ref
            rows += stampedRow
            bytes += stampedRow.bytes.size
            return bytes < maxBytes
        }
    }

    private fun refOf(type: AggregateType, row: ObjectNode): AggregateRef? {
        val tenantId = row.get("tenant_id")?.stringValue() ?: return null
        val aggregateId = row.get("aggregate_id")?.stringValue() ?: return null
        return type.ref(tenantId, aggregateId)
    }

    /**
     * Updates the `access` of [row], the row of [ref], in place as [stamps] says and returns its `JSONEachRow` line
     * (including trailing `\n`). Null when the row needs no stamp: it is newer than `asOf`, outside `[from, until)`,
     * its `(access_as_of, access_as_of_epoch)` pair is strictly greater than `(stamp.asOf, stamp.epoch)`, or the pair
     * equals it with equivalent attributes. A stamp with a strictly higher `(asOf, epoch)` is always written even when
     * the attributes match so the stored epoch rises.
     */
    private fun stamped(ref: AggregateRef, row: ObjectNode, stamps: List<AccessStamp>): StampedRow? {
        val version = row.get("version")?.intValue() ?: return null
        val stampedAsOf = row.get(AS_OF)?.intValue() ?: 0
        val stampedEpoch = row.get(AS_OF_EPOCH)?.intValue() ?: 0
        val winner = winningStamp(stamps, version) ?: return null
        val order = comparePair(winner.asOf, winner.epoch, stampedAsOf, stampedEpoch)
        if (order < 0) {
            return null
        }
        val currentAccess = row.get("access")?.stringValue().orEmpty()
        val newAccess = AccessValues.text(winner.access)
        if (order == 0 && sameAccess(currentAccess, newAccess, winner.access)) {
            return null
        }
        row.put("access", newAccess)
        row.put(AS_OF, winner.asOf)
        row.put(AS_OF_EPOCH, winner.epoch)
        val json = WowJson.mapper.writeValueAsBytes(row)
        val line = ByteArray(json.size + 1)
        json.copyInto(line)
        line[json.size] = '\n'.code.toByte()
        val id = row.get("id")?.stringValue() ?: "$ref@$version"
        return StampedRow(id, newAccess, line)
    }

    /**
     * Builds a unique, strictly monotonic deduplication token for a re-stamp batch so rapid `A -> B -> A` oscillations
     * within ClickHouse's `non_replicated_deduplication_window` are never silently dropped, while retries remain
     * idempotent via [sameAccess].
     */
    fun tokenOf(batch: List<StampedRow>, timestamp: Long, seq: Long, instanceId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        batch.forEach { row ->
            digest.update(row.id.toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
            digest.update(row.access.toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
        }
        val hex = HexFormat.of().formatHex(digest.digest())
        return "stamp:$timestamp-$seq-$instanceId:$hex"
    }

    private fun winningStamp(candidates: List<AccessStamp>, version: Int): AccessStamp? {
        var best: AccessStamp? = null
        for (stamp in candidates) {
            if (version in stamp.from until stamp.until && version <= stamp.asOf) {
                if (best == null || comparePair(stamp.asOf, stamp.epoch, best.asOf, best.epoch) >= 0) {
                    best = stamp
                }
            }
        }
        return best
    }

    private fun comparePair(asOf: Int, epoch: Int, otherAsOf: Int, otherEpoch: Int): Int {
        val byAsOf = asOf.compareTo(otherAsOf)
        return if (byAsOf != 0) byAsOf else epoch.compareTo(otherEpoch)
    }

    private fun sameAccess(currentText: String, newText: String, target: Map<String, Any?>): Boolean {
        if (currentText == newText) {
            return true
        }
        if (!currentText.startsWith('{')) {
            return false
        }
        return runCatching { AccessValues.parse(currentText) == AccessValues.normalized(target) }.getOrDefault(false)
    }
}
