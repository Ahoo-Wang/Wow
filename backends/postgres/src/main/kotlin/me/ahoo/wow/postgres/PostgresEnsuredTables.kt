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

package me.ahoo.wow.postgres

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The per-type PostgreSQL tables a store has confirmed exist, by key: once confirmed, subsequent lookups read the map
 * lock-free with no database query. Concurrent first uses of one key serialize on a [ReentrantLock] (no virtual-thread
 * carrier pinning). When [ensure] returns `null` (a missing table under `ddl: none`), nothing is cached — not even
 * transiently — so context-wide reads (`values`) never include a missing table and a later-created table is confirmed
 * on its next use.
 */
internal class PostgresEnsuredTables<K : Any, T : Any> {
    private val ensured = ConcurrentHashMap<K, T>()
    private val locks = ConcurrentHashMap<K, ReentrantLock>()

    /** The tables confirmed to exist so far. */
    val values: Collection<T> get() = ensured.values

    /**
     * Returns the confirmed table for [key], running [ensure] under [key]'s lock when not yet confirmed. Returns
     * `null` without caching when [ensure] returns `null`.
     */
    fun getIfPresent(key: K, ensure: () -> T?): T? = ensured[key]
        ?: locks.computeIfAbsent(key) { ReentrantLock() }.withLock {
            ensured[key] ?: ensure()?.also { ensured[key] = it }
        }

    /** Forgets [value] for [key], so its next use confirms the table again. */
    fun forget(key: K, value: T) {
        ensured.remove(key, value)
    }

    /** Forgets any cached table for [key] without re-ensuring it. */
    fun forget(key: K) {
        ensured.remove(key)
    }
}
