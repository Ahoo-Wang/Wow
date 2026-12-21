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
import ch.qos.logback.classic.Logger
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Starting and stopping an ownership's partitions on their own, with the gates map they alone write. */
class PartitionRunsTest {
    private val time = TestTimeSource()
    private val options = ClusterOptions()
    private val gates = ConcurrentHashMap<Int, PartitionGate>()
    private val runtime = mockk<SubscriptionRuntime>(relaxed = true)
    private val intake = mockk<SubscriptionRuntime>(relaxed = true)
    private val changed = CopyOnWriteArrayList<Int>()
    private val leases = InMemoryLeaseStore()
    private val runs = PartitionRuns(
        GROUP,
        NODE,
        leases,
        options,
        time,
        options.leaseTtl - options.renewInterval,
        gates,
        listOf(runtime),
        intake,
        emptyList(),
        partitionChanged = { changed += it },
    )

    @Test
    fun `a partition no gate holds is not handed off`(): Unit = runBlocking {
        runs.handOff(listOf(0))
        coVerify(exactly = 0) { runtime.stopPartition(any()) }
        coVerify(exactly = 0) { intake.stopPartition(any()) }
        changed.assert().isEmpty()
    }

    @Test
    fun `a partition whose lease was lost is stopped whole, its states dropped, and its gate removed`(): Unit =
        runBlocking {
            gates[0] = PartitionGate(time.markNow(), options.leaseTtl).also {
                it.started()
                it.lost = true
            }
            runs.dropLost(gates.toMap(), retaken = emptySet(), reads = null)
            coVerify { intake.stopPartition(0) }
            coVerify { runtime.stopPartition(0) }
            changed.assert().containsExactly(0)
            gates.assert().isEmpty()
        }

    @Test
    fun `a lease taken while the ownership is fenced is lost at once, never renewed nor opened`(): Unit = runBlocking {
        val steps = CopyOnWriteArrayList<Int>()
        val fenced = PartitionRuns(
            GROUP,
            NODE,
            leases,
            options,
            time,
            options.leaseTtl - options.renewInterval,
            gates,
            listOf(runtime),
            intake,
            emptyList(),
            partitionChanged = { changed += it },
            progressed = { steps += 0 },
            fenced = { true },
        )
        fenced.acquire(0, null)
        val gate = gates.getValue(0)
        gate.lost.assert().isTrue()
        gate.open.assert().isFalse()
        // The acquisition is a step of the reconcile all the same.
        steps.assert().hasSize(1)
        // Once the reconcile moves again, it is dropped as any lost partition.
        fenced.dropLost(gates.toMap(), retaken = emptySet(), reads = null)
        gates.assert().isEmpty()
        steps.assert().hasSize(2)
    }

    @Test
    fun `a fence that falls while a partition starts is asked again once its gate opens, which closes it`(): Unit =
        runBlocking {
            var fencedNow = false
            // No walk of the gates here: the start alone must see the fence that fell while it ran.
            coEvery { runtime.startPartition(0, any()) } answers { fencedNow = true }
            val runs = PartitionRuns(
                GROUP,
                NODE,
                leases,
                options,
                time,
                options.leaseTtl - options.renewInterval,
                gates,
                listOf(runtime),
                intake,
                emptyList(),
                partitionChanged = { changed += it },
                fenced = { fencedNow },
            )
            runs.acquire(0, null)
            val gate = gates.getValue(0)
            gate.starting.assert().isFalse()
            gate.lost.assert().isTrue()
            gate.open.assert().isFalse()
        }

    @Test
    fun `a start cancelled from within is stopped, released and forgotten, then the cancellation goes on up`(): Unit =
        runBlocking {
            // #5879: the cancellation was rethrown before the failed start's way out, and its gate stayed, never open.
            coEvery { runtime.startPartition(0, any()) } throws CancellationException("The runtime's scope is gone.")
            assertThrows<CancellationException> { runs.acquire(0, null) }
            gates.assert().isEmpty()
            leases.owners(GROUP).assert().isEmpty()
            coVerify { runtime.stopPartition(0) }
        }

