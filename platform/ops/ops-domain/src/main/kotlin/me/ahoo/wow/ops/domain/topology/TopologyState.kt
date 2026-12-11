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

import me.ahoo.wow.api.query.annotation.QueryTemporal
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.ops.api.topology.TopologyContext
import me.ahoo.wow.ops.api.topology.TopologyRemoved
import me.ahoo.wow.ops.api.topology.TopologyStatus
import me.ahoo.wow.ops.api.topology.TopologySynced

/**
 * The last static topology synced for one bounded context, whose snapshot is the read model the ops console queries.
 */
class TopologyState {
    var service: String = ""
        private set
    var version: String? = null
        private set
    var digest: String = ""
        private set
    var status: String = TopologyStatus.ACTIVE
        private set

    @field:QueryTemporal
    var syncedAt: Long = 0
        private set

    var context: TopologyContext = TopologyContext("")
        private set
    var removedReason: String? = null
        private set

    /** Whether an operator has removed this context from the active topology view. */
    val removed: Boolean get() = status == TopologyStatus.REMOVED

    /** Whether [command] carries the same topology and service identity this state already holds as active. */
    fun holds(command: SyncTopology): Boolean =
        !removed && service == command.service && version == command.version && digest == command.digest

    fun onSourcing(event: TopologySynced) {
        service = event.service
        version = event.version
        digest = event.digest
        syncedAt = event.syncedAt
        context = event.context
        status = TopologyStatus.ACTIVE
        removedReason = null
    }

    fun onSourcing(event: TopologyRemoved) {
        status = TopologyStatus.REMOVED
        removedReason = event.reason
    }
}
