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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.schedule.ScheduleContext

/** What a run did ([history]), what it broke ([violations]), and the part of its tape it read ([read]). */
class RunResult(val workload: Workload, val history: History, val violations: List<Violation>, val read: IntArray) {
    /** Whether the run broke [invariant]. */
    fun broke(invariant: String): Boolean = violations.any { it.invariant == invariant }
}

/**
 * One run of the kernel cluster from a [Tape]: it draws the [Workload], builds the nodes ([SimNode]) over one
 * [SimStore], plays the actions in virtual time, then quiesces (every node thawed, every answer back, every tail read)
 * and checks the history ([Checker]). Failures nothing injected, and seams reached off the scheduler, are violations
 * too (I0): either is a defect of the simulation or of what it runs. A run whose store gives out blocks keeps the
 * contract with [BlockStore.Rules.CORRECT]; a wrong rule shows what the checker catches of a store that breaks it.
 */
object SimRun {
    /** How long a run goes on after its horizon: long enough for any reply, freeze or tail's backstop to pass. */
    const val QUIESCE: Long = 30_000L

    /** How long the raw tails read after the run settled: many times a block store's poll. */
    const val DRAIN: Long = 1_000L

    /**
     * I1's other side: what the store holds is what the run recorded as committed, entry by entry. A store that wrote an
     * entry and answered a refusal, or named another position than the one it wrote, holds what no commit recorded.
     */
    private fun reconciled(sim: Sim, store: SimStore): List<Violation> {
        val recorded = sim.history.all.filterIsInstance<Commit>()
            .associateBy { it.partition to it.sequence }
        return runBlocking { store.entries() }.mapNotNull { entry ->
            val position = entry.position.partition to entry.position.sequence
            val commit = recorded[position]
            if (commit != null && commit.aggregate == entry.stream.ref.id && commit.version == entry.stream.version) {
                return@mapNotNull null
            }
            Violation(
                "I1",
                "the log holds ${entry.stream.ref.id} at version ${entry.stream.version} at $position, which no " +
                    "commit recorded",
                listOfNotNull(commit),
            )
        }
    }

    /** How long a step of the settling after the nodes stop lasts: past any seam's latency. */
    private const val SETTLE_STEP: Long = 15_000L

    /** The most steps of settling: enough for any group's members, each of which may wait at a seam. */
    private const val MAX_SETTLE_STEPS = 40

    /**
     * Advances [sim] a step at a time until a step commits nothing and leaves nothing open in [store], sealing at the
     * end of each step whatever is open, as a seal is recorded: what the stopped nodes' appends still write lands in
     * a block above, and the tails then have every commit before them.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun settle(sim: Sim, store: SimStore, partitions: Int) {
        var commits = sim.history.all.count { it is Commit }
        repeat(MAX_SETTLE_STEPS) {
            sim.scheduler.advanceTimeBy(SETTLE_STEP)
            sim.scheduler.runCurrent()
            val sealed = (0 until partitions).associateWith { store.sealStalled(it, Long.MAX_VALUE) }
                .filterValues { it.isNotEmpty() }
            if (sealed.isNotEmpty()) sim.record { step, at -> Fault(step, at, -1, "sealed at the end: $sealed") }
            val now = sim.history.all.count { it is Commit }
            if (now == commits && sealed.isEmpty()) return
            commits = now
        }
        sim.unexpected(-1, IllegalStateException("The run did not settle in $MAX_SETTLE_STEPS steps."))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun run(tape: Tape, rules: BlockStore.Rules = BlockStore.Rules.CORRECT): RunResult {
        val sim = Sim(tape)
        val workload = Workload.draw(tape)
        val topology = workload.topology
        val store = SimStore(topology.partitions, mode = topology.mode, now = { sim.now }, rules = rules)
        val tails = RawTails(sim, store)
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
                play(action, sim, nodes, ownership, routing, tails)
            }
        }
        sim.scheduler.advanceTimeBy(workload.horizon)
        sim.scheduler.runCurrent()
        sim.thawAll()
        sim.scheduler.advanceTimeBy(QUIESCE)
        sim.scheduler.runCurrent()
        // The nodes stop. Their appends, which nothing cancels, go on: what they leave open is sealed, as the nodes are
        // gone, until a whole step passes with nothing committed and nothing open. Then the raw tails read what is
        // left, and close.
        nodes.forEach(SimNode::stop)
        settle(sim, store, topology.partitions)
        sim.scheduler.advanceTimeBy(DRAIN)
        sim.scheduler.runCurrent()
        sim.record { step, at -> RunEnd(step, at, -1) }
        environment.cancel()
        sim.scheduler.advanceUntilIdle()
        val failures = reconciled(sim, store) + sim.escapes.map { Violation("I0", it, emptyList()) } +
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
        tails: RawTails,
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
            is Watch -> tails.watch(action)
        }
    }

    private suspend fun send(send: Send, sim: Sim, nodes: List<SimNode>, routing: SimRouting) {
        // A caller reaches a node that runs: the one it was sent to, or the next one up.
        val arrival = (nodes.indices).map { nodes[(send.arrival + it) % nodes.size] }.firstOrNull { it.alive }
        val ref = SimModel.TYPE.ref(TENANT, "tank-${send.aggregate}")
        // A scheduled command carries its slot, which its retries share; the kernel holds it until it is due.
        val schedule = send.slot?.let { slot ->
            ScheduleContext("$ref#check@$slot", "check", 1, Sim.EPOCH + checkNotNull(send.due)).headers()
        }
        val command = Command(send.commandId, send.requestId, ref, send.body, headers = schedule.orEmpty())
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
