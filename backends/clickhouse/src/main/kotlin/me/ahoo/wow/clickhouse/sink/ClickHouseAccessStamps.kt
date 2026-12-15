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

/**
 * Re-stamps existing `_state` rows of a [ClickHouseSink] without touching `_state_events` or `_events` history.
 *
 * Each updated row keeps its committed `version` and every other stored column in [ClickHouseSinkSchema.STATE_COLUMNS]
 * verbatim, replacing only `access`. On ClickHouse's `ReplacingMergeTree(version)`, higher versions always win (so a
 * newer commit is never downgraded by an older walk stamp), while equal-version inserts resolve in insertion order so
 * a re-stamped row immediately wins on `FINAL` and after merges.
 */
internal object ClickHouseAccessStamps {
    internal class StampedRow(val id: String, val access: String, val bytes: ByteArray)

    /** Verifies every stamp in [stamps] belongs to [type]. */
    fun validate(type: AggregateType, stamps: List<AccessStamp>) {
        val foreign = stamps.firstOrNull { it.ref.type != type }
        require(foreign == null) { "ClickHouseSink of $type cannot stamp ${foreign?.ref?.type}." }
    }

    /**
     * Selects the rows from [rows] that need their `access` updated according to [stamps], returning each updated row's
     * serialized `JSONEachRow` line (including trailing `\n`). Rows absent from [rows], newer than `asOf`, outside
     * `[from, until)`, or already holding equivalent access attributes are skipped.
     */
    fun prepareUpdates(
        type: AggregateType,
        rows: List<ObjectNode>,
        stamps: List<AccessStamp>,
    ): List<StampedRow> {
        if (rows.isEmpty() || stamps.isEmpty()) {
            return emptyList()
        }
        val byRef = stamps.groupBy { it.ref }
        return rows.mapNotNull { row -> prepareRow(type, row, byRef) }
    }

    private fun prepareRow(
        type: AggregateType,
        row: ObjectNode,
        byRef: Map<AggregateRef, List<AccessStamp>>,
    ): StampedRow? {
        val tenantId = row.get("tenant_id")?.stringValue() ?: return null
        val aggregateId = row.get("aggregate_id")?.stringValue() ?: return null
        val version = row.get("version")?.intValue() ?: return null
        val ref = type.ref(tenantId, aggregateId)
        val winner = byRef[ref]?.let { winningStamp(it, version) } ?: return null
        val currentAccess = row.get("access")?.stringValue().orEmpty()
        val newAccess = AccessValues.text(winner.access)
        if (sameAccess(currentAccess, newAccess, winner.access)) {
            return null
        }
        val updated = row.deepCopy().apply { put("access", newAccess) }
        val json = WowJson.mapper.writeValueAsBytes(updated)
        val line = ByteArray(json.size + 1)
        json.copyInto(line)
        line[json.size] = '\n'.code.toByte()
        val id = updated.get("id")?.stringValue() ?: "$ref@$version"
        return StampedRow(id, newAccess, line)
    }

    /**
     * Splits [rows] into non-empty batches bounded by [batchSize] and [maxBatchBytes], flushing buffered rows before
     * any single row larger than [maxBatchBytes].
     */
    suspend fun forEachBatch(
        rows: List<StampedRow>,
        batchSize: Int,
        maxBatchBytes: Int,
        action: suspend (List<StampedRow>) -> Unit,
    ) {
        if (rows.size == 1) {
            action(rows)
            return
        }
        if (batchSize == 1) {
            for (row in rows) {
                action(listOf(row))
            }
            return
        }
        val limit = maxBatchBytes.toLong()
        var chunk = ArrayList<StampedRow>()
        var chunkBytes = 0L
        for (row in rows) {
            val rowBytes = row.bytes.size.toLong()
            if (chunk.isNotEmpty() && (chunk.size >= batchSize || chunkBytes + rowBytes > limit)) {
                action(chunk)
                chunk = ArrayList()
                chunkBytes = 0L
            }
            chunk.add(row)
            chunkBytes += rowBytes
        }
        if (chunk.isNotEmpty()) {
            action(chunk)
        }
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
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return "stamp:$timestamp-$seq-$instanceId:$hex"
    }

    private fun winningStamp(candidates: List<AccessStamp>, version: Int): AccessStamp? {
        var best: AccessStamp? = null
        for (stamp in candidates) {
            if (version in stamp.from until stamp.until && version <= stamp.asOf) {
                if (best == null || stamp.asOf >= best.asOf) {
                    best = stamp
                }
            }
        }
        return best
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
