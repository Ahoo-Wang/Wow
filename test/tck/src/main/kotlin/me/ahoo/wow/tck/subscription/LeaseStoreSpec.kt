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

package me.ahoo.wow.tck.subscription

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.WowVersion
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The [LeaseStore] contract (documentation/designs/04-subscriptions.md §1) every backend
 * passes. A backend's test extends it and supplies a store whose time comes from [clock]; each test uses its own
 * service, so the tests may share one table.
 */
@WowSpi
abstract class LeaseStoreSpec {
    protected abstract fun createStore(clock: Clock): LeaseStore

    private val service = "tck_" + UUID.randomUUID().toString().replace("-", "").take(GROUP_SUFFIX)
    private val group = LeaseGroup.of(service, "order")
    private val clock = MutableClock()
    private val store by lazy { createStore(clock) }

    @Test
    fun `a free partition is acquired at epoch 1 until now plus the ttl`(): Unit = runBlocking {
        val lease = store.acquire(group, 0, "node-a", TTL)
        lease.assert().isEqualTo(Lease(group, 0, "node-a", 1, clock.millis() + TTL.inWholeMilliseconds))
        store.owners(group).assert().containsExactly(lease)
    }

    @Test
    fun `concurrent acquisitions of a partition have exactly one winner`(): Unit = runBlocking {
        val leases = coroutineScope {
            (1..CONTENDERS).map { node -> async(Dispatchers.Default) { store.acquire(group, 0, "node-$node", TTL) } }
                .awaitAll()
        }
        val winner = leases.filterNotNull().single()
        winner.epoch.assert().isEqualTo(1L)
        store.owners(group).assert().containsExactly(winner)
    }

    @Test
    fun `concurrent acquisitions of an expired partition have exactly one winner`(): Unit = runBlocking {
        store.acquire(group, 0, "node-0", TTL)
        clock.advance(TTL)
        val leases = coroutineScope {
            (1..CONTENDERS).map { node -> async(Dispatchers.Default) { store.acquire(group, 0, "node-$node", TTL) } }
                .awaitAll()
        }
        val winner = leases.filterNotNull().single()
        winner.epoch.assert().isEqualTo(2L)
        store.owners(group).assert().containsExactly(winner)
    }

    @Test
    fun `a live lease cannot be taken, an expired one can`(): Unit = runBlocking {
        store.acquire(group, 0, "node-a", TTL)
        clock.advance(TTL - 1.seconds)
        store.acquire(group, 0, "node-b", TTL).assert().isNull()
        clock.advance(1.seconds)
        store.owners(group).assert().isEmpty()
        val taken = store.acquire(group, 0, "node-b", TTL)
        taken.assert().isEqualTo(Lease(group, 0, "node-b", 2, clock.millis() + TTL.inWholeMilliseconds))
        store.renew(group, listOf(0), "node-a", TTL).assert().isEmpty()
        store.release(group, 0, "node-a").assert().isFalse()
        store.owners(group).assert().containsExactly(taken)
    }

    @Test
    fun `the owner acquiring again extends its lease and keeps the epoch`(): Unit = runBlocking {
        store.acquire(group, 0, "node-a", TTL)
        clock.advance(TTL - 1.seconds)
        store.acquire(group, 0, "node-a", TTL)
            .assert().isEqualTo(Lease(group, 0, "node-a", 1, clock.millis() + TTL.inWholeMilliseconds))
    }

    @Test
    fun `an owner taking back its expired lease starts a new epoch`(): Unit = runBlocking {
        store.acquire(group, 0, "node-a", TTL)
        clock.advance(TTL)
        store.acquire(group, 0, "node-a", TTL)?.epoch.assert().isEqualTo(2L)
    }

