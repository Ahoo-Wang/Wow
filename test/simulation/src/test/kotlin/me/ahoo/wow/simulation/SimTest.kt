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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The scheduler on toy coroutines: what each seam draws, how it interleaves them, and what it refuses. */
class SimTest {
    private fun Sim.launch(block: suspend CoroutineScope.() -> Unit) =
        CoroutineScope(dispatcher("test")).launch(block = block)

    /**
     * Two toy coroutines, A and B, on nodes 0 and 1, each passing two seams and marking each step in the history and
     * in the order it returns.
     */
    private fun toyRun(tape: Tape): Pair<List<String>, Sim> {
        val sim = Sim(tape)
        val order = ArrayList<String>()
        listOf("A" to 0, "B" to 1).forEach { (name, node) ->
            sim.launch {
                for (step in 1..2) {
                    sim.seam(node, "$name.seam")
                    order += "$name$step"
                    sim.record { at, time -> Fault(at, time, node, "$name$step") }
                }
            }
        }
        sim.scheduler.advanceUntilIdle()
        return order to sim
    }

    @Test
    fun `a seam waits the latency it draws`() {
        // A short latency (class 5) of 1 + 2 ms, no yield.
        val sim = Sim(Tape(intArrayOf(5, 2, 0)))
        var at = -1L
        sim.launch {
            sim.seam(0, "read")
            at = sim.now
        }
        sim.scheduler.advanceUntilIdle()
        at.assert().isEqualTo(3)
        sim.history.all.single().assert().isEqualTo(Seam(0, 0, 0, "read", 3, 0))
    }

    @Test
    fun `a latency near a bound lands around it, and a long one past it`() {
        // Class 8: the second bound (10 s), one below.
        Sim(Tape(intArrayOf(8, 1, 0, 0))).run {
            launch { seam(0, "read") }
            scheduler.advanceUntilIdle()
            now.assert().isEqualTo(9_999)
        }
        // Class 9: from one to three seconds, here 1 s and 7 ms.
        Sim(Tape(intArrayOf(9, 7, 0))).run {
            launch { seam(0, "read") }
            scheduler.advanceUntilIdle()
            now.assert().isEqualTo(1_007)
        }
        // Class 7: 10 to 199 ms, here 10 + 5.
        Sim(Tape(intArrayOf(7, 5, 0))).run {
            launch { seam(0, "read") }
            scheduler.advanceUntilIdle()
            now.assert().isEqualTo(15)
        }
    }

    @Test
    fun `yields put a seam's caller behind the others runnable at that instant`() {
        // A yields twice at its first seam; everything else neither waits nor yields.
        toyRun(Tape(intArrayOf(0, 2))).first.assert().containsExactly("B1", "B2", "A1", "A2")
        // Nothing drawn: each runs to its end in the order it was started.
        toyRun(Tape(intArrayOf())).first.assert().containsExactly("A1", "A2", "B1", "B2")
    }

    @Test
    fun `the seeds reach every order of two coroutines' steps`() {
        val orders = (0L until SEEDS).map { toyRun(Tape.random(it)).first }.toSet()
        // Each keeps its own steps in order: the six ways to interleave two steps with two.
        orders.assert().containsExactlyInAnyOrder(
            listOf("A1", "A2", "B1", "B2"),
            listOf("A1", "B1", "A2", "B2"),
            listOf("A1", "B1", "B2", "A2"),
            listOf("B1", "A1", "A2", "B2"),
            listOf("B1", "A1", "B2", "A2"),
            listOf("B1", "B2", "A1", "A2"),
        )
    }

    @Test
    fun `a tape replayed gives the same history, and another tape another`() {
        val (order, sim) = toyRun(Tape.random(SEEDS))
        val (again, replayed) = toyRun(Tape.random(SEEDS))
        again.assert().isEqualTo(order)
        replayed.history.lines().assert().isEqualTo(sim.history.lines())
        replayed.history.digest().assert().isEqualTo(sim.history.digest())
        // Another seed draws other latencies, so another history.
        toyRun(Tape.random(SEEDS + 1)).second.history.digest().assert().isNotEqualTo(sim.history.digest())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a frozen node's seams wait until it is thawed`() {
        val sim = Sim(Tape(intArrayOf()))
        var passed = false
        sim.freeze(0)
        sim.freeze(0)
        sim.launch {
            sim.seam(0, "read")
            passed = true
        }
        sim.scheduler.advanceTimeBy(1_000)
        sim.scheduler.runCurrent()
        passed.assert().isFalse()
        sim.thawAll()
        sim.thaw(0)
        sim.scheduler.advanceUntilIdle()
        passed.assert().isTrue()
        sim.history.all.map { (it as Fault).kind }.assert().containsExactly("frozen", "thawed")
    }

    @Test
    fun `a node's clock is the run's time and its offset`() {
        val sim = Sim(Tape(intArrayOf()))
        sim.millisOf(0).assert().isEqualTo(Sim.EPOCH)
        sim.stepClock(1, -200)
        sim.stepClock(1, -300)
        sim.millisOf(1).assert().isEqualTo(Sim.EPOCH - 500)
        sim.clockOf(1).millis().assert().isEqualTo(Sim.EPOCH - 500)
        sim.clockOf(0).instant().toEpochMilli().assert().isEqualTo(Sim.EPOCH)
        sim.clockOf(0).zone.id.assert().isEqualTo("Z")
        sim.clockOf(0).withZone(java.time.ZoneId.of("Asia/Shanghai")).millis().assert().isEqualTo(Sim.EPOCH)
        sim.history.all.map { (it as Fault).kind }.assert()
            .containsExactly("clock stepped by -200 ms", "clock stepped by -300 ms")
    }

    @Test
    fun `a seam reached off the scheduler's thread fails the run`() {
        val sim = Sim(Tape(intArrayOf()))
        assertThrows<IllegalStateException> {
            runBlocking(Dispatchers.Default) { sim.seam(0, "read") }
        }
        sim.escapes.single().assert().startsWith("escaped the scheduler at read on thread ")
    }

    @Test
    fun `a store fails a call rarely, and says where`() {
        val sim = Sim(Tape(intArrayOf(98, 99)))
        sim.storeFails(0, "append.after").assert().isFalse()
        sim.storeFails(0, "append.after").assert().isTrue()
        (sim.history.all.single() as Fault).kind.assert().isEqualTo("store failed at append.after")
    }

    @Test
    fun `a failure nothing injected is kept for the run`() {
        val sim = Sim(Tape(intArrayOf()))
        sim.unexpected(2, IllegalStateException("broken"))
        sim.unexpected.assert().containsExactly("node 2: java.lang.IllegalStateException: broken")
    }

    private companion object {
        /** Seeds enough to reach every order: each one is reached within the first fifty. */
        const val SEEDS = 200L
    }
}
