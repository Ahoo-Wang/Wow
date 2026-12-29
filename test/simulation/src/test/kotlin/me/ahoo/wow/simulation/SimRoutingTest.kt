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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.runtime.Executor
import org.junit.jupiter.api.Test

/** A caller that gives up on a command run where it arrived: cancelled with it, or left to run, as the caller runs it. */
@OptIn(ExperimentalCoroutinesApi::class)
class SimRoutingTest {
    private val topology = Topology(1, 1, 1, 64, 32, Executor.DEFAULT_LANE_CAPACITY, Executor.DEFAULT_MAX_BATCH)
    private val ref = SimModel.TYPE.ref(SimRun.TENANT, "tank-0")

    private data class RunResult(val outcome: Outcome?, val committed: List<String>)

    /**
     * The outcome a caller that gives up after 100 ms gets for a check (a decide that does I/O) sent while the node's I/O
     * is frozen: held at its lookup, before its append, which the kernel runs to its end whatever cancels it.
     * Constructs [Sim] on the test's own thread so JUnit's `SEPARATE_THREAD` timeout mode keeps scheduler checks valid.
     */
    private fun givingUp(cancels: Boolean): RunResult {
        val sim = Sim(Tape(intArrayOf()))
        val node = SimNode(0, sim, SimStore(1), topology)
        val routing = SimRouting(sim, SimOwnership(sim, intArrayOf(0), listOf(node)), listOf(node), 1)
        node.start()
        var outcome: Outcome? = null
        val caller = CoroutineScope(sim.dispatcher("caller"))
        caller.launch { routing.route(node, Command("c1", "r1", ref, Open(SimModel.LIMIT))) }
        sim.scheduler.advanceTimeBy(10)
        sim.freeze(0)
        caller.launch {
            outcome = withTimeoutOrNull(100) { routing.route(node, Command("c2", "r2", ref, Check("x")), cancels) }
        }
        sim.scheduler.advanceTimeBy(1_000)
        sim.thawAll()
        sim.scheduler.advanceTimeBy(1_000)
        sim.scheduler.runCurrent()
        node.stop()
        return RunResult(outcome, sim.history.all.filterIsInstance<Commit>().map { it.commandId })
    }

    @Test
    fun `a caller that runs its command cancels it as it gives up`() {
        val result = givingUp(cancels = true)
        result.outcome.assert().isNull()
        result.committed.assert().containsExactly("c1")
    }

    @Test
    fun `a command run apart from its caller goes on after the caller gives up`() {
        val result = givingUp(cancels = false)
        result.outcome.assert().isNull()
        result.committed.assert().containsExactly("c1", "c2")
    }
}
