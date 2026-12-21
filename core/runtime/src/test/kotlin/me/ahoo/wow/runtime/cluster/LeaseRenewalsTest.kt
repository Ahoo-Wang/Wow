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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/** The renewals of an ownership's leases on their own, against a store that misbehaves at a chosen moment of a round. */
class LeaseRenewalsTest {
    private val time = TestTimeSource()
    private val options = ClusterOptions()
    private val limit = options.leaseTtl - options.renewInterval
    private val gates = ConcurrentHashMap<Int, PartitionGate>()
    private val rounds = CopyOnWriteArrayList<RenewalRound>()
    private var woken = 0

    private val acquisitions = AcquisitionGate(NODE, GROUP.service, options.reconcileInterval, options.leaseTtl, time)

    private fun renewals(leases: LeaseStore, hook: (RenewalRound) -> Unit = { rounds += it }) =
        LeaseRenewals(GROUP, NODE, leases, options, time, gates, limit, hook, acquisitions) { woken++ }

    private fun held(partition: Int): PartitionGate =
        PartitionGate(time.markNow(), limit).also { it.started() }.also { gates[partition] = it }

    @Test
    fun `a lease that goes overdue while its round's renewal fails is lost in that round`(): Unit = runBlocking {
        val gate = held(0)
        val leases = mockk<LeaseStore> {
            coEvery { renew(any(), any(), any(), any()) } answers {
                // The store hangs past the margin, then fails: the lease may have expired meanwhile.
                time += limit + 1.seconds
                error("The lease store is unreachable.")
            }
        }
        renewals(leases).renew()
        gate.lost.assert().isTrue()
        gate.open.assert().isFalse()
        rounds.single().lost.assert().isEqualTo(1)
        rounds.single().failed.assert().isEqualTo(0)
        woken.assert().isEqualTo(1)
    }

    @Test
    fun `a lease going overdue while its renewal runs is lost as it does, not once the call answers`() = runTest {
        val clock = testScheduler.timeSource
        val gate = PartitionGate(clock.markNow(), limit).also { it.started() }.also { it.current = true }
        val own = ConcurrentHashMap(mapOf(0 to gate))
        val held = AcquisitionGate(NODE, GROUP.service, options.reconcileInterval, options.leaseTtl, clock)
        val leases = mockk<LeaseStore> {
            // A store that answers within the call's TTL, as its contract allows, but no sooner.
            coEvery { renew(any(), any(), any(), any()) } coAnswers {
                delay(options.leaseTtl)
                emptyList()
            }
        }
        val sut = LeaseRenewals(GROUP, NODE, leases, options, clock, own, limit, { rounds += it }, held) { woken++ }
        val round = launch { sut.renew() }
        advanceTimeBy(limit + 1.milliseconds)
        gate.lost.assert().isTrue()
        woken.assert().isEqualTo(1)
        held.state.assert().isEqualTo(AcquisitionGate.State.HOLDING)
        round.join()
        // Lost once, in time: the round reports it, and the store's answer wakes nothing again.
        woken.assert().isEqualTo(1)
        rounds.single().lost.assert().isEqualTo(1)
    }

