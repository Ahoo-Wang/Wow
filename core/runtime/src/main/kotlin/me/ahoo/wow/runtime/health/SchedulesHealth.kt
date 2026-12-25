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

/**
 * The `schedules` component of a node's health ([NodeHealth]): `DEGRADED` when any timer runner of this node has
 * retried a tick of a non-sharded job the node does not declare (`unknownJobs`, `<context>.<job>`, sorted and
 * distinct), `UP` otherwise (#10420). Never `DOWN` and never part of readiness or liveness.
 */
internal object SchedulesHealth {
    fun of(node: ServiceNode): ComponentHealth {
        val unknown = node.contexts.values
            .flatMap { context ->
                (context.logGroups.mapNotNull { it.timers?.runner } + listOfNotNull(context.timers?.runner)).distinct()
            }
            .flatMapTo(sortedSetOf()) { runner ->
                runner.unknownJobNames().map { job -> "${runner.context}.$job" }
            }
            .toList()
        if (unknown.isEmpty()) {
            return ComponentHealth(NodeHealth.SCHEDULES, HealthStatus.UP)
        }
        return ComponentHealth(
            NodeHealth.SCHEDULES,
            HealthStatus.DEGRADED,
            linkedMapOf("unknownJobs" to unknown),
        )
    }
}
