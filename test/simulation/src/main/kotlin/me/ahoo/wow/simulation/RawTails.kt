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

import me.ahoo.wow.runtime.subscription.SubscriptionStart

/**
 * The raw tails of a run: readers of [store]'s log apart from the nodes, each opened at a drawn time and read to the end
 * of the run, whose deliveries I3 checks ([TailChecks]). A tail from the end starts where a subscription that starts
 * from the end does, by the runtime's own rule ([SubscriptionStart.End]); one from a checkpoint starts after the last
 * entry an earlier tail of its partition delivered, as a subscription resumes.
 */
class RawTails(private val sim: Sim, private val store: SimStore) {
    private var opened = 0
    private val delivered = HashMap<Int, Long>()

    /** Opens the tail [watch] names, and reads it until the run ends. */
    suspend fun watch(watch: Watch) {
        val partition = watch.partition
        val after = when (watch.start) {
            TailStart.BEGINNING -> 0L
            TailStart.END -> SubscriptionStart.End.checkpointIn(store.log, partition)
            TailStart.CHECKPOINT -> delivered[partition] ?: 0L
        }
        val tail = ++opened
        // Nothing suspends between the start's read and this record, so its step is the read's.
        sim.record { step, at -> TailOpen(step, at, OBSERVER, tail, partition, watch.start, after) }
        store.log.tail(partition, after).collect { entry ->
            val sequence = entry.position.sequence
            delivered[partition] = maxOf(delivered[partition] ?: 0L, sequence)
            sim.record { step, at ->
                TailDelivered(
                    step,
                    at,
                    OBSERVER,
                    tail,
                    partition,
                    sequence,
                    entry.stream.ref.id,
                    entry.stream.version,
                )
            }
        }
    }

    private companion object {
        /** The node a raw tail's events name: none. */
        const val OBSERVER = -1
    }
}
