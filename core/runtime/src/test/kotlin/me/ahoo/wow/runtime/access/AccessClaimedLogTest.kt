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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.health.StoreActivity
import me.ahoo.wow.runtime.health.trackedLog
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.log.HandoffLog
import me.ahoo.wow.runtime.log.LogGroupRouter
import me.ahoo.wow.runtime.log.PartitionAppendQueue
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies the explicit [EventLog.accessWalks] and [ClaimedLog] contracts in the runtime:
 * - Every read inside [AccessWalking] (`maintain`, `restampMoved`, `stampCurrent`, `stampRetried`, `retry`) goes
 *   through [ClaimedLog] rather than calling direct [EventLog.read], [EventLog.positionOf], or
 *   [AccessWalks.aggregates].
 * - Delegating [EventLog] wrappers ([HandoffLog], [PartitionAppendQueue]) forward [EventLog.accessWalks] unchanged,
 *   while [LogGroupRouter.accessWalks] throws [UnsupportedOperationException].
 * - [trackedLog] records [StoreActivity] on every [ClaimedLog] operation (`read`, `positionOf`, `aggregates`).
 */
class AccessClaimedLogTest : AccessWalkingFixtures() {
    @Test
    fun `AccessWalking routes maintain, restampMoved, stampCurrent, stampRetried, and retry strictly through ClaimedLog`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog()
            unstamped(backing, listOf("d-1", "d-2"), "sales")
            val ref1 = type.ref("tenant", "d-1")
            val claimedReads = AtomicInteger()
            val claimedPositions = AtomicInteger()
            val claimedPages = AtomicInteger()
            var appendOnFirstStamp = true

            val strict = object : EventLog by backing {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    throw AssertionError("direct EventLog.read bypassed ClaimedLog for $ref")

                override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
                    throw AssertionError("direct EventLog.positionOf bypassed ClaimedLog for $ref@$version")

                override val accessWalks: AccessWalks = object : AccessWalks by backing.accessWalks {
                    override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
                        throw AssertionError("direct AccessWalks.aggregates bypassed ClaimedLog for $type")

                    override suspend fun stamp(stamp: AccessStamp): Int {
                        val written = backing.accessWalks.stamp(stamp)
                        if (appendOnFirstStamp && stamp.ref == ref1) {
                            appendOnFirstStamp = false
                            // Advance d-1 mid-walk so restampMoved must check claimed.positionOf and restamp.
                            Kernel(backing).execute(
                                model,
                                Command("c-move", "r-move", ref1, Move("legal"), scope = Scope("alice")),
                            )
                        }
                        return written
                    }

                    override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
                        backing.accessWalks.afterClaim(type) { inner ->
                            val trackedClaim = object : ClaimedLog {
                                override val walk: AccessWalk? get() = inner.walk

                                override fun read(ref: AggregateRef): Flow<EventStreamRecord> {
                                    claimedReads.incrementAndGet()
                                    return inner.read(ref)
                                }

                                override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? {
                                    claimedPositions.incrementAndGet()
                                    return inner.positionOf(ref, version)
                                }

                                override suspend fun aggregates(after: String?, limit: Int): AggregatePage {
                                    claimedPages.incrementAndGet()
                                    return inner.aggregates(after, limit)
                                }
                            }
                            block(trackedClaim)
                        }
                }
            }

