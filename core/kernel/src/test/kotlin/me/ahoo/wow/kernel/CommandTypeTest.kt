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

/** A command type is named, and is a value of its name, its class and its former names. */
class CommandTypeTest {
    @Test
    fun `a blank name should be refused`() {
        assertThrows<IllegalArgumentException> { CommandType(" ", String::class.java) }
            .message.assert().isEqualTo("A command type needs a name.")
    }

    @Test
    fun `a command type should be equal by its name, its class and its former names`() {
        val place = CommandType("shop.order.Place", String::class.java, setOf("shop.order.Submit"))
        place.equals(place).assert().isTrue()
        place.assert().isEqualTo(CommandType("shop.order.Place", String::class.java, setOf("shop.order.Submit")))
        place.hashCode().assert()
            .isEqualTo(CommandType("shop.order.Place", String::class.java, setOf("shop.order.Submit")).hashCode())
        place.assert().isNotEqualTo(CommandType("shop.order.Place", String::class.java))
        place.equals("shop.order.Place").assert().isFalse()
    }
}
