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

package me.ahoo.wow.runtime

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.StateCache
import me.ahoo.wow.kernel.StateSizes
import me.ahoo.wow.spi.log.Partitioner
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A [StateCache] of at most [capacity] aggregates and [maxBytes] of their estimated size ([weigh]),
 * evicting the least recently used while either is passed. Taking a state out (for a command) frees its room until the
 * command puts it back, weighed again then. [invalidate] drops a partition's states when the node acquires or releases
 * it, scanning every stripe; [dropBefore] drops one state behind the log, under its stripe's lock.
 *
 * A state taken out leaves an *out* entry in its place, and so does a miss: it holds no state and no bytes, is no hit
 * for a later [take], and counts toward neither bound, so it never pushes a cached state out. It keeps what was
 * learned while the command held the state: the highest version [dropBefore] named, or that [invalidate] dropped its
 * partition. [put] turns it back into a cached state unless that says the state is behind, and then leaves it out; a
 * put that finds no entry (its out entry evicted) is refused as well, so losing one only costs the next command a
 * reload. A state [dropBefore] drops leaves an out entry too, holding the notice. Either way a later put of the same
 * execution (a batch's next member) at or after the version the notice named still caches its state.
 *
 * An out entry whose command ends without a put (a failure, a run without the lease, an explicit drop) stays until
 * the aggregate's next take, which starts it afresh (the command loads the log after it), or until it is evicted:
 * passed by a put that makes room, in its turn of the access order like a state (freeing none), or as the eldest
 * past [OUT_ROOM] out entries in its stripe, found in constant time from the stripe's own list of out entries in the
 * order they were made. A take in flight is among the youngest entries, since taking moves an entry to the end of
 * both orders: it is evicted before its put when its stripe's whole room of states was put after it, or more than
 * [OUT_ROOM] other out entries were made in its stripe after it. Either costs only a reload. At most [OUT_ROOM] out
 * entries a stripe are kept, each a map entry and a small object beside the key: they are not counted in [bytes].
 *
 * A large cache is striped by aggregate: each of up to [Stripes.MAX] stripes is an LRU of its share of
 * the bounds under its own lock, so the commands of different aggregates rarely take the same lock. Eviction is then
 * least recently used within a stripe; a cache smaller than two stripes' minimum is one exact LRU.
 */
@InternalWowApi
class LruStateCache(
    private val capacity: Int = Int.MAX_VALUE,
    private val maxBytes: Long = Long.MAX_VALUE,
    /** The estimated bytes of a state, weighed when it is put: its class's measured size ([StateSizes]) on a node. */
    private val weigh: (CachedState) -> Long = CachedState::bytes,
    /** Called for each state evicted to make room, from the putting thread: a metric hook. */
    private val evicted: () -> Unit = {},
) : StateCache {
    init {
        require(capacity >= 1) { "A state cache holds at least one state." }
        require(maxBytes >= CachedState.STATE_BYTES) { "A state cache holds at least one state's bytes." }
        require(capacity < Int.MAX_VALUE || maxBytes < Long.MAX_VALUE) { "A state cache is bounded." }
    }

    /** Striped by the most states it may hold: its capacity, or as many as its bytes hold at their smallest. */
    private val stripes: Array<Stripe> =
        stripesOf(Stripes.of(minOf(capacity.toLong(), maxBytes / CachedState.STATE_BYTES).toInt()))

    private fun stripesOf(count: Int): Array<Stripe> = Array(count) { index ->
        Stripe(
            if (capacity == Int.MAX_VALUE) Int.MAX_VALUE else Stripes.share(capacity, count, index),
            if (maxBytes == Long.MAX_VALUE) Long.MAX_VALUE else maxBytes / count,
            evicted,
        )
    }

    /** The states it holds; out entries are not counted. */
    val size: Int get() = stripes.sumOf { it.size }

    /** The estimated bytes of the states it holds. */
    val bytes: Long get() = stripes.sumOf { it.bytes }

    /** The out entries it keeps: states taken out or dropped, and misses, not put back yet. */
    internal val outs: Int get() = stripes.sumOf { it.outs }

    override fun take(ref: AggregateRef): CachedState? = Stripes.pick(stripes, ref).take(ref)

    override fun put(ref: AggregateRef, state: CachedState) {
        // Weighed outside the stripe's lock.
        Stripes.pick(stripes, ref).put(ref, state, weigh(state))
    }

    override fun invalidate(partition: Int, partitions: Int) {
        stripes.forEach { stripe -> stripe.invalidate { Partitioner.partitionOf(it, partitions) == partition } }
    }

    override fun dropBefore(ref: AggregateRef, version: Int): Boolean =
        Stripes.pick(stripes, ref).dropBefore(ref, version)

    /**
     * The entry of the aggregate [ref]: its [state] with the [bytes] it was weighed at when put, or, while [state] is
     * null, an out entry: [version] the version of the state taken out or dropped (0 for a miss), [behind] the highest
     * version a stream of the aggregate is known to have in the log since (0 for none, [Int.MAX_VALUE] once its
     * partition was invalidated), and its place among the stripe's out entries ([older], [younger]).
     */
    private class Held(val ref: AggregateRef, var state: CachedState?, var bytes: Long) {
        var version = 0
        var behind = 0
        var older: Held? = null
        var younger: Held? = null
    }

    private class Stripe(
        private val capacity: Int,
        private val maxBytes: Long,
        private val evicted: () -> Unit,
    ) {
        private val lock = ReentrantLock()
        private val states = LinkedHashMap<AggregateRef, Held>(INITIAL, LOAD_FACTOR, true)
        private var held = 0L
        private var cached = 0
        private var out = 0

        /** The out entries, from the one made first ([oldestOut]) to the one made last ([youngestOut]). */
        private var oldestOut: Held? = null
        private var youngestOut: Held? = null

        val size: Int get() = lock.withLock { cached }

        val bytes: Long get() = lock.withLock { held }

        val outs: Int get() = lock.withLock { out }

        fun take(ref: AggregateRef): CachedState? = lock.withLock {
            val entry = states[ref]
            if (entry == null) {
                // A miss: the command loads the state, and its put finds this entry.
                val missed = Held(ref, null, 0)
                states[ref] = missed
                madeOut(missed)
                return@withLock null
            }
            val taken = entry.state
            if (taken == null) {
                // An out entry whose command ended without a put, or a state dropped: no hit. This command loads the
                // log after this take, so what the entry learned before it is in what it loads.
                unlink(entry)
                out--
                entry.version = 0
                entry.behind = 0
                madeOut(entry)
                return@withLock null
            }
            entry.state = null
            entry.version = taken.version
            entry.behind = 0
            held -= entry.bytes
            entry.bytes = 0
            cached--
            madeOut(entry)
            taken
        }

        fun put(ref: AggregateRef, state: CachedState, bytes: Long) {
            lock.withLock {
                // No entry: its out entry was evicted; nothing tells what happened meanwhile.
                val entry = states[ref] ?: return
                if (entry.state == null) {
                    // Behind the log: refused, the entry left out for a later put of the same execution (a batch's
                    // next member) at or after the version the notice named.
                    if (entry.behind > state.version) return
                    unlink(entry)
                    out--
                    cached++
                } else {
                    // Put again in the same execution (a batch's members): the entry is the command's own.
                    held -= entry.bytes
                }
                entry.state = state
                entry.bytes = bytes
                held += bytes
                evict(ref)
            }
        }

        /** [entry], just made an out entry, the youngest; the eldest past [OUT_ROOM] are evicted, never [entry]. */
        private fun madeOut(entry: Held) {
            entry.older = youngestOut
            entry.younger = null
            youngestOut?.younger = entry
            youngestOut = entry
            if (oldestOut == null) oldestOut = entry
            out++
            while (out > OUT_ROOM) {
                val eldest = checkNotNull(oldestOut) { "The stripe counts more out entries than it lists." }
                states.remove(eldest.ref)
                unlink(eldest)
                out--
            }
        }

        /** Takes [entry] out of the list of out entries. */
        private fun unlink(entry: Held) {
            val older = entry.older
            val younger = entry.younger
            if (older == null) oldestOut = younger else older.younger = younger
            if (younger == null) youngestOut = older else younger.older = older
            entry.older = null
            entry.younger = null
        }

        /** Evicts the least recently used states, never [ref]'s, while the stripe holds more than its bounds. */
        private fun evict(ref: AggregateRef) {
            if (cached <= capacity && held <= maxBytes) return
            val eldest = states.entries.iterator()
            while ((cached > capacity || held > maxBytes) && eldest.hasNext()) {
                val entry = eldest.next()
                // The state just put stays, the eldest is evicted first: it is the last in access order.
                if (entry.key == ref) break
                eldest.remove()
                val value = entry.value
                if (value.state == null) {
                    // Used less recently than every state after it: evicted in its turn, and frees no room.
                    unlink(value)
                    out--
                    continue
                }
                cached--
                held -= value.bytes
                evicted()
            }
        }

        /**
         * Whether it dropped a cached state, or was the first to tell a state taken out that it is behind: a miss's
         * entry, or one already told, counts for nothing more.
         */
        fun dropBefore(ref: AggregateRef, version: Int): Boolean = lock.withLock {
            val entry = states[ref] ?: return@withLock false
            val state = entry.state
            if (state == null) {
                // Out: its put is refused unless it puts a state at this version or after it.
                val first = entry.version > 0 && entry.behind <= entry.version && version > entry.version
                if (version > entry.behind) entry.behind = version
                return@withLock first
            }
            if (state.version >= version) {
                return@withLock false
            }
            // Dropped, keeping the notice: a put of this execution at this version or after it still caches.
            entry.state = null
            entry.version = state.version
            entry.behind = version
            held -= entry.bytes
            entry.bytes = 0
            cached--
            madeOut(entry)
            true
        }

        /** Drops the states [matches] names, and marks their out entries so that no put brings one back. */
        fun invalidate(matches: (AggregateRef) -> Boolean) {
            lock.withLock {
                val all = states.entries.iterator()
                while (all.hasNext()) {
                    val entry = all.next()
                    if (!matches(entry.key)) continue
                    val value = entry.value
                    if (value.state == null) {
                        value.behind = Int.MAX_VALUE
                    } else {
                        all.remove()
                        cached--
                        held -= value.bytes
                    }
                }
            }
        }
    }

    internal companion object {
        private const val INITIAL = 16
        private const val LOAD_FACTOR = 0.75f

        /**
         * The out entries a stripe keeps at most. The node's commands in flight are bounded by
         * `wow.executor.max-in-flight` ([InFlightLimit.DEFAULT_MAX] by default), and a full cache has up to
         * [Stripes.MAX] stripes: under the default bound spread evenly over them, a stripe holds about half this
         * many takes in flight. Past it a take is evicted before its put, which costs a reload. Each out entry is a
         * map entry and a small object beside the key: at most about 1.6 MB a cache of sixteen stripes.
         */
        const val OUT_ROOM: Int = 512
    }
}

internal object Stripes {
    const val MAX: Int = 16
    const val MIN_SHARE: Int = 256
    private const val FIBONACCI_HASH: Int = 0x9e3779b9.toInt()

    /** How many stripes hold [capacity]: shares of at least [minShare], at most [max] of them. */
    fun of(capacity: Int, minShare: Int = MIN_SHARE, max: Int = MAX): Int = (capacity / minShare).coerceIn(1, max)

    /** The capacity of stripe [index] of [count]: [capacity] spread evenly, the remainder over the first ones. */
    fun share(capacity: Int, count: Int, index: Int): Int = capacity / count + if (index < capacity % count) 1 else 0

    /**
     * Picks a stripe index in `0 until count` using high-bit Fibonacci mixing so stripe selection is independent of
     * `HashMap`'s low bucket bits (`(h ^ (h >>> 16)) & (cap - 1)`).
     */
    fun index(hashCode: Int, count: Int): Int {
        if (count == 1) return 0
        val mixed = ((hashCode xor (hashCode ushr 16)) * FIBONACCI_HASH) ushr 16
        return if (count and (count - 1) == 0) {
            mixed and (count - 1)
        } else {
            mixed % count
        }
    }

    fun <T> pick(stripes: Array<T>, ref: AggregateRef): T = stripes[index(ref.hashCode(), stripes.size)]
}
