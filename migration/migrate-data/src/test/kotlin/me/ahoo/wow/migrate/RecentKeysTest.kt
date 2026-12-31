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

package me.ahoo.wow.migrate

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The window of recorded keys the reservation import, its convergence and its comparison hold (#9851). */
class RecentKeysTest {
    private val owner = AggregateType("example", "order").ref("(0)", "o-1")
    private val scope = ReservationScope.of(owner.type, ReservationScope.SYSTEM_TENANT, "order.no")

    private fun key(n: Int) = ImportedKey.of("order_no", "NO-$n", scope, owner)

    @Test
    fun `the window holds a few pages of keys, however many go through it`() {
        val window = RecentKeys.ofPages(pageSize = 2)
        (1..100_000).forEach { window.add(key(it)).assert().isTrue() }
        window.size.assert().isEqualTo(6)
    }

    @Test
    fun `a key repeated within the window is told apart and is the newest again, one repeated beyond it is new`() {
        val window = RecentKeys.ofPages(pageSize = 1)
        window.add(key(1)).assert().isTrue()
        window.add(key(2)).assert().isTrue()
        window.add(key(1)).assert().isFalse()
        window.add(key(3)).assert().isTrue()
        window.add(key(4)).assert().isTrue()
        // key(1), seen again after key(2), is newer than it: key(2) was the oldest of the three, and has gone.
        window.add(key(1)).assert().isFalse()
        window.add(key(2)).assert().isTrue()
        window.add(key(4)).assert().isFalse()
    }

    /** A page size a checkpoint recorded before it had a bound: three pages of it are more than an Int counts. */
    @Test
    fun `a window whose pages overflow an Int holds the keys added`() {
        val window = RecentKeys.ofPages(pageSize = 1_300_000_000)
        (1..100).forEach { window.add(key(it)).assert().isTrue() }
        window.size.assert().isEqualTo(100)
        (1..100).forEach { window.add(key(it)).assert().isFalse() }
    }

    @Test
    fun `a window that holds no key is refused`() {
        assertThrows<IllegalArgumentException> { RecentKeys.ofPages(0) }.message.assert()
            .isEqualTo("A page holds at least one key.")
        assertThrows<IllegalArgumentException> { RecentKeys(capacity = 0) }.message.assert()
            .isEqualTo("A window holds at least one key.")
        RecentKeys(capacity = 1).add(key(1)).assert().isTrue()
    }
}
