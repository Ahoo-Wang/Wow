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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import org.junit.jupiter.api.Test

/** Unit tests for [PostgresIdentifiers.scanPrefix] and [PostgresIdentifiers.matchesContext]. */
class PostgresIdentifiersMatchTest {
    @Test
    fun `normal and hyphenated contexts match their own tables and reject sibling prefixes`() {
        val shop = PostgresTimerTables("shop")
        shop.scanPrefix.assert().isEqualTo("wow_timer__shop__")
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop", "order")).assert().isTrue()
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop", "order-item")).assert().isTrue()
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop", "a".repeat(80))).assert().isTrue()
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop-cart", "order")).assert().isFalse()
        shop.matchesContext("wow_timer_aggregate").assert().isFalse()

        val hyphen = PostgresTimerTables("my-shop")
        hyphen.scanPrefix.assert().isEqualTo("wow_timer__my_shop__")
        hyphen.matchesContext(PostgresIdentifiers.of("wow_timer", "my-shop", "order")).assert().isTrue()
    }

    @Test
    fun `boundary-length and truncated contexts match both untruncated and hashed tables without false positives`() {
        val boundary = "c".repeat(41)
        val boundaryTables = PostgresTimerTables(boundary)
        val untruncated = PostgresIdentifiers.of("wow_timer", boundary, "order")
        val truncated = PostgresIdentifiers.of("wow_timer", boundary, "a".repeat(30))
        val sibling = PostgresIdentifiers.of("wow_timer", "$boundary-x", "order")

        untruncated.startsWith(boundaryTables.scanPrefix).assert().isTrue()
        truncated.startsWith(boundaryTables.scanPrefix).assert().isTrue()
        boundaryTables.matchesContext(untruncated).assert().isTrue()
        boundaryTables.matchesContext(truncated).assert().isTrue()
        boundaryTables.matchesContext(sibling).assert().isFalse()

        val longContext = "l".repeat(50)
        val longTables = PostgresTimerTables(longContext)
        val longHashed = PostgresIdentifiers.of("wow_timer", longContext, "order")
        longHashed.startsWith(longTables.scanPrefix).assert().isTrue()
        longTables.matchesContext(longHashed).assert().isTrue()
        longTables.matchesContext("wow_timer__${"l".repeat(43)}_notahash").assert().isFalse()
        longTables.matchesContext("wow_timer__other__order").assert().isFalse()
    }
}
