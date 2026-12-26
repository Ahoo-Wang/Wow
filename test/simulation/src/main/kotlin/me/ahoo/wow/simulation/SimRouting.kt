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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.log.Partitioner

/**
 * Where a command runs, after the rules of the `Partitioned` router (`PartitionedRouter`), in place of it until the
 * simulation runs whole nodes:
 *
 * - at a node that holds its partition, there, under the lease;
 * - elsewhere, forwarded to the holder, who runs it under the lease. The holder's reply may be lost, and the caller is
 *   then told the outcome is unknown while the holder goes on; a holder that went down, or no longer holds the
 *   partition, did not run it, so the command runs where it arrived, without the lease;
 * - or, as the run draws, not forwarded at all: unsent (no connection to the holder), so it runs where it arrived
 *   without the lease; or busy (the holder has its most forwards in flight), so it runs nowhere.
 *
 * The router's deadlines (a forward past its wait's deadline runs nowhere) are not modelled: commands carry no wait.
 */
class SimRouting(
    private val sim: Sim,
    private val ownership: SimOwnership,
    private val nodes: List<SimNode>,
    private val partitions: Int,
) {
    /**
     * What the caller of [command], which arrived at [arrival], is told. When the caller gives up and [cancels], the
     * run where it arrived is cancelled with it, as `PartitionedRouter` runs a local command in its caller's
     * coroutine; otherwise it goes on, as a command a gateway runs apart from its caller does. A forwarded run goes on
     * either way: a peer's execution outlives the caller that sent it.
     */
    suspend fun route(arrival: SimNode, command: Command<*>, cancels: Boolean = false): Outcome {
        val partition = Partitioner.partitionOf(command.ref, partitions)
        if (ownership.holds(arrival.index, partition)) return local(arrival.execute(command, held = true), cancels)
        val holder = nodes[ownership.ownerOf(partition)]
        return when (sim.tape.draw(ROUTES)) {
            in 0..FORWARDED -> forward(arrival, holder, command, partition, cancels)
            BUSY -> Outcome.Busy
            else -> degraded(arrival, command, "unsent", cancels)
        }
    }

    private suspend fun forward(
        arrival: SimNode,
        holder: SimNode,
        command: Command<*>,
        partition: Int,
        cancels: Boolean,
    ): Outcome {
        sim.seam(arrival.index, "forward.send")
        if (!holder.alive) return degraded(arrival, command, "holder down", cancels)
        if (!ownership.holds(holder.index, partition)) return degraded(arrival, command, "not the holder", cancels)
        val replyLost = sim.tape.chance(REPLY_LOST_PERCENT)
        val running = holder.execute(command, held = true)
        if (replyLost) {
            delay(FORWARD_TIMEOUT)
            sim.record { step, at -> Fault(step, at, arrival.index, "reply to ${command.id} lost") }
            return Outcome.Unknown("no reply from node ${holder.index}")
        }
        val outcome = try {
            running.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            // The holder went down while it ran: it may have committed.
            return Outcome.Unknown("node ${holder.index} went down")
        }
        sim.seam(arrival.index, "forward.reply")
        return outcome
    }

    private suspend fun degraded(arrival: SimNode, command: Command<*>, why: String, cancels: Boolean): Outcome {
        sim.record { step, at -> Fault(step, at, arrival.index, "${command.id} runs without the lease: $why") }
        return local(arrival.execute(command, held = false), cancels)
    }

    /**
     * The outcome of a run on the node the caller reached: nothing, when that node went down meanwhile. A caller that
     * gives up cancels the run when it [cancels].
     */
    private suspend fun local(running: Deferred<Outcome>, cancels: Boolean): Outcome = try {
        running.await()
    } catch (cancelled: CancellationException) {
        if (!currentCoroutineContext().isActive) {
            if (cancels) running.cancel()
            throw cancelled
        }
        Outcome.Lost
    }

    private companion object {
        /** The draws of a route: forwarded (the simplest), busy, or unsent. */
        const val ROUTES = 10
        const val FORWARDED = 6
        const val BUSY = 7

        const val REPLY_LOST_PERCENT = 10

        /** How long a caller waits for a reply that does not come (same order as a wait-less forward's default wait). */
        const val FORWARD_TIMEOUT = 1_000L
    }
}
