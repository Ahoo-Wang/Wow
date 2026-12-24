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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.NodeAddress
import me.ahoo.wow.runtime.cluster.ServiceMembership
import me.ahoo.wow.runtime.cluster.VersionSkew
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.untracked
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One node's [ServiceMembership]s across the distinct [LeaseStore]s its contexts and topics use: one record and one
 * member read per store, shared by every lease group on it, plus the startup and activation version compatibility check
 * ([requireCompatible], #10495) and live peer address lookup ([knownMembers], [memberAddress]).
 */
internal class NodeMemberships(
    private val service: String,
    private val node: String,
    private val addressOf: () -> String,
    private val options: ClusterOptions,
    private val fatals: NodeFatals,
    private val timeSource: TimeSource,
    wowVersion: String?,
) {
    private val memberships = HashMap<LeaseStore, ServiceMembership>()
    private val versionSkew = VersionSkew(service, node, wowVersion, options.memberTtl)
    private val refreshLock = Mutex()

    @Volatile
    private var lastRefresh: TimeMark? = null

    /** The node's membership in its service on [leases], created once per underlying store. */
    fun of(leases: LeaseStore): ServiceMembership = synchronized(memberships) {
        memberships.getOrPut(untracked(leases)) {
            ServiceMembership(
                service,
                node,
                addressOf,
                leases,
                options,
                Dispatchers.Default + fatals.contextOf(Component.MEMBERSHIP, service),
                timeSource,
                versionSkew::check,
            )
        }
    }

    /**
     * Reads the service's live members on every lease store this node uses and refuses with [IllegalStateException]
     * when any live peer runs an incompatible Wow version (#10495). Reads nothing when this node's own version is
     * missing or unparseable, warning once instead.
     */
    suspend fun requireCompatible() {
        if (versionSkew.warnIfOwnUnusable()) {
            return
        }
        val current = synchronized(memberships) { memberships.values.toList() }
        if (current.isEmpty()) {
            return
        }
        versionSkew.check(current.flatMap { it.liveMembers() })
    }

    /** Live nodes of this service known to this node (`node -> address`), including itself once [bound]. */
    fun knownMembers(bound: String?): Map<String, String> {
        val current = synchronized(memberships) { memberships.values.toList() }
        val known = LinkedHashMap<String, String>()
        current.forEach { membership ->
            membership.members.forEach { member ->
                if (NodeAddress.isAddress(member.address)) known[member.node] = member.address
            }
        }
        bound?.takeIf(NodeAddress::isAddress)?.let { known[node] = it }
        return known
    }

    /** Internal address of [nodeId] in this service, refreshing memberships on miss or [refresh] with cooldown. */
    @Suppress("TooGenericExceptionCaught") // A failing store must not crash origin resolution.
    suspend fun memberAddress(nodeId: String, bound: String?, refresh: Boolean = false): String? {
        if (nodeId == node) return bound?.takeIf(NodeAddress::isAddress)
        if (!refresh) knownMembers(bound)[nodeId]?.let { return it }
        val current = synchronized(memberships) { memberships.values.toList() }
        if (current.isEmpty()) return null
        refreshLock.withLock {
            if (!refresh) knownMembers(bound)[nodeId]?.let { return it }
            if (lastRefresh?.let { it.elapsedNow() < MEMBER_REFRESH_COOLDOWN } != true) {
                current.forEach { membership ->
                    try {
                        membership.refresh()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the last snapshot; another store may still know the member.
                    }
                }
                lastRefresh = TimeSource.Monotonic.markNow()
            }
        }
        return knownMembers(bound)[nodeId]
    }

    private companion object {
        val MEMBER_REFRESH_COOLDOWN = 1.seconds
    }
}
