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

package me.ahoo.wow.ops.api.topology

import jakarta.validation.constraints.NotBlank
import me.ahoo.wow.api.annotation.AllowCreate
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.annotation.Summary

/**
 * Syncs a bounded context's static [context] topology from its owning [service] (at [version], with content [digest]
 * and timestamp [syncedAt]). Recorded by ops after reading each listed service's Manifest (and its own): internal,
 * not exposed on the public port.
 */
@AllowCreate
@InternalCommand
@Summary("Sync a bounded context's static topology")
data class SyncTopology(
    @field:NotBlank val service: String,
    val version: String? = null,
    @field:NotBlank val digest: String,
    val syncedAt: Long,
    val context: TopologyContext,
)

/**
 * Marks a decommissioned bounded context as removed from the active topology view. If the context is synced again
 * later, [SyncTopology] restores it to active.
 */
@Summary("Remove a bounded context from the topology")
data class RemoveTopology(val reason: String? = null)