    @Test
    fun `only the owner renews, and only while the lease is live`(): Unit = runBlocking {
        store.acquire(group, 0, "node-a", TTL)
        clock.advance(TTL - 1.seconds)
        store.renew(group, listOf(0), "node-b", TTL).assert().isEmpty()
        val renewed = store.renew(group, listOf(0), "node-a", TTL)
        renewed.assert().containsExactly(Lease(group, 0, "node-a", 1, clock.millis() + TTL.inWholeMilliseconds))
        clock.advance(TTL - 1.seconds)
        store.owners(group).assert().isEqualTo(renewed)
        clock.advance(1.seconds)
        store.renew(group, listOf(0), "node-a", TTL).assert().isEmpty()
        store.renew(group, listOf(1), "node-a", TTL).assert().isEmpty()
    }

    @Test
    fun `a renewal renews the live leases the owner holds and leaves the others out`(): Unit = runBlocking {
        store.acquire(group, 0, "node-a", TTL)
        store.acquire(group, 1, "node-a", TTL)
        store.acquire(group, 2, "node-b", TTL)
        store.acquire(group, 3, "node-a", TTL)
        store.release(group, 3, "node-a")
        clock.advance(TTL - 1.seconds)
        val expiresAt = clock.millis() + TTL.inWholeMilliseconds
        store.renew(group, listOf(0, 1, 2, 3, 4), "node-a", TTL).sortedBy { it.partition }.assert().containsExactly(
            Lease(group, 0, "node-a", 1, expiresAt),
            Lease(group, 1, "node-a", 1, expiresAt),
        )
        store.owners(
            group
        ).filter { it.owner == "node-a" }.map { it.expiresAt }.assert().containsExactly(expiresAt, expiresAt)
        clock.advance(TTL)
        store.renew(group, listOf(0, 1), "node-a", TTL).assert().isEmpty()
        store.renew(group, emptyList(), "node-a", TTL).assert().isEmpty()
    }

    @Test
    fun `a released lease can be acquired at once`(): Unit = runBlocking {
        store.acquire(group, 0, "node-a", TTL)
        store.release(group, 0, "node-b").assert().isFalse()
        store.acquire(group, 0, "node-b", TTL).assert().isNull()
        store.release(group, 0, "node-a").assert().isTrue()
        store.release(group, 0, "node-a").assert().isFalse()
        store.owners(group).assert().isEmpty()
        store.renew(group, listOf(0), "node-a", TTL).assert().isEmpty()
        store.acquire(group, 0, "node-b", TTL)?.epoch.assert().isEqualTo(2L)
        store.release(group, 1, "node-a").assert().isFalse()
    }

    @Test
    fun `owners lists the live leases of one group in partition order`(): Unit = runBlocking {
        val other = LeaseGroup.of(service, "order_other")
        store.acquire(group, 2, "node-a", TTL * 2)
        store.acquire(group, 0, "node-b", TTL)
        store.acquire(group, 1, "node-a", TTL)
        store.acquire(other, 0, "node-c", TTL)
        store.owners(group).map { it.partition to it.owner }
            .assert().containsExactly(0 to "node-b", 1 to "node-a", 2 to "node-a")
        clock.advance(TTL)
        store.owners(group).map { it.partition to it.owner }.assert().containsExactly(2 to "node-a")
        store.owners(other).assert().isEmpty()
    }

