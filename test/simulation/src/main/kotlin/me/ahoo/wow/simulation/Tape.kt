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

import java.util.SplittableRandom

/**
 * Every choice a run makes, in the order it makes them: the workload, the faults, and each seam's latency and yields.
 * A run is a function of its tape, so a tape that fails is replayed, and shrunk, by itself.
 *
 * [draw] reads the next value modulo its bound; past the end it reads 0. A draw of 0 is always the simplest choice (no
 * latency, no yield, no fault, the first option), so a shorter tape, or one whose values were lowered, is a simpler run:
 * that is what [Shrinker] relies on.
 */
class Tape(values: IntArray) {
    private val values = values.copyOf()

    /** How many draws the run made: the part of the tape it read. */
    var drawn: Int = 0
        private set

    /** The next choice among [bound] options, 0 the simplest. */
    fun draw(bound: Int): Int {
        require(bound > 0) { "A draw has at least one option." }
        val value = if (drawn < values.size) values[drawn] else 0
        drawn++
        return value % bound
    }

    /** Whether the next choice comes out true, [percent] times in a hundred on a random tape; false when it reads 0. */
    fun chance(percent: Int): Boolean = draw(HUNDRED) >= HUNDRED - percent

    /** A value in [range], its first when the draw reads 0. */
    fun between(range: IntRange): Int = range.first + draw(range.last - range.first + 1)

    /** The part of the tape the run read, which is all a replay needs. */
    fun read(): IntArray = values.copyOf(minOf(drawn, values.size))

    override fun toString(): String = values.joinToString(",")

    companion object {
        private const val HUNDRED = 100

        /** The largest value a random tape holds: enough for any bound a run draws. */
        const val MAX_VALUE: Int = 1 shl 16

        /** A tape of [length] values drawn from [seed]. */
        fun random(seed: Long, length: Int = DEFAULT_LENGTH): Tape {
            val random = SplittableRandom(seed)
            return Tape(IntArray(length) { random.nextInt(MAX_VALUE) })
        }

        /** A tape written as [toString] writes it. */
        fun parse(text: String): Tape =
            Tape(text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray())

        const val DEFAULT_LENGTH: Int = 8_192
    }
}
