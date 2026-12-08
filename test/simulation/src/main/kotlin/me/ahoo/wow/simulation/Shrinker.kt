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

/**
 * Makes a failing tape small: the workload, the faults and the interleaving shrink together, since all are draws of
 * one tape and a draw of 0 is the simplest choice ([Tape]). Each round, while [fails] still holds of the result:
 *
 * 1. cuts the tape to the shortest prefix that fails (a tape reads 0 past its end);
 * 2. zeroes runs of draws, longest first: the choices they made become the simplest, and every later draw keeps its
 *    place, so a latency or a fault goes without moving the rest of the run;
 * 3. deletes runs of draws, longest first;
 * 4. lowers each value (to 0, to half, by one).
 *
 * It stops when a round changes nothing or [maxRuns] candidates were tried.
 */
class Shrinker(private val maxRuns: Int = DEFAULT_MAX_RUNS, private val fails: (IntArray) -> Boolean) {
    /** How many candidates the last [shrink] tried. */
    var runs: Int = 0
        private set

    /** The smallest tape found that still fails, from [failing], which must fail. */
    fun shrink(failing: IntArray): IntArray {
        runs = 0
        var smallest = failing
        var changed = true
        while (changed && runs < maxRuns) {
            changed = false
            for (pass in listOf(::cut, ::zeroed, ::deleted, ::lowered)) {
                pass(smallest)?.let {
                    smallest = it
                    changed = true
                }
            }
        }
        return smallest
    }

    private fun tried(candidate: IntArray): Boolean {
        if (runs >= maxRuns) return false
        runs++
        return fails(candidate)
    }

    /** The shortest prefix of [tape] that fails, by halving what is left; null when none is shorter. */
    private fun cut(tape: IntArray): IntArray? {
        var failing = tape.size
        var passing = -1
        while (failing - passing > 1) {
            val length = passing + (failing - passing) / 2
            if (tried(tape.copyOf(length))) failing = length else passing = length
        }
        return tape.copyOf(failing).takeIf { failing < tape.size }
    }

    /** [tape] with runs of non-zero draws set to 0 while it still fails; null when none could be. */
    private fun zeroed(tape: IntArray): IntArray? {
        val current = tape.copyOf()
        var any = false
        for (length in chunks(current.size)) {
            var start = 0
            while (start < current.size) {
                val end = minOf(start + length, current.size)
                if ((start until end).any { current[it] != 0 }) {
                    val candidate = current.copyOf().also { it.fill(0, start, end) }
                    if (tried(candidate)) {
                        candidate.copyInto(current)
                        any = true
                    }
                }
                start = end
            }
        }
        return current.takeIf { any }
    }

    /** [tape] with runs of draws deleted while it still fails; null when none could be. */
    private fun deleted(tape: IntArray): IntArray? {
        var current = tape
        var any = false
        for (length in chunks(current.size)) {
            var start = current.size - length
            while (start >= 0) {
                val candidate = current.copyOfRange(0, start) + current.copyOfRange(start + length, current.size)
                if (tried(candidate)) {
                    current = candidate
                    any = true
                }
                start = minOf(start, current.size - length) - 1
            }
        }
        return current.takeIf { any }
    }

    /** [tape] with values lowered while it still fails; null when none could be. */
    private fun lowered(tape: IntArray): IntArray? {
        val current = tape.copyOf()
        var any = false
        for (index in current.indices) {
            for (lower in listOf(0, current[index] / 2, current[index] - 1)) {
                if (lower < 0 || lower >= current[index]) continue
                val original = current[index]
                current[index] = lower
                if (tried(current.copyOf())) {
                    any = true
                    break
                }
                current[index] = original
            }
        }
        return current.takeIf { any }
    }

    /** The lengths of the runs a pass takes over a tape of [size] draws: halving from a quarter of it down to one. */
    private fun chunks(size: Int): List<Int> =
        generateSequence(maxOf(1, size / QUARTER)) { it / 2 }.takeWhile { it >= 1 }.toList()

    companion object {
        const val DEFAULT_MAX_RUNS: Int = 2_000
        private const val QUARTER = 4
    }
}
