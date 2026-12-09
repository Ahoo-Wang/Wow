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

package me.ahoo.wow.spi.subscription

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import kotlin.time.Duration

/**
 * [owner] holds [partition] of the lease group [group] until [expiresAt] (epoch milliseconds, exclusive).
 *
 * [epoch] counts the acquisitions of the partition: each time it changes hands, or its owner takes it back after it
 * expired or was released, the epoch is one more. Wow does not fence on it; it shows handovers in
 * metrics and tests.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class Lease @InternalWowApi constructor(
    val group: LeaseGroup,
    val partition: Int,
    val owner: String,
    val epoch: Long,
    val expiresAt: Long,
) {
    /** This Lease with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        group: LeaseGroup = this.group,
        partition: Int = this.partition,
        owner: String = this.owner,
        epoch: Long = this.epoch,
        expiresAt: Long = this.expiresAt,
    ): Lease = Lease(group, partition, owner, epoch, expiresAt)

    override fun equals(other: Any?): Boolean =
        this === other || other is Lease && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "Lease(group=$group, partition=$partition, owner=$owner, epoch=$epoch, expiresAt=$expiresAt)"

    private fun valueFields(): List<Any?> = listOf(group, partition, owner, epoch, expiresAt)

    companion object {
        /** A Lease of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(group: LeaseGroup, partition: Int, owner: String, epoch: Long, expiresAt: Long): Lease =
            Lease(group, partition, owner, epoch, expiresAt)
    }
}

/**
 * [node] is a live member of [membership] of [service] until [expiresAt] (epoch milliseconds, exclusive). [address] is
 * the node's internal address (`host:port` of its internal port, never the public one): where the cluster channel
 * reaches it, so commands can be routed to the owners of partitions.
 *
 * A record is keyed by [service], [membership] and [node]. [membership] is `''` for the node's membership of its
 * service, which a node records once, not once per lease group: its [groups] are the lease groups it takes part in,
 * each by its [name][LeaseGroup.name] within [service]. A narrower membership of the service's nodes has a name of its
 * own, such as the nodes of one state revision, whose records list no groups, or the nodes of a context's access walks,
 * whose groups are the access schemas they serve.
 *
 * [wowVersion] is the version of Wow the node runs, as its store records it ([WowVersion.CURRENT]), null when the
 * store records none or the node runs from classes no release built: what a newer node reads to know which nodes it
 * shares the cluster with, readers first, writers after.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class Member @InternalWowApi constructor(
    val service: String,
    val node: String,
    val address: String,
    val expiresAt: Long,
    val groups: Set<String> = emptySet(),
    val wowVersion: String? = null,
    val membership: String = "",
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is Member && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "Member(service=$service, node=$node, address=$address, expiresAt=$expiresAt, groups=$groups, " +
            "wowVersion=$wowVersion, membership=$membership)"

    private fun valueFields(): List<Any?> = listOf(service, node, address, expiresAt, groups, wowVersion, membership)

    companion object {
        /** A Member of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            service: String,
            node: String,
            address: String,
            expiresAt: Long,
            groups: Set<String> = emptySet(),
            wowVersion: String? = null,
            membership: String = "",
        ): Member =
            Member(service, node, address, expiresAt, groups, wowVersion, membership)
    }
}

/**
 * Partition ownership within a subscription group, the deployment unit whose nodes share the partitions of a log
 * (documentation/designs/04-subscriptions.md §1, 02-write-path.md §3). Leases live in storage: no
 * ZooKeeper, consumer group or registry.
 *
 * A lease is live while the store's clock is before its expiry. At most one node holds a live lease of a partition;
 * an expired or released one can be acquired by any node. Each operation is atomic, so concurrent acquisitions of a
 * free partition have exactly one winner.
 *
 * A store keys a lease by its group's [service][LeaseGroup.service], its group's [name][LeaseGroup.name] and its
 * partition, each a column or field of its own compared for equality: two groups that differ in either keep their
 * leases apart, whatever characters the parts hold.
 *
 * Membership is separate from ownership because rebalancing needs it: a node that just joined holds no lease, so the
 * owners would never learn they must give partitions up. Membership is recorded per service and ownership per lease
 * group: each node [heartbeat]s one record for its service, listing the lease groups it takes part
 * in, and reads the service's live [members] once for all its groups; the runtime derives a node's fair share of a
 * group from the members that list it, releases surplus leases and acquires free ones. The store operations of the
 * control plane so grow with the groups only for the leases (renewals and owner reads), not for the membership.
 *
 * A store keys a member record by its service, its membership and its node, each a column or field of its own compared
 * for equality: the service's own membership is `''`, and a narrower one of the service's nodes (the runtime's, such as
 * a state revision's) has a name of its own, so the records of two memberships never meet, whatever characters their
 * names hold ([Member]).
 *
 * The store's clock decides liveness. A backend that takes the time from each node, not from the database, relies on
 * the nodes' clock skew being small against the TTL. Since Wow does not fence, a short overlap of two owners
 * during a handover is only duplicate work, never a wrong result.
 *
 * **A lease call returns or fails within the TTL it is given**: [acquire] and [renew] within the lease's, [heartbeat]
 * within the member's, and none past the store's own operation timeout. The expiry a call writes is computed at its
 * start, so a lease that comes back after its TTL is expired on arrival: waiting longer buys nothing and holds a
 * connection of a store that may be failing. A call given up on the client side is not undone on the server, which may
 * still apply its write: a lease may then show in the store that no node believes it holds. It expires on its own
 * within its TTL, as any lease left unrenewed, and another node may then acquire it.
 */
