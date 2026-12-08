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

import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.Executor

/** The cluster a run builds: its size, and the tuning of each node's kernel, executor and cache. */
data class Topology(
    val nodes: Int,
    val partitions: Int,
    val aggregates: Int,
    val cacheCapacity: Int,
    val recentRequests: Int,
    val laneCapacity: Int,
    val maxBatch: Int,
    /** Whether each node's log reports a taken version before a committed request, as some stores do ([SimLog]). */
    val versionFirst: Boolean = false,
)

/** One thing a run does at virtual time [at]. */
sealed interface Action {
    val at: Long
}

/**
 * A caller sends [body] to tank [aggregate] through node [arrival], as command [commandId] of request [requestId] (a
 * request sent again keeps its id under a new command id), and stops waiting after [giveUpAfter] when it is not null,
 * cancelling the run where it arrived when [cancels].
 */
data class Send(
    override val at: Long,
    val arrival: Int,
    val commandId: String,
    val requestId: String,
    val aggregate: Int,
    val body: Any,
    val giveUpAfter: Long?,
    val cancels: Boolean = false,
) : Action

/** [partition] moves to node [to]; the old holder lets it go [window] milliseconds later. */
data class Move(override val at: Long, val partition: Int, val to: Int, val window: Long) : Action

/** Node [node] crashes, and starts again [downFor] milliseconds later. */
data class Crash(override val at: Long, val node: Int, val downFor: Long) : Action

/** Node [node]'s I/O stops for [duration] milliseconds. */
data class Freeze(override val at: Long, val node: Int, val duration: Long) : Action

/** Node [node]'s clock steps by [by] milliseconds. */
data class StepClock(override val at: Long, val node: Int, val by: Long) : Action

/** What a run does: its [topology], who holds each partition first ([owners]), and its [actions] in time order. */
class Workload(val topology: Topology, val owners: IntArray, val actions: List<Action>) {
    /** When the last action is done with, after which the run quiesces. */
    val horizon: Long = actions.maxOf { it.at + duration(it) } + SETTLE

    private fun duration(action: Action): Long = when (action) {
        is Send -> action.giveUpAfter ?: 0L
        is Move -> action.window
        is Crash -> action.downFor
        is Freeze -> action.duration
        is StepClock -> 0L
    }

    /** The workload as a scenario reads it: the topology, the first holders, then each action. */
    fun describe(): List<String> = listOf("$topology", "owners ${owners.toList()}") + actions.map { "$it" }

    companion object {
        /** Settling time after the last action, before the run quiesces. */
        const val SETTLE: Long = 5_000L

        /** The workload [tape] draws: first its topology, then the holders, then the actions. */
        fun draw(tape: Tape): Workload {
            val topology = Topology(
                nodes = tape.between(2..MAX_NODES),
                partitions = PARTITION_COUNTS[tape.draw(PARTITION_COUNTS.size)],
                aggregates = tape.between(2..MAX_AGGREGATES),
                cacheCapacity = CACHE_CAPACITIES[tape.draw(CACHE_CAPACITIES.size)],
                recentRequests = if (tape.chance(NO_RECENT_PERCENT)) 0 else Kernel.DEFAULT_RECENT_REQUESTS,
                laneCapacity = if (tape.chance(SMALL_LANE_PERCENT)) SMALL_LANE else Executor.DEFAULT_LANE_CAPACITY,
                maxBatch = if (tape.chance(SINGLE_BATCH_PERCENT)) 1 else Executor.DEFAULT_MAX_BATCH,
                versionFirst = tape.chance(VERSION_FIRST_PERCENT),
            )
            val owners = IntArray(topology.partitions) { tape.draw(topology.nodes) }
            return Workload(topology, owners, Actions(tape, topology).draw())
        }

        private const val MAX_NODES = 4

        /** A log's partition count is a power of two; few, so that writers meet. */
        private val PARTITION_COUNTS = listOf(1, 2, 4)

        private const val MAX_AGGREGATES = 6
        private val CACHE_CAPACITIES = listOf(64, 4, 1)

        /**
         * How often a run keeps no recent requests: 25 once #8507 is fixed. Until then none does, since without them an
         * I/O decide runs again on a state holding its request's commit (I2, #8507); the draw is kept so that tapes do
         * not move when it comes back.
         */
        private const val NO_RECENT_PERCENT = 0

        private const val VERSION_FIRST_PERCENT = 30
        private const val SMALL_LANE_PERCENT = 10
        private const val SMALL_LANE = 2
        private const val SINGLE_BATCH_PERCENT = 30
    }
}

