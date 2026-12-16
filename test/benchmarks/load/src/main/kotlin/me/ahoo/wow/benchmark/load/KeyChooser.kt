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

package me.ahoo.wow.benchmark.load

import java.util.SplittableRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Which of the [accounts] seeded accounts a request targets: `uniform`, `zipf` (rank `k` drawn with a
 * probability proportional to `1 / k^s`, `s` = 1.1 by default), `hot` (a share [hotFraction] of the requests to the
 * first [hotKeys] accounts, the rest uniform over all) or `single` (every request to the first account: the load of one
 * aggregate, whose published stream is one partition's, #7109). Draws come from a seeded generator, so a run's sequence
 * of keys is the same on both versions.
 */
class KeyChooser private constructor(
    val distribution: String,
    val accounts: Int,
    private val random: SplittableRandom,
    private val zipfExponent: Double,
    private val hotFraction: Double,
    private val hotKeys: Int,
    private val zipfCumulative: DoubleArray?,
) {
    constructor(
        distribution: String,
        accounts: Int,
        seed: Long,
        zipfExponent: Double = DEFAULT_ZIPF_EXPONENT,
        hotFraction: Double = DEFAULT_HOT_FRACTION,
        hotKeys: Int = 1,
    ) : this(
        distribution = distribution,
        accounts = accounts,
        random = SplittableRandom(seed),
        zipfExponent = zipfExponent,
        hotFraction = hotFraction,
        hotKeys = hotKeys,
        zipfCumulative = if (distribution == ZIPF) sharedZipfCumulative(accounts, zipfExponent) else null,
    )

    init {
        require(accounts > 0) { "At least one account." }
        require(distribution in DISTRIBUTIONS) { "Unknown distribution '$distribution': one of $DISTRIBUTIONS." }
        require(hotKeys in 1..accounts) { "The hot keys are 1 to $accounts." }
        require(hotFraction in 0.0..1.0) { "The hot fraction is 0 to 1, not $hotFraction." }
    }

    /**
     * Splits an independent [KeyChooser] with the same distribution and shared Zipf cumulative table, backed by
     * [SplittableRandom.split], so concurrent pacer threads draw without sharing mutable RNG state.
     */
    fun split(): KeyChooser = KeyChooser(
        distribution = distribution,
        accounts = accounts,
        random = random.split(),
        zipfExponent = zipfExponent,
        hotFraction = hotFraction,
        hotKeys = hotKeys,
        zipfCumulative = zipfCumulative,
    )

    /** Whether [next] draws a single account only, so a transfer's target is drawn among the others instead. */
    private val single = distribution == SINGLE || (distribution == HOT && hotFraction == 1.0 && hotKeys == 1)

    /** The next account's index, 0 to [accounts] - 1. Not thread-safe: the scheduler draws on its own thread. */
    fun next(): Int = when (distribution) {
        UNIFORM -> random.nextInt(accounts)
        ZIPF -> zipfIndex(random.nextDouble())
        SINGLE -> 0
        else -> if (random.nextDouble() < hotFraction) random.nextInt(hotKeys) else random.nextInt(accounts)
    }

    /**
     * An account other than [index], drawn the same way: a transfer's target. A distribution of one account draws it
     * uniformly among the others, as no draw of its own would ever give one.
     */
    fun nextOtherThan(index: Int): Int {
        if (accounts == 1) return index
        if (single) return random.nextInt(accounts - 1).let { if (it >= index) it + 1 else it }
        var other = next()
        while (other == index) other = next()
        return other
    }

    /** What describes the distribution in the results. */
    fun describe(): Map<String, Any> = buildMap {
        put("distribution", distribution)
        put("accounts", accounts)
        if (distribution == ZIPF) put("zipfExponent", zipfExponent)
        if (distribution == HOT) {
            put("hotFraction", hotFraction)
            put("hotKeys", hotKeys)
        }
    }

    private fun zipfIndex(u: Double): Int {
        val cumulative = checkNotNull(zipfCumulative)
        var low = 0
        var high = cumulative.size - 1
        while (low < high) {
            val middle = (low + high) ushr 1
            if (cumulative[middle] < u) low = middle + 1 else high = middle
        }
        return low
    }

    companion object {
        const val UNIFORM = "uniform"
        const val ZIPF = "zipf"
        const val HOT = "hot"
        const val SINGLE = "single"
        val DISTRIBUTIONS = setOf(UNIFORM, ZIPF, HOT, SINGLE)
        const val DEFAULT_ZIPF_EXPONENT = 1.1
        const val DEFAULT_HOT_FRACTION = 0.5

        // A sweep's every client has a chooser of its own: each a table of its own would be 800 KB a client at 100,000
        // accounts, 3.3 GB at 4,096 clients, past the load generator's heap. Read-only once built, so one serves all.
        private val zipfTables = ConcurrentHashMap<Pair<Int, Double>, DoubleArray>()

        /** [zipfCumulative] of [n] and [s], built once and shared by every chooser that draws from it. */
        fun sharedZipfCumulative(n: Int, s: Double): DoubleArray =
            zipfTables.computeIfAbsent(n to s) { zipfCumulative(n, s) }

        /** The cumulative probabilities of the ranks 1 to [n] under Zipf's law with exponent [s]. */
        fun zipfCumulative(n: Int, s: Double): DoubleArray {
            val weights = DoubleArray(n) { 1.0 / Math.pow((it + 1).toDouble(), s) }
            val total = weights.sum()
            var running = 0.0
            return DoubleArray(n) { index ->
                running += weights[index] / total
                if (index == n - 1) 1.0 else running
            }
        }
    }
}
