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

package me.ahoo.wow.runtime.health

import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.snapshot.LeftAloneTable
import me.ahoo.wow.runtime.snapshot.RebuildWaits

/**
 * The `maintenance` component of a node's health ([NodeHealth]): the snapshot tables whose rebuild this node keeps
 * leaving to a node of a newer release, their events holding fields its classes do not know ([LeftAloneTable]). A table
 * is listed, `DEGRADED`, once this node has kept leaving it alone for at least [RebuildWaits.LONGEST], until a newer
 * node seals it. Only a rollout shorter than that ends before the table is listed: in a longer one, or a canary, the
 * older nodes list it until the rollout is complete. `UP` with no entry otherwise; never `DOWN`, and never part of
 * readiness or liveness: the node serves meanwhile, and a restart teaches it no field.
 */
internal object MaintenanceHealth {
    fun of(node: ServiceNode): ComponentHealth =
        of(node.contexts.values.mapNotNull { it.snapshotMaintenance }.flatMap { it.leftAlone() })

    fun of(tables: Iterable<LeftAloneTable>): ComponentHealth {
        val stuck = tables
            .filter { it.stuckFor >= RebuildWaits.LONGEST }
            .sortedWith(compareBy({ it.store }, { it.type.context }, { it.type.name }))
        return ComponentHealth.of(NodeHealth.MAINTENANCE, stuck.map(::entry))
    }

    private fun entry(table: LeftAloneTable): ComponentHealth {
        val type = "${table.type.context}.${table.type.name}"
        return ComponentHealth(
            "${table.store}/$type",
            HealthStatus.DEGRADED,
            linkedMapOf(
                "store" to table.store,
                "type" to type,
                "incomplete" to table.incomplete,
                "fields" to if (table.fields == LeftAloneTable.MANY) "many" else table.fields.sorted(),
                "stuckMillis" to table.stuckFor.inWholeMilliseconds,
                "waitMillis" to table.wait.inWholeMilliseconds,
            ),
        )
    }
}
