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

package me.ahoo.wow.kernel

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** An event type's revision starts at 1 and its upgrades lead up to it, from below. */
class EventTypeTest {
    private val upgrade = EventUpgrade { it }

    @Test
    fun `a revision below 1 should be refused`() {
        assertThrows<IllegalArgumentException> { EventType("Placed", 0, String::class.java) }
            .message.assert().isEqualTo("An event revision starts at 1.")
    }

    @Test
    fun `an upgrade from the revision itself or from below 1 should be refused`() {
        assertThrows<IllegalArgumentException> {
            EventType("Placed", 2, String::class.java, mapOf(1 to upgrade, 2 to upgrade))
        }.message.assert().isEqualTo("Placed has an upgrade beyond its revision.")
        assertThrows<IllegalArgumentException> {
            EventType("Placed", 2, String::class.java, mapOf(0 to upgrade, 1 to upgrade))
        }.message.assert().isEqualTo("Placed has an upgrade beyond its revision.")
    }

    @Test
    fun `an event type should be equal to itself`() {
        val placed = EventType("Placed", 2, String::class.java, mapOf(1 to upgrade))
        placed.equals(placed).assert().isTrue()
    }
}
