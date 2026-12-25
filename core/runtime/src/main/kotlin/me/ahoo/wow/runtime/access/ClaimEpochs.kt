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

package me.ahoo.wow.runtime.access

import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.concurrent.ConcurrentHashMap

/**
 * Monotonic cache of the latest observed claim epoch per [K]: [learn] only moves forward, and [get] returns the epoch
 * only when the latest known claim belongs to this node's model and [held] confirms this node's model membership is
 * still live; otherwise returns `0`.
 */
@InternalWowApi
class ClaimEpochs<K : Any>(private val held: () -> Boolean = { true }) {
    private val entries = ConcurrentHashMap<K, Entry>()

    /** Records [epoch] for [key] as [own] (this node's model) or foreign, moving only forward. */
    fun learn(key: K, epoch: Int, own: Boolean) {
        if (epoch <= 0) return
        entries.compute(key) { _, current ->
            if (current == null || epoch > current.epoch) Entry(epoch, own) else current
        }
    }

    /**
     * This node's current claim epoch for [key], or `0` when unknown, foreign, or this node's model membership is not
     * [held].
     */
    fun get(key: K): Int {
        if (!held()) return 0
        return entries[key]?.takeIf { it.own }?.epoch ?: 0
    }

    /** Drops all cached claim epochs (e.g. when re-entering model membership after a lapse). */
    fun clear() {
        entries.clear()
    }

    private class Entry(val epoch: Int, val own: Boolean)
}
