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

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.suspendCancellableCoroutine
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

/**
 * A `Distributed` table of the watched databases, and the table of this server it reads.
 */
internal data class WarehouseSpread(val whole: WarehouseTableName, val local: WarehouseTableName)

internal data class CachedTableRow(
    val name: String,
    val uuid: String,
    val engine: String,
    val modified: String,
    val columns: String,
)

internal data class CachedDatabaseTables(
    val tables: Map<String, CachedTableRow>,
    val lastFullReconcileNanos: Long,
    val lastPollServerTime: String,
)

internal data class CachedSpreads(
    val spreads: List<WarehouseSpread>,
    val checkedAtNanos: Long,
)

/**
 * Per-database table fingerprint cache, `Distributed` spread graph traversal, and timestamp granularity checks for
 * [ClickHouseWarehouseCatalog].
 */
internal class ClickHouseTableCache(
    private val metadataTtl: Duration,
    private val columnReconcileInterval: Duration,
) {
    private val cachedTables = ConcurrentHashMap<String, CachedDatabaseTables>()

    @Volatile
    private var cachedSpreads: CachedSpreads? = null

    fun previousTables(database: String): CachedDatabaseTables? =
        if (metadataTtl.isZero) null else cachedTables[database]

    fun putTables(database: String, snapshot: CachedDatabaseTables) {
        if (!metadataTtl.isZero) {
            cachedTables[database] = snapshot
        }
    }

    fun freshSpreads(nowNanos: Long): List<WarehouseSpread>? {
        if (metadataTtl.isZero) return null
        return cachedSpreads?.takeIf { nowNanos - it.checkedAtNanos < metadataTtl.toNanos() }?.spreads
    }

    fun putSpreads(spreads: List<WarehouseSpread>, nowNanos: Long) {
        if (!metadataTtl.isZero) {
            cachedSpreads = CachedSpreads(spreads, nowNanos)
        }
    }

    fun invalidateSpreads() {
        cachedSpreads = null
    }

    fun shouldFullReconcile(previous: CachedDatabaseTables?, nowNanos: Long): Boolean =
        metadataTtl.isZero ||
            previous == null ||
            columnReconcileInterval.isZero ||
            nowNanos - previous.lastFullReconcileNanos >= columnReconcileInterval.toNanos()

    fun candidatesForColumnRefresh(tableRows: List<JsonNode>, previous: CachedDatabaseTables): List<String> =
        tableRows.mapNotNull { row ->
            val name = row.jsonText("name")
            name.takeIf { needsColumnRefresh(row, previous.tables[name], previous.lastPollServerTime) }
        }

    fun distributedChanged(previous: CachedDatabaseTables?, current: List<JsonNode>): Boolean {
        if (previous == null) return false
        val prevDist = previous.tables.values.filter { it.engine == DISTRIBUTED }
            .associate { it.name to "${it.uuid}|${it.modified}" }
        val curDist = current.filter { it.jsonText("engine") == DISTRIBUTED }
            .associate { it.jsonText("name") to "${it.jsonText("uuid")}|${it.jsonText("modified")}" }
        return prevDist != curDist
    }

    private fun needsColumnRefresh(row: JsonNode, prev: CachedTableRow?, lastPollServerTime: String): Boolean =
        prev == null ||
            row.jsonText("uuid") != prev.uuid ||
            row.jsonText("engine") != prev.engine ||
            row.jsonText("modified") != prev.modified ||
            withinModificationGranularity(row.jsonText("modified"), lastPollServerTime)

    companion object {
        private const val DISTRIBUTED = "Distributed"
        private const val TIMESTAMP_SECONDS_LENGTH = 19
        private val CLICKHOUSE_SECOND: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        /** The tables [spreads] links to [table], over it or under it, through any number of them; not itself. */
        fun sameRows(
            table: WarehouseTableName,
            spreads: List<WarehouseSpread>,
            databases: List<String>,
        ): List<WarehouseTableName> {
            val found = linkedSetOf(table)
            val next = ArrayDeque(listOf(table))
            while (next.isNotEmpty()) {
                val at = next.removeFirst()
                spreads.forEach { (whole, local) ->
                    val other = if (whole == at) local else whole.takeIf { local == at }
                    if (other != null && found.add(other)) next += other
                }
            }
            return found.filter { it != table && it.database in databases }
        }

        /**
         * `system.tables.metadata_modification_time` has 1-second granularity: an `ALTER` occurring in the same second
         * as the previous poll leaves `modified` unchanged. Re-check columns whenever [modified] lies within 1 second
         * of [lastPollServerTime] (or when timestamps cannot be compared cleanly).
         */
        fun withinModificationGranularity(modified: String, lastPollServerTime: String): Boolean {
            if (lastPollServerTime.isBlank()) {
                return true
            }
            val modifiedSec = parseEpochSecond(modified)
            val pollSec = parseEpochSecond(lastPollServerTime)
            if (modifiedSec == null || pollSec == null) {
                return modified == lastPollServerTime
            }
            return abs(modifiedSec - pollSec) <= 1L
        }

        private fun parseEpochSecond(timestamp: String): Long? {
            if (timestamp.length < TIMESTAMP_SECONDS_LENGTH) {
                return null
            }
            return runCatching {
                LocalDateTime.parse(timestamp.substring(0, TIMESTAMP_SECONDS_LENGTH), CLICKHOUSE_SECOND)
                    .toEpochSecond(ZoneOffset.UTC)
            }.getOrNull()
        }
    }
}

internal fun JsonNode.jsonText(name: String): String = get(name)?.asString().orEmpty()

/**
 * Waits for the client's response, which the caller closes; one that arrives after the wait was cancelled is closed
 * here, since nothing else holds it, which releases its HTTP connection to the client's pool (#5796, #9303).
 *
 * The client's future is not cancelled: cancelled, it would drop the response its request still returns. A client
 * with synchronous operations (client-v2's default) answers with a future already completed, so the response is the
 * caller's at once.
 */
internal suspend fun <R : AutoCloseable> CompletableFuture<R>.awaitResponse(): R =
    suspendCancellableCoroutine { continuation ->
        whenComplete { response, failure ->
            if (failure == null) {
                // Nobody waits for a late response: closing it is cleanup, never a failure of its own.
                continuation.resume(response) { _, late, _ -> runCatching { late.close() } }
            } else {
                continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
            }
        }
    }
