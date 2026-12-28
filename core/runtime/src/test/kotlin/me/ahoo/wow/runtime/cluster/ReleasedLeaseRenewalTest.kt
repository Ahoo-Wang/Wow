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

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.TestTimeSource

/**
 * A renewal round that runs while this node gives a partition up, after its lease is released and before its gate is
 * removed (#7352): in a hand-off, and in a start that failed. The round finds the lease gone, and takes it for no loss:
 * no warning, nothing counted lost, nothing woken to stop the partition a second time.
 */
class ReleasedLeaseRenewalTest {
    private val time = TestTimeSource()
    private val options = ClusterOptions()
    private val limit = options.leaseTtl - options.renewInterval
    private val gates = ConcurrentHashMap<Int, PartitionGate>()

    /** What came of the renewal rounds run while a partition is given up. */
    private val rounds = CopyOnWriteArrayList<LeaseRenewals.Round>()
    private var woken = 0
    private val runtime = mockk<SubscriptionRuntime>(relaxed = true)

    /** The lease store's clock, moved by the tests that let a lease expire. */
    @Volatile
    private var now = 1_700_000_000_000L
    private val inner = InMemoryLeaseStore(clockOf { now })

    /** The renewals' lines, logged under the ownership's name. */
    private val warnings = LoggedEvents.of(PartitionOwnership::class.java.name)

    /** Run once, right after the next release returns: the partition is given up there, its gate not removed yet. */
    @Volatile
    private var afterRelease: (suspend () -> Unit)? = null

    /** Whether a release fails, the store unreachable, after [afterRelease] ran: the lease stays this node's. */
    @Volatile
    private var releaseFails = false

    private val leases = object : LeaseStore by inner {
        override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean {
            val released = releaseFails || inner.release(group, partition, owner)
            afterRelease?.let { round ->
                afterRelease = null
                round()
            }
            check(!releaseFails) { "The lease store is unreachable." }
            return released
        }
    }

    private val renewals = LeaseRenewals(GROUP, NODE, leases, options, time, gates, limit) { woken++ }

    private val runs = runs()

    /** The partitions' runs, each hand-off telling [drained] once its partition drained, before its lease goes. */
    private fun runs(drained: suspend (Int) -> Unit = {}) = PartitionRuns(
        GROUP,
        NODE,
        leases,
        options,
        time,
        limit,
        gates,
        listOf(runtime),
        null,
        emptyList(),
        partitionChanged = {},
        drained = drained,
    )

    @AfterEach
    fun close() {
        warnings.close()
    }

    /** A renewal round run while [partition]'s gate is still there, its lease released. */
    private fun roundWhileReleased(partition: Int) {
        afterRelease = {
            gates.containsKey(partition).assert().isTrue()
            rounds += renewals.renew()
        }
    }

    private fun assertNothingLost() {
        rounds.single().lost.assert().isEqualTo(0)
        woken.assert().isEqualTo(0)
        warnings.messages.filter { "lost the lease" in it }.assert().isEmpty()
        gates.assert().isEmpty()
    }

    @Test
    fun `a renewal round between a hand-off's release and the removal of its gate takes nothing for lost`(): Unit =
        runBlocking {
            runs.acquire(0, null)
            val gate = gates.getValue(0)
            roundWhileReleased(0)

            runs.handOff(listOf(0))

            gate.lost.assert().isFalse()
            assertNothingLost()
            inner.owners(GROUP).assert().isEmpty()
        }

    @Test
    fun `a renewal round between a failed start's release and the removal of its gate takes nothing for lost`(): Unit =
        runBlocking {
            coEvery { runtime.startPartition(0, any()) } throws IllegalStateException("The runtime cannot start.")
            roundWhileReleased(0)

            runs.acquire(0, null)

            assertNothingLost()
            inner.owners(GROUP).assert().isEmpty()
        }

    /**
     * After a release that failed: the gate is gone, and the lease is still this node's, as it was before the release,
     * neither renewed nor reported by the rounds since, so it expires by its TTL and another node takes the partition.
     */
    private suspend fun assertLeftToExpire(expiry: Long) {
        rounds.single().let { round ->
            round.leases.assert().isEqualTo(0)
            round.lost.assert().isEqualTo(0)
        }
        woken.assert().isEqualTo(0)
        gates.assert().isEmpty()
        renewals.renew()
        inner.owners(GROUP).single().let {
            it.owner.assert().isEqualTo(NODE)
            it.expiresAt.assert().isEqualTo(expiry)
        }
        now = expiry
        inner.acquire(GROUP, 0, OTHER, options.leaseTtl).assert().isNotNull()
    }

    @Test
    fun `a hand-off whose release fails leaves its lease to expire, its gate gone, unrenewed and unreported`():
        Unit = runBlocking {
        runs.acquire(0, null)
        val expiry = inner.owners(GROUP).single().expiresAt
        releaseFails = true
        roundWhileReleased(0)

        runs.handOff(listOf(0))

        assertLeftToExpire(expiry)
    }

    @Test
    fun `a failed start whose release fails leaves its lease to expire, its gate gone, unrenewed and unreported`():
        Unit = runBlocking {
        coEvery { runtime.startPartition(0, any()) } throws IllegalStateException("The runtime cannot start.")
        releaseFails = true
        // Its expiry is the acquisition's, read in the round while the release is under way.
        var expiry = 0L
        afterRelease = {
            expiry = inner.owners(GROUP).single().expiresAt
            gates.containsKey(0).assert().isTrue()
            rounds += renewals.renew()
        }

        runs.acquire(0, null)

        assertLeftToExpire(expiry)
    }

    @Test
    fun `a lease lost to another node while a hand-off drains, before its release, is reported lost`(): Unit =
        runBlocking {
            val draining = runs { partition ->
                // The lease expires and another node takes the partition while this one drains it.
                now = inner.owners(GROUP).single().expiresAt
                inner.acquire(GROUP, partition, OTHER, options.leaseTtl).assert().isNotNull()
                rounds += renewals.renew()
            }
            draining.acquire(0, null)
            val gate = gates.getValue(0)

            draining.handOff(listOf(0))

            gate.lost.assert().isTrue()
            rounds.single().lost.assert().isEqualTo(1)
            woken.assert().isEqualTo(1)
            warnings.messages.single { "lost the lease" in it }.assert().contains("partition 0")
            // Its release took nothing from the node that holds the partition now.
            inner.owners(GROUP).single().owner.assert().isEqualTo(OTHER)
            gates.assert().isEmpty()
        }

    private companion object {
        const val NODE = "node-1"
        const val OTHER = "node-2"
        val GROUP = LeaseGroup("releasing-service", "releasing")
    }
}
