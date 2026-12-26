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
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Total in-place retry budget (#10337): an entry parks once its own attempts (including a failed shared run), backoffs
 * (including `Retry-After`), or capped share of solo-systemic pauses reach [RetryPolicy.maxInPlace], while real
 * outages, wide partial outages, fast retries, and unbounded policies stay unaffected.
 */
class InPlaceBudgetTest {
    @Test
    fun `budget unit arithmetic tracks attempts, backoffs, solo resumes, and infinite bounds`() {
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

        // One solo resume after 1 minute charges at most shareStep (30ms), not the 1 minute elapsed.
        time += 1.minutes
        systemic.heldByPause(1L).assert().isTrue()
        systemic.spent().assert().isFalse()

        // Rapid solo resumes charge only real elapsed time (10ms < 30ms).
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

        // Mixed failure resets the solo-pause anchor so elapsed time is never double-counted.
        val mixed = InPlaceBudget(bound = 100.milliseconds, shareStep = 30.milliseconds, timeSource = time)
        mixed.heldByPause(0L).assert().isFalse()
        time += 50.milliseconds
        mixed.attempted(10.milliseconds)
        mixed.heldByPause(5L).assert().isFalse()
        mixed.spent(89.milliseconds).assert().isFalse()

        // Infinite bound never charges or spends.
        val infinite = InPlaceBudget(bound = Duration.INFINITE, shareStep = 30.milliseconds, timeSource = time)
        infinite.attempted(1.hours)
        infinite.waited(1.hours)
        infinite.heldByPause(0L).assert().isFalse()
        time += 1.hours
        infinite.heldByPause(100L).assert().isFalse()
        infinite.spent(1.hours).assert().isFalse()
    }

    @Test
    fun `RetryPolicy and SubscriptionOptions enforce positive maxInPlace and 5 minute default`() {
        SubscriptionOptions().retry.maxInPlace.assert().isEqualTo(5.minutes)
        RetryPolicy().maxInPlace.assert().isEqualTo(Duration.INFINITE)
        RetryPolicy.of(maxInPlace = 2.minutes).maxInPlace.assert().isEqualTo(2.minutes)
        RetryPolicy().with(HandlerRetry(maxInPlace = 3.minutes)).maxInPlace.assert().isEqualTo(3.minutes)
        assertThrows<IllegalArgumentException> { RetryPolicy(maxInPlace = Duration.ZERO) }
        assertThrows<IllegalArgumentException> { RetryPolicy(maxInPlace = (-1).seconds) }
    }

    @Test
    fun `a hanging handler parks after one timed-out attempt when maxInPlace matches timeout`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val ledger = InMemoryFailureLedger()
        val checkpoints = RecordingCheckpoints()
        val attempts = AtomicInteger()
        val hanging = Subscription("hanging", SubscriptionFilter("shop")) {
            attempts.incrementAndGet()
            delay(1.minutes)
        }
        val options = testOptions(maxAttempts = 5).copyWith(
            retry = RetryPolicy(
                maxAttempts = 5,
                initialBackoff = 1.milliseconds,
                maxBackoff = 5.milliseconds,
                timeout = 80.milliseconds,
                maxInPlace = 80.milliseconds,
            ),
        )
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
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
    fun `a slow failing handler parks once cumulative attempts reach maxInPlace instead of all 5 attempts`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val checkpoints = RecordingCheckpoints()
            val attempts = AtomicInteger()
            val slow = Subscription("slow", SubscriptionFilter("shop")) {
                attempts.incrementAndGet()
                delay(45.milliseconds)
                error("slow failure")
            }
            val options = testOptions(maxAttempts = 5).copyWith(
                retry = RetryPolicy(
                    maxAttempts = 5,
                    initialBackoff = 1.milliseconds,
                    maxBackoff = 5.milliseconds,
                    timeout = 1.seconds,
                    maxInPlace = 80.milliseconds,
                ),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                ledger,
                listOf(slow),
                options,
                Clock.systemUTC(),
            )
            appender.append("x")
            runtime.start(setOf(0))
            try {
                eventually(timeout = 3.seconds) {
                    ledger.parked(SubscriptionId("shop", "slow"), cart("x")) != null
                }
            } finally {
                runtime.stop()
            }
            attempts.get().assert().isEqualTo(2)
        }

    @Test
    fun `a 429 with Retry-After past the default in-place budget parks on the first refusal`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val ledger = InMemoryFailureLedger()
        val checkpoints = RecordingCheckpoints()
        val attempts = AtomicInteger()
        val handler = Subscription("limited", SubscriptionFilter("shop")) {
            attempts.incrementAndGet()
            throw WowProblemException("shop.quota", 429, RetryAdvice.SAME_REQUEST, 1.hours, "Come back in an hour.")
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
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
            val checkpoints = RecordingCheckpoints()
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
                retry = RetryPolicy(
                    maxAttempts = 5,
                    initialBackoff = 1.milliseconds,
                    maxBackoff = 5.milliseconds,
                    timeout = 5.seconds,
                    maxInPlace = 120.milliseconds,
                ),
                systemic = SystemicFailureOptions(
                    failingAggregates = 3,
                    initialBackoff = 5.milliseconds,
                    maxBackoff = 15.milliseconds,
                ),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                ledger,
                listOf(handler),
                options,
                Clock.systemUTC(),
            )
            appender.append("poison")
            runtime.start(setOf(0))
            try {
                // Continuously feed healthy aggregates so each pause caused by "poison" is ended by another aggregate.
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
            // At least ceil(120ms / 15ms) = 8 solo resumes + 1 initial systemic failure = 9 attempts.
            (poisonAttempts.get() >= 9).assert().isTrue()
            (healthyDone.get() >= 8).assert().isTrue()
        }

    @Test
    fun `a real total outage never charges the in-place budget or parks any aggregate`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val ledger = InMemoryFailureLedger()
        val checkpoints = RecordingCheckpoints()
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
            retry = RetryPolicy(
                maxAttempts = 5,
                initialBackoff = 1.milliseconds,
                maxBackoff = 5.milliseconds,
                timeout = 5.seconds,
                maxInPlace = 40.milliseconds,
            ),
            systemic = SystemicFailureOptions(
                failingAggregates = 3,
                initialBackoff = 5.milliseconds,
                maxBackoff = 10.milliseconds,
            ),
        )
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(handler),
            options,
            Clock.systemUTC(),
        )
        appender.append("x")
        runtime.start(setOf(0))
        try {
            // Stay down far longer than maxInPlace (40ms) and across many probes.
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
    fun `a wide partial outage with 3 failing systemic aggregates and skipping handlers never parks`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val down = AtomicBoolean(true)
            val failedAggregates = ConcurrentHashMap.newKeySet<String>()
            val skippedSuccesses = AtomicInteger()
            val handled = Handled()
            val handler = Subscription("wide", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id.startsWith("skip-")) {
                    skippedSuccesses.incrementAndGet()
                    return@Subscription
                }
                if (down.get()) {
                    failedAggregates += entry.ref.id
                    throw StorageUnavailableException("downstream store is down")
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
            val failing = listOf("a", "b", "c")
            failing.forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                eventually(timeout = 3.seconds) { failedAggregates.size == 3 && runtime.paused().isNotEmpty() }
                repeat(12) { idx ->
                    appender.append("skip-$idx")
                    delay(15.milliseconds)
                }
                eventually(timeout = 3.seconds) { skippedSuccesses.get() >= 5 }
                failing.forEach { ledger.parked(SubscriptionId("shop", "wide"), cart(it)).assert().isNull() }
                down.set(false)
                eventually(timeout = 3.seconds) { handled.size == 3 }
            } finally {
                runtime.stop()
            }
            failing.forEach { ledger.parked(SubscriptionId("shop", "wide"), cart(it)).assert().isNull() }
        }

    @Test
    fun `fast recoverable failures still get all 5 attempts and infinite maxInPlace is unbounded`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val appender = Appender(log)
            val ledger = InMemoryFailureLedger()
            val checkpoints = RecordingCheckpoints()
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
                retry = RetryPolicy(
                    maxAttempts = 5,
                    initialBackoff = 1.milliseconds,
                    maxBackoff = 5.milliseconds,
                    timeout = 5.seconds,
                    maxInPlace = 5.minutes,
                ),
            )
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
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
    fun `a failed shared run carries its duration into the alone retry budget`(): Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val appender = Appender(log)
        val ledger = InMemoryFailureLedger()
        val checkpoints = RecordingCheckpoints()
        val runAttempts = AtomicInteger()
        val aloneAttempts = AtomicInteger()
        val batching = Subscription.batching(
            name = "batched",
            filter = SubscriptionFilter("shop"),
            maxRun = 4,
            runHandler = {
                runAttempts.incrementAndGet()
                delay(70.milliseconds)
                RunHandled(0, IllegalStateException("run failed"))
            },
            handler = {
                aloneAttempts.incrementAndGet()
                error("alone failed")
            },
        )
        val options = testOptions(maxAttempts = 5).copyWith(
            retry = RetryPolicy(
                maxAttempts = 5,
                initialBackoff = 1.milliseconds,
                maxBackoff = 5.milliseconds,
                timeout = 5.seconds,
                maxInPlace = 60.milliseconds,
            ),
        )
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(batching),
            options,
            Clock.systemUTC(),
        )
        appender.append("x")
        runtime.start(setOf(0))
        try {
            eventually(timeout = 3.seconds) {
                ledger.parked(SubscriptionId("shop", "batched"), cart("x")) != null
            }
        } finally {
            runtime.stop()
        }
        // Shared run already spent 70ms >= maxInPlace (60ms), so handleAlone runs once and parks instead of 5 retries.
        runAttempts.get().assert().isEqualTo(1)
        aloneAttempts.get().assert().isEqualTo(1)
    }
}
