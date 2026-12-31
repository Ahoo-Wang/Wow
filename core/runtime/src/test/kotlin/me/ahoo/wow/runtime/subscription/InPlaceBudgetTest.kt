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

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Total in-place retry budget (#10337): an entry parks once its own attempts (including an unpaced failed shared run
 * with zero completed entries), backoffs (including `Retry-After`), or systemic attempts plus capped pause share
 * reach [RetryPolicy.maxInPlace], while real outages, fast retries, and unbounded policies stay unaffected.
 */
class InPlaceBudgetTest {
    @Test
    fun `budget unit arithmetic tracks attempts, backoffs, slow solo-systemic attempts, and infinite bounds`() {
        val time = TestTimeSource()
        val budget = InPlaceBudget(bound = 100.milliseconds, shareStep = 30.milliseconds, timeSource = time)
        budget.spent().assert().isFalse()
        budget.attempted(40.milliseconds)
        budget.spent(59.milliseconds).assert().isFalse()
        budget.spent(60.milliseconds).assert().isTrue()
        budget.waited(30.milliseconds)
        budget.spent(29.milliseconds).assert().isFalse()
        budget.spent(30.milliseconds).assert().isTrue()

        // First systemic failure anchors without charging; delta=0 (real outage) charges nothing and refreshes anchor.
        val systemic = InPlaceBudget(bound = 100.milliseconds, shareStep = 30.milliseconds, timeSource = time)
        systemic.heldByPause(0L).assert().isFalse()
        time += 1.minutes
        systemic.heldByPause(0L).assert().isFalse()
        systemic.spent().assert().isFalse()

        // One solo resume after 1 minute charges at most shareStep (30ms) for the pause, not the full minute.
        time += 1.minutes
        systemic.heldByPause(1L).assert().isTrue()
        systemic.spent().assert().isFalse()

        // Rapid solo resumes charge only real elapsed pause time (10ms < 30ms).
        time += 10.milliseconds
        systemic.heldByPause(2L).assert().isTrue()
        systemic.spent().assert().isFalse()

        // Two more slow solo resumes add 30ms + 30ms = 100ms total -> spent.
        time += 1.minutes
        systemic.heldByPause(3L).assert().isTrue()
        systemic.spent().assert().isFalse()
        time += 1.minutes
        systemic.heldByPause(4L).assert().isTrue()
        systemic.spent().assert().isTrue()

        // Slow solo-systemic attempts (took >> shareStep) charge full attempt duration, capping only the pause share.
        val slowSystemic = InPlaceBudget(bound = 5.minutes, shareStep = 30.seconds, timeSource = time)
        slowSystemic.heldByPause(0L, took = 3.minutes).assert().isFalse()
        time += 3.minutes
        slowSystemic.heldByPause(0L, took = 3.minutes).assert().isFalse() // delta=0 remembers at most one attempt
        slowSystemic.spent().assert().isFalse()
        time += 4.minutes // 1m pause + 3m attempt
        slowSystemic.heldByPause(1L, took = 3.minutes).assert().isTrue()
        // 3m remembered + 3m current + min(1m, 30s) = 6m30s >= 5m -> spent on first solo resume.
        slowSystemic.spent().assert().isTrue()

        // Mixed failure resets the solo-pause anchor and pending attempt so elapsed time is never double-counted.
        val mixed = InPlaceBudget(bound = 100.milliseconds, shareStep = 30.milliseconds, timeSource = time)
        mixed.heldByPause(0L, took = 50.milliseconds).assert().isFalse()
        time += 50.milliseconds
        mixed.attempted(10.milliseconds)
        mixed.heldByPause(5L, took = 5.milliseconds).assert().isFalse()
        mixed.spent(89.milliseconds).assert().isFalse()

        // Infinite bound never charges or spends.
        val infinite = InPlaceBudget(bound = Duration.INFINITE, shareStep = 30.milliseconds, timeSource = time)
        infinite.attempted(1.hours)
        infinite.waited(1.hours)
        infinite.heldByPause(0L, took = 1.hours).assert().isFalse()
        time += 1.hours
        infinite.heldByPause(100L, took = 1.hours).assert().isFalse()
        infinite.spent(1.hours).assert().isFalse()
    }

