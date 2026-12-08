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
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.fail
import java.io.File
import java.util.SplittableRandom
import java.util.stream.Stream
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The kernel cluster, one run per seed: the fixed list in `seeds.txt`, which only a commit changes, so the same seeds run
 * on every build.
 * - `-Pwow-test.sim.seed=<n>` replays one seed and writes its run's report whatever it finds;
 * - `-Pwow-test.sim.budget=<duration>` draws random seeds for that long;
 * - `-Pwow-test.sim.shrink=false` reports a failing seed without shrinking it, for a run that breaks many (a mutation's).
 *
 * A run that breaks an invariant is shrunk ([Shrinker]) to a small run that breaks the same one, whose report is written
 * under `build/simulation/seed-<n>` ([Report]). Every tenth seed runs twice, and both runs must record the same history:
 * a run that is not a function of its tape could not be replayed.
 */
class KernelClusterTest {
    @TestFactory
    fun seeds(): Stream<DynamicTest> =
        seedsToRun().map { seed -> DynamicTest.dynamicTest("seed $seed") { check(seed) } }

    private fun check(seed: Long) {
        val result = SimRun.run(Tape.random(seed))
        if (seed % REPLAYED_EVERY == 0L) {
            SimRun.run(Tape.random(seed)).history.digest().assert()
                .describedAs("the history of a second run of seed $seed").isEqualTo(result.history.digest())
        }
        // One seed replayed by hand leaves its run to read, failing or not.
        if (System.getProperty("wow-test.sim.seed") != null) Report.write(File(reports, "seed-$seed-run"), seed, result)
        if (result.violations.isEmpty()) return
        if (System.getProperty("wow-test.sim.shrink") == "false") {
            fail("Seed $seed broke ${result.violations.map { it.invariant }.distinct()}:\n${result.violations.first()}")
        }
        val invariant = result.violations.first().invariant
        val shrinker = Shrinker { SimRun.run(Tape(it)).broke(invariant) }
        val shrunk = SimRun.run(Tape(shrinker.shrink(result.read)))
        val dir = Report.write(File(reports, "seed-$seed"), seed, shrunk)
        fail(
            "Seed $seed broke ${result.violations.map { it.invariant }.distinct()}; shrunk in ${shrinker.runs} runs " +
                "to ${shrunk.read.size} draws, reported in $dir:\n${shrunk.violations.first()}",
        )
    }

    private fun seedsToRun(): Stream<Long> {
        System.getProperty("wow-test.sim.seed")?.let { return Stream.of(it.toLong()) }
        System.getProperty("wow-test.sim.budget")?.let { budget ->
            val until = TimeSource.Monotonic.markNow() + Duration.parse(budget)
            val random = SplittableRandom()
            return Stream.generate { random.nextLong() }.takeWhile { until.hasNotPassedNow() }
        }
        val listed = checkNotNull(javaClass.getResource("/seeds.txt")) { "seeds.txt is on the test class path." }
        return listed.readText().lines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
            .map { it.toLong() }.stream()
    }

    private companion object {
        const val REPLAYED_EVERY = 10L
        val reports = File(System.getProperty("wow-test.sim.reports") ?: "build/simulation")
    }
}
