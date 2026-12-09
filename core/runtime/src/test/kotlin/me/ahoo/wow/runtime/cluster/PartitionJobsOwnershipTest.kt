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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.schedule.PartitionJobs
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * #7414: the bringing-in-line of a context's jobs ([PartitionJobs]) in the work an ownership runs for the partitions it
 * holds, on virtual time: a lost lease stops the partition's sends at the reconcile the loss wakes, a fence stops the
 * sends of every partition it gives up, and a partition whose gate a fence or a renewal closed before its start ended
 * sends nothing: its sends are not started, or are stopped once the start ends.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The scheduler's time source times the leases and the reconcile.
class PartitionJobsOwnershipTest {
    /** One instance in each partition, so that every partition the node holds sends one command. */
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 0 5 * * *"), JobScope.SHARDED)

    /** Each partition's send once its command reached the forward, which holds it until it is cancelled. */
    private val reached = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

    /** Each partition's send once its held forward was cancelled. */
    private val cancelled = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

    /** Each start of a partition's work, with whether the ownership was fenced then. */
    private val starts = CopyOnWriteArrayList<Pair<Int, Boolean>>()

    private val gates = ConcurrentHashMap<Int, PartitionGate>()

    private fun reachedOf(partition: Int) = reached.computeIfAbsent(partition) { CompletableDeferred() }

    private fun cancelledOf(partition: Int) = cancelled.computeIfAbsent(partition) { CompletableDeferred() }

    @Test
    fun `a lost lease stops the partition's job sends at the reconcile it wakes, and no other partition's`(): Unit =
        runTest(timeout = 1.minutes) {
            val leases = LosingLeases(InMemoryLeaseStore(virtualClock()), LOST)
            val jobs = jobs()
            val ownership = ownership(leases, listOf(jobs))
            try {
                ownership.start()
                delay(5.seconds)
                (0 until PARTITIONS).forEach {
                    reachedOf(it).isCompleted.assert().describedAs("partition $it").isTrue()
                }

                // The next round does not get the lease back: the gate is lost, and the reconcile the loss wakes stops
                // the partition, its sends first. The lease, another node's now, is not taken back.
                leases.losing = true
                delay(ClusterOptions().renewInterval * 2)
                ownership.accepts(LOST).assert().isFalse()
                cancelledOf(LOST).isCompleted.assert().isTrue()
                jobs.partitions.assert().doesNotContain(LOST)
                (0 until PARTITIONS).filter { it != LOST }.forEach {
                    cancelledOf(it).isCompleted.assert().describedAs("partition $it").isFalse()
                }
            } finally {
                ownership.stop()
            }
        }

    @Test
    fun `a fence stops the job sends of the partitions it gives up, and one acquired while fenced starts none`(): Unit =
        runTest(timeout = 1.minutes) {
            val leases = HangingAcquisition(InMemoryLeaseStore(virtualClock()), HUNG)
            val jobs = jobs()
            lateinit var ownership: PartitionOwnership
            ownership = ownership(leases, listOf(Recorded(jobs, starts) { ownership.fenced }))
            try {
                // The first reconcile starts every partition but one, whose acquisition hangs: no step finishes after
                // the others, and past the reconcile timeout the group is fenced.
                val start = backgroundScope.launch { ownership.start() }
                val options = ClusterOptions()
                delay(options.reconcileTimeout + options.heartbeatInterval + options.drainTimeout)
                ownership.fenced.assert().isTrue()
                val givenUp = (0 until PARTITIONS) - HUNG
                givenUp.forEach {
                    reachedOf(it).isCompleted.assert().describedAs("partition $it").isTrue()
                    cancelledOf(it).isCompleted.assert().describedAs("partition $it").isTrue()
                }
                jobs.partitions.assert().isEmpty()

                // The hung acquisition returns while the group is fenced: the gate is lost at once and its work is not
                // started. Once the reconcile moves again the group recovers, and every partition's work starts anew.
                leases.release.complete(Unit)
                start.join()
                delay(30.seconds)
                ownership.fenced.assert().isFalse()
                starts.filter { (_, fenced) -> fenced }.assert().describedAs("starts while fenced").isEmpty()
                jobs.partitions.assert().isEqualTo((0 until PARTITIONS).toSet())
            } finally {
                leases.release.complete(Unit)
                ownership.stop()
            }
        }

    @Test
    fun `a partition acquired while its group is fenced starts no job send`(): Unit = runTest {
        val jobs = jobs()
        runs(listOf(Recorded(jobs, starts) { true }), fenced = { true }).acquire(HOME, null)
        gates.getValue(HOME).lost.assert().isTrue()
        starts.assert().isEmpty()
        jobs.partitions.assert().isEmpty()
    }

