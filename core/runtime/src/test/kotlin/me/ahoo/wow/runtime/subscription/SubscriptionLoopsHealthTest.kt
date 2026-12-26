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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.LoopsHealth
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * #10347: the background loops of [SubscriptionRuntime] ([CheckpointFlush] and [ParkedScan]) report their rounds to
 * [LoopsHealth], isolate per-subscription former-member adoption failures, and treat a refused crash-life as a
 * restart trigger rather than a failing loop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionLoopsHealthTest {
    private val healthOptions = HealthOptions(storeDownAfter = 15.seconds, storeWindow = 1.minutes)

    private fun shared(name: String, member: String) = Subscription.saga(
        name = name,
        filter = SubscriptionFilter("shop"),
        memberNames = listOf(member),
    ) { HandledEntry.NOTHING }

    private fun parkedEntry(subscription: SubscriptionId, ref: AggregateType, clock: Clock) = ParkedAggregate.of(
        subscription,
        ref.ref("t-1", "o-1"),
        0,
        fromVersion = 1,
        reason = "failed",
        failedAt = clock.millis(),
    )

    private fun failingAdoptionLedger(
        base: FailureLedger,
        broken: SubscriptionId,
        fail: AtomicBoolean,
        retriesScanned: AtomicInteger,
        vararg watched: SubscriptionId,
    ): FailureLedger = object : FailureLedger by base {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> {
            if (subscription == broken && fail.get()) {
                throw StorageUnavailableException("ledger unavailable for ${broken.name}")
            }
            if (subscription in watched) {
                retriesScanned.incrementAndGet()
            }
            return base.due(subscription, partitions, now, after, limit)
        }
    }

    @Test
    fun `failing checkpoint saves should degrade loops health until they succeed, while a refused life does not`() =
        runTest {
            var now = 0L
            val fatals = NodeFatals("node-1", nanos = { now })
            val log = InMemoryEventLog(partitions = 1)
            val baseCheckpoints = InMemoryCheckpointStore()
            val refuseSave = AtomicBoolean(false)
            val currentLife = AtomicReference("life-1")
            val covering = object : CoveringCheckpoints {
                override suspend fun life(): String = currentLife.get()

                override suspend fun saveAll(
                    life: String,
                    group: CheckpointGroup,
                    checkpoints: List<Checkpoint>,
                ): Boolean {
                    if (refuseSave.get()) {
                        throw StorageUnavailableException("checkpoint store down")
                    }
                    if (life != currentLife.get()) {
                        return false
                    }
                    baseCheckpoints.saveAll(group, checkpoints)
                    return true
                }
            }
            val runtime = SubscriptionRuntime(
                testGroup("orders"),
                log,
                baseCheckpoints,
                InMemoryFailureLedger(),
                listOf(Subscription("board", SubscriptionFilter("shop")) {}),
                testOptions(checkpointInterval = 100.milliseconds),
                context = StandardTestDispatcher(testScheduler),
                fatals = fatals,
                covering = covering,
            )
            try {
                runtime.start(setOf(0))
                val appender = Appender(log)
                refuseSave.set(true)
                appender.append("o-1")
                advanceTimeBy(150.milliseconds)
                LoopsHealth.of(fatals, healthOptions).status.assert().isEqualTo(HealthStatus.UP)

                // Past storeDownAfter while saveAll keeps throwing -> DEGRADED.
                now += 16.seconds.inWholeNanoseconds
                advanceTimeBy(150.milliseconds)
                val degraded = LoopsHealth.of(fatals, healthOptions)
                degraded.status.assert().isEqualTo(HealthStatus.DEGRADED)
                degraded.components.single().name.assert().endsWith("/checkpoints")
                degraded.components.single().details["lastError"].assert()
                    .isEqualTo(StorageUnavailableException::class.java.name)

                // Store recovers -> loops health returns UP.
                refuseSave.set(false)
                advanceTimeBy(150.milliseconds)
                LoopsHealth.of(fatals, healthOptions).status.assert().isEqualTo(HealthStatus.UP)

                // A crash-life refusal triggers a restart without degrading loops health.
                currentLife.set("life-2")
                appender.append("o-1")
                now += 20.seconds.inWholeNanoseconds
                advanceTimeBy(500.milliseconds)
                LoopsHealth.of(fatals, healthOptions).status.assert().isEqualTo(HealthStatus.UP)
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `a failing former-member adoption should not block retries or other adoptions, and should degrade loops health`() =
        runTest {
            var now = 0L
            val fatals = NodeFatals("node-1", nanos = { now })
            val baseLedger = InMemoryFailureLedger()
            val failBrokenAdoption = AtomicBoolean(true)
            val retriesScanned = AtomicInteger(0)
            val clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)
            val brokenMember = SubscriptionId("shop", "old-a")
            val healthyMember = SubscriptionId("shop", "old-b")
            val sharedA = shared("shared-a", brokenMember.name)
            val sharedB = shared("shared-b", healthyMember.name)
            val sharedAId = SubscriptionId("shop", sharedA.name)
            val sharedBId = SubscriptionId("shop", sharedB.name)
            val ledger = failingAdoptionLedger(
                baseLedger,
                brokenMember,
                failBrokenAdoption,
                retriesScanned,
                sharedAId,
                sharedBId,
            )
            val runtime = SubscriptionRuntime(
                testGroup("orders"),
                InMemoryEventLog(partitions = 1),
                InMemoryCheckpointStore(),
                ledger,
                listOf(sharedA, sharedB),
                SubscriptionOptions(parked = ParkedRetryOptions(scanInterval = 100.milliseconds)),
                clock = clock,
                context = StandardTestDispatcher(testScheduler),
                fatals = fatals,
            )
            try {
                failBrokenAdoption.set(false)
                runtime.start(setOf(0))
                runCurrent()
                val orderType = AggregateType("shop", "order")
                val entry = parkedEntry(healthyMember, orderType, clock)
                ParkedAggregates(baseLedger).park(entry)
                failBrokenAdoption.set(true)
                advanceTimeBy(150.milliseconds)

                baseLedger.parked(sharedBId, entry.ref).assert().isNotNull()
                baseLedger.parked(healthyMember, entry.ref).assert().isNull()
                retriesScanned.get().assert().isGreaterThan(0)

                now += 16.seconds.inWholeNanoseconds
                advanceTimeBy(150.milliseconds)
                val degraded = LoopsHealth.of(fatals, healthOptions)
                degraded.status.assert().isEqualTo(HealthStatus.DEGRADED)
                degraded.components.single().name.assert().endsWith("/parked scan")
                degraded.components.single().details["lastError"].assert()
                    .isEqualTo(StorageUnavailableException::class.java.name)

                failBrokenAdoption.set(false)
                advanceTimeBy(150.milliseconds)
                LoopsHealth.of(fatals, healthOptions).status.assert().isEqualTo(HealthStatus.UP)
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `partition restart halt failure should still restart and surface failing reads until store recovers`() =
        runTest {
            val log = InMemoryEventLog(partitions = 1)
            val baseCheckpoints = InMemoryCheckpointStore()
            val currentLife = AtomicReference("life-1")
            val failHaltSave = AtomicBoolean(false)
            val failRestartLoad = AtomicBoolean(false)
            val checkpoints = object : CheckpointStore by baseCheckpoints {
                override suspend fun loadCheckpoint(
                    group: CheckpointGroup,
                    subscription: String,
                    partition: Int,
                ): Checkpoint? {
                    if (failRestartLoad.get()) {
                        throw StorageUnavailableException("store still recovering")
                    }
                    return baseCheckpoints.loadCheckpoint(group, subscription, partition)
                }
            }
            val covering = object : CoveringCheckpoints {
                override suspend fun life(): String = currentLife.get()

                override suspend fun saveAll(
                    life: String,
                    group: CheckpointGroup,
                    checkpoints: List<Checkpoint>,
                ): Boolean {
                    if (failHaltSave.get()) {
                        throw StorageUnavailableException("halt save failed")
                    }
                    if (life != currentLife.get()) {
                        return false
                    }
                    baseCheckpoints.saveAll(group, checkpoints)
                    return true
                }
            }
            val runtime = SubscriptionRuntime(
                testGroup("orders"),
                log,
                checkpoints,
                InMemoryFailureLedger(),
                listOf(Subscription("board", SubscriptionFilter("shop")) {}),
                SubscriptionOptions(
                    checkpointInterval = 100.milliseconds,
                    readRetry = RetryPolicy(
                        maxAttempts = 2,
                        initialBackoff = 50.milliseconds,
                        maxBackoff = 100.milliseconds,
                    ),
                ),
                context = StandardTestDispatcher(testScheduler),
                covering = covering,
            )
            try {
                runtime.start(setOf(0))
                // Start with two subscriptions: board-a saves under life-1, board-b advances after life-2 so
                // halting partition 0 still has an unsaved checkpoint when covering.saveAll throws during halt.
                val appender = Appender(log)
                appender.append("o-1")
                advanceTimeBy(150.milliseconds)

                // End crash-life, fail the halt save AND fail restart checkpoint loads -> partition reports failing.
                currentLife.set("life-2")
                appender.append("o-1")
                runCurrent()
                failRestartLoad.set(true)
                failHaltSave.set(true)
                // First flush sees life-2 refusal (not throwing), then haltBeforeRestart triggers failHaltSave.
                failHaltSave.set(false)
                advanceTimeBy(120.milliseconds)
                runtime.progressOf.failing().map { it.partition }.assert().containsExactly(0)

                // Recover store -> partition restarts and clears failing.
                failHaltSave.set(false)
                failRestartLoad.set(false)
                advanceTimeBy(300.milliseconds)
                runtime.progressOf.failing().assert().isEmpty()
                runtime.partitions.assert().containsExactly(0)
            } finally {
                failHaltSave.set(false)
                failRestartLoad.set(false)
                runtime.stop()
            }
        }

    @Test
    fun `haltBeforeRestart failure during partition restart should warn redacted and still restart`() = runTest {
        val log = InMemoryEventLog(partitions = 1)
        val baseCheckpoints = InMemoryCheckpointStore()
        val currentLife = AtomicReference("life-1")
        val saveCalls = AtomicInteger(0)
        val covering = object : CoveringCheckpoints {
            override suspend fun life(): String = currentLife.get()

            override suspend fun saveAll(
                life: String,
                group: CheckpointGroup,
                checkpoints: List<Checkpoint>,
            ): Boolean {
                if (life != currentLife.get()) {
                    // First call (from CheckpointFlush) refuses life; second call (during halt) throws!
                    if (saveCalls.incrementAndGet() >= 2) {
                        throw StorageUnavailableException("halt-save-store-down")
                    }
                    return false
                }
                baseCheckpoints.saveAll(group, checkpoints)
                return true
            }
        }
        val slowGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runtime = SubscriptionRuntime(
            testGroup("orders"),
            log,
            baseCheckpoints,
            InMemoryFailureLedger(),
            listOf(
                Subscription("fast", SubscriptionFilter("shop")) {},
                Subscription("slow", SubscriptionFilter("shop")) { if (it.version == 2) slowGate.await() },
            ),
            SubscriptionOptions(checkpointInterval = 100.milliseconds),
            context = StandardTestDispatcher(testScheduler),
            covering = covering,
        )
        try {
            runtime.start(setOf(0))
            val appender = Appender(log)
            appender.append("o-1")
            advanceTimeBy(150.milliseconds)

            // End life-1: fast finishes v2 and gets refused on flush, while slow finishes v2 during halt -> throws!
            currentLife.set("life-2")
            appender.append("o-1")
            runCurrent()
            advanceTimeBy(120.milliseconds)
            slowGate.complete(Unit)
            advanceTimeBy(500.milliseconds)

            saveCalls.get().assert().isGreaterThanOrEqualTo(2)
            runtime.partitions.assert().containsExactly(0)
        } finally {
            slowGate.complete(Unit)
            runtime.stop()
        }
    }
}
