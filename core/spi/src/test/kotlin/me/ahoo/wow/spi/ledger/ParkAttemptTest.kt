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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * [ParkAttempt] recognizes a prior try's unanswered write by its minted `parkingId`, without relying on wall-clock
 * timestamps or matching fields, and never mistakes another writer's entry or a resolved-and-reparked entry for its
 * own (#10958).
 */
class ParkAttemptTest {
    private val subscription = SubscriptionId("shop", "Projector.on")
    private val ref = AggregateType("shop", "order").ref("tenant", "o-1")

    private fun entry(parkingId: String, fromVersion: Int = 1, failedAt: Long = 100L) = ParkedAggregate.of(
        subscription = subscription,
        ref = ref,
        partition = 0,
        fromVersion = fromVersion,
        reason = "boom",
        failedAt = failedAt,
        parkingId = parkingId,
    )

    private fun sequentialIds(prefix: String = "pid"): GlobalIdGenerator {
        val counter = AtomicInteger(0)
        return GlobalIdGenerator { "$prefix-${counter.incrementAndGet()}" }
    }

    @Test
    fun `recognizes an earlier unanswered try's parkingId as Changed regardless of timestamp`(): Unit = runBlocking {
        val attempt = ParkAttempt(sequentialIds())
        var landed: ParkedAggregate? = null

        // First try lands in storage and loses its answer (throws).
        runCatching {
            attempt.run { id ->
                landed = entry(id, failedAt = 500L)
                throw IllegalStateException("lost answer")
            }
        }
        // Second try sees the earlier try's id in Refused and turns it into Changed(null, landed).
        val recovered = attempt.run { id ->
            id.assert().isEqualTo("pid-2")
            Parking.Refused(landed!!)
        }
        recovered.assert().isEqualTo(Parking.Changed(null, landed))
    }

    @Test
    fun `does not claim another writer's entry even with identical version, reason, and failedAt`(): Unit = runBlocking {
        val attempt = ParkAttempt(sequentialIds("mine"))
        val other = entry(parkingId = "other-1", fromVersion = 1, failedAt = 100L)

        runCatching {
            attempt.run { throw IllegalStateException("lost before write") }
        }
        val outcome = attempt.run { Parking.Refused(other) }
        outcome.assert().isEqualTo(Parking.Refused(other))
    }

    @Test
    fun `clears remembered ids after meeting another writer's entry or completing`(): Unit = runBlocking {
        val attempt = ParkAttempt(sequentialIds("try"))
        var firstId = ""
        runCatching {
            attempt.run { id ->
                firstId = id
                throw IllegalStateException("lost")
            }
        }
        // Meeting another writer's entry clears remembered ids.
        val other = entry(parkingId = "foreign")
        attempt.run { Parking.Refused(other) }.assert().isEqualTo(Parking.Refused(other))

        // Even if firstId somehow reappeared later, it is no longer recognized.
        val stale = entry(parkingId = firstId)
        attempt.run { Parking.Refused(stale) }.assert().isEqualTo(Parking.Refused(stale))

        // A direct Changed outcome passes through unchanged and stays recognized if a later step retries (#10879).
        val fresh = entry(parkingId = "try-4")
        attempt.run { id ->
            id.assert().isEqualTo("try-4")
            Parking.Changed(null, fresh)
        }.assert().isEqualTo(Parking.Changed(null, fresh))
        attempt.run { Parking.Refused(fresh) }.assert().isEqualTo(Parking.Changed(null, fresh))
    }

    @Test
    fun `nextFailedAt advances strictly past earlier tries, foreign entries, and placed entries`(): Unit = runBlocking {
        val attempt = ParkAttempt(sequentialIds("ts"))
        attempt.nextFailedAt(100L).assert().isEqualTo(100L)
        attempt.nextFailedAt(100L).assert().isEqualTo(101L)
        attempt.nextFailedAt(90L).assert().isEqualTo(102L)

        // Meeting a foreign entry ahead of the clock advances the floor to that entry's failedAt.
        val foreign = entry(parkingId = "other", failedAt = 500L)
        attempt.run { Parking.Refused(foreign) }.assert().isEqualTo(Parking.Refused(foreign))
        attempt.nextFailedAt(100L).assert().isEqualTo(501L)

        // A Changed outcome whose placed entry has a later failedAt also advances the floor.
        val placed = entry(parkingId = "ts-2", failedAt = 900L)
        attempt.run { Parking.Changed(null, placed) }.assert().isEqualTo(Parking.Changed(null, placed))
        attempt.nextFailedAt(100L).assert().isEqualTo(901L)
    }
}