    @Test
    fun `a start failing at a timer runner stops the intake and the runners that had started`(): Unit =
        runBlocking {
            val first = mockk<TimerRunner>(relaxed = true)
            val second = mockk<TimerRunner>(relaxed = true)
            coEvery { second.startPartition(0) } throws IllegalStateException("The timer store is gone.")
            val timed = PartitionRuns(
                GROUP,
                NODE,
                leases,
                options,
                time,
                options.leaseTtl - options.renewInterval,
                gates,
                listOf(runtime),
                intake,
                listOf(first, second),
                partitionChanged = { changed += it },
            )
            timed.acquire(0, null)
            coVerify { intake.startPartition(0, any()) }
            coVerify { first.startPartition(0) }
            // Nothing of the partition runs once its lease is released: not the intake, nor the runner that started.
            coVerify { first.stopPartition(0) }
            coVerify { second.stopPartition(0) }
            coVerify { intake.stopPartition(0) }
            coVerify { runtime.stopPartition(0) }
            gates.assert().isEmpty()
            leases.owners(GROUP).assert().isEmpty()
        }

    /** Runs whose hand-offs tell [drained] of each partition; [runtime] records when it stops one into [steps]. */
    private fun telling(steps: MutableList<String>, drained: suspend (Int) -> Unit): PartitionRuns {
        coEvery { runtime.stopPartition(any()) } answers { steps += "subscriptions stopped" }
        return PartitionRuns(
            GROUP,
            NODE,
            leases,
            options,
            time,
            options.leaseTtl - options.renewInterval,
            gates,
            listOf(runtime),
            intake,
            emptyList(),
            partitionChanged = {},
            drained = drained,
        )
    }

    @Test
    fun `a hand-off tells the log once drained, before the subscriptions stop and the lease goes`(): Unit =
        runBlocking {
            val steps = CopyOnWriteArrayList<String>()
            val told = telling(steps) { partition ->
                val held = leases.owners(GROUP).map { it.partition }
                steps += "drained $partition, lease held ${partition in held}"
            }
            told.acquire(0, null)
            told.handOff(listOf(0))
            steps.assert().containsExactly("drained 0, lease held true", "subscriptions stopped")
            leases.owners(GROUP).assert().isEmpty()
        }

    @Test
    fun `a log that fails to hear of a hand-off holds up none of it`(): Unit = runBlocking {
        val steps = CopyOnWriteArrayList<String>()
        val told = telling(steps) { error("The log is unavailable.") }
        told.acquire(0, null)
        told.handOff(listOf(0))
        steps.assert().containsExactly("subscriptions stopped")
        leases.owners(GROUP).assert().isEmpty()
        gates.assert().isEmpty()
    }

    @Test
    fun `a contested partition asks the lease store once when gated`(): Unit = runBlocking {
        leases.acquire(GROUP, 0, "node-2", options.leaseTtl).assert().isNotNull()
        val counted = CountingLeases(leases)
        val acquisitions = acquisitionGate()
        gatedRuns(counted, acquisitions).acquire(0, null)
        counted.acquireCalls.get().assert().isEqualTo(1)
        gates.assert().isEmpty()
        acquisitions.open.assert().isFalse()
    }

    @Test
    fun `a probe that finds another node holding the partition closes the gate without a second call`(): Unit =
        runBlocking {
            leases.acquire(GROUP, 0, "node-2", options.leaseTtl).assert().isNotNull()
            val counted = CountingLeases(leases)
            val acquisitions = acquisitionGate()
            acquisitions.failed("previous acquisition", IllegalStateException("down"), hold = true)
            time += 1.seconds
            gatedRuns(counted, acquisitions).acquire(0, null)
            counted.acquireCalls.get().assert().isEqualTo(1)
            acquisitions.state.assert().isEqualTo(AcquisitionGate.State.CLOSED)
            gates.assert().isEmpty()
        }

    @Test
    fun `an acquisition held back by an open gate does not call the lease store`(): Unit = runBlocking {
        val counted = CountingLeases(leases)
        val acquisitions = acquisitionGate()
        acquisitions.failed("previous acquisition", IllegalStateException("down"), hold = true)
        gatedRuns(counted, acquisitions).acquire(0, null)
        counted.acquireCalls.get().assert().isEqualTo(0)
        acquisitions.state.assert().isEqualTo(AcquisitionGate.State.HOLDING)
        gates.assert().isEmpty()
    }

    @Test
    fun `an uncontested partition with a gate acquires once and opens its gate`(): Unit = runBlocking {
        val counted = CountingLeases(leases)
        val acquisitions = acquisitionGate()
        gatedRuns(counted, acquisitions).acquire(0, null)
        counted.acquireCalls.get().assert().isEqualTo(1)
        gates.getValue(0).open.assert().isTrue()
        acquisitions.open.assert().isFalse()
    }

