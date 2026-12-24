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

package me.ahoo.wow.runtime.cluster

import ch.qos.logback.classic.Level
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Startup and standby-activation version compatibility checks (#10495): a node refuses to join its service beside a
 * live member on another major version or more than one minor version away, leaving no member record and no lease.
 */
class VersionSkewTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stopAll(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    @Test
    fun `a node two minors ahead refuses beside a live member, names it and the ttl, and leaves no trace`(): Unit =
        runBlocking {
            val shared = SharedCluster()
            val live = node("node-old", shared.forVersion("10.0.3"), wowVersion = "10.0.3")
            live.start()

            val refused = node("node-new", shared.forVersion("10.2.0"), wowVersion = "10.2.0")
            val failure = assertThrows<IllegalStateException> { refused.start() }

            failure.message.assert()
                .contains("node-new")
                .contains("10.2.0")
                .contains("node-old")
                .contains("10.0.3")
                .contains("wow.cluster.member-ttl")
            refused.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            live.isReady.assert().isTrue()

            // No live member record (service or narrower) and no lease left by the refused node.
            shared.leases.members(NODE_SERVICE).map { it.node }.assert().containsExactly("node-old")
            shared.leases.members(NODE_SERVICE, "$BANK#access").map { it.node }.assert().containsExactly("node-old")
            shared.leases.owners(LeaseGroup.of(NODE_SERVICE, BANK)).map { it.owner }.distinct().assert()
                .containsExactly("node-old")
        }

    @Test
    fun `a node two minors behind refuses beside a live newer member`(): Unit = runBlocking {
        val shared = SharedCluster()
        val live = node("node-new", shared.forVersion("10.2.1"), wowVersion = "10.2.1")
        live.start()

        val refused = node("node-old", shared.forVersion("10.0.0"), wowVersion = "10.0.0")
        val failure = assertThrows<IllegalStateException> { refused.start() }

        failure.message.assert().contains("node-new").contains("10.2.1").contains("10.0.0")
        refused.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        shared.leases.members(NODE_SERVICE).map { it.node }.assert().containsExactly("node-new")
    }

    @Test
    fun `a node on another major version refuses in both directions`(): Unit = runBlocking {
        val forward = SharedCluster()
        node("node-10-fwd", forward.forVersion("10.9.0"), wowVersion = "10.9.0").start()
        assertThrows<IllegalStateException> {
            node("node-11-fwd", forward.forVersion("11.0.0"), wowVersion = "11.0.0").start()
        }.message.assert().contains("node-10-fwd").contains("10.9.0").contains("11.0.0")
        forward.leases.members(NODE_SERVICE).map { it.node }.assert().containsExactly("node-10-fwd")

        val backward = SharedCluster()
        node("node-11-bwd", backward.forVersion("11.0.0"), wowVersion = "11.0.0").start()
        assertThrows<IllegalStateException> {
            node("node-10-bwd", backward.forVersion("10.9.0"), wowVersion = "10.9.0").start()
        }.message.assert().contains("node-11-bwd").contains("11.0.0").contains("10.9.0")
        backward.leases.members(NODE_SERVICE).map { it.node }.assert().containsExactly("node-11-bwd")
    }

    @Test
    fun `a standby node starts beside an incompatible member and refuses on activation, stopping cleanly`(): Unit =
        runBlocking {
            val shared = SharedCluster()
            val live = node("node-old", shared.forVersion("10.0.0"), wowVersion = "10.0.0")
            live.start()

            val standby = node("node-new", shared.forVersion("10.2.0"), wowVersion = "10.2.0")
            standby.start(standby = true)
            standby.standby.assert().isTrue()
            standby.isReady.assert().isTrue()

            val failure = assertThrows<IllegalStateException> { standby.activate("operator", "cut-over") }
            failure.message.assert().contains("node-old").contains("10.0.0").contains("10.2.0")
            standby.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            live.isReady.assert().isTrue()

            shared.leases.members(NODE_SERVICE).map { it.node }.assert().containsExactly("node-old")
            shared.leases.members(NODE_SERVICE, "$BANK#access").map { it.node }.assert().containsExactly("node-old")
            shared.leases.owners(LeaseGroup.of(NODE_SERVICE, BANK)).map { it.owner }.distinct().assert()
                .containsExactly("node-old")
        }

    @Test
    fun `adjacent minors, patches, and pre-releases of same or adjacent minors start beside each other`(): Unit =
        runBlocking {
            val allowedPairs = listOf(
                "10.0.0" to "10.1.0",
                "10.1.0" to "10.0.0",
                "10.1.0" to "10.1.5",
                "10.0.0-rc.32" to "10.0.0",
                "10.0.0" to "10.0.0-SNAPSHOT",
                "10.0.0-rc.32" to "10.1.0-SNAPSHOT",
                "10.1.2+build.42" to "10.0.9-beta.1",
                "10.0" to "10.1",
            )
            allowedPairs.forEachIndexed { index, (liveVersion, startingVersion) ->
                val shared = SharedCluster()
                val first = node("first-$index", shared.forVersion(liveVersion), wowVersion = liveVersion)
                val second = node("second-$index", shared.forVersion(startingVersion), wowVersion = startingVersion)
                first.start()
                second.start()
                second.isReady.assert().isTrue()
                shared.leases.members(NODE_SERVICE).map { it.node }.assert()
                    .containsExactlyInAnyOrder("first-$index", "second-$index")
                second.stop()
                first.stop()
            }
        }

    @Test
    fun `a pre-release two minors away still refuses`(): Unit = runBlocking {
        val shared = SharedCluster()
        node("node-rc-0", shared.forVersion("10.0.0-rc.32"), wowVersion = "10.0.0-rc.32").start()
        assertThrows<IllegalStateException> {
            node("node-rc-2", shared.forVersion("10.2.0-rc.1"), wowVersion = "10.2.0-rc.1").start()
        }.message.assert().contains("node-rc-0").contains("10.0.0-rc.32")
    }

    @Test
    fun `a node starts once a killed incompatible member expires past member-ttl`(): Unit = runBlocking {
        val clock = MutableClock(Instant.parse("2026-12-24T00:00:00Z").toEpochMilli())
        val shared = SharedCluster(clock = clock)
        val ttl = fastNodeOptions().cluster.memberTtl
        // Simulate a killed 10.0.0 node whose record still sits live in the lease store.
        shared.leases.writeAs("10.0.0").heartbeat(
            NODE_SERVICE,
            "node-killed",
            "node-killed.internal:9090",
            ttl,
            setOf(BANK),
        )

        assertThrows<IllegalStateException> {
            node("node-new-1", shared.forVersion("10.2.0"), clock = clock, wowVersion = "10.2.0").start()
        }.message.assert().contains("node-killed").contains("10.0.0")

        clock.advance(ttl + 1.seconds)

        val retry = node("node-new-2", shared.forVersion("10.2.0"), clock = clock, wowVersion = "10.2.0")
        retry.start()
        retry.isReady.assert().isTrue()
        shared.leases.members(NODE_SERVICE).map { it.node }.assert().containsExactly("node-new-2")
    }

    @Test
    fun `a missing or unparseable version on a live member or the starting node warns and starts`(): Unit =
        runBlocking {
            val badVersions = listOf(null, "", "unknown", "v10.0.0", "010.0.0", "10.0.0.1", "10.0.0-", "9999999999.0.0")
            LoggedEvents.of("me.ahoo.wow.runtime.cluster.VersionSkew").use { logged ->
                badVersions.forEachIndexed { index, bad ->
                    val shared = SharedCluster()
                    val first = node("peer-$index", shared.forVersion(bad), wowVersion = bad)
                    val second = node("check-$index", shared.forVersion("10.2.0"), wowVersion = "10.2.0")
                    first.start()
                    second.start()
                    second.isReady.assert().isTrue()
                    second.stop()
                    first.stop()
                }
                val warnMessages = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                warnMessages.size.assert().isGreaterThanOrEqualTo(badVersions.size * 2)
                badVersions.indices.forEach { index ->
                    warnMessages.any { it.contains("peer-$index") }.assert().isTrue()
                }
            }
        }

    @Test
    fun `a pod restarted under the same node id ignores its own stale incompatible record`(): Unit = runBlocking {
        val clock = MutableClock(Instant.parse("2026-12-24T00:00:00Z").toEpochMilli())
        val shared = SharedCluster(clock = clock)
        shared.leases.writeAs("10.0.0")
            .heartbeat(NODE_SERVICE, "pod-0", "pod-0.internal:9090", 30.seconds, setOf(BANK))

        val restarted = node("pod-0", shared.forVersion("10.2.0"), clock = clock, wowVersion = "10.2.0")
        restarted.start()
        restarted.isReady.assert().isTrue()
        shared.leases.members(NODE_SERVICE).single().wowVersion.assert().isEqualTo("10.2.0")
    }

    @Test
    fun `two incompatible nodes starting at the same instant catch each other on join`(): Unit = runBlocking {
        val shared = SharedCluster()
        val arrived = AtomicInteger(0)
        val bothCheckedA = CompletableDeferred<Unit>()
        fun barrierFor(version: String): LeaseStore {
            val writer = shared.leases.writeAs(version)
            return object : LeaseStore by writer {
                override suspend fun members(service: String, membership: String): List<Member> {
                    val result = writer.members(service, membership)
                    if (membership.isEmpty() && result.isEmpty()) {
                        if (arrived.incrementAndGet() == 2) {
                            bothCheckedA.complete(Unit)
                        }
                        bothCheckedA.await()
                    }
                    return result
                }
            }
        }

        val nodeA = node("node-a", shared.withLeases(barrierFor("10.0.0")), wowVersion = "10.0.0")
        val nodeB = node("node-b", shared.withLeases(barrierFor("10.2.0")), wowVersion = "10.2.0")
        val outcomes = coroutineScope {
            listOf(
                async { runCatching { nodeA.start() } },
                async { runCatching { nodeB.start() } },
            ).awaitAll()
        }

        outcomes.count { it.isFailure }.assert().isGreaterThanOrEqualTo(1)
        outcomes.filter { it.isFailure }.forEach {
            it.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
        }
        // Never both running side by side, and any refused node left no record or lease.
        val liveNodes = shared.leases.members(NODE_SERVICE).map { it.node }
        liveNodes.size.assert().isLessThanOrEqualTo(1)
        shared.leases.owners(LeaseGroup.of(NODE_SERVICE, BANK)).map { it.owner }.distinct().forEach { owner ->
            liveNodes.contains(owner).assert().isTrue()
        }
    }

    @Test
    fun `a refusal on a second lease store leaves no member record or lease on the first store`(): Unit = runBlocking {
        val storeOne = VersionedLeaseStore()
        val storeTwo = VersionedLeaseStore()
        val logOne = InMemoryEventLog(PARTITIONS)
        val logTwo = InMemoryEventLog(PARTITIONS)
        val checkADone = AtomicInteger(0)

        // Live incompatible member appears on storeTwo right after Check A reads storeTwo.
        val racingStoreTwo = object : LeaseStore by storeTwo.writeAs("10.2.0") {
            override suspend fun members(service: String, membership: String): List<Member> {
                val current = storeTwo.members(service, membership)
                if (membership.isEmpty() && checkADone.incrementAndGet() == 1) {
                    storeTwo.writeAs("10.0.0").heartbeat(
                        service,
                        "node-late",
                        "node-late.internal:9090",
                        30.seconds,
                        setOf(LEDGER),
                    )
                }
                return current
            }
        }

        val backends = BackendFactory { context ->
            val log = if (context == BANK) logOne else logTwo
            val leases = if (context == BANK) storeOne.writeAs("10.2.0") else racingStoreTwo
            ContextBackends(
                log = log,
                checkpoints = InMemoryCheckpointStore(),
                leases = leases,
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                reservations = InMemoryReservationStore(),
            )
        }

        val refused = node("node-multi", backends, contexts = arrayOf(BANK, LEDGER), wowVersion = "10.2.0")
        val failure = assertThrows<IllegalStateException> { refused.start() }
        failure.message.assert().contains("node-late").contains("10.0.0")
        refused.state.assert().isEqualTo(ServiceNode.State.STOPPED)

        storeOne.members(NODE_SERVICE).assert().isEmpty()
        storeOne.members(NODE_SERVICE, "$BANK#access").assert().isEmpty()
        storeOne.owners(LeaseGroup.of(NODE_SERVICE, BANK)).assert().isEmpty()
        storeTwo.members(NODE_SERVICE).map { it.node }.assert().containsExactly("node-late")
        storeTwo.members(NODE_SERVICE, "$LEDGER#access").assert().isEmpty()
        storeTwo.owners(LeaseGroup.of(NODE_SERVICE, LEDGER)).assert().isEmpty()
    }

    @Test
    fun `startup adds at most one members read per lease store`(): Unit = runBlocking {
        val shared = SharedCluster()
        val reads = AtomicInteger(0)
        val counted = object : LeaseStore by shared.leases.writeAs("10.0.0") {
            override suspend fun members(service: String, membership: String): List<Member> {
                if (membership.isEmpty()) {
                    reads.incrementAndGet()
                }
                return shared.leases.members(service, membership)
            }
        }
        val quietCluster = ClusterOptions(
            leaseTtl = 10.minutes,
            renewInterval = 1.minutes,
            memberTtl = 10.minutes,
            heartbeatInterval = 1.minutes,
            reconcileInterval = 1.minutes,
            routeRefreshInterval = 1.minutes,
            reconcileTimeout = 15.minutes,
        )
        val started = node(
            "node-cost",
            shared.withLeases(counted),
            contexts = arrayOf(BANK, LEDGER),
            options = fastNodeOptions().copyWith(cluster = quietCluster),
            wowVersion = "10.0.0",
        )
        started.start()
        // 1 read for Check A on the single shared store + 1 per joined context group (BANK and LEDGER).
        reads.get().assert().isEqualTo(3)
    }

    @Test
    fun `memberAddress resolves itself and live peers, refreshing on miss and tolerating a failing store`(): Unit =
        runBlocking {
            val shared = SharedCluster()
            val first = node("addr-a", shared.forVersion("10.0.0"), wowVersion = "10.0.0")
            val second = node("addr-b", shared.forVersion("10.0.0"), wowVersion = "10.0.0")
            first.start()
            first.memberAddress("addr-a").assert().isEqualTo("addr-a.internal:9090")

            second.start()
            // Miss triggers a refresh from the lease store and populates knownMembers().
            first.memberAddress("addr-b").assert().isEqualTo("addr-b.internal:9090")
            first.memberAddress("addr-b").assert().isEqualTo("addr-b.internal:9090")
            first.knownMembers().assert()
                .containsEntry("addr-a", "addr-a.internal:9090")
                .containsEntry("addr-b", "addr-b.internal:9090")

            val failRefresh = AtomicInteger(0)
            val flaky = object : LeaseStore by shared.leases.writeAs("10.0.0") {
                override suspend fun members(service: String, membership: String): List<Member> {
                    if (failRefresh.get() > 0) error("store temporarily down")
                    return shared.leases.members(service, membership)
                }
            }
            val third = node("addr-c", shared.withLeases(flaky), wowVersion = "10.0.0")
            third.start()
            failRefresh.set(1)
            // A failing store refresh keeps the last snapshot rather than throwing.
            third.memberAddress("missing-peer", refresh = true).assert().isNull()
        }

    private fun node(
        name: String,
        backends: BackendFactory,
        vararg contexts: String = arrayOf(BANK),
        options: ServiceNodeOptions = fastNodeOptions(),
        clock: Clock = Clock.systemUTC(),
        wowVersion: String?,
    ): ServiceNode = ServiceNode(
        NODE_SERVICE,
        name,
        "$name.internal:9090",
        contexts.map { accountModel(it) },
        accountsManifest(*contexts),
        backends,
        channel,
        options = options,
        clock = clock,
        contracts = ContractDirectory(accountsManifest(*contexts)),
        wowVersion = wowVersion,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    /** One shared in-memory lease store backing multiple nodes with distinct [wowVersion]s. */
    private class VersionedLeaseStore(private val clock: Clock = Clock.systemUTC()) : LeaseStore {
        private val backing = InMemoryLeaseStore(clock, wowVersion = null)
        private val versions = ConcurrentHashMap<Triple<String, String, String>, String>()

        fun writeAs(version: String?): LeaseStore = VersionedWriter(version)

        private inner class VersionedWriter(private val version: String?) : LeaseStore by this {
            override suspend fun heartbeat(
                service: String,
                node: String,
                address: String,
                ttl: Duration,
                groups: Set<String>,
                membership: String,
            ): Member {
                val key = Triple(service, membership, node)
                if (version == null) versions.remove(key) else versions[key] = version
                return backing.heartbeat(service, node, address, ttl, groups, membership)
                    .let { Member(it.service, it.node, it.address, it.expiresAt, it.groups, version, it.membership) }
            }
        }

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration) =
            backing.acquire(group, partition, owner, ttl)

        override suspend fun renew(group: LeaseGroup, partitions: Collection<Int>, owner: String, ttl: Duration) =
            backing.renew(group, partitions, owner, ttl)

        override suspend fun release(group: LeaseGroup, partition: Int, owner: String) =
            backing.release(group, partition, owner)

        override suspend fun owners(group: LeaseGroup) = backing.owners(group)

        override suspend fun heartbeat(
            service: String,
            node: String,
            address: String,
            ttl: Duration,
            groups: Set<String>,
            membership: String,
        ) = backing.heartbeat(service, node, address, ttl, groups, membership)

        override suspend fun members(service: String, membership: String): List<Member> =
            backing.members(service, membership).map { member ->
                val version = versions[Triple(service, membership, member.node)]
                Member(
                    member.service,
                    member.node,
                    member.address,
                    member.expiresAt,
                    member.groups,
                    version,
                    member.membership,
                )
            }

        override suspend fun leave(service: String, node: String, membership: String) {
            versions.remove(Triple(service, membership, node))
            backing.leave(service, node, membership)
        }
    }

    private class SharedCluster(clock: Clock = Clock.systemUTC()) {
        val leases = VersionedLeaseStore(clock)
        private val logs = ConcurrentHashMap<String, InMemoryEventLog>()
        private val checkpoints = ConcurrentHashMap<String, InMemoryCheckpointStore>()
        private val ledgers = ConcurrentHashMap<String, InMemoryFailureLedger>()
        private val snapshots = ConcurrentHashMap<String, InMemorySnapshotStore>()
        private val reservations = ConcurrentHashMap<String, InMemoryReservationStore>()

        fun forVersion(version: String?): BackendFactory = withLeases(leases.writeAs(version))

        fun withLeases(store: LeaseStore): BackendFactory = BackendFactory { context ->
            ContextBackends(
                log = logs.computeIfAbsent(context) { InMemoryEventLog(PARTITIONS) },
                checkpoints = checkpoints.computeIfAbsent(context) { InMemoryCheckpointStore() },
                leases = store,
                ledger = ledgers.computeIfAbsent(context) { InMemoryFailureLedger() },
                snapshots = SnapshotTargets.single(snapshots.computeIfAbsent(context) { InMemorySnapshotStore() }),
                reservations = reservations.computeIfAbsent(context) { InMemoryReservationStore() },
            )
        }
    }

    private companion object {
        const val BANK = "bank"
        const val LEDGER = "ledger"
        const val PARTITIONS = 4
    }
}
