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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import me.ahoo.wow.kernel.StateCache

/**
 * What the tails of [run], one run of a node, tell its state cache: each entry another run committed (another node's, or
 * this node's before a restart), read from the store, drops the cached state it is past ([StateCache.dropBefore]), as
 * `HandoffLog`'s read-back does in the node's assembly (`ContextHandoff`). It stands in for that tail until the
 * simulation runs whole nodes.
 *
 * A tail reads the store at drawn times: within the probe interval (1 s) mostly, within the backstop (10 s) at times,
 * which is how late another node's commit may reach the owner. Now and then it also reads this node's own commits back,
 * as a tail that overflowed does. It reads every partition, not only those the node holds: a notice can only make the
 * cache more careful, and every notice that lands while a command holds a state is one more case of the rule.
 */
class SimTail(
    private val run: Writer,
    private val sim: Sim,
    private val store: SimStore,
    private val cache: StateCache,
) {
    fun start(scope: CoroutineScope) {
        repeat(store.partitions) { partition ->
            scope.launch { follow(partition) }
        }
    }

    private suspend fun follow(partition: Int) {
        var cursor = store.log.head(partition) ?: 0L
        while (true) {
            delay(wait())
            sim.seam(run.node, "tail.read")
            val head = store.log.head(partition) ?: 0L
            if (head <= cursor) continue
            store.log.tail(partition, cursor).take((head - cursor).toInt()).toList().forEach { entry ->
                val own = store.writerOf(entry.position) == run
                if (!own || sim.tape.chance(READ_BACK_PERCENT)) {
                    cache.dropBefore(entry.stream.ref, entry.stream.version)
                }
            }
            cursor = head
        }
    }

    private fun wait(): Long = if (sim.tape.chance(BACKSTOP_PERCENT)) {
        sim.tape.between(PROBE_INTERVAL..BACKSTOP_INTERVAL).toLong()
    } else {
        sim.tape.between(MIN_WAIT..PROBE_INTERVAL).toLong()
    }

    private companion object {
        /** The shortest time between two reads: a tail is not read in a loop. */
        const val MIN_WAIT = 50

        /** `HandoffOptions.probeInterval`'s default. */
        const val PROBE_INTERVAL = 1_000

        /** `HandoffOptions.backstopInterval`'s default. */
        const val BACKSTOP_INTERVAL = 10_000

        const val BACKSTOP_PERCENT = 10

        /** How often a read gives this node's own commits back, as a tail that overflowed reads them. */
        const val READ_BACK_PERCENT = 5
    }
}
