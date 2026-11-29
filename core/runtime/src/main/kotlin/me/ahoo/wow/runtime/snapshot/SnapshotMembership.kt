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

package me.ahoo.wow.runtime.snapshot

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.Duration

/**
 * This node's membership in its state revision of each snapshotted type, [revisions]: [node], reachable at [address],
 * is a member of the lease group `<group>#snapshot/<aggregate>@<revision>` in [leases] for [ttl] after each heartbeat.
 * A node of another revision reads it ([noneLeft]) before it lowers a table's claim ([SnapshotMaintenance]).
 */
internal class SnapshotMembership(
    private val group: String,
    private val node: String,
    private val revisions: Map<AggregateType, Int>,
    private val leases: LeaseStore,
    private val ttl: Duration,
    private val address: () -> String,
) {
    /** Keeps this node a member of its revision of each type. */
    suspend fun heartbeat() {
        revisions.forEach { (type, revision) ->
            leases.heartbeat(
                memberGroup(type, revision),
                node,
                address(),
                ttl
            )
        }
    }

    /** Whether no node of [revision] of [type] is a member any more. */
    suspend fun noneLeft(type: AggregateType, revision: Int): Boolean =
        leases.members(memberGroup(type, revision)).isEmpty()

    /** Leaves this node's revision of each type at once. */
    suspend fun leave() {
        revisions.forEach { (type, revision) -> leases.leave(memberGroup(type, revision), node) }
    }

    private fun memberGroup(type: AggregateType, revision: Int): String = "$group#snapshot/${type.name}@$revision"
}