    /**
     * A lease is keyed by its group's service and name apart, never by the two joined: groups that differ in either
     * keep their leases apart, those whose parts would join into one string (`a` and `b/c` against `a/b` and `c`, a
     * tool's group of service `''` against a node's) included.
     */
    @Test
    fun `groups that differ only in service or name keep their leases apart`(): Unit = runBlocking {
        val groups = listOf(
            group,
            LeaseGroup.of("$service.x", "order"),
            LeaseGroup.of(service, "order.x"),
            LeaseGroup.of("${service}a", "b/c"),
            LeaseGroup.of("${service}a/b", "c"),
            LeaseGroup.of("", "$service/order"),
        )
        val leases = groups.mapIndexed { index, each -> store.acquire(each, 0, "node-$index", TTL) }
        leases.forEachIndexed { index, lease -> lease?.group.assert().isEqualTo(groups[index]) }
        groups.forEachIndexed { index, each -> store.owners(each).assert().containsExactly(leases[index]) }
        // The first group's owner reaches no lease of the group of the same name in another service, nor of another
        // name in the same service, and its own lease keeps its expiry.
        clock.advance(1.seconds)
        listOf(groups[1], groups[2]).forEach { other ->
            store.renew(other, listOf(0), "node-0", TTL).assert().isEmpty()
            store.release(other, 0, "node-0").assert().isFalse()
        }
        store.owners(group).assert().containsExactly(leases[0])
        store.renew(groups[4], listOf(0), "node-3", TTL).assert().isEmpty()
        store.release(groups[4], 0, "node-3").assert().isFalse()
        store.release(groups[3], 0, "node-3").assert().isTrue()
        store.owners(groups[3]).assert().isEmpty()
        groups.drop(4).forEachIndexed { index, each -> store.owners(each).assert().containsExactly(leases[index + 4]) }
    }

    @Test
    fun `members are the nodes whose heartbeat is live`(): Unit = runBlocking {
        val other = service + "_other"
        val written = store.heartbeat(service, "node-b", address("node-b"), TTL)
        val expiresAt = clock.millis() + TTL.inWholeMilliseconds
        written.assert().isEqualTo(
            Member(service, "node-b", address("node-b"), expiresAt, wowVersion = written.wowVersion),
        )
        store.heartbeat(service, "node-a", address("node-a"), TTL)
        store.heartbeat(other, "node-c", address("node-c"), TTL)
        store.members(service).map { it.node }.assert().containsExactly("node-a", "node-b")
        clock.advance(TTL - 1.seconds)
        store.heartbeat(service, "node-a", address("node-a"), TTL)
        clock.advance(1.seconds)
        store.members(service).map { it.node }.assert().containsExactly("node-a")
        store.heartbeat(service, "node-b", address("node-b"), TTL)
        store.members(service).map { it.node }.assert().containsExactly("node-a", "node-b")
    }

    @Test
    fun `a node that leaves is no longer a member but keeps its leases`(): Unit = runBlocking {
        store.heartbeat(service, "node-a", address("node-a"), TTL)
        store.heartbeat(service, "node-b", address("node-b"), TTL)
        val lease = store.acquire(group, 0, "node-a", TTL)
        store.leave(service, "node-a")
        store.leave(service, "node-missing")
        store.members(service).map { it.node }.assert().containsExactly("node-b")
        store.owners(group).assert().containsExactly(lease)
    }

    @Test
    fun `members carry the address of their last heartbeat`(): Unit = runBlocking {
        store.heartbeat(service, "node-a", "10.0.0.1:7070", TTL)
        store.heartbeat(service, "node-b", "10.0.0.2:7070", TTL)
        store.members(service).map { it.node to it.address }
            .assert().containsExactly("node-a" to "10.0.0.1:7070", "node-b" to "10.0.0.2:7070")
        clock.advance(1.seconds)
        val moved = store.heartbeat(service, "node-a", "10.0.0.9:7071", TTL)
        val expiresAt = clock.millis() + TTL.inWholeMilliseconds
        moved.assert().isEqualTo(
            Member(service, "node-a", "10.0.0.9:7071", expiresAt, wowVersion = moved.wowVersion),
        )
        store.members(service).first().assert().isEqualTo(moved)
    }

    /** A member record carries the node's version of Wow ([WowVersion.CURRENT]), or none, read back as written. */
    @Test
    fun `a member records the node's version of Wow, or none`(): Unit = runBlocking {
        val written = store.heartbeat(service, "node-a", address("node-a"), TTL)
        written.wowVersion.assert().isIn(null, WowVersion.CURRENT)
        store.members(service).single().wowVersion.assert().isEqualTo(written.wowVersion)
    }

