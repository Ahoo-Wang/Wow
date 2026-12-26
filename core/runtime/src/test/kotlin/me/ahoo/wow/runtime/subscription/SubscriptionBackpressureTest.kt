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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Backpressure (decision D263): a downstream that is up but overloaded is never taken for systemic. The entry is
 * retried with backoff and jitter, at least the `Retry-After`, the partition is throttled until handlings succeed again,
 * and the aggregate parks only once the backpressure budget is spent; the partition never pauses.
 */
class SubscriptionBackpressureTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val checkpoints = RecordingCheckpoints()
    private val signals = RecordingSignals()
    private val options = testOptions(maxAttempts = MAX_ATTEMPTS).copyWith(
        systemic = SystemicFailureOptions(initialBackoff = 2.milliseconds, maxBackoff = 10.milliseconds),
        backpressure = BackpressureOptions(
            maxAttempts = BACKPRESSURE_ATTEMPTS,
            initialBackoff = 1.milliseconds,
            maxBackoff = 5.milliseconds,
        ),
    )

    private fun runtime(subscription: Subscription, options: SubscriptionOptions = this.options) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        ledger,
        listOf(subscription),
        options,
        Clock.systemUTC(),
        observer = signals,
    )

    @Test
    fun `derived commands that time out under load throttle the partition and never pause it`(): Unit = runBlocking {
        // The load ends at one point all lanes agree on: no attempt is between reading it and failing ([gate]), and
        // no success is handled before every failure before it was (the throttle hears of a failure only after the
        // lane gives back its room), so the partition is throttled once and lifted once, however slow the machine.
        val gate = Mutex()
        var overloaded = true
        var failed = 0
        // The failures before the load ended, -1 while it lasts.
        val failedBeforeLift = AtomicInteger(-1)
        val drained = CompletableDeferred<Unit>()
        val handled = Handled()
        signals.onBackpressure = { reported ->
            val before = failedBeforeLift.get()
            if (before >= 0 && reported >= before) {
                drained.complete(Unit)
            }
        }
        val saga = Subscription("saga", SubscriptionFilter("shop")) { entry ->
            gate.withLock {
                if (overloaded) {
                    failed++
                    throw timedOut(entry.ref.id)
                }
            }
            drained.await()
            handled.record(entry)
        }
        val patient = options.copyWith(
            backpressure = BackpressureOptions(
                maxAttempts = 1_000,
                initialBackoff = 1.milliseconds,
                maxBackoff = 5.milliseconds
            ),
        )
        val runtime = runtime(saga, patient)
        AGGREGATES.forEach { appender.append(it) }
        runtime.start(setOf(0))
        // Far beyond what pauses a partition (3 aggregates within the window) and every aggregate's own budget.
        eventually { signals.codes.size > AGGREGATES.size * MAX_ATTEMPTS * 2 }
        runtime.paused().assert().isEmpty()
        runtime.throttled().single().assert().satisfies({
            it.subscription.assert().isEqualTo("saga")
            it.limit.assert().isEqualTo(1)
        })
        gate.withLock {
            overloaded = false
            failedBeforeLift.set(failed)
        }
        if (signals.codes.size >= failedBeforeLift.get()) {
            drained.complete(Unit)
        }
        eventually { handled.size == AGGREGATES.size }
        eventually { checkpoints.loadCheckpoint(testGroup("group"), "saga", 0)?.position == appender.ends[0] }
        eventually { runtime.throttled().isEmpty() }
        runtime.stop()

        ledger.list(SubscriptionId("shop", "saga")).assert().isEmpty()
        signals.events.filter { it.startsWith("paused") }.assert().isEmpty()
        signals.events.filter { "throttled" in it }.assert().containsExactly("throttled saga@0", "unthrottled saga@0")
        signals.codes.assert().containsOnly(FrameworkCodes.WAIT_TIMEOUT)
    }

    @Test
    fun `the budget of backpressure spent, the aggregate parks and the partition goes on`(): Unit = runBlocking {
        val attempts = AtomicInteger()
        val handled = Handled()
        val saga = Subscription("saga", SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x") {
                attempts.incrementAndGet()
                throw WowProblemException(
                    FrameworkCodes.COMMAND_BUSY,
                    TOO_MANY_REQUESTS,
                    RetryAdvice.SAME_REQUEST,
                    null,
                    "The node already has its commands in flight.",
                )
            }
            handled.record(entry)
        }
        val runtime = runtime(saga)
        listOf("x", "y").forEach { appender.append(it) }
        runtime.start(setOf(0))
        eventually { ledger.parked(SubscriptionId("shop", "saga"), cart("x")) != null && handled.size == 1 }
        runtime.stop()

        attempts.get().assert().isEqualTo(BACKPRESSURE_ATTEMPTS)
        ledger.parked(SubscriptionId("shop", "saga"), cart("x"))!!.assert().satisfies({
            it.reason.assert().contains("The node already has its commands in flight.")
            // Parked as after any spent budget: the parked retries take it from here.
            it.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        })
        runtime.paused().assert().isEmpty()
    }

    @Test
    fun `a Retry-After is waited at least, however short the backoff`(): Unit = runBlocking {
        val times = CopyOnWriteArrayList<Long>()
        val saga = Subscription("saga", SubscriptionFilter("shop")) {
            times += System.nanoTime()
            if (times.size < 3) {
                throw WowProblemException(
                    "shop.quota.exceeded",
                    TOO_MANY_REQUESTS,
                    RetryAdvice.SAME_REQUEST,
                    RETRY_AFTER,
                    "Too many requests.",
                )
            }
        }
        val runtime = runtime(saga)
        appender.append("x")
        runtime.start(setOf(0))
        eventually { times.size == 3 }
        runtime.stop()

        times.zipWithNext { a, b -> (b - a).milliseconds() }.forEach { it.assert().isGreaterThanOrEqualTo(RETRY_AFTER) }
        ledger.list(SubscriptionId("shop", "saga")).assert().isEmpty()
    }

    @Test
    fun `a throttled partition runs fewer handlings at once, and all of them again once it recovers`(): Unit =
        runBlocking {
            val overloaded = AtomicBoolean(true)
            val running = AtomicInteger()
            val most = AtomicInteger()
            val mostWhileThrottled = AtomicInteger()
            val measuring = AtomicBoolean(false)
            val seen = ConcurrentHashMap.newKeySet<String>()
            val saga = Subscription("saga", SubscriptionFilter("shop")) { entry ->
                val now = running.incrementAndGet()
                most.accumulateAndGet(now, ::maxOf)
                try {
                    if (overloaded.get()) {
                        if (measuring.get()) {
                            mostWhileThrottled.accumulateAndGet(now, ::maxOf)
                        }
                        seen += entry.ref.id
                        delay(2)
                        throw timedOut(entry.ref.id)
                    }
                    delay(HANDLING)
                } finally {
                    running.decrementAndGet()
                }
            }
            val slow = options.copyWith(
                backpressure = BackpressureOptions(
                    maxAttempts = 1_000,
                    initialBackoff = 1.milliseconds,
                    maxBackoff = 2.milliseconds,
                    jitter = 0.0,
                ),
            )
            val runtime = runtime(saga, slow)
            AGGREGATES.forEach { appender.append(it) }
            runtime.start(setOf(0))
            eventually { seen.size == AGGREGATES.size && runtime.throttled().singleOrNull()?.limit == 1 }
            // Once the handlings that started under a higher limit have ended: one at a time.
            eventually { running.get() == 0 }
            measuring.set(true)
            delay(THROTTLED_FOR)
            mostWhileThrottled.get().assert().isLessThanOrEqualTo(1)
            overloaded.set(false)
            eventually { runtime.throttled().isEmpty() }
            eventually { checkpoints.loadCheckpoint(testGroup("group"), "saga", 0)?.position == appender.ends[0] }
            runtime.stop()

            most.get().assert().isGreaterThan(1)
            runtime.paused().assert().isEmpty()
        }

    @Test
    fun `a hanging parked retry does not stop live entries when the throttle is at limit 1`(): Unit = runBlocking {
        val retryEntered = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        val liveDone = CompletableDeferred<Unit>()
        val saga = Subscription("saga", SubscriptionFilter("shop")) { entry ->
            when (entry.ref.id) {
                "bad" -> if (!entry.retried) {
                    throw IllegalStateException("fail once")
                } else {
                    retryEntered.complete(Unit)
                    releaseRetry.await()
                }
                "bp" -> throw timedOut("bp")
                "live" -> liveDone.complete(Unit)
            }
        }
        val throttled = options.copyWith(
            maxInFlight = 2,
            retry = RetryPolicy(maxAttempts = 1, initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds),
            backpressure = BackpressureOptions(
                maxAttempts = 10,
                initialBackoff = 5.seconds,
                maxBackoff = 5.seconds,
                jitter = 0.0,
            ),
            parked = ParkedRetryOptions(
                spec = ParkedRetrySpec(initialBackoff = 10.milliseconds),
                scanInterval = 10.milliseconds,
            ),
        )
        val runtime = runtime(saga, throttled)
        appender.append("bad")
        runtime.start(setOf(0))
        try {
            eventually { ledger.parked(SubscriptionId("shop", "saga"), cart("bad")) != null }
            appender.append("bp")
            eventually { runtime.throttled().singleOrNull()?.limit == 1 }
            withTimeout(5.seconds) { retryEntered.await() }

            // While the parked retry hangs inside the handler at live limit 1, a live entry still runs.
            appender.append("live")
            withTimeout(1.seconds) { liveDone.await() }
        } finally {
            releaseRetry.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `backpressure on a parked retry leaves live throttle, health and observer unthrottled`(): Unit = runBlocking {
        val retryBackpressured = CompletableDeferred<Unit>()
        val liveDone = CompletableDeferred<Unit>()
        val saga = Subscription("saga", SubscriptionFilter("shop")) { entry ->
            when (entry.ref.id) {
                "bad" -> if (!entry.retried) {
                    throw IllegalStateException("fail once")
                } else {
                    retryBackpressured.complete(Unit)
                    throw timedOut("bad")
                }
                "live" -> liveDone.complete(Unit)
            }
        }
        val retryOptions = options.copyWith(
            maxInFlight = 2,
            retry = RetryPolicy(maxAttempts = 1, initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds),
            backpressure = BackpressureOptions(
                maxAttempts = 10,
                initialBackoff = 5.seconds,
                maxBackoff = 5.seconds,
                jitter = 0.0,
            ),
            parked = ParkedRetryOptions(
                spec = ParkedRetrySpec(initialBackoff = 10.milliseconds),
                scanInterval = 10.milliseconds,
            ),
        )
        val runtime = runtime(saga, retryOptions)
        appender.append("bad")
        runtime.start(setOf(0))
        try {
            eventually { ledger.parked(SubscriptionId("shop", "saga"), cart("bad")) != null }
            withTimeout(5.seconds) { retryBackpressured.await() }
            eventually { signals.codes.isNotEmpty() }

            // Retry backpressure never throttles live health or emits PartitionThrottled.
            runtime.throttled().assert().isEmpty()
            signals.events.assert().isEmpty()

            appender.append("live")
            withTimeout(1.seconds) { liveDone.await() }
        } finally {
            runtime.stop()
        }
    }

    private fun timedOut(id: String) = IllegalStateException(
        "The saga failed.",
        WowProblemException(
            FrameworkCodes.WAIT_TIMEOUT,
            GATEWAY_TIMEOUT,
            RetryAdvice.SAME_REQUEST,
            null,
            "The derived command on $id failed: ${FrameworkCodes.WAIT_TIMEOUT} The wait timed out.",
        ),
    )

    private fun Long.milliseconds(): Duration = (this / 1_000_000).milliseconds

    /** Hears the pauses, the throttles and the backpressure codes. */
    private class RecordingSignals : Observer {
        val events = CopyOnWriteArrayList<String>()
        val codes = CopyOnWriteArrayList<String>()

        override fun observed(event: ObservedEvent) {
            when (event) {
                is ObservedEvent.PartitionPaused -> events += "paused ${event.subscription}@${event.partition}"
                is ObservedEvent.PartitionThrottled -> {
                    val kind = if (event.throttled) "throttled" else "unthrottled"
                    events += "$kind ${event.subscription}@${event.partition}"
                }
                is ObservedEvent.Backpressured -> {
                    codes += event.code
                    onBackpressure(codes.size)
                }
                else -> Unit
            }
        }

        /** Told how many backpressures were reported so far, after each one. */
        @Volatile
        var onBackpressure: (Int) -> Unit = {}
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val BACKPRESSURE_ATTEMPTS = 6
        const val TOO_MANY_REQUESTS = 429
        const val GATEWAY_TIMEOUT = 504
        val AGGREGATES = listOf("a", "b", "c", "d", "e")
        val RETRY_AFTER = 50.milliseconds
        val HANDLING = 20.milliseconds
        val THROTTLED_FOR = 100.milliseconds
    }
}
