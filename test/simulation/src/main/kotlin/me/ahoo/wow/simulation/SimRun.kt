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

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.decide.Command

/** What a run did ([history]), what it broke ([violations]), and the part of its tape it read ([read]). */
class RunResult(val workload: Workload, val history: History, val violations: List<Violation>, val read: IntArray) {
    /** Whether the run broke [invariant]. */
    fun broke(invariant: String): Boolean = violations.any { it.invariant == invariant }
}

/**
 * One run of the kernel cluster from a [Tape]: it draws the [Workload], builds the nodes ([SimNode]) over one
 * [SimStore], plays the actions in virtual time, then quiesces (every node thawed, every answer back, every tail read)
 * and checks the history ([Checker]). Failures nothing injected, and seams reached off the scheduler, are violations
 * too (I0): either is a defect of the simulation or of what it runs.
 */
object SimRun {
    /** How long a run goes on after its horizon: long enough for any reply, freeze or tail's backstop to pass. */
    const val QUIESCE: Long = 30_000L

    @OptIn(ExperimentalCoroutinesApi::class)
    fun run(tape: Tape): RunResult {
        val sim = Sim(tape)
        val workload = Workload.draw(tape)
        val topology = workload.topology
        val store = SimStore(topology.partitions)
        val nodes = List(topology.nodes) { SimNode(it, sim, store, topology) }
        val ownership = SimOwnership(sim, workload.owners, nodes)
        val routing = SimRouting(sim, ownership, nodes, topology.partitions)
        val environment = CoroutineScope(
            SupervisorJob() + sim.dispatcher("run") +
                CoroutineExceptionHandler { _, failure -> sim.unexpected(-1, failure) },
        )
        nodes.forEach(SimNode::start)
        workload.actions.forEach { action ->
            environment.launch {
                delay(action.at)
                play(action, sim, nodes, ownership, routing)
            }
        }
        sim.scheduler.advanceTimeBy(workload.horizon)
        sim.scheduler.runCurrent()
        sim.thawAll()
        sim.scheduler.advanceTimeBy(QUIESCE)
        sim.scheduler.runCurrent()
        environment.cancel()
        nodes.forEach(SimNode::stop)
        sim.scheduler.advanceUntilIdle()
        val failures = sim.escapes.map { Violation("I0", it, emptyList()) } +
            sim.unexpected.map { Violation("I0", "unexpected failure: $it", emptyList()) } +
            sim.history.all.filterIsInstance<Answer>().filter { it.outcome is Outcome.Unexpected }
                .map { Violation("I0", "unexpected failure of ${it.commandId}", listOf(it)) }
        return RunResult(workload, sim.history, failures + Checker.check(sim.history), tape.read())
    }

    private suspend fun play(
        action: Action,
        sim: Sim,
        nodes: List<SimNode>,
        ownership: SimOwnership,
        routing: SimRouting,
    ) {
        when (action) {
            is Send -> send(action, sim, nodes, routing)
            is Move -> ownership.move(action.partition, action.to, action.window)
            is Crash -> {
                val node = nodes[action.node]
                // A node already down is not crashed again: the crash that took it down restarts it.
                if (!node.alive) return
                node.crash()
                delay(action.downFor)
                node.start()
            }
            is Freeze -> {
                sim.freeze(action.node)
                delay(action.duration)
                sim.thaw(action.node)
            }
            is StepClock -> sim.stepClock(action.node, action.by)
        }
    }

    private suspend fun send(send: Send, sim: Sim, nodes: List<SimNode>, routing: SimRouting) {
        // A caller reaches a node that runs: the one it was sent to, or the next one up.
        val arrival = (nodes.indices).map { nodes[(send.arrival + it) % nodes.size] }.firstOrNull { it.alive }
        val ref = SimModel.TYPE.ref(TENANT, "tank-${send.aggregate}")
        val command = Command(send.commandId, send.requestId, ref, send.body)
        sim.record { step, at ->
            Invoke(step, at, arrival?.index ?: send.arrival, send.commandId, send.requestId, ref.id, kindOf(send.body))
        }
        val outcome = when {
            arrival == null -> Outcome.Lost
            send.giveUpAfter != null ->
                withTimeoutOrNull(send.giveUpAfter) { routing.route(arrival, command, send.cancels) } ?: Outcome.Lost
            else -> routing.route(arrival, command)
        }
        sim.record { step, at ->
            Answer(step, at, arrival?.index ?: send.arrival, send.commandId, send.requestId, outcome)
        }
    }

    private fun kindOf(body: Any): String = body.javaClass.simpleName

    const val TENANT: String = "t"
}
