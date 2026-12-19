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
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/** The marks that fence a park from a ledger read by what a worker resolved since the read (#9781). */
class ResolutionMarksTest {
    private val id = SubscriptionId("shop", "marked")
    private val marks = ResolutionMarks()

    @Test
    fun `a resolution after a read's mark fences a park from it, one before does not`() {
        marks.reading { first ->
            marks.resolved(id, cart("x"))
            marks.reading { second ->
                marks.resolvedSince(id, cart("x"), first).assert().isTrue()
                marks.resolvedSince(id, cart("x"), second).assert().isFalse()
                marks.resolvedSince(id, cart("y"), first).assert().isFalse()
            }
        }
    }

    @Test
    fun `nothing is marked while no read is open, and the marks are dropped once none is`() {
        marks.resolved(id, cart("x"))
        marks.reading { mark -> marks.resolvedSince(id, cart("x"), mark - 1).assert().isFalse() }
        marks.reading { marks.resolved(id, cart("x")) }
        marks.reading { mark -> marks.resolvedSince(id, cart("x"), mark - 1).assert().isFalse() }
    }
}
