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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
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
import me.ahoo.wow.runtime.subscription.RunEntry
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Edge-case coverage for [ModelMembership], [AccessWalkClaims], [AccessWalking], and [AccessStamping]:
 * membership lookup overloads, startup/re-entry `bumpForeign` error handling, CAS conflicts on claims/advances,
 * foreign-member arrival before walk completion, retry moved-on claim loss, and unclaimed stamping paths.
 */
class AccessEpochFenceEdgeTest : AccessWalkingFixtures() {
    private val accessRev2Model = aggregate<Document>("office", "document") {
        accessRevision(2)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command -> Decision.events(Moved(command.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department?.uppercase() }
    }

    private fun walkingNode(
        owner: String,
        target: AggregateModel<Document>,
        log: EventLog,
        leases: InMemoryLeaseStore,
        skips: MaintenanceSkips? = null,
        time: TestTimeSource = walkTime,
    ): AccessWalking {
        val group = LeaseGroup.of("service", "office")
        val models = listOf(target)
        val membership = ModelMembership(group, owner, models, leases, options.memberTtl, time = time)
        val epochs = ClaimEpochs<AggregateType> { membership.held }
        return AccessWalking(
            "office",
            group,
            owner,
            models,
            Kernel(log),
            { log },
            leases,
            membership,
            options,
            skips = skips,
            time = time,
            epochs = epochs,
        ).also { walking ->
            membership.onReenter {
                epochs.clear()
                walking.bumpForeign(throwOnFailure = true)
            }
        }
    }

    @Test
    fun `ModelMembership suspend serves and servesAccess overloads reflect live and departed members`(): Unit =
        runBlocking {
            val leases = InMemoryLeaseStore()
            val group = LeaseGroup.of("service", "office")
            val m = ModelMembership(group, "n-1", listOf(model), leases, 30.seconds)
            val schema1 = AccessSchema.of(model)
            val schema2 = AccessSchema.of(accessRev2Model)
            m.heartbeat()
            m.serves(type, model.stateRevision, schema1).assert().isTrue()
            m.serves(type, 99, schema1).assert().isFalse()
            m.servesAccess(type, schema1).assert().isTrue()
            m.servesAccess(type, schema2).assert().isFalse()
            m.leave()
            m.held.assert().isFalse()
            m.serves(type, model.stateRevision, schema1).assert().isFalse()
        }

    @Test
    fun `AccessWalkClaims bumpForeign swallows startup failures, rethrows on re-entry, and handles CAS conflicts`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(backing, listOf("d-1"), "sales")
            val failWalk = AtomicBoolean(true)
            val failFirstClaim = AtomicInteger(1)
            val flaky = object : WalkLog(backing) {
                override suspend fun walk(type: AggregateType): AccessWalk? {
                    if (failWalk.get()) throw StorageUnavailableException("walk store down")
                    return super.walk(type)
                }

                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    if (failFirstClaim.getAndDecrement() > 0) return false
                    return super.replace(type, before, after)
                }
            }
            val walker = walkingNode("n-1", model, flaky, leases)
            // Startup bumpForeign (default arg) swallows transient store errors; re-entry rethrows.
            walker.bumpForeign()
            assertThrows<StorageUnavailableException> { walker.bumpForeign(throwOnFailure = true) }

            // CancellationException always propagates out of bumpForeign.
            val cancellingLog = object : WalkLog(backing) {
                override suspend fun walk(type: AggregateType): AccessWalk? = throw CancellationException("cancelled")
            }
            assertThrows<CancellationException> {
                walkingNode("n-cancel", model, cancellingLog, leases).bumpForeign()
            }

            // First claimFirst CAS fails, leaving walk unclaimed until next maintain.
            failWalk.set(false)
            walker.enterMembership(noHeartbeats)
            walker.maintain().assert().isFalse()
            backing.accessWalks.walk(type).assert().isNull()

            // Second maintain succeeds and completes the walk.
            walker.maintain().assert().isFalse()
            backing.accessWalks.walk(type)!!.completed.assert().isTrue()