    @Test
    fun `RetryPolicy and SubscriptionOptions enforce positive maxInPlace and 5 minute default`() {
        SubscriptionOptions().retry.maxInPlace.assert().isEqualTo(5.minutes)
        RetryPolicy().maxInPlace.assert().isEqualTo(Duration.INFINITE)
        RetryPolicy(maxInPlace = 2.minutes).maxInPlace.assert().isEqualTo(2.minutes)
        RetryPolicy().with(HandlerRetry(maxInPlace = 3.minutes)).maxInPlace.assert().isEqualTo(3.minutes)
        assertThrows<IllegalArgumentException> { RetryPolicy(maxInPlace = Duration.ZERO) }
        assertThrows<IllegalArgumentException> { RetryPolicy(maxInPlace = (-1).seconds) }
    }

    @Test
    fun `a hanging handler parks after one timed-out attempt when maxInPlace matches timeout`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val ledger = InMemoryFailureLedger()
        val attempts = AtomicInteger()
        val hanging = Subscription("hanging", SubscriptionFilter("shop")) {
            attempts.incrementAndGet()
            delay(1.minutes)
        }
        val options = testOptions(maxAttempts = 5).copyWith(
            retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 80.milliseconds, 80.milliseconds),
        )
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            RecordingCheckpoints(),
            ledger,
            listOf(hanging),
            options,
            Clock.systemUTC(),
        )
        appender.append("x")
        runtime.start(setOf(0))
        try {
            eventually(timeout = 3.seconds) {
                ledger.parked(SubscriptionId("shop", "hanging"), cart("x")) != null
            }
        } finally {
            runtime.stop()
        }
        attempts.get().assert().isEqualTo(1)
        ledger.parked(SubscriptionId("shop", "hanging"), cart("x"))!!.reason.assert()
            .contains(HandlerTimeoutException::class.java.name)
    }

    @Test
    fun `a slow failing handler parks once cumulative attempts reach maxInPlace using TestTimeSource`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val attempts = AtomicInteger()
            val slow = Subscription("slow", SubscriptionFilter("shop")) {
                attempts.incrementAndGet()
                time += 40.milliseconds
                error("slow failure")
            }
            val options = testOptions(maxAttempts = 5).copyWith(
                retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 1.seconds, 80.milliseconds),
            )
            val pause = PartitionPause(testGroup("group"), "slow", 0, options.systemic, Clock.systemUTC())
            val throttles = PartitionThrottles(
                testGroup("group"),
                "slow",
                0,
                options.maxInFlight,
                options.backpressure,
                Clock.systemUTC(),
            )
            val handling = EntryHandling(
                testGroup("group"),
                slow,
                0,
                LogSource(InMemoryEventLog(partitions = 1)),
                options,
                options.retry,
                RuntimeFailures.DEFAULT,
                pause,
                throttles,
                Observer.NONE,
                Random(0),
                0L,
                timeSource = time,
            )
            val sourced = testSourcedEntry("x")
            handling.handle(sourced, AttemptSlot()).isFailure.assert().isTrue()
            // Attempt 1 (40ms) + backoff (1ms) + Attempt 2 (40ms) = 81ms >= 80ms -> stops after 2 attempts, not 5.
            attempts.get().assert().isEqualTo(2)
        }

    @Test
    fun `a 429 with Retry-After past the default in-place budget parks on the first refusal`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val ledger = InMemoryFailureLedger()
        val attempts = AtomicInteger()
        val handler = Subscription("limited", SubscriptionFilter("shop")) {
            attempts.incrementAndGet()
            throw WowProblemException("shop.quota", 429, RetryAdvice.SAME_REQUEST, 1.hours, "Come back in an hour.")
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            RecordingCheckpoints(),
            ledger,
            listOf(handler),
            SubscriptionOptions(),
            Clock.systemUTC(),
        )
        appender.append("x")
        runtime.start(setOf(0))
        try {
            eventually(timeout = 2.seconds) {
                ledger.parked(SubscriptionId("shop", "limited"), cart("x")) != null
            }
        } finally {
            runtime.stop()
        }
        attempts.get().assert().isEqualTo(1)
    }

    @Test
    fun `one aggregate failing systemic beside healthy aggregates parks after its share reaches maxInPlace`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val poisonAttempts = AtomicInteger()
            val healthyDone = AtomicInteger()
            val handler = Subscription("solo", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "poison") {
                    poisonAttempts.incrementAndGet()
                    throw StorageUnavailableException("bad shard for poison only")
                }
                healthyDone.incrementAndGet()
            }
            val options = testOptions(maxAttempts = 5).copyWith(
                retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 5.seconds, 120.milliseconds),
                systemic = SystemicFailureOptions(3, initialBackoff = 5.milliseconds, maxBackoff = 15.milliseconds),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                RecordingCheckpoints(),
                ledger,
                listOf(handler),
                options,
                Clock.systemUTC(),
            )
            appender.append("poison")
            runtime.start(setOf(0))
            try {
                var seq = 0
                eventually(timeout = 5.seconds) {
                    if (ledger.parked(SubscriptionId("shop", "solo"), cart("poison")) == null) {
                        appender.append("healthy-${seq++}")
                        delay(20.milliseconds)
                        false
                    } else {
                        true
                    }
                }
            } finally {
                runtime.stop()
            }
            (poisonAttempts.get() >= 9).assert().isTrue()
            (healthyDone.get() >= 8).assert().isTrue()
        }

    @Test
    fun `a slow systemic aggregate beside healthy aggregates parks in full attempt time instead of 10 shares`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val poisonAttempts = AtomicInteger()
            val handler = Subscription("slow-sys", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "poison") {
                    poisonAttempts.incrementAndGet()
                    delay(80.milliseconds)
                    throw StorageUnavailableException("slow systemic failure")
                }
            }
            val options = testOptions(maxAttempts = 5).copyWith(
                retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 5.seconds, 120.milliseconds),
                systemic = SystemicFailureOptions(3, initialBackoff = 5.milliseconds, maxBackoff = 10.milliseconds),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                RecordingCheckpoints(),
                ledger,
                listOf(handler),
                options,
                Clock.systemUTC(),
            )
            appender.append("poison")
            runtime.start(setOf(0))
            try {
                var seq = 0
                eventually(timeout = 5.seconds) {
                    if (ledger.parked(SubscriptionId("shop", "slow-sys"), cart("poison")) == null) {
                        appender.append("healthy-${seq++}")
                        delay(20.milliseconds)
                        false
                    } else {
                        true
                    }
                }
            } finally {
                runtime.stop()
            }
            // Full attempt duration (80ms each) charges 160ms >= 120ms on the first solo resume, well below 12 shares.
            (poisonAttempts.get() <= 5).assert().isTrue()
        }

    @Test
    fun `a real total outage never charges the in-place budget or parks any aggregate`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val ledger = InMemoryFailureLedger()
        val down = AtomicBoolean(true)
        val attempts = AtomicInteger()
        val handled = Handled()
        val handler = Subscription("outage", SubscriptionFilter("shop")) { entry ->
            attempts.incrementAndGet()
            if (down.get()) {
                throw StorageUnavailableException("store is completely down")
            }
            handled.record(entry)
        }
        val options = testOptions(maxAttempts = 5).copyWith(
            retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 5.seconds, 40.milliseconds),
            systemic = SystemicFailureOptions(3, initialBackoff = 5.milliseconds, maxBackoff = 10.milliseconds),
        )
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            RecordingCheckpoints(),
            ledger,
            listOf(handler),
            options,
            Clock.systemUTC(),
        )
        appender.append("x")
        runtime.start(setOf(0))
        try {
            eventually(timeout = 3.seconds) { attempts.get() >= 8 }
            delay(150.milliseconds)
            ledger.parked(SubscriptionId("shop", "outage"), cart("x")).assert().isNull()
            down.set(false)
            eventually(timeout = 3.seconds) { handled.size == 1 }
        } finally {
            runtime.stop()
        }
        ledger.parked(SubscriptionId("shop", "outage"), cart("x")).assert().isNull()
    }

    @Test
    fun `multiple aggregates failing systemic beside healthy aggregates all park deterministically`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val failing = listOf("a", "b", "c")
            val handler = Subscription("dead-shard", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id in failing) {
                    throw StorageUnavailableException("broken shard")
                }
            }
            val options = testOptions(maxAttempts = 5).copyWith(
                retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 5.seconds, 60.milliseconds),
                systemic = SystemicFailureOptions(3, initialBackoff = 5.milliseconds, maxBackoff = 15.milliseconds),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                RecordingCheckpoints(),
                ledger,
                listOf(handler),
                options,
                Clock.systemUTC(),
            )
            failing.forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                var seq = 0
                eventually(timeout = 5.seconds) {
                    if (failing.any { ledger.parked(SubscriptionId("shop", "dead-shard"), cart(it)) == null }) {
                        appender.append("healthy-${seq++}")
                        delay(15.milliseconds)
                        false
                    } else {
                        true
                    }
                }
            } finally {
                runtime.stop()
            }
            failing.forEach { ledger.parked(SubscriptionId("shop", "dead-shard"), cart(it)).assert().isNotNull() }
        }

    @Test
    fun `fast recoverable failures still get all 5 attempts and infinite maxInPlace is unbounded`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val fastAttempts = AtomicInteger()
            val unboundedAttempts = AtomicInteger()
            val fast = Subscription("fast", SubscriptionFilter("shop")) {
                fastAttempts.incrementAndGet()
                error("fast boom")
            }
            val unbounded = Subscription(
                "unbounded",
                SubscriptionFilter("shop"),
                retry = HandlerRetry(maxAttempts = 3, timeout = 40.milliseconds, maxInPlace = Duration.INFINITE),
            ) {
                unboundedAttempts.incrementAndGet()
                delay(1.minutes)
            }
            val options = testOptions(maxAttempts = 5).copyWith(
                retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 5.seconds, 5.minutes),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                RecordingCheckpoints(),
                ledger,
                listOf(fast, unbounded),
                options,
                Clock.systemUTC(),
            )
            appender.append("x")
            runtime.start(setOf(0))
            try {
                eventually(timeout = 5.seconds) {
                    ledger.parked(SubscriptionId("shop", "fast"), cart("x")) != null &&
                        ledger.parked(SubscriptionId("shop", "unbounded"), cart("x")) != null
                }
            } finally {
                runtime.stop()
            }
            fastAttempts.get().assert().isEqualTo(5)
            unboundedAttempts.get().assert().isEqualTo(3)
        }

    @Test
    fun `unpaced failed shared run carries duration while paced shared run keeps full alone attempts`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val unpacedAlone = AtomicInteger()
            val pacedAlone = AtomicInteger()
            val unpaced = Subscription.batching(
                name = "unpaced",
                filter = SubscriptionFilter("shop"),
                maxRun = 4,
                runHandler = {
                    delay(70.milliseconds)
                    RunHandled(0, IllegalStateException("run failed"))
                },
                handler = {
                    unpacedAlone.incrementAndGet()
                    error("alone failed")
                },
            )
            val paced = Subscription.batching(
                name = "paced",
                filter = SubscriptionFilter("shop"),
                maxRun = 4,
                minRunInterval = 10.milliseconds,
                paced = "test-sink",
                runHandler = {
                    delay(70.milliseconds)
                    RunHandled(0, IllegalStateException("paced run failed"))
                },
                handler = {
                    pacedAlone.incrementAndGet()
                    error("paced alone failed")
                },
            )
            val options = testOptions(maxAttempts = 5).copyWith(
                retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 5.seconds, 60.milliseconds),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                RecordingCheckpoints(),
                ledger,
                listOf(unpaced, paced),
                options,
                Clock.systemUTC(),
            )
            appender.append("x")
            runtime.start(setOf(0))
            try {
                eventually(timeout = 5.seconds) {
                    ledger.parked(SubscriptionId("shop", "unpaced"), cart("x")) != null &&
                        ledger.parked(SubscriptionId("shop", "paced"), cart("x")) != null
                }
            } finally {
                runtime.stop()
            }
            unpacedAlone.get().assert().isEqualTo(1)
            pacedAlone.get().assert().isEqualTo(5)
        }

    @Test
    fun `attemptRun reports zero took for partial-success and systemic shared run failures`(): Unit = runBlocking {
        val time = TestTimeSource()
        val options = testOptions(maxAttempts = 5).copyWith(
            retry = RetryPolicy(5, 1.milliseconds, 5.milliseconds, 2.0, 5.seconds, 60.milliseconds),
        )
        val pause = PartitionPause(testGroup("group"), "batch", 0, options.systemic, Clock.systemUTC())
        val throttles = PartitionThrottles(
            testGroup("group"),
            "batch",
            0,
            options.maxInFlight,
            options.backpressure,
            Clock.systemUTC(),
        )
        val handling = EntryHandling(
            testGroup("group"),
            Subscription("batch", SubscriptionFilter("shop")) {},
            0,
            LogSource(InMemoryEventLog(partitions = 1)),
            options,
            options.retry,
            RuntimeFailures.DEFAULT,
            pause,
            throttles,
            Observer.NONE,
            Random(0),
            0L,
            timeSource = time,
        )
        val entry = testSourcedEntry("x")
        val partial = handling.attemptRun(entry, AttemptSlot()) {
            time += 50.milliseconds
            RunHandled(1, IllegalStateException("second entry failed"))
        }
        partial.took.assert().isEqualTo(Duration.ZERO)
        val systemic = handling.attemptRun(entry, AttemptSlot()) {
            time += 50.milliseconds
            RunHandled(0, StorageUnavailableException("broker down"))
        }
        systemic.took.assert().isEqualTo(Duration.ZERO)
        val recoverable = handling.attemptRun(entry, AttemptSlot()) {
            time += 50.milliseconds
            RunHandled(0, IllegalStateException("first entry failed"))
        }
        recoverable.took.assert().isEqualTo(50.milliseconds)
    }

    @Test
    fun `register warns when initialBackoff already reaches maxInPlace with maxAttempts above 1`() {
        LoggedEvents.of<SubscriptionRuntime>().use { logged ->
            val sub = Subscription(
                "slow-backoff",
                SubscriptionFilter("shop"),
                retry = HandlerRetry(maxAttempts = 3, initialBackoff = 10.minutes),
            ) {}
            SubscriptionRuntime(
                testGroup("group"),
                InMemoryEventLog(partitions = 1),
                RecordingCheckpoints(),
                InMemoryFailureLedger(),
                listOf(sub),
                SubscriptionOptions(),
                Clock.systemUTC(),
            )
            logged.messages.any {
                "slow-backoff" in it && "max-in-place-duration" in it
            }.assert().isTrue()
        }
    }

    private fun testSourcedEntry(id: String) = SourcedEntry(
        LogPosition(0, 1L),
        EventStreamRecord(
            cart(id),
            1,
            "c-1",
            "r-1",
            "shop.cart.Act",
            0L,
            listOf(EventRecord(ADDED, 1, "{}")),
            Scope.NONE,
            appendId = "append-1",
        ),
        null,
    )
}
