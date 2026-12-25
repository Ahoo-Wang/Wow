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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import java.time.Clock

/**
 * The attempts of one writer to park an aggregate in the failure ledger, across lost answers and concurrent resolutions
 * (#10879, #10958).
 *
 * Each try writes at a failure time strictly later than every parking the writer knows of (its own earlier tries and
 * any other writer's entry it met), so an entry recorded again after a parking was resolved is never taken by ops for a
 * late record of the resolved one. Every time tried since another writer's entry was last met is remembered until a
 * try settles, so a retry after one or more lost answers still recognises its own standing entry as [Parking.Changed]
 * without mistaking another writer's same-millisecond entry for its own.
 */
internal class ParkTries(private val clock: Clock, private val first: Long = clock.millis()) {
    /** Failure times of the tries made since another writer's parking was last met: the ledger may hold any of them. */
    private val tried = ArrayList<Long>()
    private var latest: Long? = null

    /** A failure time strictly later than every parking known here, or [first] before any try has been made. */
    fun later(): Long = synchronized(this) {
        (latest?.let { maxOf(clock.millis(), it + 1) } ?: first).also { latest = it }
    }

    /**
     * Tries to park the entry built for the next failure time: returns [Parking.Changed] when the ledger took this try
     * or still holds one of this writer's earlier unanswered tries, and [Parking.Refused] for another writer's parking.
     */
    suspend fun park(entries: ParkedAggregates, entryAt: (Long) -> ParkedAggregate): Parking {
        val at = begin()
        val parked = entries.park(entryAt(at))
        if (parked !is Parking.Refused) {
            return parked
        }
        val held = parked.held
        return if (matched(at, held, entryAt)) Parking.Changed(null, held) else parked
    }

    private fun begin(): Long = synchronized(this) {
        later().also { tried += it }
    }

    private fun matched(at: Long, held: ParkedAggregate, entryAt: (Long) -> ParkedAggregate): Boolean =
        synchronized(this) {
            if (held.failedAt != at && held.failedAt in tried && held.isOf(entryAt(held.failedAt))) {
                true
            } else {
                tried.clear()
                latest = maxOf(checkNotNull(latest), held.failedAt)
                false
            }
        }
}
