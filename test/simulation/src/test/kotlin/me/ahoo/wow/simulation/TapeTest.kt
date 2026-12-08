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

package me.ahoo.wow.simulation

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TapeTest {
    @Test
    fun `a draw reads the next value within its bound, and 0 past the end`() {
        val tape = Tape(intArrayOf(7, 12, 3))
        tape.draw(5).assert().isEqualTo(2)
        tape.draw(100).assert().isEqualTo(12)
        tape.between(10..12).assert().isEqualTo(10)
        tape.draw(9).assert().isZero()
        tape.chance(10).assert().isFalse()
        tape.drawn.assert().isEqualTo(5)
        tape.read().toList().assert().containsExactly(7, 12, 3)
    }

    @Test
    fun `a chance comes out true only for a value at its top`() {
        Tape(intArrayOf(89, 90)).run {
            chance(10).assert().isFalse()
            chance(10).assert().isTrue()
        }
    }

    @Test
    fun `the part read is all a replay needs`() {
        val tape = Tape(intArrayOf(1, 2, 3, 4))
        tape.draw(10)
        tape.read().toList().assert().containsExactly(1)
    }

    @Test
    fun `a random tape is the same for one seed, and written as it is read`() {
        val tape = Tape.random(42, length = 16)
        Tape.random(42, length = 16).toString().assert().isEqualTo(tape.toString())
        Tape.random(43, length = 16).toString().assert().isNotEqualTo(tape.toString())
        Tape.parse(tape.toString()).toString().assert().isEqualTo(tape.toString())
        Tape.parse(" 3, ,5,\n").toString().assert().isEqualTo("3,5")
        tape.toString().split(',').map { it.toInt() }.all { it in 0 until Tape.MAX_VALUE }.assert().isTrue()
    }

    @Test
    fun `a draw has at least one option`() {
        assertThrows<IllegalArgumentException> { Tape(intArrayOf()).draw(0) }
    }
}