@WowSpi
interface LeaseStore {
    /**
     * Acquires [partition] of [group] for [owner] for [ttl]: the lease is free, expired or released, or [owner]
     * already holds it (then it is extended and keeps its epoch, so a retried acquisition is harmless). Returns the
     * lease, or null when another node holds it, within [ttl].
     */
    suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease?

    /**
     * Extends to [ttl] from now each live lease [owner] holds on one of [partitions], and returns them; a partition
     * [owner] no longer holds is left out. A node renews all its leases with one call each round, so a
     * backend renews them in one round trip where it can; a failure fails the whole call. Returns or fails within
     * [ttl].
     */
    suspend fun renew(group: LeaseGroup, partitions: Collection<Int>, owner: String, ttl: Duration): List<Lease>

    /** Releases the live lease [owner] holds on [partition], so another node can acquire it at once. */
    suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean

    /** The live leases of [group], in partition order. */
    suspend fun owners(group: LeaseGroup): List<Lease>

    /**
     * Registers [node] as a member of [membership] of [service] reachable at [address], serving [groups] (in the
     * service's own membership the lease groups, each its [name][LeaseGroup.name] within [service]; in a narrower one
     * what it lists), or keeps it one, for [ttl] from now. A later heartbeat replaces the address and the groups, so a
     * node restarted on another address is found there, and one that stops taking part in a group drops it at once.
     * Returns or fails within [ttl].
     *
     * A node that crashes leaves its record behind, and a node restarted writes a new one (its id changes with each
     * start), so a heartbeat also deletes the records of [membership] of [service] expired for more than
     * [EXPIRED_MEMBER_TTLS] times [ttl], at most once per [ttl] for each membership the store heartbeats (#6703), and
     * none of another membership. It does so after it wrote the node's own record, within what is left of [ttl] and at
     * most a quarter of it; a delete that fails or does not answer in time is given up, and the heartbeat still returns
     * the member it wrote. A store that does not delete them is no worse than reads that pass over expired records.
     */
    suspend fun heartbeat(
        service: String,
        node: String,
        address: String,
        ttl: Duration,
        groups: Set<String> = emptySet(),
        membership: String = "",
    ): Member

    /** The live members of [membership] of [service], in node order, each with the groups it serves. */
    suspend fun members(service: String, membership: String = ""): List<Member>

    /**
     * Removes [node] from [membership] of [service] at once, for a graceful shutdown; it keeps the leases it has not
     * released, and its records of the service's other memberships.
     */
    suspend fun leave(service: String, node: String, membership: String = "")

    companion object {
        /**
         * How many member TTLs a member record stays expired before a heartbeat deletes it ([heartbeat]): ten, 100
         * seconds at the default TTL. Times are the calling nodes' clocks, so a node whose clock runs ahead sees
         * another's record expired early; ten TTLs is far longer than any clock skew a deployment tolerates (the TTL
         * itself must stay well above it), so a delete never removes a record its writer still keeps live. And a record
         * it removes was already passed over by every read.
         */
        const val EXPIRED_MEMBER_TTLS: Int = 10
    }
}

/**
 * The version of Wow this node runs: its release's, as the jar of this module states it (`Implementation-Version`),
 * null when it runs from classes no release built (a build's own tests). A store records it in its member records
 * ([Member.wowVersion]). A store written against the SPI records it as Wow's own do.
 */
@WowSpi
object WowVersion {
    /** This node's version of Wow, null when no release built the classes it runs. */
    val CURRENT: String? = WowVersion::class.java.`package`?.implementationVersion
}
