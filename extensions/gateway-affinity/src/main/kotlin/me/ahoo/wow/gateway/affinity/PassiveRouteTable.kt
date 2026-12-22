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

package me.ahoo.wow.gateway.affinity

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.spi.log.Partitioner
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Compact, lock-free L1d-friendly passive route table for a single `(serviceId, context)`.
 *
 * - In steady state (`P = 64`), holds a single `AtomicReferenceArray<String>(64)` (~256–512 B, resident in L1d).
 * - On a larger modulus (`hint.m > modulus`), atomically expands to `AtomicReferenceArray<String>(hint.m)` via CAS,
 *   preserving existing entries across child partitions until each child emits its own hint. No log that holds entries
 *   sends one yet: its partition count is fixed, and an online split is not designed (#8888).
 * - Any stale in-flight hint with `hint.m < modulus` is discarded so the table never regresses or balloons in size.
 */
@ExperimentalWowApi
class PassiveRouteTable {
    private val state = AtomicReference(EMPTY)

    /** Current modulus (`0` before the first hint, or a power of two `P` in `1..4096`). */
    val modulus: Int get() = state.get().modulus

    /** Looks up the cached owner node id for [slot] (`0 until 4096`), or `null` on cold miss. */
    fun lookup(slot: Int): String? {
        if (slot !in 0 until Partitioner.SLOTS) return null
        val current = state.get()
        if (current.modulus == 0) return null
        return current.owners.get(slot and (current.modulus - 1))
    }

    /** Records an authoritative `(slot, modulus, ownerNode)` mismatch hint. */
    fun record(slot: Int, modulus: Int, ownerNode: String) {
        if (slot !in 0 until Partitioner.SLOTS || !Partitioner.isValidPartitions(modulus)) {
            return
        }
        while (true) {
            val current = state.get()
            when {
                current.modulus == 0 -> {
                    val owners = AtomicReferenceArray<String>(modulus)
                    owners.set(slot and (modulus - 1), ownerNode)
                    if (state.compareAndSet(current, State(modulus, owners))) {
                        return
                    }
                }
                current.modulus == modulus -> {
                    current.owners.set(slot and (modulus - 1), ownerNode)
                    return
                }
                modulus > current.modulus -> {
                    val expanded = AtomicReferenceArray<String>(modulus)
                    val oldMask = current.modulus - 1
                    for (i in 0 until modulus) {
                        expanded.set(i, current.owners.get(i and oldMask))
                    }
                    expanded.set(slot and (modulus - 1), ownerNode)
                    if (state.compareAndSet(current, State(modulus, expanded))) {
                        return
                    }
                }
                else -> {
                    // Stale in-flight hint from before a 2x split: discard safely without regressing.
                    return
                }
            }
        }
    }

    private class State(
        val modulus: Int,
        val owners: AtomicReferenceArray<String>,
    )

    private companion object {
        val EMPTY = State(modulus = 0, owners = AtomicReferenceArray(0))
    }
}

/**
 * Bounded in-memory registry holding:
 * 1. Two-level per-`(serviceId, context)` [PassiveRouteTable]s (zero key allocation on lookup);
 * 2. A bounded short-TTL mismatch skip set per `(serviceId, context, aggregate)` (anti-poisoning for pure-path
 *    mismatches such as fixed-tenant or custom default-tenant aggregates);
 * 3. A bounded short-TTL 503 unavailability cooldown blacklist per `(serviceId, nodeId)` (standby/starting/closing
 *    write avoidance), with throttled eviction to prevent EventLoop CPU spikes under saturation.
 */
@ExperimentalWowApi
class PassiveRouteTableRegistry(
    private val mismatchSkipTtl: Duration = DEFAULT_MISMATCH_SKIP_TTL,
    private val cooldownTtl: Duration = DEFAULT_COOLDOWN_TTL,
    private val maxTables: Int = DEFAULT_MAX_TABLES,
    private val maxSkipEntries: Int = DEFAULT_MAX_SKIP_ENTRIES,
    private val maxCooldownEntries: Int = DEFAULT_MAX_COOLDOWN_ENTRIES,
    private val evictThrottleNanos: Long = DEFAULT_EVICT_THROTTLE_NANOS,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val tables = ConcurrentHashMap<String, ConcurrentHashMap<String, PassiveRouteTable>>()
    private val tableCount = AtomicInteger(0)
    private val skipped = ConcurrentHashMap<SkipKey, Long>()
    private val cooldowns = ConcurrentHashMap<NodeKey, Long>()
    private val lastSkipEvictNanos = AtomicLong(Long.MIN_VALUE)
    private val lastCooldownEvictNanos = AtomicLong(Long.MIN_VALUE)

    /** Looks up the cached owner node id for ([serviceId], [context], [slot]), or `null`. */
    fun lookup(serviceId: String, context: String, slot: Int): String? =
        tables[serviceId]?.get(context)?.lookup(slot)

    /** Returns the [PassiveRouteTable] for ([serviceId], [context]), or `null` if none has learned yet. */
    fun tableOf(serviceId: String, context: String): PassiveRouteTable? =
        tables[serviceId]?.get(context)

    /** Records an authoritative hint into the table for ([serviceId], [context]). */
    fun record(serviceId: String, context: String, slot: Int, modulus: Int, ownerNode: String) {
        val existing = tables[serviceId]?.get(context)
        if (existing != null) {
            existing.record(slot, modulus, ownerNode)
            return
        }
        if (tableCount.get() >= maxTables) {
            return
        }
        val byContext = tables.computeIfAbsent(serviceId) { ConcurrentHashMap() }
        val table = byContext.computeIfAbsent(context) {
            tableCount.incrementAndGet()
            PassiveRouteTable()
        }
        table.record(slot, modulus, ownerNode)
    }

    /** Returns `true` when ([serviceId], [context], [aggregate]) is currently skipped due to a prior path mismatch. */
    fun isSkipped(serviceId: String, context: String, aggregate: String): Boolean {
        if (skipped.isEmpty()) return false
        return isActive(skipped, SkipKey(serviceId, context, aggregate))
    }

    /** Marks ([serviceId], [context], [aggregate]) as skipped for [mismatchSkipTtl]. */
    fun markSkipped(serviceId: String, context: String, aggregate: String) {
        putBounded(
            skipped,
            SkipKey(serviceId, context, aggregate),
            mismatchSkipTtl.toNanos(),
            maxSkipEntries,
            lastSkipEvictNanos,
        )
    }

    /** Fast O(1) zero-allocation check indicating whether any node is currently tracked in cooldown. */
    fun hasCooldowns(): Boolean = cooldowns.isNotEmpty()

    /** Returns `true` when [nodeId] of [serviceId] is in short 503 unavailability write cooldown. */
    fun isCooledDown(serviceId: String, nodeId: String): Boolean {
        if (cooldowns.isEmpty()) return false
        return isActive(cooldowns, NodeKey(serviceId, nodeId))
    }

    /** Marks [nodeId] of [serviceId] in write cooldown for [cooldownTtl]. */
    fun markCooledDown(serviceId: String, nodeId: String) {
        putBounded(
            cooldowns,
            NodeKey(serviceId, nodeId),
            cooldownTtl.toNanos(),
            maxCooldownEntries,
            lastCooldownEvictNanos,
        )
    }

    private fun <K : Any> isActive(map: ConcurrentHashMap<K, Long>, key: K): Boolean {
        val expiry = map[key] ?: return false
        if (nanoTime() - expiry >= 0L) {
            map.remove(key, expiry)
            return false
        }
        return true
    }

    private fun <K : Any> putBounded(
        map: ConcurrentHashMap<K, Long>,
        key: K,
        ttlNanos: Long,
        maxSize: Int,
        lastEvictNanos: AtomicLong,
    ) {
        val now = nanoTime()
        if (!map.containsKey(key) && map.size >= maxSize) {
            tryEvictExpired(map, now, lastEvictNanos)
            if (map.size >= maxSize) {
                return
            }
        }
        map[key] = now + ttlNanos
    }

    private fun <K : Any> tryEvictExpired(
        map: ConcurrentHashMap<K, Long>,
        now: Long,
        lastEvictNanos: AtomicLong,
    ) {
        val previous = lastEvictNanos.get()
        if (previous != Long.MIN_VALUE && now - previous < evictThrottleNanos) {
            return
        }
        if (!lastEvictNanos.compareAndSet(previous, now)) {
            return
        }
        for ((k, expiry) in map) {
            if (now - expiry >= 0L) {
                map.remove(k, expiry)
            }
        }
    }

    private data class SkipKey(val serviceId: String, val context: String, val aggregate: String)
    private data class NodeKey(val serviceId: String, val nodeId: String)

    companion object {
        val DEFAULT_MISMATCH_SKIP_TTL: Duration = Duration.ofSeconds(60)
        val DEFAULT_COOLDOWN_TTL: Duration = Duration.ofSeconds(8)
        const val DEFAULT_MAX_TABLES: Int = 1024
        const val DEFAULT_MAX_SKIP_ENTRIES: Int = 4096
        const val DEFAULT_MAX_COOLDOWN_ENTRIES: Int = 4096
        const val DEFAULT_EVICT_THROTTLE_NANOS: Long = 1_000_000_000L
    }
}