            val ledger = InMemoryFailureLedger()
            val skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, backing.partitions) })
            val walking = AccessWalking(
                "office",
                LeaseGroup.of("service", "office"),
                "n-1",
                listOf(model),
                Kernel(strict),
                { strict },
                InMemoryLeaseStore(),
                options,
                skips = skips,
                time = walkTime,
            )
            walking.enter(noHeartbeats)

            // 1. maintain() walks pages, stamps, detects d-1 moved via claimed.positionOf, and restamps via claimed.read.
            walking.maintain().assert().isFalse()
            claimedPages.get().assert().isGreaterThanOrEqualTo(1)
            claimedPositions.get().assert().isGreaterThanOrEqualTo(2)
            claimedReads.get().assert().isGreaterThanOrEqualTo(3)
            history(backing, "d-1").assert().containsExactly(access("legal"), access("legal"))
            history(backing, "d-2").assert().containsExactly(access("sales"))

            // 2. stampCurrent() reads strictly through claimed.read.
            val beforeCurrent = claimedReads.get()
            checkNotNull(walking.stampCurrent(model, ref1, Cause.CATCH_UP)).version.assert().isEqualTo(2)
            claimedReads.get().assert().isEqualTo(beforeCurrent + 1)

            // 3. stampRetried() reads strictly through claimed.read.
            val beforeRetried = claimedReads.get()
            walking.stampRetried(ref1)
            claimedReads.get().assert().isEqualTo(beforeRetried + 1)

            // 4. retry() reads strictly through claimed.read and checks movedOn via claimed.positionOf.
            skips.attempt(ref1) { throw UnreplayableHistoryException(ref1, IllegalStateException("poison")) }
                .assert().isFalse()
            val beforeRetryReads = claimedReads.get()
            val beforeRetryPositions = claimedPositions.get()
            walking.retry(ref1).assert().isTrue()
            claimedReads.get().assert().isEqualTo(beforeRetryReads + 1)
            claimedPositions.get().assert().isEqualTo(beforeRetryPositions + 1)
        }

    @Test
    fun `delegating EventLog wrappers forward accessWalks and LogGroupRouter rejects direct accessWalks`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 2)
            val other = InMemoryEventLog(partitions = 2)
            val handoff = HandoffLog(memory, "office")
            val queue = PartitionAppendQueue(memory)
            try {
                (handoff.accessWalks === memory.accessWalks).assert().isTrue()
                (queue.accessWalks === memory.accessWalks).assert().isTrue()

                val router = LogGroupRouter.of(memory, mapOf(AggregateType("office", "other") to other))
                assertThrows<UnsupportedOperationException> { router.accessWalks }
            } finally {
                queue.close()
            }
        }

    @Test
    fun `trackedLog records StoreActivity on ClaimedLog read, positionOf, and aggregates`(): Unit = runBlocking {
        val backing = InMemoryEventLog()
        unstamped(backing, listOf("d-1"), "sales")
        val ref = type.ref("tenant", "d-1")

        // Success path records lastSuccess for each ClaimedLog operation.
        val okActivity = StoreActivity(StoreActivity.LOG, "office")
        val trackedOk = checkNotNull(trackedLog(backing, okActivity).accessWalks)
        trackedOk.afterClaim(type) { claimed ->
            claimed.aggregates(null, 10).refs.assert().containsExactly(ref)
            claimed.read(ref).toList().map { it.version }.assert().containsExactly(1)
            claimed.positionOf(ref, 1).assert().isNotNull()
        }
        okActivity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
        okActivity.failingSince.assert().isEqualTo(StoreActivity.NONE)

        // Failure path records failingSince when ClaimedLog.read, positionOf, or aggregates throws unavailable.
        val failingClaim = object : ClaimedLog {
            override val walk: AccessWalk? get() = null
            override fun read(ref: AggregateRef): Flow<EventStreamRecord> =
                flow { throw StorageUnavailableException("read down") }
            override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
                throw StorageUnavailableException("positionOf down")
            override suspend fun aggregates(after: String?, limit: Int): AggregatePage =
                throw StorageUnavailableException("aggregates down")
        }
        val failingLog = object : EventLog by backing {
            override val accessWalks: AccessWalks = object : AccessWalks by backing.accessWalks {
                override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T =
                    block(failingClaim)
            }
        }
        listOf<suspend (ClaimedLog) -> Unit>(
            { it.read(ref).toList() },
            { it.positionOf(ref, 1) },
            { it.aggregates(null, 10) },
        ).forEach { op ->
            val activity = StoreActivity(StoreActivity.LOG, "office")
            val tracked = checkNotNull(trackedLog(failingLog, activity).accessWalks)
            assertThrows<StorageUnavailableException> { tracked.afterClaim(type) { op(it) } }
            activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)
        }
    }
}
