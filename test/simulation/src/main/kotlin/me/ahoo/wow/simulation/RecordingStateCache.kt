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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.StateCache

/**
 * The state cache of incarnation [incarnation] of node [node], [delegate], with each call recorded: what a take gave ([Take]), what was put back ([Put]),
 * each notice that the log moved past a state ([Notice]) and each partition dropped ([Invalidate]). It changes nothing
 * the cache does.
 */
class RecordingStateCache(
    private val delegate: StateCache,
    private val node: Int,
    private val incarnation: Int,
    private val sim: Sim,
) : StateCache {
    override fun take(ref: AggregateRef): CachedState? = delegate.take(ref).also { taken ->
        sim.record { step, at -> Take(step, at, node, ref.id, taken?.version, incarnation, Running.current()) }
    }

    override fun put(ref: AggregateRef, state: CachedState) {
        sim.record { step, at -> Put(step, at, node, ref.id, state.version, incarnation) }
        delegate.put(ref, state)
    }

    override fun dropBefore(ref: AggregateRef, version: Int): Boolean {
        sim.record { step, at -> Notice(step, at, node, ref.id, version, incarnation) }
        return delegate.dropBefore(ref, version)
    }

    override fun invalidate(partition: Int, partitions: Int) {
        sim.record { step, at -> Invalidate(step, at, node, partition, incarnation) }
        delegate.invalidate(partition, partitions)
    }
}
