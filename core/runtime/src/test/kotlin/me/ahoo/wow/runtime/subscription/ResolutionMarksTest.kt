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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/** The marks that fence a park from a ledger read by what a worker resolved since the read (#9781). */
class ResolutionMarksTest {
    private val id = SubscriptionId("shop", "marked")
    private val marks = ResolutionMarks()

    private fun parking(
        id: String,
        failedAt: Long = 10,
        fromVersion: Int = 2,
        parkingId: String = "park-$id-$failedAt",
    ) = ParkedAggregate.of(this.id, cart(id), 0, fromVersion, "failed", failedAt, parkingId = parkingId)

    @Test
    fun `a resolution after a read's mark fences a park from it, one before does not`() {
        marks.reading { first ->
            marks.resolved(id, cart("x"))
            marks.reading { second ->
                marks.resolvedSince(parking("x"), first).assert().isTrue()
                marks.resolvedSince(parking("x"), second).assert().isFalse()
                marks.resolvedSince(parking("y"), first).assert().isFalse()
            }
        }
    }

    @Test
    fun `a resolution of a known parking fences that parking alone, even in the same millisecond`() {
        marks.reading { mark ->
            marks.resolved(id, cart("x"), parking("x", failedAt = 10, fromVersion = 2, parkingId = "p-1"))
            // The parking resolved, and as it stood before its retry moved it past an unrecorded entry.
            marks.resolvedSince(parking("x", failedAt = 10, fromVersion = 2, parkingId = "p-1"), mark).assert().isTrue()
            marks.resolvedSince(parking("x", failedAt = 10, fromVersion = 1, parkingId = "p-1"), mark).assert().isTrue()
            // Parked after it with a new parkingId: even in the same millisecond at the same or earlier version!
            marks.resolvedSince(
                parking("x", failedAt = 10, fromVersion = 1, parkingId = "p-2"),
                mark
            ).assert().isFalse()
            marks.resolvedSince(parking("x", failedAt = 9, fromVersion = 3, parkingId = "p-3"), mark).assert().isFalse()
            marks.resolvedSince(
                parking("x", failedAt = 10, fromVersion = 3, parkingId = "p-1"),
                mark
            ).assert().isFalse()
            marks.resolvedSince(
                parking("x", failedAt = 11, fromVersion = 1, parkingId = "p-4"),
                mark
            ).assert().isFalse()
            // Every resolution recorded since the mark fences its own parking.
            marks.resolved(id, cart("x"), parking("x", failedAt = 20, fromVersion = 4, parkingId = "p-5"))
            marks.resolvedSince(parking("x", failedAt = 10, fromVersion = 2, parkingId = "p-1"), mark).assert().isTrue()
            marks.resolvedSince(parking("x", failedAt = 20, fromVersion = 4, parkingId = "p-5"), mark).assert().isTrue()
            // A resolution of an unknown parking fences every one.
            marks.resolved(id, cart("x"))
            marks.resolvedSince(parking("x", failedAt = 99, fromVersion = 9, parkingId = "p-6"), mark).assert().isTrue()
        }
    }

    @Test
    fun `nothing is marked while no read is open, and the marks are dropped once none is`() {
        marks.resolved(id, cart("x"))
        marks.reading { mark -> marks.resolvedSince(parking("x"), mark - 1).assert().isFalse() }
        marks.reading { marks.resolved(id, cart("x")) }
        marks.reading { mark -> marks.resolvedSince(parking("x"), mark - 1).assert().isFalse() }
    }
}