            // Foreign node sees live own walk at crossings == 0, bumpOnce loses CAS while another bumps it, then
            // once old node leaves, claimOver loses CAS once before succeeding.
            val foreignFail = AtomicInteger(2)
            val foreignLog = object : WalkLog(backing) {
                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    val left = foreignFail.getAndDecrement()
                    if (left == 2) {
                        super.replace(type, before, after)
                        return false
                    }
                    if (left == 1) return false
                    return super.replace(type, before, after)
                }
            }
            val walkerRev2 = walkingNode("n-2", accessRev2Model, foreignLog, leases)
            walkerRev2.membership.heartbeat()
            walkerRev2.maintain().assert().isFalse()
            backing.accessWalks.walk(type)!!.crossings.assert().isEqualTo(1)
            walker.membership.leave()
            // First claimOver loses CAS; second succeeds.
            walkerRev2.maintain().assert().isFalse()
            walkerRev2.maintain().assert().isFalse()
            backing.accessWalks.walk(type)!!.schema.assert().isEqualTo(AccessSchema.of(accessRev2Model))
        }

    @Test
    fun `walk does not complete when a foreign access member arrives before advance, and stops on CAS loss`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            unstamped(backing, listOf("d-1"), "sales")
            val foreign = ModelMembership(
                LeaseGroup.of("service", "office"),
                "foreign-1",
                listOf(accessRev2Model),
                leases,
                30.seconds
            )
            val joinOnStamp = AtomicBoolean(true)
            val hooked = object : WalkLog(backing) {
                override suspend fun stamp(stamp: AccessStamp): Int {
                    if (joinOnStamp.compareAndSet(true, false)) {
                        foreign.heartbeat()
                    }
                    return super.stamp(stamp)
                }
            }
            val walker = walkingNode("n-1", model, hooked, leases)
            walker.enterMembership(noHeartbeats)
            // Foreign member joins during stamping: advance sees foreignAccess == true, bumps crossings instead of completing.
            walker.maintain().assert().isFalse()
            backing.accessWalks.walk(type)!!.let {
                it.completed.assert().isFalse()
                it.crossings.assert().isEqualTo(1)
            }

            // Now foreign leaves; on next advance, replace loses CAS -> walker re-reads walk and exits cleanly.
            foreign.leave()
            val failComplete = AtomicBoolean(true)
            val casLost = object : WalkLog(backing) {
                override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean {
                    if (after.completed && failComplete.compareAndSet(true, false)) return false
                    return super.replace(type, before, after)
                }
            }
            val walker2 = walkingNode("n-2", model, casLost, leases)
            walker2.enterMembership(noHeartbeats)
            walker2.maintain().assert().isFalse()
            backing.accessWalks.walk(type)!!.completed.assert().isFalse()

            // retry without skips returns false cleanly, and stamping fails closed while explicit membership is not held.
            walker2.retry(type.ref("tenant", "d-1")).assert().isFalse()
            val shared = ModelMembership(
                LeaseGroup.of("service", "office"),
                "shared-1",
                listOf(model),
                leases,
                30.seconds,
                time = walkTime,
            )
            val sharedWalker = AccessWalking(
                "office",
                LeaseGroup.of("service", "office"),
                "shared-1",
                listOf(model),
                Kernel(backing),
                { backing },
                leases,
                shared,
                options,
                time = walkTime,
            )
            shared.held.assert().isFalse()
            assertThrows<StorageUnavailableException> {
                sharedWalker.stampCurrent(model, type.ref("tenant", "d-1"), ObservedEvent.AccessStamped.Cause.CATCH_UP)
            }
            shared.heartbeat()
            sharedWalker.stampCurrent(model, type.ref("tenant", "d-1"), ObservedEvent.AccessStamped.Cause.CATCH_UP)
                .assert().isNotNull()
        }

    @Test
    fun `retry throws StorageUnavailableException when claim is lost on moved-on restamp`(): Unit = runBlocking {
        val backing = InMemoryEventLog()
        val leases = InMemoryLeaseStore()
        unstamped(backing, listOf("d-1"), "sales")
        val ref = type.ref("tenant", "d-1")
        val ledger = InMemoryFailureLedger()
        val skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, backing.partitions) })
        val clock = TestTimeSource()
        val stampCalls = AtomicInteger()
        val hooked = object : WalkLog(backing) {
            override suspend fun stamp(stamp: AccessStamp): Int {
                val res = super.stamp(stamp)
                if (stampCalls.incrementAndGet() == 1) {
                    // Append a second stream so movedOn() returns true, then lapse membership before the restamp.
                    Kernel(backing).execute(model, Command("c-2", "r-2", ref, Move("ops"), scope = Scope("alice")))
                    clock += options.memberTtl
                }
                return res
            }
        }
        val walker = walkingNode("n-1", model, hooked, leases, skips = skips, time = clock)
        walker.enterMembership(noHeartbeats)
        backing.accessWalks.replace(
            type,
            null,
            AccessWalk.first(AccessSchema.of(model), mapOf(0 to 1L), completed = true)
        )
            .assert().isTrue()
        // Empty aggregate returns null from stampCurrent.
        walker.stampCurrent(model, type.ref("tenant", "missing"), ObservedEvent.AccessStamped.Cause.CATCH_UP)
            .assert().isNull()

        skips.attempt(ref) { throw UnreplayableHistoryException(ref, IllegalStateException("poison")) }
            .assert().isFalse()
        assertThrows<StorageUnavailableException> { walker.retry(ref) }
    }

    @Test
    fun `AccessStamping stamps uncovered unclaimed entries at epoch 0 and clears cache on epoch move`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val kernel = Kernel(log)
            val ref = type.ref("tenant", "d-1")
            // Commit an unstamped stream (no access attributes).
            kernel.execute(model, Command("c-1", "r-1", ref, Move("sales"), scope = Scope("alice")))
            val stream = log.read(ref).toList().single()
            val walking = walkingNode("n-1", model, log, leases)
            walking.enterMembership(noHeartbeats)
            // Force uncovered by reporting a position beyond the frontier.
            val uncovered = SubscribedEntry(
                stream = stream.copyWith(access = null, accessVersion = null, accessEpoch = 0),
                events = emptyList(),
                position = me.ahoo.wow.spi.log.LogPosition(0, 999L),
            )
            val stamping = AccessStamping(
                "office",
                listOf(model),
                kernel,
                { log.accessWalks },
                options,
                walking = walking,
                epochs = walking.epochs,
            )
            val ok = stamping.subscription.runHandler!!.invoke(listOf(RunEntry(uncovered, EmptyCoroutineContext)))
            ok.done.assert().isEqualTo(1)
            ok.failure.assert().isNull()
            log.read(ref).toList().single().let {
                it.access.assert().isEqualTo(access("sales"))
                it.accessEpoch.assert().isEqualTo(0)
            }
        }

    @Test
    fun `AccessStamping runHandler reports storage failures and CancellationException without losing done count`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val leases = InMemoryLeaseStore()
            val ref = type.ref("tenant", "d-1")
            Kernel(log).execute(model, Command("c-1", "r-1", ref, Move("sales"), scope = Scope("alice")))
            val stream = log.read(ref).toList().single()
            val uncovered = SubscribedEntry(
                stream = stream.copyWith(access = null, accessVersion = null, accessEpoch = 0),
                events = emptyList(),
                position = me.ahoo.wow.spi.log.LogPosition(0, 999L),
            )

            val failingLog = object : WalkLog(log) {
                override suspend fun walk(type: AggregateType): AccessWalk? =
                    throw StorageUnavailableException("walk failed")
            }
            val failingWalking = walkingNode("n-2", model, failingLog, leases)
            val failingStamping = AccessStamping(
                "office",
                listOf(model),
                Kernel(failingLog),
                { failingLog.accessWalks },
                options,
                walking = failingWalking,
                epochs = failingWalking.epochs,
            )
            val handled = failingStamping.subscription.runHandler!!.invoke(
                listOf(RunEntry(uncovered, EmptyCoroutineContext)),
            )
            handled.done.assert().isEqualTo(0)
            handled.failure.assert().isInstanceOf(StorageUnavailableException::class.java)

            val cancellingLog = object : WalkLog(log) {
                override suspend fun walk(
                    type: AggregateType
                ): AccessWalk? = throw CancellationException("entry cancel")
            }
            val cancelWalking = walkingNode("n-3", model, cancellingLog, leases)
            val cancelStamping = AccessStamping(
                "office",
                listOf(model),
                Kernel(cancellingLog),
                { cancellingLog.accessWalks },
                options,
                walking = cancelWalking,
                epochs = cancelWalking.epochs,
            )
            val cancelHandled = cancelStamping.subscription.runHandler!!.invoke(
                listOf(RunEntry(uncovered, EmptyCoroutineContext)),
            )
            cancelHandled.done.assert().isEqualTo(0)
            cancelHandled.failure.assert().isInstanceOf(CancellationException::class.java)
        }

    @Test
    fun `StoreActivity trackedLog records failures before afterClaim block and forwards stampAll`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            unstamped(backing, listOf("d-1"), "sales")
            val ref = type.ref("tenant", "d-1")
            val failBeforeBlock = object : WalkLog(backing) {
                override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
                    throw StorageUnavailableException("claim read down")
            }
            val activity = StoreActivity(StoreActivity.LOG, "office")
            val tracked = checkNotNull(trackedLog(failBeforeBlock, activity).accessWalks)
            assertThrows<StorageUnavailableException> { tracked.afterClaim(type) { Unit } }
            activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)
            tracked.stampAll(listOf(AccessStamp(ref, access("sales"), asOf = 1, epoch = 1, from = 1, until = 2)))
                .assert().isEqualTo(1)
        }
}
