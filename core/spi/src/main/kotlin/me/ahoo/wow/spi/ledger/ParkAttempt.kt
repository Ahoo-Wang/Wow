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

package me.ahoo.wow.spi.ledger

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.id.GlobalIdGenerator

/**
 * The single lost-answer detector for one writer's attempts to park an aggregate in [FailureLedger].
 *
 * Each call to [run] mints a fresh [ParkedAggregate.parkingId] and records it before invoking [write]. If a prior try
 * applied to the ledger and lost its answer, a later try receives [Parking.Refused] holding that earlier `parkingId`
 * and converts it into [Parking.Changed] — recognizing its own write without inspecting wall-clock timestamps,
 * reasons, or versions. Because every try uses a distinct id, an entry resolved between tries never reappears under
 * the resolved id (#10958). Meeting another writer's entry clears the remembered ids so only tries after that point
 * can match.
 */
@InternalWowApi
class ParkAttempt(private val ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7) {
    private val tried = HashSet<String>()

    /** Runs one park [write] with a freshly minted `parkingId`, recognizing any earlier unanswered try's id. */
    suspend fun run(write: suspend (parkingId: String) -> Parking): Parking {
        val id = nextId()
        val outcome = write(id)
        if (outcome !is Parking.Refused) {
            return outcome
        }
        val held = outcome.held
        val own = synchronized(tried) {
            val matched = held.parkingId != id && held.parkingId in tried
            if (!matched) {
                tried.clear()
            }
            matched
        }
        return if (own) Parking.Changed(null, held) else outcome
    }

    /** Whether [parkingId] was minted by an earlier unanswered try of this attempt (distinct from [currentId]). */
    fun isEarlierTry(parkingId: String, currentId: String): Boolean =
        parkingId != currentId && synchronized(tried) { parkingId in tried }

    private fun nextId(): String {
        val id = ids.next()
        synchronized(tried) { tried += id }
        return id
    }
}
