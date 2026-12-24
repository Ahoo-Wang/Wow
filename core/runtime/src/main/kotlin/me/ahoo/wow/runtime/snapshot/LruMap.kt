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

package me.ahoo.wow.runtime.snapshot

import me.ahoo.wow.runtime.Stripes
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * At most [capacity] entries, evicting the least recently used; safe to use from any thread.
 *
 * A large map is striped by key hash into up to [STRIPES] independent LRU stripes so concurrent partition workers do
 * not contend on one global lock; a small map (below two stripes' [STRIPE_SHARE]) stays one exact LRU.
 *
 * What a caller learned before a [clear] can be kept out after it: read the [generation] first, then put with [putIn],
 * which puts nothing once the map was cleared since.
 */
internal class LruMap<K : Any, V : Any>(private val capacity: Int) {
    init {
        require(capacity >= 1) { "An LRU map holds at least one entry." }
    }

    private val stripes: Array<Stripe<K, V>> = Stripes.of(capacity, STRIPE_SHARE, STRIPES).let { count ->
        Array(count) { index -> Stripe(Stripes.share(capacity, count, index)) }
    }

    private val cleared = AtomicLong()

    /** How many times the map was [clear]ed: what [putIn] puts by. */
    val generation: Long get() = cleared.get()

    val size: Int get() = stripes.sumOf { it.size }

    operator fun get(key: K): V? = stripe(key)[key]

    operator fun set(key: K, value: V) {
        stripe(key)[key] = value
    }

    /**
     * Puts [value] at [key] unless the map was [clear]ed since [generation] was read; whether it did. The generation is
     * compared under the stripe's lock and raised before a clear takes any, so a put either sees the clear, or is in its
     * stripe before the clear empties it.
     */
    fun putIn(generation: Long, key: K, value: V): Boolean =
        stripe(key).putIf(key, value) { cleared.get() == generation }

    fun remove(key: K): V? = stripe(key).remove(key)

    /** Removes and returns the value of [key] when [predicate] holds for it. */
    fun removeIf(key: K, predicate: (V) -> Boolean): V? = stripe(key).removeIf(key, predicate)

    /** Removes every entry whose key satisfies [predicate]. */
    fun removeAll(predicate: (K) -> Boolean) {
        stripes.forEach { it.removeAll(predicate) }
    }

    /** Removes every entry, and keeps out what [putIn] puts by a [generation] read before. */
    fun clear() {
        cleared.incrementAndGet()
        stripes.forEach { it.clear() }
    }

    private fun stripe(key: K): Stripe<K, V> = stripes[Stripes.index(key.hashCode(), stripes.size)]

    private class Stripe<K : Any, V : Any>(private val capacity: Int) {
        private val lock = ReentrantLock()
        private val entries = object : LinkedHashMap<K, V>(INITIAL, LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > capacity
        }

        val size: Int get() = lock.withLock { entries.size }

        operator fun get(key: K): V? = lock.withLock { entries[key] }

        operator fun set(key: K, value: V) {
            lock.withLock { entries[key] = value }
        }

        inline fun putIf(key: K, value: V, holds: () -> Boolean): Boolean = lock.withLock {
            holds().also { if (it) entries[key] = value }
        }

        fun remove(key: K): V? = lock.withLock { entries.remove(key) }

        fun removeIf(key: K, predicate: (V) -> Boolean): V? = lock.withLock {
            entries[key]?.takeIf(predicate)?.also { entries.remove(key) }
        }

        fun removeAll(predicate: (K) -> Boolean) {
            lock.withLock {
                entries.keys.removeIf(predicate)
            }
        }

        fun clear() = lock.withLock { entries.clear() }
    }

    private companion object {
        const val INITIAL = 16
        const val LOAD_FACTOR = 0.75f
        const val STRIPES = 64
        const val STRIPE_SHARE = 64
    }
}
