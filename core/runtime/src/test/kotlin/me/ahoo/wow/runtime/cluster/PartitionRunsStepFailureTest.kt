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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Verifies [PartitionRuns] and [GroupFence] emit [NodeStepFailed] on absorbed step and cancellation failures. */
@OptIn(ExperimentalCoroutinesApi::class)
class PartitionRunsStepFailureTest {
    @Test
    fun `PartitionOwnership stop should observe PARTITION_STEP with class name only on exception and self-cancellation`() =
        runTest {
            val secret = "secret-lease-token-1234"
            val delegate = InMemoryLeaseStore()
            val failingRelease = object : LeaseStore by delegate {
                override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean =
                    throw IllegalStateException("release failed: $secret")
            }
            val cancellingTimer = object : PartitionWork {
                override suspend fun startPartition(partition: Int) = Unit

                override suspend fun stopPartition(partition: Int) = Unit

                override suspend fun stop() {
                    throw CancellationException("timer stop cancelled: $secret")
                }
            }
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    observed += event
                }
            }
            val ownership = PartitionOwnership(
                GROUP,
                NODE,
                { "$NODE.internal:7070" },
                partitions = 1,
                leases = failingRelease,
                options = ClusterOptions(
                    leaseTtl = 10.seconds,
                    renewInterval = 3.seconds,
                    reconcileInterval = 50.milliseconds,
                    heartbeatInterval = 50.milliseconds,
                    routeRefreshInterval = 50.milliseconds,
                ),
                context = StandardTestDispatcher(testScheduler),
                timeSource = testScheduler.timeSource,
                timers = listOf(cancellingTimer),
                observer = observer,
            )

            ownership.start()
            ownership.owned.assert().containsExactly(0)
            ownership.stop()

            val failures = observed.filterIsInstance<NodeStepFailed>()
            failures.assert().contains(
                NodeStepFailed(
                    NodeStepFailed.Step.PARTITION_STEP,
                    GROUP.display,
                    IllegalStateException::class.java.name,
                ),
                NodeStepFailed(
                    NodeStepFailed.Step.PARTITION_STEP,
                    GROUP.display,
                    CancellationException::class.java.name,
                ),
            )
            failures.forEach { event ->
                event.error.assert().doesNotContain(secret)
                event.toString().assert().doesNotContain(secret)
            }
        }

    @Test
    fun `GroupFence stopTimers failure should observe PARTITION_STEP with exception class name only`() = runTest {
        val secret = "secret-fence-timer-5678"

        val failures = fenceStopping(work { throw IllegalArgumentException("bad timer state: $secret") })

        failures.assert().containsExactly(
            NodeStepFailed(
                NodeStepFailed.Step.PARTITION_STEP,
                GROUP.display,
                IllegalArgumentException::class.java.name,
            ),
        )
        failures.single().toString().assert().doesNotContain(secret)
    }

    @Test
    fun `GroupFence stopTimers should observe a stop's own cancellation and stop the timers after it`() = runTest {
        val secret = "secret-store-cancel"
        val stopped = CopyOnWriteArrayList<Int>()

        val failures = fenceStopping(work { throw CancellationException(secret) }, work { stopped += it })

        failures.assert().containsExactly(
            NodeStepFailed(
                NodeStepFailed.Step.PARTITION_STEP,
                GROUP.display,
                CancellationException::class.java.name,
            ),
        )
        failures.single().toString().assert().doesNotContain(secret)
        stopped.assert().containsExactly(0)
    }

    /** Work that does [stopping] with a partition it is to stop. */
    private fun work(stopping: (Int) -> Unit) = object : PartitionWork {
        override suspend fun startPartition(partition: Int) = Unit

        override suspend fun stopPartition(partition: Int) = stopping(partition)

        override suspend fun stop() = Unit
    }

    /** The failed steps observed as a stuck reconcile's fence stops the [timers] of partition 0. */
    private suspend fun TestScope.fenceStopping(vararg timers: PartitionWork): List<NodeStepFailed> {
        val options = ClusterOptions()
        val gates = ConcurrentHashMap<Int, PartitionGate>()
        gates[0] = PartitionGate(testScheduler.timeSource.markNow(), options.leaseTtl).also { it.started() }
        val membership = ServiceMembership(
            GROUP.service,
            NODE,
            { "$NODE.internal:7070" },
            InMemoryLeaseStore(),
            options,
            StandardTestDispatcher(testScheduler),
            testScheduler.timeSource,
        )
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val fence = GroupFence(
            GROUP,
            NODE,
            options,
            testScheduler.timeSource,
            gates,
            membership,
            timers.toList(),
            observer,
        ) {}

        fence.reconcileStarted()
        advanceTimeBy(options.reconcileTimeout + 1.seconds)
        fence.check(this)
        runCurrent()
        return observed.filterIsInstance<NodeStepFailed>()
    }

    private companion object {
        const val NODE = "node-1"
        val GROUP = LeaseGroup("step-service", "step-ctx")
    }
}