    @Test
    fun `a reconcile wave logs one INFO summary for 64 partitions and individual acquisitions at DEBUG`(): Unit =
        runBlocking {
            val ownershipLogger = LoggerFactory.getLogger(PartitionOwnership::class.java) as Logger
            val previousLevel = ownershipLogger.level
            ownershipLogger.level = Level.DEBUG
            try {
                LoggedEvents.of<PartitionOwnership>().use { logged ->
                    ReconcileRound(runs, gates).move((0 until 64).toSet(), reads = null)
                    val infoMessages = logged.events.filter { it.level == Level.INFO }.map { it.formattedMessage }
                    val debugMessages = logged.events.filter { it.level == Level.DEBUG }.map { it.formattedMessage }
                    infoMessages.assert().containsExactly(
                        "$NODE acquired 64 partitions (0..63) of ${GROUP.display}.",
                    )
                    debugMessages.assert().hasSize(64)
                    debugMessages.any { it == "$NODE acquired partition 0 of ${GROUP.display}." }.assert().isTrue()
                    debugMessages.any { it == "$NODE acquired partition 63 of ${GROUP.display}." }.assert().isTrue()
                }
            } finally {
                ownershipLogger.level = previousLevel
            }
        }

    @Test
    fun `a reconcile wave summarizes non-contiguous and single acquisitions, and logs nothing when none acquired`(): Unit =
        runBlocking {
            val round = ReconcileRound(runs, gates)
            LoggedEvents.of<PartitionOwnership>().use { logged ->
                round.move(setOf(0, 1, 2, 5, 8, 9), reads = null)
                round.move(setOf(0, 1, 2, 5, 8, 9, 12), reads = null)
                round.move(setOf(0, 1, 2, 5, 8, 9, 12), reads = null)
                val infoMessages = logged.events.filter { it.level == Level.INFO }.map { it.formattedMessage }
                infoMessages.assert().containsExactly(
                    "$NODE acquired 6 partitions (0..2, 5, 8..9) of ${GROUP.display}.",
                    "$NODE acquired 1 partition (12) of ${GROUP.display}.",
                )
            }
        }

    @Test
    fun `re-acquiring lost partitions in a reconcile wave is included in the INFO summary`(): Unit = runBlocking {
        gates[3] = PartitionGate(time.markNow(), options.leaseTtl).also {
            it.started()
            it.lost = true
        }
        LoggedEvents.of<PartitionOwnership>().use { logged ->
            ReconcileRound(runs, gates).move(setOf(3, 4), reads = null)
            val infoMessages = logged.events.filter { it.level == Level.INFO }.map { it.formattedMessage }
            infoMessages.assert().containsExactly(
                "$NODE acquired 2 partitions (3..4) of ${GROUP.display}.",
            )
        }
    }

    @Test
    fun `formatPartitionRanges formats empty, single, contiguous, and disjoint sets`() {
        formatPartitionRanges(emptyList()).assert().isEqualTo("")
        formatPartitionRanges(listOf(7)).assert().isEqualTo("7")
        formatPartitionRanges(listOf(3, 1, 2)).assert().isEqualTo("1..3")
        formatPartitionRanges(listOf(9, 2, 0, 5, 1, 8)).assert().isEqualTo("0..2, 5, 8..9")
    }

    @Test
    fun `runPast should absorb a block's own cancellation and rethrow the caller's own cancellation (#10056)`(): Unit =
        runBlocking {
            runPast(NODE, GROUP, "release partition 0", "continuing") {
                throw CancellationException("store timed out")
            }

            val entered = CompletableDeferred<Unit>()
            val job = async {
                runPast(NODE, GROUP, "release partition 0", "continuing") {
                    entered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
            }
            entered.await()
            job.cancel()
            assertThrows<CancellationException> { job.await() }
        }

    private fun acquisitionGate(): AcquisitionGate = AcquisitionGate(
        NODE,
        GROUP.service,
        base = 1.seconds,
        cap = 10.seconds,
        timeSource = time,
        random = object : Random() {
            override fun nextBits(bitCount: Int): Int = -1

            override fun nextDouble(): Double = 1.0
        },
    )

    private fun gatedRuns(leaseStore: LeaseStore, acquisitions: AcquisitionGate): PartitionRuns = PartitionRuns(
        GROUP,
        NODE,
        leaseStore,
        options,
        time,
        options.leaseTtl - options.renewInterval,
        gates,
        listOf(runtime),
        intake,
        emptyList(),
        partitionChanged = { changed += it },
        acquisitions = acquisitions,
    )

    private class CountingLeases(private val delegate: LeaseStore) : LeaseStore by delegate {
        val acquireCalls = AtomicInteger()

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
            acquireCalls.incrementAndGet()
            return delegate.acquire(group, partition, owner, ttl)
        }
    }

    private companion object {
        const val NODE = "node-1"
        val GROUP = LeaseGroup("running-service", "running")
    }
}