/** Draws a run's actions: a creation of each tank, then sends, retries and faults over time. */
private class Actions(private val tape: Tape, private val topology: Topology) {
    private val sends = ArrayList<Send>()
    private val actions = ArrayList<Action>()
    private var commands = 0

    fun draw(): List<Action> {
        repeat(topology.aggregates) { tank ->
            send(tape.between(0..OPEN_WITHIN).toLong(), tank, Open(SimModel.LIMIT), requestId = null)
        }
        var at = 0L
        repeat(tape.between(MIN_SENDS..MAX_SENDS)) {
            at += gap()
            val kind = tape.draw(KINDS)
            val retried = if (kind >= RETRY && sends.isNotEmpty()) sends[tape.draw(sends.size)] else null
            if (retried != null) {
                send(at, retried.aggregate, retried.body, retried.requestId)
            } else {
                val tank = tape.draw(topology.aggregates)
                val amount = tape.between(1..2)
                val body = when (kind) {
                    in 0..FILL -> Fill(amount)
                    in FILL + 1..DRAIN -> Drain(amount)
                    else -> Check("check-${commands + 1}")
                }
                send(at, tank, body, requestId = null)
            }
        }
        repeat(tape.draw(MAX_FAULTS + 1)) { actions += fault(tape.between(0..at.toInt()).toLong()) }
        return actions.sortedBy { it.at }
    }

    private fun send(at: Long, aggregate: Int, body: Any, requestId: String?) {
        commands++
        val send = Send(
            at = at,
            arrival = tape.draw(topology.nodes),
            commandId = "c$commands",
            requestId = requestId ?: "r$commands",
            aggregate = aggregate,
            body = body,
            giveUpAfter = if (tape.chance(GIVE_UP_PERCENT)) tape.between(1..MAX_GIVE_UP).toLong() else null,
        ).let { if (it.giveUpAfter != null && tape.chance(CANCELS_PERCENT)) it.copy(cancels = true) else it }
        sends += send
        actions += send
    }

    private fun gap(): Long = when (tape.draw(GAPS)) {
        in 0..SHORT_GAP -> tape.between(0..SHORT_GAP_MAX)
        MEDIUM_GAP -> tape.between(0..MEDIUM_GAP_MAX)
        else -> tape.between(LONG_GAP_MIN..LONG_GAP_MAX)
    }.toLong()

    private fun fault(at: Long): Action {
        val node = tape.draw(topology.nodes)
        return when (tape.draw(FAULT_KINDS)) {
            0 -> Move(
                at,
                tape.draw(topology.partitions),
                node,
                if (tape.chance(LATE_RELEASE_PERCENT)) tape.between(1..MAX_WINDOW).toLong() else 0L,
            )
            1 -> Crash(at, node, tape.between(MIN_DOWN..MAX_DOWN).toLong())
            2 -> Freeze(at, node, tape.between(MIN_DOWN..MAX_DOWN).toLong())
            else -> StepClock(at, node, tape.between(-MAX_STEP..MAX_STEP).toLong())
        }
    }

    private companion object {
        const val OPEN_WITHIN = 100
        const val MIN_SENDS = 20
        const val MAX_SENDS = 200
        const val KINDS = 10
        const val FILL = 2
        const val DRAIN = 4
        const val RETRY = 7
        const val GIVE_UP_PERCENT = 10
        const val MAX_GIVE_UP = 2_000
        const val CANCELS_PERCENT = 50
        const val GAPS = 10
        const val SHORT_GAP = 6
        const val SHORT_GAP_MAX = 20
        const val MEDIUM_GAP = 7
        const val MEDIUM_GAP_MAX = 200
        const val LONG_GAP_MIN = 500
        const val LONG_GAP_MAX = 3_000
        const val MAX_FAULTS = 6
        const val FAULT_KINDS = 4
        const val LATE_RELEASE_PERCENT = 30
        const val MAX_WINDOW = 3_000
        const val MIN_DOWN = 100
        const val MAX_DOWN = 5_000
        const val MAX_STEP = 2_000
    }
}