    /**
     * Membership is recorded per service, with the lease groups a node serves on its one record, each by its name
     * within the service, read back as written whatever characters it holds: a heartbeat replaces them, and a record
     * without groups lists none.
     */
    @Test
    fun `a member records the lease groups it serves by name, and a heartbeat replaces them`(): Unit = runBlocking {
        val served = setOf("order", "topic:a.b", "intake:order", "order#snapshot/order.order@1", "b/c")
        val first = store.heartbeat(service, "node-a", address("node-a"), TTL, served)
        first.groups.assert().isEqualTo(served)
        store.heartbeat(service, "node-b", address("node-b"), TTL)
        store.members(service).associate { it.node to it.groups }.assert().isEqualTo(
            mapOf("node-a" to served, "node-b" to emptySet()),
        )
        val narrowed = store.heartbeat(service, "node-a", address("node-a"), TTL, setOf("topic:a.b"))
        store.members(service).first().assert().isEqualTo(narrowed)
        narrowed.groups.assert().containsExactly("topic:a.b")
    }

    /**
     * A service's own membership (`''`) and two narrower ones of the same service keep their records apart, each keyed
     * by its service, its membership and its node: each lists its own members alone, as their heartbeats wrote them,
     * and one node's record in one is not its record in another. A service named as the joined key of a narrower one
     * (`<service>/<membership>`) is another service, whose members no membership of the first lists.
     */
    @Test
    fun `memberships of one service and the service's own keep their members apart`(): Unit = runBlocking {
        val own = store.heartbeat(service, "node-a", address("node-a"), TTL, setOf("order"))
        val walker = store.heartbeat(service, "node-a", address("node-a"), TTL, setOf("order.order@1a2b"), ACCESS)
        store.heartbeat(service, "node-b", address("node-b"), TTL, membership = ACCESS)
        store.heartbeat(service, "node-c", address("node-c"), TTL, membership = REVISION)
        store.heartbeat("$service/$ACCESS", "node-d", address("node-d"), TTL)
        own.membership.assert().isEmpty()
        walker.membership.assert().isEqualTo(ACCESS)
        store.members(service).assert().containsExactly(own)
        store.members(service, ACCESS).map { it.node }.assert().containsExactly("node-a", "node-b")
        store.members(service, ACCESS).first().assert().isEqualTo(walker)
        store.members(service, REVISION).map { it.node to it.membership }.assert().containsExactly("node-c" to REVISION)
        store.members("$service/$ACCESS").map { it.node }.assert().containsExactly("node-d")
        store.members(service + "_other", ACCESS).assert().isEmpty()
    }

    @Test
    fun `a node that leaves one membership stays a member of the others`(): Unit = runBlocking {
        listOf("", ACCESS, REVISION).forEach { membership ->
            store.heartbeat(service, "node-a", address("node-a"), TTL, membership = membership)
        }
        store.leave(service, "node-a", ACCESS)
        store.members(service, ACCESS).assert().isEmpty()
        store.members(service).map { it.node }.assert().containsExactly("node-a")
        store.members(service, REVISION).map { it.node }.assert().containsExactly("node-a")
        store.leave(service, "node-a")
        store.members(service).assert().isEmpty()
        store.members(service, REVISION).map { it.node }.assert().containsExactly("node-a")
    }

