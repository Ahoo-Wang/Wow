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

package me.ahoo.wow.runtime.freshness

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * Tracks whether each snapshot store holds any snapshot whose stripped `schema_fingerprint` differs from this node's
 * state model (#10343).
 *
 * Runs once on startup and hourly thereafter in an isolated background loop per `(context, store)`. Until a store's
 * check answers (or after a failed/expired check), [signal] returns [FreshnessSignal.UNKNOWN] and retries on
 * [retryInterval]; when an outdated shape is found, [signal] returns [FreshnessSignal.LAGGING] (`behind`). Once a
 * raised revision, completed rebuild, or table removal settles the table, [signal] and [notifyIfEnded] wake the
 * store's loop immediately and report [FreshnessSignal.UNKNOWN] until the re-check confirms `false` ->
 * [FreshnessSignal.CURRENT].
 */
internal class SnapshotShapeFreshness(
    private val checkInterval: Duration,
    private val retryInterval: Duration,
    private val readTimeout: Duration,
    private val nanos: () -> Long,
    private val isStopped: () -> Boolean,
    private val read: suspend (action: String, timeout: Duration, block: suspend () -> Boolean) -> Boolean?,
) {
    private val sampleTtl: Duration = checkInterval * 3 + readTimeout
    private val samples = ConcurrentHashMap<ShapeKey, ShapeSample>()
    private val wakes = ConcurrentHashMap<Pair<String, String>, Channel<Unit>>()

    /** Launches one isolated startup + hourly shape-check loop for `(context, store)` in [scope]. */
    fun launchIn(scope: CoroutineScope, context: String, maintenance: SnapshotMaintenance, store: String) {
        val wake = wakeChannel(context, store)
        var force = false
        scope.launchLoop("freshness:shape:$context:$store") {
            var allReadable = true
            reportRound("sample snapshot shapes of $context/$store") {
                allReadable = sampleStore(maintenance, store, force = force)
            }
            val wait = if (allReadable) checkInterval else minOf(retryInterval, checkInterval)
            val woken = withTimeoutOrNull(wait) { wake.receive() }
            force = woken == null && allReadable
        }
    }

    /** Samples every due type of `(maintenance, store)` (first run, unreadable, hourly due, or table ended outdated). */
    suspend fun sampleDue(maintenance: SnapshotMaintenance, store: String) {
        sampleStore(maintenance, store, force = false)
    }

    /** Wakes the shape loop for `(context, store)` when any outdated type's cached table has sealed or been removed. */
    fun notifyIfEnded(context: String, maintenance: SnapshotMaintenance, store: String) {
        val tables = maintenance.tables()
        val ended = maintenance.typesOf(store).any { type ->
            val sample = samples[ShapeKey(store, type)]
            sample != null && sample.readable && sample.outdated && tableEndedOutdated(sample, tables[store to type])
        }
        if (ended) {
            wakes[context to store]?.trySend(Unit)
        }
    }

    /** Current shape [FreshnessSignal] for [type] in [store] from memory alone (zero I/O). */
    fun signal(context: String, type: AggregateType, store: String, table: SnapshotTable?): FreshnessSignal {
        val sample = samples[ShapeKey(store, type)] ?: return FreshnessSignal.UNKNOWN
        if (!sample.readable || isExpired(sample.sampledAt)) return FreshnessSignal.UNKNOWN
        if (!sample.outdated) return FreshnessSignal.CURRENT
        if (tableEndedOutdated(sample, table)) {
            wakes[context to store]?.trySend(Unit)
            return FreshnessSignal.UNKNOWN
        }
        return FreshnessSignal.LAGGING
    }

    private suspend fun sampleStore(maintenance: SnapshotMaintenance, store: String, force: Boolean): Boolean {
        var allReadable = true
        for (type in maintenance.typesOf(store)) {
            if (isStopped()) return allReadable
            val key = ShapeKey(store, type)
            val tableBefore = maintenance.tables()[store to type]
            val existing = samples[key]
            if (!force && existing != null && !isDue(existing, tableBefore)) continue
            val result = read("check snapshot shape of ${type.name} in $store", readTimeout) {
                maintenance.outdatedShape(store, type)
            }
            samples[key] = ShapeSample(
                sampledAt = nanos(),
                readable = result != null,
                outdated = result == true,
                table = tableBefore,
            )
            if (result == null) {
                allReadable = false
            }
        }
        return allReadable
    }

    private fun isDue(sample: ShapeSample, table: SnapshotTable?): Boolean {
        if (!sample.readable || nanos() - sample.sampledAt >= checkInterval.inWholeNanoseconds) return true
        return sample.outdated && tableEndedOutdated(sample, table)
    }

    private fun isExpired(sampledAt: Long): Boolean = nanos() - sampledAt > sampleTtl.inWholeNanoseconds

    private fun tableEndedOutdated(sample: ShapeSample, table: SnapshotTable?): Boolean {
        if (table == null) return false
        if (table.removed) return true
        if (table.catchingUp) return false
        val sampled = sample.table ?: return true
        return sampled.catchingUp || table.revision != sampled.revision || table.epoch != sampled.epoch
    }

    private fun wakeChannel(context: String, store: String): Channel<Unit> =
        wakes.computeIfAbsent(context to store) { Channel(Channel.CONFLATED) }

    private data class ShapeKey(val store: String, val type: AggregateType)

    private class ShapeSample(
        val sampledAt: Long,
        val readable: Boolean,
        val outdated: Boolean,
        val table: SnapshotTable?,
    )
}
