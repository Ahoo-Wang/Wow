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

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How long this node leaves a table alone, by its [K], once its rebuild left incomplete snapshots in it that only a
 * node of a newer release completes ([SnapshotRebuildLoop]): [FIRST], and twice as long each time, up to [LONGEST]. In
 * a rolling upgrade the newer node takes the table in the first wait. With none left, after a rollback, each try replays
 * every such snapshot again for nothing, so they come ever less often, and never end: what else is pending in the table
 * is this node's to rewrite. An access walk that met an aggregate only such a node stamps is left alone alike, by its
 * type and claim epoch, but for the pages it still has to stamp ([me.ahoo.wow.runtime.access.PartialScans]).
 */
internal class RebuildWaits<K : Any>(private val time: TimeSource) {
    /** A wait of [length] that ends [at]. */
    private class Wait(val length: Duration, val at: TimeMark)

    private val waits = ConcurrentHashMap<K, Wait>()

    /** Whether the table [key] is left alone now. */
    fun waiting(key: K): Boolean = waits[key]?.at?.hasNotPassedNow() == true

    /** Leaves the table [key] alone from now on, the [FIRST] wait again once a try [progressed]; how long. */
    fun wait(key: K, progressed: Boolean): Duration {
        val last = waits[key]?.takeUnless { progressed }
        val length = last?.let { minOf(it.length * 2, LONGEST) } ?: FIRST
        waits[key] = Wait(length, time.markNow() + length)
        return length
    }

    /** Leaves the table [key] alone no longer, and its next wait is the [FIRST]. */
    fun end(key: K) {
        waits -= key
    }

    /** Ends every wait. */
    fun clear() = waits.clear()

    companion object {
        val FIRST: Duration = 1.minutes
        val LONGEST: Duration = 15.minutes
    }
}
