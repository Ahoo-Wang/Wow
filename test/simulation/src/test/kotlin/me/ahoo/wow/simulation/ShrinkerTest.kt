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

class ShrinkerTest {
    /** Fails when a 7 comes somewhere before a value of at least 3. */
    private fun fails(tape: IntArray): Boolean {
        val seven = tape.indexOf(7)
        return seven >= 0 && (seven + 1 until tape.size).any { tape[it] >= 3 }
    }

    @Test
    fun `a failing tape shrinks to the smallest that still fails`() {
        val failing = intArrayOf(9, 4, 7, 1, 8, 0, 5, 12, 6, 2, 30, 11)
        val shrinker = Shrinker(fails = ::fails)
        shrinker.shrink(failing).toList().assert().containsExactly(7, 3)
        shrinker.runs.assert().isPositive()
    }

    @Test
    fun `a tape nothing can be taken from is kept`() {
        Shrinker(fails = ::fails).shrink(intArrayOf(7, 3)).toList().assert().containsExactly(7, 3)
    }

    @Test
    fun `it tries at most its bound of candidates`() {
        var tried = 0
        val shrinker = Shrinker(maxRuns = 5) {
            tried++
            fails(it)
        }
        val shrunk = shrinker.shrink(intArrayOf(9, 4, 7, 1, 8, 0, 5, 12, 6, 2, 30, 11))
        tried.assert().isEqualTo(5)
        shrinker.runs.assert().isEqualTo(5)
        fails(shrunk).assert().isTrue()
    }
}
