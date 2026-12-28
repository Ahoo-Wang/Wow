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
import me.ahoo.wow.runtime.health.RoundFailures
import me.ahoo.wow.runtime.health.currentReport
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Tracks whether each query snapshot store holds any snapshot whose stripped `schema_fingerprint` differs from this
 * node's state model (#10343).
 *
 * Runs once on startup and every [checkInterval] (1 hour by default) thereafter in an isolated background loop per
 * `(context, store)`, scanning only aggregate types whose snapshot queries read from that store. Until a type's check
 * answers (or after a failed/expired check), [signal] returns [FreshnessSignal.UNKNOWN]; failures back off
 * exponentially toward [checkInterval] (jumping straight to a longer backoff after slow/timed-out scans so a large
 * table never triggers back-to-back full scans). When an outdated shape is found, [signal] returns
 * [FreshnessSignal.LAGGING] (`behind`). Once a raised revision, completed rebuild, or table removal settles the table,
 * [signal] and [notifyIfEnded] wake the store's loop immediately and report [FreshnessSignal.UNKNOWN] until the
 * re-check confirms `false` -> [FreshnessSignal.CURRENT].
 */
internal class SnapshotShapeFreshness(
    private val checkInterval: Duration,
    private val retryInterval: Duration,
    private val readTimeout: Duration,
    private val nanos: () -> Long,
    private val isStopped: () -> Boolean,
    private val read: suspend (
        action: String,
        timeout: Duration,
        failures: RoundFailures?,
        block: suspend () -> Boolean,
    ) -> Boolean?,
) {
    private val sampleTtl: Duration = checkInterval * 3 + readTimeout
    private val samples = ConcurrentHashMap<ShapeKey, ShapeSample>()
    private val wakes = ConcurrentHashMap<Pair<String, String>, Channel<Unit>>()

    /** Launches one isolated startup + hourly shape-check loop for `(context, store)` in [scope]. */
    fun launchIn(scope: CoroutineScope, context: String, maintenance: SnapshotMaintenance, store: String) {
        val wake = wakeChannel(context, store)
        val action = "sample snapshot shapes of $context/$store"
        scope.launchLoop("freshness:shape:$context:$store") {
            var wait = checkInterval
            reportRound(action = action, worked = { it }) {
                val failures = RoundFailures()
                val outcome = sampleStore(maintenance, store, failures)
                wait = outcome.nextWait
                if (outcome.stopped) currentReport(action).clear()
                failures.throwAll()
                outcome.allReadable
            }
            withTimeoutOrNull(wait) { wake.receive() }
        }
    }

    /** Samples every due query type of `(maintenance, store)`. */
    suspend fun sampleDue(maintenance: SnapshotMaintenance, store: String) {
        sampleStore(maintenance, store, failures = null)
    }

    /** Wakes the shape loop for `(context, store)` when any outdated query type's cached table has settled/removed. */
    fun notifyIfEnded(context: String, maintenance: SnapshotMaintenance, store: String) {
        val tables = maintenance.tables()
        val ended = maintenance.queryTypesOf(store).any { type ->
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

    /**
     * Samples every due query type of `(maintenance, store)` and returns the duration until the earliest next due check
     * among the store's query types (preventing one type's wake or retry from drifting another type's schedule).
     */
    private suspend fun sampleStore(
        maintenance: SnapshotMaintenance,
        store: String,
        failures: RoundFailures?,
    ): StoreSample {
        val types = maintenance.queryTypesOf(store)
        for (type in types) {
            if (isStopped()) return StoreSample(checkInterval, allReadable = false, stopped = true)
            val key = ShapeKey(store, type)
            val tableBefore = maintenance.tables()[store to type]
            val existing = samples[key]
            val before = nanos()
            if (existing != null && !isDue(existing, tableBefore, before)) continue
            val result = read("check snapshot shape of ${type.name} in $store", readTimeout, failures) {
                maintenance.outdatedShape(store, type)
            }
            val now = nanos()
            samples[key] = nextSample(existing, result, now, now - before, tableBefore)
        }
        val allReadable = types.all { type -> samples[ShapeKey(store, type)]?.readable != false }
        return StoreSample(nextWait(store, types, nanos()), allReadable, stopped = false)
    }

    private fun nextSample(
        existing: ShapeSample?,
        result: Boolean?,
        now: Long,
        elapsedNanos: Long,
        tableBefore: SnapshotTable?,
    ): ShapeSample {
        if (result != null) {
            return ShapeSample(
                sampledAt = now,
                nextCheckAt = now + checkInterval.inWholeNanoseconds,
                failures = 0,
                readable = true,
                outdated = result,
                table = tableBefore,
            )
        }
        val failures = (existing?.failures ?: 0) + 1
        val slowThreshold = minOf(retryInterval.inWholeNanoseconds, readTimeout.inWholeNanoseconds / 2)
        val slow = elapsedNanos >= slowThreshold
        val cap = if (slow) checkInterval else minOf(QUICK_RETRY_CAP, checkInterval)
        val base = if (slow) {
            val slowBase = maxOf(elapsedNanos.nanoseconds * SLOW_BACKOFF_FACTOR, retryInterval * SLOW_BACKOFF_FACTOR)
            minOf(slowBase, cap)
        } else {
            minOf(retryInterval, cap)
        }
        val backoff = scaleBackoff(base, failures - 1, cap)
        return ShapeSample(
            sampledAt = now,
            nextCheckAt = now + backoff.inWholeNanoseconds,
            failures = failures,
            readable = false,
            outdated = false,
            table = tableBefore,
        )
    }

    private fun scaleBackoff(base: Duration, doublings: Int, cap: Duration): Duration {
        var delay = base
        repeat(minOf(doublings, MAX_BACKOFF_DOUBLINGS)) {
            if (delay >= cap) return cap
            delay = minOf(delay * 2, cap)
        }
        return delay
    }

    private fun nextWait(store: String, types: Set<AggregateType>, now: Long): Duration {
        var earliest = Long.MAX_VALUE
        for (type in types) {
            val dueAt = samples[ShapeKey(store, type)]?.nextCheckAt ?: now
            if (dueAt < earliest) earliest = dueAt
        }
        val remaining = (earliest - now).coerceAtLeast(1L)
        return minOf(remaining.nanoseconds, checkInterval)
    }

    private fun isDue(sample: ShapeSample, table: SnapshotTable?, now: Long): Boolean {
        if (now >= sample.nextCheckAt) return true
        return sample.readable && sample.outdated && tableEndedOutdated(sample, table)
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

    private class StoreSample(val nextWait: Duration, val allReadable: Boolean, val stopped: Boolean)

    private class ShapeSample(
        val sampledAt: Long,
        val nextCheckAt: Long,
        val failures: Int,
        val readable: Boolean,
        val outdated: Boolean,
        val table: SnapshotTable?,
    )

    private companion object {
        const val SLOW_BACKOFF_FACTOR = 4
        const val MAX_BACKOFF_DOUBLINGS = 10
        val QUICK_RETRY_CAP: Duration = 5.minutes
    }
}
