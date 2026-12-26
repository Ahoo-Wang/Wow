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
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.runtime.health.LoopsHealth
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A lease store that fails one kind of call and answers the others, its probe too, as one whose account may not write a
 * table: the loop that makes the call is named in the node's `loops` health, alone, until the store answers it again.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The leases and the failures run on the test scheduler's virtual time.
class OwnershipLoopsHealthTest {
    /** A call on the lease store, and the loop that makes it. */
    enum class Call(val loop: String) {
        HEARTBEAT("membership/$SERVICE/heartbeat"),
        MEMBERS("membership/$SERVICE/read the members"),
        RENEW("ownership/$SERVICE/$GROUP/lease renewals"),
        OWNERS("ownership/$SERVICE/$GROUP/route refresh"),

        /** Held back between its failures ([AcquisitionGate]): a reconcile that asks for none is not one that works. */
        ACQUIRE("ownership/$SERVICE/$GROUP/reconcile"),
    }

    /** [leases], each call of the kind [down] failing. */
    private class FailingCalls(private val leases: LeaseStore) : LeaseStore {
        var down: Call? = null

        private fun check(call: Call) {
            if (down == call) throw StorageUnavailableException("The lease store refuses $call.")
        }

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
            check(Call.ACQUIRE)
            return leases.acquire(group, partition, owner, ttl)
        }

        override suspend fun renew(group: LeaseGroup, partitions: Collection<Int>, owner: String, ttl: Duration): List<Lease> {
            check(Call.RENEW)
            return leases.renew(group, partitions, owner, ttl)
        }

        override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean =
            leases.release(group, partition, owner)

        override suspend fun owners(group: LeaseGroup): List<Lease> {
            check(Call.OWNERS)
            return leases.owners(group)
        }

        override suspend fun heartbeat(
            service: String,
            node: String,
            address: String,
            ttl: Duration,
            groups: Set<String>,
            membership: String,
        ): Member {
            check(Call.HEARTBEAT)
            return leases.heartbeat(service, node, address, ttl, groups, membership)
        }

        override suspend fun members(service: String, membership: String): List<Member> {
            check(Call.MEMBERS)
            return leases.members(service, membership)
        }

        override suspend fun leave(service: String, node: String, membership: String) =
            leases.leave(service, node, membership)
    }

    private fun TestScope.ownership(
        leases: LeaseStore,
        fatals: NodeFatals,
        subscriptions: SubscriptionRuntime? = null,
    ): PartitionOwnership {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val address = { "$NODE.internal:7070" }
        val membership = ServiceMembership(
            SERVICE,
            NODE,
            address,
            leases,
            context = dispatcher + fatals.contextOf(Component.MEMBERSHIP, SERVICE),
            timeSource = testScheduler.timeSource,
        )
        return PartitionOwnership(
            LEASES,
            NODE,
            address,
            PARTITIONS,
            leases,
            subscriptions = subscriptions,
            context = dispatcher + fatals.contextOf(Component.OWNERSHIP, LEASES.display),
            timeSource = testScheduler.timeSource,
            membership = membership,
        )
    }

    private fun NodeFatals.failing(): List<String> = LoopsHealth.of(this, HealthOptions()).components.map { it.name }

    @ParameterizedTest
    @EnumSource(Call::class)
    fun `a loop whose call the store keeps failing should be named alone, until the call is answered`(call: Call) =
        runTest {
            val fatals = NodeFatals(NODE, nanos = { testScheduler.currentTime * NANOS_PER_MILLI })
            val memory = InMemoryLeaseStore(clockOf { testScheduler.currentTime })
            // Another node held a partition as it crashed: this one has it still to acquire.
            memory.acquire(LEASES, 0, "crashed", 3.seconds).assert().isNotNull()
            val leases = FailingCalls(memory)
            val ownership = ownership(leases, fatals)
            ownership.start()
            try {
                leases.down = call
                delay(5.seconds)
                // Failing, and not for as long as a store is taken for down after.
                fatals.failing().assert().isEmpty()

                delay(55.seconds)
                fatals.failing().assert().containsExactly(call.loop)

                leases.down = null
                delay(30.seconds)
                fatals.failingLoops.assert().isEmpty()
                ownership.owned.assert().hasSize(PARTITIONS)
            } finally {
                ownership.abort()
            }
            fatals.failingLoops.assert().isEmpty()
        }

    @Test
    fun `a reconcile whose partition start keeps failing while acquire succeeds should name reconcile once`() = runTest {
        val fatals = NodeFatals(NODE, nanos = { testScheduler.currentTime * NANOS_PER_MILLI })
        val memory = InMemoryLeaseStore(clockOf { testScheduler.currentTime })
        // Another node held partition 0 as it crashed: this node acquires 1..3 cleanly at start, then retries 0.
        memory.acquire(LEASES, 0, "crashed", 3.seconds).assert().isNotNull()
        var failZero = true
        val subscriptions = mockk<SubscriptionRuntime>(relaxed = true)
        coEvery { subscriptions.startPartition(0, any()) } coAnswers {
            if (failZero) throw StorageUnavailableException("The checkpoint store is down.")
        }
        val ownership = ownership(memory, fatals, subscriptions)
        LoggedEvents.of<LoopReport>().use { logged ->
            ownership.start()
            try {
                // Partitions 1..3 started cleanly while partition 0's start keeps failing after the lease expires.
                ownership.owned.assert().containsExactlyInAnyOrder(1, 2, 3)
                delay(30.seconds)
                fatals.failing().assert().containsExactly(Call.ACQUIRE.loop)
                ownership.owned.assert().containsExactlyInAnyOrder(1, 2, 3)
                logged.events.count {
                    it.level == Level.WARN && Call.ACQUIRE.loop in it.formattedMessage
                }.assert().isEqualTo(1)

                failZero = false
                delay(10.seconds)
                fatals.failingLoops.assert().isEmpty()
                ownership.owned.assert().hasSize(PARTITIONS)
            } finally {
                ownership.abort()
            }
        }
    }

    @Test
    fun `a reconcile whose partition start throws a store cancellation should still name reconcile`() = runTest {
        val fatals = NodeFatals(NODE, nanos = { testScheduler.currentTime * NANOS_PER_MILLI })
        val memory = InMemoryLeaseStore(clockOf { testScheduler.currentTime })
        memory.acquire(LEASES, 0, "crashed", 3.seconds).assert().isNotNull()
        var cancelZero = true
        val subscriptions = mockk<SubscriptionRuntime>(relaxed = true)
        coEvery { subscriptions.startPartition(0, any()) } coAnswers {
            if (cancelZero) throw CancellationException("store read timed out")
        }
        val ownership = ownership(memory, fatals, subscriptions)
        ownership.start()
        try {
            ownership.owned.assert().containsExactlyInAnyOrder(1, 2, 3)
            delay(30.seconds)
            fatals.failing().assert().containsExactly(Call.ACQUIRE.loop)

            cancelZero = false
            delay(10.seconds)
            fatals.failingLoops.assert().isEmpty()
            ownership.owned.assert().hasSize(PARTITIONS)
        } finally {
            ownership.abort()
        }
    }

    private companion object {
        const val SERVICE = "loops-service"
        const val GROUP = "loops"
        const val NODE = "node-a"
        const val PARTITIONS = 4
        const val NANOS_PER_MILLI = 1_000_000L
        val LEASES = LeaseGroup(SERVICE, GROUP)
    }
}
