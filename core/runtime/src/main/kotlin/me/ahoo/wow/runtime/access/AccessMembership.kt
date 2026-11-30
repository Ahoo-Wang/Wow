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

package me.ahoo.wow.runtime.access

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.Duration

/**
 * This node's membership in the access walks of its context: [node], reachable at [address], is a member of the lease
 * group `<group>#access` in [leases] for [ttl] after each heartbeat, serving `<aggregate>@<schema hash>` for its access
 * schema of each type ([schemas]). A node of another schema reads it before it claims a type's walk ([AccessWalking]).
 */
internal class AccessMembership(
    group: String,
    private val node: String,
    private val schemas: Map<AggregateType, String>,
    private val leases: LeaseStore,
    private val ttl: Duration,
    private val address: () -> String,
) {
    /** The membership of the nodes of the context, each serving its schema of each type ([servedOf]). */
    private val members = "$group#access"
    private val served: Set<String> = schemas.mapTo(LinkedHashSet()) { (type, schema) -> servedOf(type, schema) }

    /** Keeps this node a member of the context's walks, serving its schema of each type. */
    suspend fun heartbeat() {
        if (schemas.isNotEmpty()) {
            leases.heartbeat(members, node, address(), ttl, served)
        }
    }

    /** Whether a member of the context's walks serves [type] under [schema]. */
    suspend fun has(type: AggregateType, schema: String): Boolean =
        leases.members(members).any { servedOf(type, schema) in it.groups }

    /** What the members of the context's walks serve, all of them, read once. */
    suspend fun served(): Set<String> = leases.members(members).flatMapTo(HashSet()) { it.groups }

    /** Leaves the context's walks at once. */
    suspend fun leave() {
        if (schemas.isNotEmpty()) {
            leases.leave(members, node)
        }
    }

    /** What a member serves for [type] under [schema]: `<aggregate>@<schema hash>`. */
    fun servedOf(type: AggregateType, schema: String): String = "${type.name}@${AccessSchema.hashOf(schema)}"
}
