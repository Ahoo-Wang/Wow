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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.subscription.ExpiredMembers
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.WowVersion
import java.time.Clock
import kotlin.time.Duration

/**
 * A [LeaseStore] in memory, for tests and single-process samples; its time comes from [clock]. One lock serializes
 * every operation, a lease is keyed by its [LeaseGroup] (its service and name apart) and its partition, and a member
 * record by its service, its membership and its node. A released lease is kept with expiry 0, so the next acquisition
 * continues its epoch. A heartbeat deletes the member records of its membership long expired ([LeaseStore.heartbeat]).
 */
@InternalWowApi
class InMemoryLeaseStore(
    private val clock: Clock = Clock.systemUTC(),
    /** The version of Wow the member records carry: this node's ([WowVersion.CURRENT]); a test's own. */
    private val wowVersion: String? = WowVersion.CURRENT,
) : LeaseStore {
    private val lock = Mutex()
    private val leases = HashMap<Pair<LeaseGroup, Int>, Lease>()
    private val members = HashMap<Triple<String, String, String>, Member>()
    private val expired = ExpiredMembers(clock)

    override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
        lock.withLock {
            val now = clock.millis()
            val current = leases[group to partition]
            val live = current != null && current.expiresAt > now
            if (live && current.owner != owner) {
                return null
            }
            val epoch = when {
                current == null -> 1L
                live -> current.epoch
                else -> current.epoch + 1
            }
            Lease(group, partition, owner, epoch, now + ttl.inWholeMilliseconds)
                .also { leases[group to partition] = it }
        }

    override suspend fun renew(
        group: LeaseGroup,
        partitions: Collection<Int>,
        owner: String,
        ttl: Duration,
    ): List<Lease> =
        lock.withLock {
            val now = clock.millis()
            partitions.mapNotNull { partition ->
                held(group, partition, owner, now)?.copyWith(expiresAt = now + ttl.inWholeMilliseconds)
                    ?.also { leases[group to partition] = it }
            }
        }

    override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean = lock.withLock {
        val current = held(group, partition, owner, clock.millis()) ?: return false
        leases[group to partition] = current.copyWith(expiresAt = 0)
        true
    }

    override suspend fun owners(group: LeaseGroup): List<Lease> = lock.withLock {
        val now = clock.millis()
        leases.values.filter { it.group == group && it.expiresAt > now }.sortedBy { it.partition }
    }

    override suspend fun heartbeat(
        service: String,
        node: String,
        address: String,
        ttl: Duration,
        groups: Set<String>,
        membership: String,
    ): Member = lock.withLock {
        val expiresAt = clock.millis() + ttl.inWholeMilliseconds
        val member = Member(service, node, address, expiresAt, groups.toSortedSet(), wowVersion, membership)
        members[Triple(service, membership, node)] = member
        expired.due(service, membership, ttl)?.let { before ->
            members.entries.removeIf { (key, record) ->
                key.first == service && key.second == membership && record.expiresAt < before
            }
        }
        member
    }

    override suspend fun members(service: String, membership: String): List<Member> = lock.withLock {
        val now = clock.millis()
        members.values
            .filter { it.service == service && it.membership == membership && it.expiresAt > now }
            .sortedBy { it.node }
    }

    override suspend fun leave(service: String, node: String, membership: String) {
        lock.withLock { members.remove(Triple(service, membership, node)) }
    }

    private fun held(group: LeaseGroup, partition: Int, owner: String, now: Long): Lease? =
        leases[group to partition]?.takeIf { it.owner == owner && it.expiresAt > now }
}
