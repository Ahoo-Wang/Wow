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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.reservation.ReservationStoreSpec
import org.junit.jupiter.api.Test

class InMemoryReservationStoreTest : ReservationStoreSpec() {
    override fun createStore(): ReservationStore = InMemoryReservationStore()

    @Test
    fun `a store that starts with another's rows goes on alone`(): Unit = runTest {
        val scope = ReservationScope.of(AggregateType("sales", "order"), "t", "order.no")
        val digest = scope.digestOf("NO-1")
        val first = InMemoryReservationStore()
        first.replace(scope, digest, null, "one").assert().isTrue()

        val second = InMemoryReservationStore(first.rows())
        second.read(scope, digest).assert().isEqualTo("one")
        second.replace(scope, digest, "one", "two").assert().isTrue()
        first.read(scope, digest).assert().isEqualTo("one")
        first.replace(scope, digest, "one", null).assert().isTrue()
        second.read(scope, digest).assert().isEqualTo("two")
        first.rows().assert().isEmpty()
    }
}
