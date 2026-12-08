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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * The checker against a store that breaks the log's contract ([BlockStore]'s wrong rules): each is caught by the
 * invariant its rule breaks within the first seeds that give out blocks. A store the kernel relies on is checked as
 * well as the kernel: I1 holds the store's keys, and I3 its tails. `NODE_CLAIMS` is not here: it breaks the claim of a
 * creation that names no id, which this workload never sends.
 */
class WrongStoresTest {
    @ParameterizedTest
    @CsvSource("NODE_KEYS, I1", "SKIPPING_TAIL, I3")
    fun `a store that breaks a rule is caught by the invariant that holds it`(
        rule: BlockStore.Rules,
        invariant: String,
    ) {
        val broke = (1L..SEEDS).map { SimRun.run(Tape.random(it), rule) }
            .filter { it.workload.topology.mode == LogMode.BLOCKS }
            .count { it.broke(invariant) }
        broke.assert().describedAs("runs of $SEEDS seeds that broke $invariant under $rule").isPositive()
    }

    private companion object {
        const val SEEDS = 200L
    }
}
