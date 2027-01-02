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

package me.ahoo.wow.runtime.access

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A walk holds its lease while it walks (#7476): its pace's pause renews the lease every third of its TTL, so a pause
 * longer than the lease lets no other node take it; and a renewal that answers nothing stops the run, which records
 * nothing more over the progress of the node that holds the lease now, as the snapshot rebuild's run stops.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The lease store's clock and the walk's time are the scheduler's.
class AccessWalkLeaseTest : AccessWalkingFixtures() {
    /** [log], recording what [node] stamps and the progress it records for the walk. */
    private class Recorded(
        log: InMemoryEventLog,
        private val node: String,
        private val calls: MutableList<String>,
        private val recorded: () -> Unit = {},
    ) : WalkLog(log) {
        override suspend fun stamp(stamp: AccessStamp): Int =
            super.stamp(stamp).also { calls += "$node stamped ${stamp.ref.id}" }

        override suspend fun stampAll(stamps: List<AccessStamp>): Int =
            super.stampAll(stamps).also { stamps.forEach { calls += "$node stamped ${it.ref.id}" } }

        override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean =
            super.replace(type, before, after).also {
                if (before != null && after.epoch == before.epoch && after.crossings == before.crossings) {
                    calls += "$node recorded ${after.walked}"
                    recorded()
                }
            }
    }

    /** [Recorded], whose history reads the log store refuses (`StorageBusyException`), as its bulkhead does. */
    private class Refusing(log: InMemoryEventLog, node: String, calls: MutableList<String>) :
        WalkLog(Recorded(log, node, calls)) {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            flow { throw StorageBusyException("The log store's query bulkhead is full.") }
    }

    /** [leases], whose renewals answer nothing once [lost] is set. */
    private class Losing(private val leases: LeaseStore) : LeaseStore by leases {
        @Volatile
        var lost = false

        override suspend fun renew(
            group: LeaseGroup,
            partitions: Collection<Int>,
            owner: String,
            ttl: Duration,
        ): List<Lease> = if (lost) emptyList() else leases.renew(group, partitions, owner, ttl)
    }

    /** Two aggregates a second: a pause of about 500 ms after each, longer than the 240 ms lease. */
    private val slow =
        AccessStampOptions(walkBatch = 1, walkRate = 2, interval = 200.milliseconds, leaseTtl = 240.milliseconds)

    private fun TestScope.node(name: String, log: InMemoryEventLog, leases: LeaseStore, calls: MutableList<String>) =
        Recorded(log, name, calls).let { walks ->
            accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                name,
                listOf(model),
                Kernel(walks),
                { walks },
                leases,
                slow,
                time = testScheduler.timeSource,
            )
        }

    @Test
    fun `a pause longer than the lease keeps it, so no other node walks the type meanwhile`() =
        runTest(timeout = 1.minutes) {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2", "d-3"), "sales")
            val leases = InMemoryLeaseStore(clockOf { testScheduler.currentTime })
            val calls = CopyOnWriteArrayList<String>()
            val one = launch { node("n-1", log, leases, calls).maintain() }
            // n-1 stamps d-1 and pauses past the lease's TTL; n-2 runs meanwhile.
            delay(300.milliseconds)
            val two = launch { node("n-2", log, leases, calls).maintain() }
            one.join()
            two.join()
            calls.filter { it.startsWith("n-2") }.assert().isEmpty()
            calls.assert().contains("n-1 stamped d-1", "n-1 recorded 1")
        }

    @Test
    fun `a renewal that answers nothing stops the run without recording its page`() = runTest(timeout = 1.minutes) {
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1", "d-2"), "sales")
        val leases = Losing(InMemoryLeaseStore(clockOf { testScheduler.currentTime }))
        val calls = CopyOnWriteArrayList<String>()
        val walking = node("n-1", log, leases, calls)
        val run = launch { walking.maintain() }
        // As n-1 pauses after d-1, the lease store stops renewing its lease.
        delay(10.milliseconds)
        leases.lost = true
        run.join()
        calls.assert().containsExactly("n-1 stamped d-1")
        log.accessWalks.walk(type)!!.walked.assert().isEqualTo(0)
    }

    @Test
    fun `a lease lost waiting to read again after a refusal stops the run without recording its page`() =
        runTest(timeout = 1.minutes) {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1"), "sales")
            val leases = Losing(InMemoryLeaseStore(clockOf { testScheduler.currentTime }))
            val calls = CopyOnWriteArrayList<String>()
            val walks = Refusing(log, "n-1", calls)
            val walking = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(walks),
                { walks },
                leases,
                slow,
                time = testScheduler.timeSource,
            )
            // Every read of a history is refused; the lease store stops renewing as the walk waits to read again.
            leases.lost = true
            walking.maintain().assert().isFalse()
            calls.assert().isEmpty()
            log.accessWalks.walk(type)!!.walked.assert().isEqualTo(0)
        }

    @Test
    fun `a renewal after a page that answers nothing stops the run before its next page`() =
        runTest(timeout = 1.minutes) {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2", "d-3"), "sales")
            val leases = Losing(InMemoryLeaseStore(clockOf { testScheduler.currentTime }))
            val calls = CopyOnWriteArrayList<String>()
            // A pace that never waits: the run's first page holds one aggregate, and the lease is lost once it is
            // recorded.
            val walks = Recorded(log, "n-1", calls) { leases.lost = true }
            val walking = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(walks),
                { walks },
                leases,
                AccessStampOptions(
                    walkBatch = 1,
                    walkRate = 1_000_000,
                    interval = 200.milliseconds,
                    leaseTtl = 240.milliseconds,
                ),
                time = testScheduler.timeSource,
            )
            walking.maintain().assert().isFalse()
            calls.assert().containsExactly("n-1 stamped d-1", "n-1 recorded 1")
            log.accessWalks.walk(type)!!.completed.assert().isFalse()
        }

    @Test
    fun `a slow acquire past two thirds of the lease TTL still renews before expiry`() = runTest(timeout = 1.minutes) {
        // #8140: LeaseStore computes expiry at acquire's start; a 180 ms acquire on a 240 ms TTL (> 2/3 TTL) leaves
        // only 60 ms. Without counting from acquire's start, WalkLease would not renew until 180 + 80 = 260 ms, past
        // the 240 ms expiry, letting n-2 steal the walk at 250 ms.
        val log = InMemoryEventLog()
        unstamped(log, listOf("d-1", "d-2"), "sales")
        val backing = InMemoryLeaseStore(clockOf { testScheduler.currentTime })
        val slowAcquire = object : LeaseStore by backing {
            override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                val acquired = backing.acquire(group, partition, owner, ttl) ?: return null
                if (owner == "n-1") delay(180.milliseconds)
                return acquired
            }
        }
        val calls = CopyOnWriteArrayList<String>()
        val one = launch { node("n-1", log, slowAcquire, calls).maintain() }
        delay(250.milliseconds)
        val two = launch { node("n-2", log, slowAcquire, calls).maintain() }
        one.join()
        two.join()
        calls.filter { it.startsWith("n-2") }.assert().isEmpty()
        calls.assert().contains("n-1 stamped d-1", "n-1 recorded 1")
    }

    @Test
    fun `a slow access membership heartbeat past two thirds of TTL still heartbeats before expiry`() =
        runTest(timeout = 1.minutes) {
            // #8140: a 200 ms heartbeat on a 240 ms memberTtl leaves 40 ms; next heartbeat must start before 240 ms.
            val log = InMemoryEventLog()
            val backing = InMemoryLeaseStore(clockOf { testScheduler.currentTime })
            var first = true
            val slowHeartbeat = object : LeaseStore by backing {
                override suspend fun heartbeat(
                    service: String,
                    node: String,
                    address: String,
                    ttl: Duration,
                    groups: Set<String>,
                    membership: String,
                ): Member {
                    val member = backing.heartbeat(service, node, address, ttl, groups, membership)
                    if (first) {
                        first = false
                        delay(200.milliseconds)
                    }
                    return member
                }
            }
            val walking = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(log),
                { log },
                slowHeartbeat,
                AccessStampOptions(interval = 200.milliseconds, memberTtl = 240.milliseconds),
                time = testScheduler.timeSource,
                heartbeat = false,
            )
            walking.enterMembership(backgroundScope)
            // At 250 ms (past the initial 240 ms expiry), the member must still be live.
            delay(50.milliseconds)
            slowHeartbeat.members("service", "office#model").map { it.node }.assert().containsExactly("n-1")
            walking.stopWithMembership()
        }

    @Test
    fun `a stalled node whose lease lapsed cannot rewind a walk another node took over and completed`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2", "d-3", "d-4"), "sales")
            val clock = TestClock()
            val leases = InMemoryLeaseStore(clock)
            val reachedAdvance = CompletableDeferred<Unit>()
            val releaseAdvance = CompletableDeferred<Unit>()

            val stalled = object : WalkLog(log) {
                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    if (before != null && after.epoch == before.epoch && after.crossings == before.crossings) {
                        reachedAdvance.complete(Unit)
                        releaseAdvance.await()
                    }
                    return super.replace(type, before, after)
                }
            }
            val stalledNode = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(stalled),
                { stalled },
                leases,
                options,
                time = walkTime,
            )
            val finished = CompletableDeferred<Boolean>()
            val walkJob = launch(Dispatchers.Default) {
                try {
                    finished.complete(stalledNode.maintain())
                } catch (failure: Throwable) {
                    finished.completeExceptionally(failure)
                }
            }
            withTimeout(10.seconds) { reachedAdvance.await() }
            log.accessWalks.walk(type)!!.completed.assert().isFalse()

            clock.advance(options.leaseTtl + 1.milliseconds)
            val taking = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-2",
                listOf(model),
                Kernel(log),
                { log },
                leases,
                options,
                time = walkTime,
            )
            withTimeout(10.seconds) { while (taking.maintain()) continue }
            val completed = log.accessWalks.walk(type)!!
            completed.completed.assert().isTrue()
            completed.walked.assert().isEqualTo(4)
            completed.cursor.assert().isNotNull()

            releaseAdvance.complete(Unit)
            withTimeout(10.seconds) { finished.await() }.assert().isFalse()

            val after = log.accessWalks.walk(type)!!
            after.completed.assert().isTrue()
            after.walked.assert().isEqualTo(4)
            after.cursor.assert().isEqualTo(completed.cursor)
            stalledNode.pending(type).assert().isFalse()
            walkJob.cancel()
        }

    @Test
    fun `a stalled node whose lease lapsed cannot rewind a walk another node advanced partway`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            unstamped(log, listOf("d-1", "d-2", "d-3", "d-4", "d-5", "d-6"), "sales")
            val clock = TestClock()
            val leases = InMemoryLeaseStore(clock)
            val reachedAdvance = CompletableDeferred<Unit>()
            val releaseAdvance = CompletableDeferred<Unit>()

            val stalled = object : WalkLog(log) {
                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    if (before != null && after.epoch == before.epoch && after.crossings == before.crossings) {
                        reachedAdvance.complete(Unit)
                        releaseAdvance.await()
                    }
                    return super.replace(type, before, after)
                }
            }
            val stalledNode = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(stalled),
                { stalled },
                leases,
                AccessStampOptions(walkBatch = 1, walkRate = 1_000_000, interval = 1.seconds),
                time = walkTime,
            )
            val finished = CompletableDeferred<Boolean>()
            val walkJob = launch(Dispatchers.Default) {
                try {
                    finished.complete(stalledNode.maintain())
                } catch (failure: Throwable) {
                    finished.completeExceptionally(failure)
                }
            }
            withTimeout(10.seconds) { reachedAdvance.await() }

            clock.advance(options.leaseTtl + 1.milliseconds)
            val current = log.accessWalks.walk(type)!!
            val page2 = log.accessWalks.aggregates(type, null, limit = 3)
            log.accessWalks.replace(type, current, current.copy(cursor = page2.next, walked = 3, completed = false))
                .assert().isTrue()
            val partway = log.accessWalks.walk(type)!!

            releaseAdvance.complete(Unit)
            withTimeout(10.seconds) { finished.await() }.assert().isFalse()

            log.accessWalks.walk(type).assert().isEqualTo(partway)
            stalledNode.ownWalk(type).assert().isEqualTo(partway)
            walkJob.cancel()
        }

    @Test
    fun `acquiring a walk lease refreshes the recorded walk and stops when completed, changed or absent`(): Unit =
        runBlocking {
            // Case 1: completed between refresh and lease acquisition.
            val log1 = InMemoryEventLog()
            unstamped(log1, listOf("d-1", "d-2"), "sales")
            val backing1 = InMemoryLeaseStore()
            val completingOnAcquire = object : LeaseStore by backing1 {
                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                    val existing = log1.accessWalks.walk(type)!!
                    log1.accessWalks.replace(type, existing, existing.copy(cursor = null, walked = 2, completed = true))
                    return backing1.acquire(group, partition, owner, ttl)
                }
            }
            val recorded1 = Recording(log1)
            val walking1 = walkingOf(recorded1, completingOnAcquire)
            walking1.maintain().assert().isFalse()
            recorded1.calls.assert().isEmpty()
            walking1.pending(type).assert().isFalse()
            backing1.owners(LeaseGroup.of("service", "office#access-walk/document")).assert().isEmpty()

            // Case 2: schema changed between refresh and lease acquisition.
            val log2 = InMemoryEventLog()
            unstamped(log2, listOf("d-1"), "sales")
            val backing2 = InMemoryLeaseStore()
            val changingSchemaOnAcquire = object : LeaseStore by backing2 {
                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                    val existing = log2.accessWalks.walk(type)!!
                    log2.accessWalks.replace(type, existing, existing.claimed("other", existing.heads))
                    return backing2.acquire(group, partition, owner, ttl)
                }
            }
            val recorded2 = Recording(log2)
            val walking2 = walkingOf(recorded2, changingSchemaOnAcquire)
            walking2.maintain().assert().isFalse()
            recorded2.calls.assert().isEmpty()
            walking2.walks().getValue(type).schema.assert().isEqualTo("other")

            // Case 3: walk missing on re-read after lease acquisition.
            val log3 = InMemoryEventLog()
            unstamped(log3, listOf("d-1"), "sales")
            var hideWalk = false
            val disappearing = object : WalkLog(log3) {
                override suspend fun walk(type: AggregateType): AccessWalk? =
                    if (hideWalk) null else super.walk(type)
            }
            val backing3 = InMemoryLeaseStore()
            val hidingOnAcquire = object : LeaseStore by backing3 {
                override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                    hideWalk = true
                    return backing3.acquire(group, partition, owner, ttl)
                }
            }
            val walking3 = walkingOf(disappearing, hidingOnAcquire)
            walking3.maintain().assert().isFalse()
            backing3.owners(LeaseGroup.of("service", "office#access-walk/document")).assert().isEmpty()
        }
}
