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
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Leases this node held current that go overdue while their round's renewal fails ([LeaseRenewals.renew]): the
 * leases are lost and the reconciler woken, as [LeaseRenewals.loseOverdue] does for one overdue before the round.
 * The acquisitions gate states one contract for both: "leases this node held current went unrenewed past the margin
 * (`leaseTtl − renewInterval`), which is what drops partitions in the first place. Only the probe's answer closes it"
 * ([AcquisitionGate]).
 */
class LapsedDuringFailedRenewalTest {
    private val time = TestTimeSource()
    private val options = ClusterOptions()
    private val limit = options.leaseTtl - options.renewInterval
    private val gates = ConcurrentHashMap<Int, PartitionGate>()
    private val rounds = CopyOnWriteArrayList<RenewalRound>()
    private val acquisitions =
        AcquisitionGate(NODE, GROUP.service, options.reconcileInterval, options.leaseTtl, time, Random(1))

    private fun held(partition: Int): PartitionGate =
        PartitionGate(time.markNow(), limit).also { it.started() }.also { gates[partition] = it }

    /** A store whose renewal hangs past the margin, then fails: the leases may have expired meanwhile. */
    private fun hangingStore() = mockk<LeaseStore> {
        coEvery { renew(any(), any(), any(), any()) } answers {
            time += limit + 1.seconds
            error("The lease store is unreachable.")
        }
    }

    private fun renewals(leases: LeaseStore, onWake: () -> Unit = {}) =
        LeaseRenewals(GROUP, NODE, leases, options, time, gates, limit, { rounds += it }, acquisitions, onWake)

    @Test
    fun `current leases that go overdue while their renewal fails hold the acquisitions back`(): Unit = runBlocking {
        val all = (0 until 4).map { held(it).also { gate -> gate.current = true } }
        var stateAtWake: AcquisitionGate.State? = null
        renewals(hangingStore()) {
            stateAtWake = acquisitions.state
        }.renew()

        val lostAtWake = all.all { it.lost && !it.open }
        // A heartbeat answered before the woken reconcile asks the four partitions again.
        acquisitions.recorded("a heartbeat") { Unit }
        val admissions = (0 until 4).map { acquisitions.admit() }

        lostAtWake.assert().isTrue()
        stateAtWake.assert().isEqualTo(AcquisitionGate.State.HOLDING)
        // One at a time, a probe, until the store answers it: not every partition at once.
        admissions.first().assert().isEqualTo(AcquisitionGate.Admission.PROBE)
        admissions.drop(1).assert().containsExactly(null, null, null)
    }

    @Test
    fun `the same leases overdue before the round hold the acquisitions back`(): Unit = runBlocking {
        (0 until 4).map { held(it).also { gate -> gate.current = true } }
        time += limit + 1.seconds
        renewals(mockk()).loseOverdue()

        acquisitions.recorded("a heartbeat") { Unit }
        val admissions = (0 until 4).map { acquisitions.admit() }

        acquisitions.state.assert().isEqualTo(AcquisitionGate.State.HOLDING)
        admissions.first().assert().isEqualTo(AcquisitionGate.Admission.PROBE)
        admissions.drop(1).assert().containsExactly(null, null, null)
    }

    @Test
    fun `a lease never held current, lapsed while its renewal fails, holds nothing back`(): Unit = runBlocking {
        held(0)
        var stateAtWake: AcquisitionGate.State? = null
        renewals(hangingStore()) {
            stateAtWake = acquisitions.state
        }.renew()

        // The renewal's failure alone suspects the store; a slow acquisition the store answered holds nothing back.
        stateAtWake.assert().isEqualTo(AcquisitionGate.State.SUSPECTED)
    }

    private companion object {
        const val NODE = "node-1"
        val GROUP = LeaseGroup("lapsed-service", "lapsed")
    }
}
