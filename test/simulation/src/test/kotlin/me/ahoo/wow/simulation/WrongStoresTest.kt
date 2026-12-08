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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * The checker against a store that breaks the log's contract ([BlockStore]'s wrong rules): each is caught, within the
 * first seeds that give out blocks, by the clause that holds the rule it breaks. A store the kernel relies on is checked
 * as well as the kernel: I1 holds the store's keys and what it holds, I3 its tails and its frontier.
 * - Not here: `NODE_CLAIMS` breaks the claim of a creation that names no id, which this workload never sends;
 *   `GIVES_UP_HELD` and `HOLDS_THE_STORE` act on the kit's blocking hold, which a run never passes; `START_AT_END` acts
 *   on a tail opened with no position, which nothing opens (a tail from the beginning names 0).
 * - A frontier at the head is caught only when an END tail opens while a write is open below the head: a few seeds in
 *   a thousand, so that row reads more seeds.
 */
class WrongStoresTest {
    private fun blockRuns(rule: BlockStore.Rules, seeds: Long = SEEDS): List<RunResult> = (1L..seeds)
        .filter { Workload.draw(Tape.random(it)).topology.mode == LogMode.BLOCKS }
        .map { SimRun.run(Tape.random(it), rule) }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "NODE_KEYS            | I1 | committed 2 times        | 200",
            "MISREPORTED_POSITION | I1 | which no commit recorded | 200",
            "SKIPPING_TAIL        | I3 | never delivered          | 200",
            "PASSED_FRONTIER      | I3 | started past             | 1000",
            "FRONTIER_PAST_HEAD   | I3 | started past             | 200",
            "REVERSED_GROUP       | I3 | after version            | 200",
        ],
    )
    fun `a store that breaks a rule is caught by the clause that holds it`(
        rule: BlockStore.Rules,
        invariant: String,
        clause: String,
        seeds: Long,
    ) {
        val caught = blockRuns(rule, seeds).count { run ->
            run.violations.any { it.invariant == invariant && it.message.contains(clause) }
        }
        caught.assert().describedAs("runs of the first $seeds seeds caught by $invariant ($clause) under $rule")
            .isPositive()
    }

    @Test
    fun `runs whose store gives out blocks seal what stalls, during the run and at its end`() {
        val seals = blockRuns(BlockStore.Rules.CORRECT).flatMap { run ->
            run.history.all.filterIsInstance<Fault>().map { it.kind }.filter { it.startsWith("sealed") }
        }
        seals.any { it.startsWith("sealed [") }.assert().describedAs("a tail sealed during a run").isTrue()
    }

    private companion object {
        const val SEEDS = 200L
    }
}