    @Test
    fun `a fence that falls as a partition's job sends start stops them once the start ends`(): Unit = runTest {
        var fencedNow = false
        val jobs = jobs()
        val work = object : PartitionWork by jobs {
            override suspend fun startPartition(partition: Int) {
                jobs.startPartition(partition)
                fencedNow = true
            }
        }
        runs(listOf(work), fenced = { fencedNow }).acquire(HOME, null)
        gates.getValue(HOME).lost.assert().isTrue()
        jobs.partitions.assert().isEmpty()
    }

    @Test
    fun `a lease lost as a partition's job sends start stops them once the start ends`(): Unit = runTest {
        val jobs = jobs()
        val work = object : PartitionWork by jobs {
            override suspend fun startPartition(partition: Int) {
                jobs.startPartition(partition)
                // A renewal that did not get the lease back, as the partition started.
                gates.getValue(partition).let {
                    it.lost = true
                    it.accepting = false
                }
            }
        }
        runs(listOf(work), fenced = { false }).acquire(HOME, null)
        gates.getValue(HOME).lost.assert().isTrue()
        jobs.partitions.assert().isEmpty()
    }

    /** The bringing-in-line of [sweep], whose forward holds each partition's send until it is cancelled. */
    private fun TestScope.jobs(): PartitionJobs = checkNotNull(
        PartitionJobs.of(
            NODE,
            GROUP.name,
            listOf(sweep),
            listOf(ScheduleJobModel.model(GROUP.name, listOf(sweep))),
            ServiceNodeOptions(),
            PARTITIONS,
            GlobalIdGenerator.UUID_V7,
            StandardTestDispatcher(testScheduler),
        ),
    ).also { jobs ->
        jobs.forward = { _, command ->
            val partition = Partitioner.partitionOf(command.ref, PARTITIONS)
            reachedOf(partition).complete(Unit)
            try {
                awaitCancellation()
            } catch (stopped: CancellationException) {
                cancelledOf(partition).complete(Unit)
                throw stopped
            }
        }
    }

    private fun TestScope.ownership(leases: LeaseStore, work: List<PartitionWork>) = PartitionOwnership(
        GROUP,
        NODE,
        { "$NODE.internal:7070" },
        PARTITIONS,
        leases,
        ClusterOptions(),
        context = StandardTestDispatcher(testScheduler),
        timeSource = testScheduler.timeSource,
        timers = work,
    )

    private fun TestScope.runs(work: List<PartitionWork>, fenced: () -> Boolean): PartitionRuns {
        val options = ClusterOptions()
        return PartitionRuns(
            GROUP,
            NODE,
            InMemoryLeaseStore(virtualClock()),
            options,
            testScheduler.timeSource,
            options.leaseTtl - options.renewInterval,
            gates,
            emptyList(),
            null,
            work,
            partitionChanged = {},
            fenced = fenced,
        )
    }

    /** The store's clock follows the test's virtual time. */
    private fun TestScope.virtualClock(): Clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(testScheduler.currentTime)
    }

    /** [work], each start of a partition recorded into [starts] with whether [fenced] said the group was fenced. */
    private class Recorded(
        private val work: PartitionWork,
        private val starts: MutableList<Pair<Int, Boolean>>,
        private val fenced: () -> Boolean,
    ) : PartitionWork by work {
        override suspend fun startPartition(partition: Int) {
            starts += partition to fenced()
            work.startPartition(partition)
        }
    }

    /** Leases that, once [losing], do not give back [partition]'s lease on a renewal, nor let it be acquired again. */
    private class LosingLeases(private val delegate: LeaseStore, private val partition: Int) : LeaseStore by delegate {
        @Volatile
        var losing = false

        override suspend fun renew(
            group: LeaseGroup,
            partitions: Collection<Int>,
            owner: String,
            ttl: Duration,
        ): List<Lease> = delegate.renew(group, partitions, owner, ttl).filter { !losing || it.partition != partition }

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
            if (losing && partition == this.partition) null else delegate.acquire(group, partition, owner, ttl)
    }

    /** Leases whose acquisitions of [partition] hang until [release] completes. */
    private class HangingAcquisition(private val delegate: LeaseStore, private val partition: Int) :
        LeaseStore by delegate {
        val release = CompletableDeferred<Unit>()

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
            if (partition == this.partition) {
                release.await()
            }
            return delegate.acquire(group, partition, owner, ttl)
        }
    }

    private companion object {
        const val NODE = "node-1"
        const val PARTITIONS = 4
        const val HOME = 0
        const val LOST = 1
        const val HUNG = 2
        val GROUP = LeaseGroup("shop-service", "shop")
    }
}
