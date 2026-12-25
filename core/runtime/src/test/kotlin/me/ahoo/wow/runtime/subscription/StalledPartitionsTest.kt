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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A partition whose oldest attempt has run its subscription's stalled-after is reported stalled (#8425): read from the
 * attempts the worker's lanes record, logged once as it starts and once as it clears, a subscription's own threshold
 * over the global one.
 */
class StalledPartitionsTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val released = CompletableDeferred<Unit>()
    private val logged = LoggedEvents.of<SubscriptionRuntime>()

    @AfterEach
    fun release() {
        released.complete(Unit)
        logged.close()
    }

    private fun runtime(
        subscriptions: List<Subscription>,
        options: SubscriptionOptions,
        checkpoints: CheckpointStore = RecordingCheckpoints(),
        ledger: FailureLedger = InMemoryFailureLedger(),
    ) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        ledger,
        subscriptions,
        options,
        Clock.systemUTC(),
    )

    /** A subscription whose handler completes [entered] and waits until the test is done, with no timeout. */
    private fun hung(name: String, entered: CompletableDeferred<Unit> = CompletableDeferred()) = Subscription(
        name,
        SubscriptionFilter("shop"),
        retry = HandlerRetry.of(timeout = "0"),
    ) {
        entered.complete(Unit)
        released.await()
    }

    /** The test options, the parked scan (which reports the stalls) every 50 ms, with [stalledAfter] for all. */
    private fun options(stalledAfter: Duration, stalledAfters: Map<SubscriptionId, Duration> = emptyMap()) =
        testOptions().copyWith(
            parked = ParkedRetryOptions(scanInterval = 50.milliseconds),
            stalledAfter = stalledAfter,
            stalledAfters = stalledAfters,
        )

    @Test
    fun `a partition whose attempt runs past its stalled-after should be reported stalled, and not before`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val quick = Subscription("quick", SubscriptionFilter("shop")) {}
            val runtime = runtime(listOf(hung("hung", entered), quick), options(1.seconds))
            appender.append("x")
            runtime.start(setOf(0, 1))
            withTimeout(WITHIN) { entered.await() }

            eventually { runtime.stalled().isNotEmpty() }
            val now = System.nanoTime()
            val stalled = runtime.stalled(now).single()
            // At its stalled-after and not a nanosecond before, read at times the row chooses from the attempt's start.
            val started = now - stalled.stalledFor.inWholeNanoseconds
            runtime.stalled(started + 1.seconds.inWholeNanoseconds - 1).assert().isEmpty()
            runtime.stalled(started + 1.seconds.inWholeNanoseconds).single().stalledFor.assert().isEqualTo(1.seconds)
            stalled.group.assert().isEqualTo(testGroup("group"))
            stalled.subscription.assert().isEqualTo("hung")
            stalled.ref.assert().isEqualTo(cart("x"))
            stalled.stalledAfter.assert().isEqualTo(1.seconds)
            stalled.stalledFor.assert().isGreaterThanOrEqualTo(1.seconds)
            eventually { logged.messages.any { "has been handling" in it } }

            released.complete(Unit)
            eventually { runtime.stalled().isEmpty() }
            eventually { logged.messages.any { "no longer stalled" in it } }
            runtime.stop()
            // One line as it started and one as it cleared, never one a scan. Exact: the runtime logs a partition's
            // stall once while it is reported, and its clearing once, whatever the scans between.
            val lines = logged.events.filter { event ->
                listOf("has been handling", "no longer stalled").any { it in event.formattedMessage }
            }
            lines.map { it.level }.assert().containsExactly(Level.WARN, Level.INFO)
            lines.first().formattedMessage.assert().contains("hung", cart("x").toString(), "1s")
        }

    @Test
    fun `a stall should be logged afresh after a restart of its runtime`(): Unit = runBlocking {
        val entries = AtomicInteger()
        val counting = Subscription("hung", SubscriptionFilter("shop"), retry = HandlerRetry.of(timeout = "0")) {
            entries.incrementAndGet()
            released.await()
        }
        val runtime = runtime(listOf(counting), options(100.milliseconds))
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { logged.messages.count { "has been handling" in it } == 1 }
        // Stopped while its stall is reported, then started again: the entry is handled again, and stalls again.
        runtime.stop()
        runtime.start(setOf(0, 1))
        eventually { entries.get() == 2 }
        eventually { logged.messages.count { "has been handling" in it } == 2 }
        runtime.stop()
        logged.messages.filter { "no longer stalled" in it }.assert().isEmpty()
    }

    @Test
    fun `a partition handed over while stalled should be forgotten without a line saying it recovered`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val runtime = runtime(listOf(hung("hung", entered)), options(100.milliseconds))
            appender.append("x")
            runtime.start(setOf(0, 1))
            withTimeout(WITHIN) { entered.await() }
            eventually { logged.messages.count { "has been handling" in it } == 1 }
            // The partition leaves this node with its attempt: it did not recover here.
            runtime.stopPartition(runtime.stalled().single().partition)
            runtime.stalled().assert().isEmpty()
            // Several scans later (one every 50 ms), still no line saying it recovered.
            delay(300.milliseconds)
            runtime.stop()
            logged.messages.filter { "no longer stalled" in it }.assert().isEmpty()
        }

    @Test
    fun `a subscription's own stalled-after should hold over the global one`(): Unit = runBlocking {
        val shortEntered = CompletableDeferred<Unit>()
        val longEntered = CompletableDeferred<Unit>()
        val runtime = runtime(
            listOf(hung("short", shortEntered), hung("long", longEntered)),
            options(100.milliseconds, mapOf(SubscriptionId("shop", "long") to 1.minutes)),
        )
        appender.append("x")
        runtime.start(setOf(0, 1))
        withTimeout(WITHIN) {
            shortEntered.await()
            longEntered.await()
        }
        eventually { runtime.stalled().isNotEmpty() }
        runtime.stalled().map { it.subscription }.assert().containsExactly("short")
        runtime.stop()
        runtime.stalled().assert().isEmpty()
    }

    @Test
    fun `a stalled-after should be positive and finite`() {
        listOf(Duration.ZERO, (-1).seconds, Duration.INFINITE).forEach { refused ->
            assertThrownBy<IllegalArgumentException> { SubscriptionOptions(stalledAfter = refused) }
            assertThrownBy<IllegalArgumentException> {
                SubscriptionOptions(stalledAfters = mapOf(SubscriptionId("shop", "x") to refused))
            }
        }
        SubscriptionOptions().stalledAfter.assert().isEqualTo(1.minutes)
        SubscriptionOptions().stalledAfterOf(SubscriptionId("shop", "x")).assert().isEqualTo(1.minutes)
    }

    @Test
    fun `a scan during a stop after lanes are cancelled should not log recovery`(): Unit = runBlocking {
        assertScanDuringHaltDoesNotLogRecovery(stopOnePartition = false)
    }

    @Test
    fun `a scan during a partition hand-off after lanes are cancelled should not log recovery`(): Unit = runBlocking {
        assertScanDuringHaltDoesNotLogRecovery(stopOnePartition = true)
    }

    @Test
    fun `a partition re-acquired before the next scan should forget its earlier stall without logging recovery`(): Unit =
        runBlocking {
            val attempts = AtomicInteger()
            val firstEntered = CompletableDeferred<Unit>()
            val secondHandled = CompletableDeferred<Unit>()
            val hungThenQuick = Subscription(
                "hung",
                SubscriptionFilter("shop"),
                retry = HandlerRetry.of(timeout = "0"),
            ) {
                if (attempts.incrementAndGet() == 1) {
                    firstEntered.complete(Unit)
                    released.await()
                } else {
                    secondHandled.complete(Unit)
                }
            }
            val ledger = ScanTrackingLedger()
            val runtime = runtime(
                listOf(hungThenQuick),
                testOptions(stopTimeout = 50.milliseconds).copyWith(
                    parked = ParkedRetryOptions(scanInterval = 20.milliseconds),
                    stalledAfter = 100.milliseconds,
                ),
                ledger = ledger,
            )
            appender.append("x")
            runtime.start(setOf(0, 1))
            try {
                withTimeout(WITHIN) { firstEntered.await() }
                eventually { logged.messages.count { "has been handling" in it } == 1 }
                val partition = runtime.stalled().single().partition
                // Hold the parked scan before it runs stalls.report, swap the partition's worker, then let the scan run.
                ledger.holdNextScan()
                withTimeout(WITHIN) { ledger.scanHeld.await() }
                runtime.stopPartition(partition)
                runtime.startPartition(partition)
                withTimeout(WITHIN) { secondHandled.await() }
                val before = ledger.scans.get()
                ledger.resumeScan()
                // Wait for the scan after the held one so the held scan's stalls.report has completed.
                eventually { ledger.scans.get() >= before + 1 }
            } finally {
                ledger.resumeScan()
                runtime.stop()
            }
            logged.messages.filter { "no longer stalled" in it }.assert().isEmpty()
        }

    /**
     * Holds a stop or partition hand-off in `checkpoints.saveAll` — strictly after `lanesJob.cancelAndJoin()` has
     * cancelled the hung attempt and before the parked scan stops or the worker leaves `run.workers` — and waits for a
     * full parked scan (`stalls.report`) to run in that window (#8807).
     */
    private suspend fun assertScanDuringHaltDoesNotLogRecovery(stopOnePartition: Boolean) {
        val quickDone = CompletableDeferred<Unit>()
        val quick = Subscription("quick", SubscriptionFilter("shop")) { quickDone.complete(Unit) }
        val hungEntered = CompletableDeferred<Unit>()
        val inSave = CompletableDeferred<Unit>()
        val allowSave = CompletableDeferred<Unit>()
        val delegate = InMemoryCheckpointStore()
        val checkpoints = object : CheckpointStore by delegate {
            override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
                if (checkpoints.any { it.position > 0 }) {
                    inSave.complete(Unit)
                    allowSave.await()
                }
                delegate.saveAll(group, checkpoints)
            }
        }
        val ledger = ScanTrackingLedger()
        val runtime = runtime(
            listOf(hung("hung", hungEntered), quick),
            testOptions(checkpointInterval = 1.hours, stopTimeout = 50.milliseconds).copyWith(
                parked = ParkedRetryOptions(scanInterval = 20.milliseconds),
                stalledAfter = 100.milliseconds,
            ),
            checkpoints = checkpoints,
            ledger = ledger,
        )
        appender.append("x")
        runtime.start(setOf(0, 1))
        try {
            withTimeout(WITHIN) {
                quickDone.await()
                hungEntered.await()
            }
            eventually { logged.messages.count { "has been handling" in it } == 1 }
            val partition = runtime.stalled().single().partition
            coroutineScope {
                val job = launch {
                    if (stopOnePartition) {
                        runtime.stopPartition(partition)
                    } else {
                        runtime.stop()
                    }
                }
                try {
                    withTimeout(WITHIN) { inSave.await() }
                    val before = ledger.scans.get()
                    // Two scan starts after inSave guarantee one complete scan (including stalls.report) ran while held.
                    eventually { ledger.scans.get() >= before + 2 }
                } finally {
                    allowSave.complete(Unit)
                }
                job.join()
            }
        } finally {
            allowSave.complete(Unit)
            runtime.stop()
        }
        logged.messages.filter { "no longer stalled" in it }.assert().isEmpty()
    }

    /** A [FailureLedger] that counts parked scans of `"hung"` and can hold the next scan on a gate. */
    private class ScanTrackingLedger(
        private val delegate: FailureLedger = InMemoryFailureLedger(),
    ) : FailureLedger by delegate {
        val scans = AtomicInteger()
        private val hold = AtomicBoolean(false)
        val scanHeld = CompletableDeferred<Unit>()
        private val resume = CompletableDeferred<Unit>()

        fun holdNextScan() {
            hold.set(true)
        }

        fun resumeScan() {
            resume.complete(Unit)
        }

        override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> {
            if (subscriptions.any { it.name == "hung" }) {
                scans.incrementAndGet()
                if (hold.compareAndSet(true, false)) {
                    scanHeld.complete(Unit)
                    resume.await()
                }
            }
            return delegate.parkedSubscriptions(subscriptions)
        }

        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> {
            if (subscription.name == "hung" && now != ParkedAggregate.NEVER) {
                scans.incrementAndGet()
                if (hold.compareAndSet(true, false)) {
                    scanHeld.complete(Unit)
                    resume.await()
                }
            }
            return delegate.due(subscription, partitions, now, after, limit)
        }
    }

    private companion object {
        val WITHIN = 10.seconds
    }
}