    /**
     * A crashed node's record stays behind (#6703): a heartbeat deletes the records of its membership expired for more
     * than [LeaseStore.EXPIRED_MEMBER_TTLS] TTLs, and keeps the ones expired for less, the live ones and other
     * services'. The store is read as it stood at the start, where a kept record shows and a deleted one does not.
     */
    @Test
    fun `a heartbeat deletes the member records long expired, and keeps the others`(): Unit = runBlocking {
        val other = service + "_other"
        val start = clock.millis()
        store.heartbeat(service, "node-old", address("node-old"), TTL)
        store.heartbeat(other, "node-x", address("node-x"), TTL)
        clock.advance(60.seconds)
        store.heartbeat(service, "node-recent", address("node-recent"), TTL)
        // node-old has been expired for the multiple and a second more, node-recent for less.
        clock.set(start + (TTL * (LeaseStore.EXPIRED_MEMBER_TTLS + 1)).inWholeMilliseconds + 1_000)
        store.heartbeat(service, "node-live", address("node-live"), TTL)
        clock.set(start)
        store.members(service).map { it.node }.assert().containsExactly("node-live", "node-recent")
        store.members(other).map { it.node }.assert().containsExactly("node-x")
    }

    @Test
    fun `a heartbeat deletes the expired member records at most once per ttl`(): Unit = runBlocking {
        val now = clock.millis()
        val long = (TTL * (LeaseStore.EXPIRED_MEMBER_TTLS + 1)).inWholeMilliseconds
        // The first heartbeat of the membership deletes; then a record written long ago, by a clock behind.
        store.heartbeat(service, "node-a", address("node-a"), TTL)
        clock.set(now - long)
        store.heartbeat(service, "node-old", address("node-old"), TTL)
        // Less than a TTL after the last delete, a heartbeat deletes nothing.
        clock.set(now + (TTL - 1.seconds).inWholeMilliseconds)
        store.heartbeat(service, "node-a", address("node-a"), TTL)
        clock.set(now - long)
        store.members(service).map { it.node }.assert().contains("node-old")
        // A TTL after it, the next one does.
        clock.set(now + TTL.inWholeMilliseconds)
        store.heartbeat(service, "node-a", address("node-a"), TTL)
        clock.set(now - long)
        store.members(service).map { it.node }.assert().doesNotContain("node-old")
    }

    /**
     * A heartbeat deletes the long expired records of its own membership alone: the service's other memberships, its
     * own included, keep theirs, expired as long or live, until a heartbeat of theirs is due. Each store is read late,
     * where a live record shows, and as it stood at the start, where a kept expired record shows too.
     */
    @Test
    fun `a heartbeat deletes the long expired member records of its membership alone`(): Unit = runBlocking {
        val start = clock.millis()
        val long = TTL * (LeaseStore.EXPIRED_MEMBER_TTLS + 2)
        listOf("", ACCESS, REVISION).forEach { membership ->
            store.heartbeat(service, "node-old", address("node-old"), TTL, membership = membership)
        }
        // Live past the late heartbeat; written less than a TTL of its own after the first delete, it deletes nothing.
        listOf("", REVISION).forEach { membership ->
            store.heartbeat(service, "node-long", address("node-long"), long, membership = membership)
        }
        clock.set(start + (TTL * (LeaseStore.EXPIRED_MEMBER_TTLS + 1)).inWholeMilliseconds + 1_000)
        store.heartbeat(service, "node-live", address("node-live"), TTL, membership = ACCESS)
        store.members(service, ACCESS).map { it.node }.assert().containsExactly("node-live")
        store.members(service).map { it.node }.assert().containsExactly("node-long")
        store.members(service, REVISION).map { it.node }.assert().containsExactly("node-long")
        clock.set(start)
        store.members(service, ACCESS).map { it.node }.assert().containsExactly("node-live")
        store.members(service).map { it.node }.assert().containsExactly("node-long", "node-old")
        store.members(service, REVISION).map { it.node }.assert().containsExactly("node-long", "node-old")
    }

    protected companion object {
        internal const val GROUP_SUFFIX = 12
        private const val CONTENDERS = 16
        val TTL = 10.seconds

        /** A narrower membership of the service's nodes, as the runtime names a context's access walks'. */
        private const val ACCESS = "order#access"

        /** Another, as the runtime names a state revision's. */
        private const val REVISION = "order#snapshot/order.order@1"

        /** The internal address the tests give [node]. */
        fun address(node: String): String = "$node.internal:7070"
    }
}