    @Test
    fun `a lease lost while its renewal ran, which then fails, is reported lost, not failed`() = runTest {
        val clock = testScheduler.timeSource
        val gate = PartitionGate(clock.markNow(), limit).also { it.started() }.also { it.current = true }
        val held = AcquisitionGate(NODE, GROUP.service, options.reconcileInterval, options.leaseTtl, clock)
        val leases = mockk<LeaseStore> {
            // A store that gives up at the TTL, as a PostgreSQL renewal timing out does.
            coEvery { renew(any(), any(), any(), any()) } coAnswers {
                delay(options.leaseTtl)
                error("The lease store timed out.")
            }
        }
        val own = ConcurrentHashMap(mapOf(0 to gate))
        LeaseRenewals(GROUP, NODE, leases, options, clock, own, limit, { rounds += it }, held) { woken++ }.renew()
        gate.lost.assert().isTrue()
        rounds.single().lost.assert().isEqualTo(1)
        rounds.single().failed.assert().isEqualTo(0)
        woken.assert().isEqualTo(1)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a watch whose loss fails ends alone, and the round reads its answer`(cancelled: Boolean) = runTest {
        val clock = testScheduler.timeSource
        val gate = PartitionGate(clock.markNow(), limit).also { it.started() }
        // A partition still starting takes no command: the watch does not wait for it.
        val starting = PartitionGate(clock.markNow(), limit)
        val leases = mockk<LeaseStore> {
            // The store renews the starting partition's lease, not the other's, which the watch lost meanwhile.
            coEvery { renew(any(), any(), any(), any()) } coAnswers {
                delay(options.leaseTtl)
                listOf(Lease(GROUP, 1, NODE, 1, 0))
            }
        }
        val own = ConcurrentHashMap(mapOf(0 to gate, 1 to starting))
        val sut = LeaseRenewals(GROUP, NODE, leases, options, clock, own, limit, { rounds += it }, null) {
            woken++
            if (cancelled) throw CancellationException("The wake was cancelled.") else error("The wake failed.")
        }
        val round = launch { sut.renew() }
        advanceTimeBy(limit + 1.milliseconds)
        // The watch took the lease as lost before its wake failed, and ended; the round still waits for its store.
        gate.lost.assert().isTrue()
        round.isActive.assert().isTrue()
        round.join()
        round.isCancelled.assert().isFalse()
        rounds.single().lost.assert().isEqualTo(1)
    }

    @Test
    fun `a lease going overdue while a renewal blocks its thread is lost as it does`(): Unit = runBlocking {
        val short = ClusterOptions(leaseTtl = 1.seconds, renewInterval = 300.milliseconds)
        val margin = short.leaseTtl - short.renewInterval
        val clock = TimeSource.Monotonic
        val gate = PartitionGate(clock.markNow(), margin).also { it.started() }.also { it.current = true }
        val own = ConcurrentHashMap(mapOf(0 to gate))
        val held = AcquisitionGate(NODE, GROUP.service, short.reconcileInterval, short.leaseTtl, clock)
        val answer = CountDownLatch(1)
        val leases = mockk<LeaseStore> {
            // A store on a blocking driver: no cancellation ends the call before it answers.
            coEvery { renew(any(), any(), any(), any()) } coAnswers {
                withContext(Dispatchers.IO) { answer.await() }
                emptyList()
            }
        }
        val sut = LeaseRenewals(GROUP, NODE, leases, short, clock, own, margin, { rounds += it }, held) { woken++ }
        val round = launch(Dispatchers.Default) { sut.renew() }
        try {
            delay(margin + 150.milliseconds)
            round.isCompleted.assert().isFalse()
            gate.lost.assert().isTrue()
            woken.assert().isEqualTo(1)
            held.state.assert().isEqualTo(AcquisitionGate.State.HOLDING)
        } finally {
            answer.countDown()
        }
        round.join()
        rounds.single().lost.assert().isEqualTo(1)
        woken.assert().isEqualTo(1)
    }

    @Test
    fun `a renewal that fails holds the node's acquisitions on the store back, and one that answers lets them go`(): Unit =
        runBlocking {
            held(0)
            val failing = mockk<LeaseStore> {
                coEvery { renew(any(), any(), any(), any()) } throws IllegalStateException("The lease store is down.")
            }
            renewals(failing).renew()
            acquisitions.state.assert().isEqualTo(AcquisitionGate.State.SUSPECTED)
            val answering = mockk<LeaseStore> {
                coEvery { renew(any(), any(), any(), any()) } answers { emptyList() }
            }
            renewals(answering).renew()
            acquisitions.open.assert().isFalse()
        }

    @Test
    fun `a lease left unrenewed past the margin holds the acquisitions back, though no call failed`(): Unit = runBlocking {
        held(0).current = true
        time += limit + 1.seconds
        renewals(mockk()).loseOverdue().assert().isEqualTo(1)
        acquisitions.state.assert().isEqualTo(AcquisitionGate.State.HOLDING)
        // A heartbeat answered before the woken reconcile asks the partition again: the gate still holds.
        acquisitions.recorded("a heartbeat") { Unit }
        acquisitions.state.assert().isEqualTo(AcquisitionGate.State.HOLDING)
    }

    @Test
    fun `a lease overdue from the start, a slow acquisition the store answered, holds nothing back`() {
        held(0)
        time += limit + 1.seconds
        renewals(mockk()).loseOverdue().assert().isEqualTo(1)
        acquisitions.open.assert().isFalse()
    }

    @Test
    fun `a partition handed off while its renewal runs is not lost`(): Unit = runBlocking {
        val gate = held(0)
        val leases = mockk<LeaseStore> {
            coEvery { renew(any(), any(), any(), any()) } answers {
                // Handed off and released meanwhile: the store no longer gives its lease back.
                gates.remove(0)
                emptyList()
            }
        }
        renewals(leases).renew()
        gate.lost.assert().isFalse()
        rounds.single().lost.assert().isEqualTo(0)
        woken.assert().isEqualTo(0)
    }

    @Test
    fun `a partition released while its renewal runs, its gate not yet removed, is not lost`(): Unit = runBlocking {
        val gate = held(0)
        val leases = mockk<LeaseStore> {
            coEvery { renew(any(), any(), any(), any()) } answers {
                // Asked before its hand-off released it, answered after: the store no longer gives its lease back, and
                // its gate is still there (#7352).
                gate.released = true
                emptyList()
            }
        }
        renewals(leases).renew()
        gate.lost.assert().isFalse()
        rounds.single().lost.assert().isEqualTo(0)
        woken.assert().isEqualTo(0)
    }

    @Test
    fun `a round's hook cancelled is not taken for a failure of the hook`(): Unit = runBlocking {
        held(0)
        val leases = mockk<LeaseStore> { coEvery { renew(any(), any(), any(), any()) } returns emptyList() }
        assertThrows<CancellationException> {
            renewals(leases) { throw CancellationException("The node stops.") }.renew()
        }
    }

    @Test
    fun `losing several leases in one round marks every lost gate before waking the reconciler once`(): Unit =
        runBlocking {
            val all = (0 until 4).map { held(it) }
            val leases = mockk<LeaseStore> { coEvery { renew(any(), any(), any(), any()) } returns emptyList() }
            var allLostAtWake = false
            val sut = LeaseRenewals(GROUP, NODE, leases, options, time, gates, limit, { rounds += it }, acquisitions) {
                woken++
                allLostAtWake = all.all { it.lost && !it.open }
            }
            sut.renew()
            woken.assert().isEqualTo(1)
            allLostAtWake.assert().isTrue()
            rounds.single().lost.assert().isEqualTo(4)
        }

    @Test
    fun `several overdue leases are all marked lost and acquisitions held before waking the reconciler once`() {
        val all = (0 until 4).map { held(it).also { gate -> gate.current = true } }
        time += limit + 1.seconds
        var allLostAtWake = false
        var stateAtWake: AcquisitionGate.State? = null
        val sut = LeaseRenewals(GROUP, NODE, mockk(), options, time, gates, limit, { rounds += it }, acquisitions) {
            woken++
            allLostAtWake = all.all { it.lost && !it.open }
            stateAtWake = acquisitions.state
        }
        sut.loseOverdue().assert().isEqualTo(4)
        woken.assert().isEqualTo(1)
        allLostAtWake.assert().isTrue()
        stateAtWake.assert().isEqualTo(AcquisitionGate.State.HOLDING)
    }

    private companion object {
        const val NODE = "node-1"
        val GROUP = LeaseGroup("renewing-service", "renewing")
    }
}
