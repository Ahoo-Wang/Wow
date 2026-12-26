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

package me.ahoo.wow.ops.domain.topology

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.ops.api.topology.RemoveTopology
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.ops.api.topology.TopologyRemoved
import me.ahoo.wow.ops.api.topology.TopologySynced

/**
 * One bounded context's static topology, keyed by the context's name (`id == context.name`): the aggregates it owns
 * (their commands and events), its processors (sagas, projections and reactors), and its published state-event streams.
 *
 * Ops periodically reads each listed service's Manifest (and its own) and records it through [SyncTopology]; an
 * unchanged sync (same service, version and digest while active) or a stale sync (`syncedAt` older than the last
 * synced topology) appends no event. An operator may remove a decommissioned context with [RemoveTopology] after
 * taking it off ops's peer list; a later [SyncTopology] brings it back to active.
 */
@AggregateRoot(lifecycle = [], ownership = Ownership.TENANT, published = false)
@Description("A bounded context's static topology, read by ops from its owning service's Manifest")
class Topology(private val state: TopologyState) {
    fun onCommand(command: Command<SyncTopology>): TopologySynced? {
        val body = command.body
        if (body.service.isBlank()) {
            reject(TopologyRejections.INVALID, "The topology's service name must not be blank.")
        }
        if (body.digest.isBlank()) {
            reject(TopologyRejections.INVALID, "The topology's digest must not be blank.")
        }
        if (body.context.name.isBlank()) {
            reject(TopologyRejections.INVALID, "The topology's context name must not be blank.")
        }
        if (body.context.name != command.ref.id) {
            reject(
                TopologyRejections.MISMATCHED,
                "The topology of context '${body.context.name}' must be synced under id '${body.context.name}', " +
                    "not '${command.ref.id}'.",
            )
        }
        if (state.holds(body)) {
            return null
        }
        if (state.service.isNotEmpty() && body.syncedAt < state.syncedAt) {
            return null
        }
        return TopologySynced(
            service = body.service,
            version = body.version,
            digest = body.digest,
            syncedAt = body.syncedAt,
            context = body.context,
        )
    }

    fun onCommand(command: RemoveTopology): TopologyRemoved? =
        if (state.removed) null else TopologyRemoved(command.reason)
}
