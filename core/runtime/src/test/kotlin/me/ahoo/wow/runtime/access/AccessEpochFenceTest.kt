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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.health.StoreActivity
import me.ahoo.wow.runtime.health.trackedLog
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Epoch-fenced access walk invariants: idempotent `crossings` bumps during rolling deploys, `StoreActivity` forwarding
 * `afterClaim` with its coroutine context, and unified [ModelMembership] isolating state-revision changes from
 * access-schema crossings.
 */
class AccessEpochFenceTest : AccessWalkingFixtures() {
    private val rev2Model = aggregate<Document>("office", "document") {
        stateRevision(2)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department }
    }

    private val accessRev2Model = aggregate<Document>("office", "document") {
        accessRevision(2)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department?.uppercase() }
    }

    private class MarkerElement(val id: String) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<MarkerElement>
    }

    private fun walkingNode(
        owner: String,
        target: AggregateModel<Document>,
        log: EventLog,
        leases: InMemoryLeaseStore,
    ): AccessWalking = accessWalkingWithMembership(
        "office",
        LeaseGroup.of("service", "office"),
        owner,
        listOf(target),
        Kernel(log),
        { log },
        leases,
        options,
        time = walkTime,
        heartbeat = false,
    )

    @Test
    fun `crossings bump is idempotent during steady-state rolling deploys while startup bumps once`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")

            val replaceCalls = AtomicInteger()
            val counted = object : WalkLog(log) {
                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    replaceCalls.incrementAndGet()
                    return super.replace(type, before, after)
                }
            }

            val oldNode = walkingNode("old-1", model, counted, leases)
            oldNode.enterMembership(noHeartbeats)
            oldNode.maintain().assert().isFalse()
            log.accessWalks.walk(type)!!.let {
                it.completed.assert().isTrue()
                it.crossings.assert().isEqualTo(0)
            }

            // New node starts up: enterMembership() calls bumpForeign() which bumps crossings from 0 -> 1 once.
            val newNode = walkingNode("new-1", accessRev2Model, counted, leases)
            replaceCalls.set(0)
            newNode.enterMembership(noHeartbeats)
            replaceCalls.get().assert().isEqualTo(1)
            log.accessWalks.walk(type)!!.crossings.assert().isEqualTo(1)

            // Repeated maintenance ticks from BOTH nodes while co-deployed perform ZERO further replace CAS writes.
            repeat(5) {
                oldNode.maintain().assert().isFalse()
                newNode.maintain().assert().isFalse()
            }
            replaceCalls.get().assert().isEqualTo(1)
            log.accessWalks.walk(type)!!.crossings.assert().isEqualTo(1)

            // A second new node booting still bumps crossings once on startup to break any in-flight seal.
            walkingNode("new-2", accessRev2Model, counted, leases).enterMembership(noHeartbeats)
            replaceCalls.get().assert().isEqualTo(2)
            log.accessWalks.walk(type)!!.crossings.assert().isEqualTo(2)
        }

    @Test
    fun `StoreActivity forwards afterClaim with its coroutine context and records store activity`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            var seenInBlock: String? = null
            val contextLog = object : WalkLog(backing) {
                override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
                    withContext(MarkerElement("causal-session")) {
                        super.afterClaim(type, block)
                    }
            }
            val activity = StoreActivity(StoreActivity.LOG, "office")
            val tracked = checkNotNull(trackedLog(contextLog, activity).accessWalks)
            val result = tracked.afterClaim(type) { _ ->
                seenInBlock = currentCoroutineContext()[MarkerElement]?.id
                42
            }
            result.assert().isEqualTo(42)
            seenInBlock.assert().isEqualTo("causal-session")
            activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
        }

    @Test
    fun `ModelMembership isolates state-revision-only rollouts from access-schema crossings`(): Unit = runBlocking {
        val leases = InMemoryLeaseStore()
        val group = LeaseGroup.of("service", "office")
        val m1 = ModelMembership(group, "n-1", listOf(model), leases, 30.seconds)
        val m2 = ModelMembership(group, "n-2", listOf(rev2Model), leases, 30.seconds)
        m1.heartbeat()
        m2.heartbeat()

        // Different stateRevision, identical accessSchema:
        // Snapshot maintenance sees foreign(type) == true, while AccessWalking sees foreignAccess(type) == false!
        m1.foreign(type).assert().isTrue()
        m2.foreign(type).assert().isTrue()
        m1.foreignAccess(type).assert().isFalse()
        m2.foreignAccess(type).assert().isFalse()
    }

    @Test
    fun `claim change between log read and stamp aborts the walk without writing a stale epoch stamp`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(backing, listOf("d-1"), "sales")
            val ref = type.ref("tenant", "d-1")
            val stamps = AtomicInteger()
            var moveClaim = false
            val hooked = object : WalkLog(backing) {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    backing.read(ref, fromVersion, toVersion).onCompletion {
                        if (moveClaim) {
                            moveClaim = false
                            val current = checkNotNull(backing.accessWalks.walk(type))
                            backing.accessWalks.replace(
                                type,
                                current,
                                current.claimed(AccessSchema.of(accessRev2Model), current.heads)
                            )
                            backing.accessWalks.stamp(
                                AccessStamp(ref, access("SALES"), asOf = 1, epoch = 2, from = 1, until = 2),
                            )
                        }
                    }

                override suspend fun stamp(stamp: AccessStamp): Int {
                    stamps.incrementAndGet()
                    return super.stamp(stamp)
                }
            }
            val walker = walkingNode("old-1", model, hooked, leases)
            walker.enterMembership(noHeartbeats)
            moveClaim = true
            walker.maintain().assert().isFalse()
            stamps.get().assert().isZero()
            backing.read(ref).toList().single().let {
                it.accessEpoch.assert().isEqualTo(2)
                it.access.assert().isEqualTo(access("SALES"))
            }
        }

    @Test
    fun `stampRetried advances equal-content streams from a lower epoch to the current walk epoch`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")
            val ref = type.ref("tenant", "d-1")
            log.accessWalks.stamp(AccessStamp(ref, access("sales"), asOf = 1, epoch = 0, from = 1, until = 2))
                .assert().isEqualTo(1)
            log.accessWalks.replace(
                type,
                null,
                AccessWalk.first(AccessSchema.of(model), mapOf(0 to 1L), completed = true)
            )
                .assert().isTrue()
            val walker = walkingNode("n-1", model, log, leases)
            walker.enterMembership(noHeartbeats)
            walker.stampRetried(ref)
            log.read(ref).toList().single().accessEpoch.assert().isEqualTo(1)
        }

    @Test
    fun `StoreActivity afterClaim does not attribute a target failure inside block to the log store`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            val activity = StoreActivity(StoreActivity.LOG, "office")
            val tracked = checkNotNull(trackedLog(backing, activity).accessWalks)
            assertThrows<StorageUnavailableException> {
                tracked.afterClaim(type) { throw StorageUnavailableException("Target sink is down.") }
            }
            activity.failingSince.assert().isEqualTo(StoreActivity.NONE)
            activity.lastError.assert().isNull()
        }

    @Test
    fun `lapsed membership throws StorageUnavailableException instead of resolving retry or skipping stamp`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(log, listOf("d-1"), "sales")
            val ref = type.ref("tenant", "d-1")
            val ledger = InMemoryFailureLedger()
            val skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, log.partitions) })
            val clock = TestTimeSource()
            val walker = accessWalkingWithMembership(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(log),
                { log },
                leases,
                options,
                skips = skips,
                time = clock,
                heartbeat = false,
            )
            walker.enterMembership(noHeartbeats)
            log.accessWalks.replace(
                type,
                null,
                AccessWalk.first(AccessSchema.of(model), mapOf(0 to 1L), completed = true)
            )
                .assert().isTrue()

            // Park d-1 in the skip ledger via a simulated domain failure.
            val walkSubscription = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)
            skips.attempt(ref) { throw UnreplayableHistoryException(ref, IllegalStateException("poison")) }
                .assert().isFalse()
            ledger.count(walkSubscription, 10).assert().isEqualTo(1)

            // Lapse membership past 2/3 of memberTtl.
            clock += options.memberTtl
            walker.membership.held.assert().isFalse()

            // retry, stampRetried, and stampCurrent must all throw StorageUnavailableException — NEVER resolve/skip.
            assertThrows<StorageUnavailableException> { walker.retry(ref) }
            ledger.count(walkSubscription, 10).assert().isEqualTo(1)
            assertThrows<StorageUnavailableException> { walker.stampRetried(ref) }
            assertThrows<StorageUnavailableException> {
                walker.stampCurrent(model, ref, ObservedEvent.AccessStamped.Cause.CATCH_UP)
            }
            log.read(ref).toList().single().access.assert().isNull()
        }

    @Test
    fun `ModelMembership runs onReenter after a slow heartbeat and keeps held false if onReenter fails`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val slowNext = AtomicBoolean(false)
            val backing = InMemoryLeaseStore()
            val slowLeases = object : LeaseStore by backing {
                override suspend fun heartbeat(
                    service: String,
                    node: String,
                    address: String,
                    ttl: Duration,
                    groups: Set<String>,
                    membership: String,
                ): Member = backing.heartbeat(service, node, address, ttl, groups, membership).also {
                    if (slowNext.get()) {
                        clock += ttl
                    }
                }
            }
            val membership = ModelMembership(
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                slowLeases,
                30.seconds,
                time = clock,
            )
            val reentered = AtomicInteger()
            var failReenter = true
            membership.onReenter {
                reentered.incrementAndGet()
                if (failReenter) throw StorageUnavailableException("store down")
            }
            membership.heartbeat()
            membership.held.assert().isTrue()

            // Heartbeat starts while held is true, but takes >= ttl so held lapses mid-call.
            // onReenter must fire, and because it throws, held must stay false.
            slowNext.set(true)
            assertThrows<StorageUnavailableException> { membership.heartbeat() }
            reentered.get().assert().isEqualTo(1)
            membership.held.assert().isFalse()

            // Once onReenter succeeds, held recovers to true.
            slowNext.set(false)
            failReenter = false
            membership.heartbeat()
            reentered.get().assert().isEqualTo(2)
            membership.held.assert().isTrue()
        }
}
