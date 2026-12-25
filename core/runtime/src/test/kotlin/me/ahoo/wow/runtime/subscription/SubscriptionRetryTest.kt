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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.health.NodeFatal
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * The in-process retry budget of each subscription: the host's for its name, over its handler's own
 * (`@Retry`), over the global one; a timeout counts as a failed attempt.
 */
class SubscriptionRetryTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val checkpoints = RecordingCheckpoints()

    private fun runtime(
        subscriptions: List<Subscription>,
        options: SubscriptionOptions = testOptions(
            maxAttempts = 3
        )
    ) =
        SubscriptionRuntime(testGroup("group"), log, checkpoints, ledger, subscriptions, options, Clock.systemUTC())

    @Test
    fun `a slow handler times out and parks after its own budget while another keeps the global one`(): Unit =
        runBlocking {
            val slowAttempts = AtomicInteger()
            val failingAttempts = AtomicInteger()
            val slow = Subscription(
                "slow",
                SubscriptionFilter("shop"),
                retry = HandlerRetry(maxAttempts = 2, timeout = 50.milliseconds),
            ) { entry ->
                if (entry.ref.id == "x") {
                    slowAttempts.incrementAndGet()
                    delay(1.minutes)
                }
            }
            val failing = Subscription("failing", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "x") {
                    failingAttempts.incrementAndGet()
                    error("x is broken")
                }
            }
            val runtime = runtime(listOf(slow, failing))
            appender.append("x")
            appender.append("y")
            runtime.start(setOf(0, 1))
            eventually {
                ledger.parked(SubscriptionId("shop", "slow"), cart("x")) != null &&
                    ledger.parked(SubscriptionId("shop", "failing"), cart("x")) != null
            }
            runtime.stop()

            slowAttempts.get().assert().isEqualTo(2)
            ledger.parked(SubscriptionId("shop", "slow"), cart("x"))!!.reason.assert()
                .isEqualTo("${HandlerTimeoutException::class.java.name}: timed out after 50 ms")
            failingAttempts.get().assert().isEqualTo(3)
            (ledger.parked(SubscriptionId("shop", "slow"), cart("y")) != null).assert().isFalse()
            (ledger.parked(SubscriptionId("shop", "failing"), cart("y")) != null).assert().isFalse()
        }

    @Test
    fun `a busy node is backpressure, retried past the handler's budget without parking`(): Unit = runBlocking {
        // Review R2.1-1, decision D263: a busy node spends the backpressure budget, not the handler's.
        val attempts = AtomicInteger()
        val busy = Subscription("busy", SubscriptionFilter("shop")) { entry ->
            if (attempts.incrementAndGet() <= BUSY_ROUNDS) {
                throw CommandBusyException(
                    entry.ref,
                    "c-${entry.version}",
                    "The node already has 1 commands in flight."
                )
            }
        }
        val runtime = runtime(listOf(busy))
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { reachedEnd("busy") }
        runtime.stop()

        attempts.get().assert().isEqualTo(BUSY_ROUNDS + 1)
        (ledger.parked(SubscriptionId("shop", "busy"), cart("x")) != null).assert().isFalse()
    }

    @Test
    fun `a handler's own timeout or an error parks its aggregate and the checkpoint moves on`(): Unit = runBlocking {
        // Finding A1-4: neither is the lane's cancellation, so neither may end the lane silently.
        val timeouts = AtomicInteger()
        val errors = AtomicInteger()
        val handled = Handled()
        val timingOut = Subscription("timing-out", SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x") {
                timeouts.incrementAndGet()
                withTimeout(1.milliseconds) { delay(1.minutes) }
            }
            handled.record(entry)
        }
        val erring = Subscription("erring", SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x") {
                errors.incrementAndGet()
                TODO("x is not handled yet")
            }
        }
        val runtime = runtime(listOf(timingOut, erring))
        listOf("x", "y", "x", "y").forEach { appender.append(it) }
        runtime.start(setOf(0, 1))
        eventually {
            ledger.parked(SubscriptionId("shop", "timing-out"), cart("x")) != null &&
                ledger.parked(SubscriptionId("shop", "erring"), cart("x")) != null
        }
        eventually { reachedEnd("timing-out") && reachedEnd("erring") }
        runtime.stop()

        timeouts.get().assert().isEqualTo(3)
        errors.get().assert().isEqualTo(3)
        ledger.parked(
            SubscriptionId("shop", "timing-out"),
            cart("x")
        )!!.reason.assert().contains("TimeoutCancellationException")
        ledger.parked(
            SubscriptionId("shop", "erring"),
            cart("x")
        )!!.reason.assert().contains(NotImplementedError::class.java.name)
        handled.versionsOf("y").assert().containsExactly(1, 2)
    }

    @Test
    fun `a fatal virtual machine error stops its lane as the node's, neither retried nor parked, the others going on`(): Unit =
        runBlocking {
            // X-80: the lane records the node's fatal error and stops; the checkpoint stays below its entry.
            val fatals = NodeFatals("node-1")
            val attempts = AtomicInteger()
            val handled = Handled()
            val fatal = Subscription("fatal", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "x") {
                    attempts.incrementAndGet()
                    throw OutOfMemoryError("not really")
                }
                handled.record(entry)
            }
            val partition = Partitioner.partitionOf(cart("x"), 2)
            // An aggregate of the same partition, in a lane of its own.
            val other = (1..100).map { "y$it" }.first { Partitioner.partitionOf(cart(it), 2) == partition }
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                ledger,
                listOf(fatal),
                testOptions(stopTimeout = 100.milliseconds),
                Clock.systemUTC(),
                fatals = fatals,
            )
            val first = appender.append("x")
            listOf(other, "x", other).forEach { appender.append(it) }
            runtime.start(setOf(0, 1))
            // Recorded as fatal once its handling returned: the lane makes no attempt after it.
            eventually { handled.versionsOf(other).size == 2 && fatals.isFatal }
            runtime.stop()

            attempts.get().assert().isEqualTo(1)
            handled.versionsOf("x").assert().isEmpty()
            (ledger.parked(SubscriptionId("shop", "fatal"), cart("x")) != null).assert().isFalse()
            fatals.first.assert().isEqualTo(
                NodeFatal(
                    Component.SUBSCRIPTION,
                    "group/fatal",
                    partition,
                    OutOfMemoryError::class.java.name,
                    fatals.first!!.at,
                ),
            )
            fatals.count.assert().isEqualTo(1)
            // The partition's next owner handles the entry again, from the checkpoint.
            checkpoints.loadCheckpoint(testGroup("group"), "fatal", partition)?.position!!.assert().isLessThan(first)
        }

    @Test
    fun `a stack overflow is a handler failure, retried and parked, never the node's`(): Unit = runBlocking {
        // X-80: one poison entry must not make every owner of its partition step out in turn.
        val fatals = NodeFatals("node-1")
        val attempts = AtomicInteger()
        val handled = Handled()
        val recursive = Subscription("recursive", SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x") {
                attempts.incrementAndGet()
                throw StackOverflowError()
            }
            handled.record(entry)
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(recursive),
            testOptions(maxAttempts = 3),
            Clock.systemUTC(),
            fatals = fatals,
        )
        listOf("x", "y").forEach { appender.append(it) }
        runtime.start(setOf(0, 1))
        eventually { ledger.parked(SubscriptionId("shop", "recursive"), cart("x")) != null && reachedEnd("recursive") }
        runtime.stop()

        attempts.get().assert().isEqualTo(3)
        ledger.parked(
            SubscriptionId("shop", "recursive"),
            cart("x")
        )!!.reason.assert().contains(StackOverflowError::class.java.name)
        handled.versionsOf("y").assert().containsExactly(1)
        fatals.isFatal.assert().isFalse()
    }

    @Test
    fun `an operator's retry that meets a virtual machine error fails with it, fatal or not`(): Unit = runBlocking {
        // X-80: the retry's caller never waits on a lane that stopped.
        listOf(OutOfMemoryError("not really") to true, StackOverflowError() to false).forEach { (error, fatal) ->
            val fatals = NodeFatals("node-1")
            val reading = AtomicReference<Throwable?>()
            val failing = object : EventLog by log {
                override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                    reading.get()?.let { thrown -> flow { throw thrown } } ?: log.readEntries(ref, fromVersion, toVersion)
            }
            val name = "retried-$fatal"
            val parking = Subscription(name, SubscriptionFilter("shop")) { entry ->
                check(entry.ref.id != "x") { "x is broken" }
            }
            // A group of its own, so the subscription reads the log from its start.
            val runtime = SubscriptionRuntime(
                testGroup("group-$fatal"),
                failing,
                checkpoints,
                ledger,
                listOf(parking),
                testOptions(maxAttempts = 1),
                Clock.systemUTC(),
                fatals = fatals,
            )
            if (fatal) appender.append("x")
            runtime.start(setOf(0, 1))
            eventually { ledger.parked(SubscriptionId("shop", name), cart("x")) != null }
            reading.set(error)
            runCatching { runtime.retry(name, cart("x")) }.exceptionOrNull().assert().isInstanceOf(error.javaClass)
            runtime.stop()
            fatals.isFatal.assert().isEqualTo(fatal)
            (ledger.parked(SubscriptionId("shop", name), cart("x")) != null).assert().isTrue()
        }
    }

    private suspend fun reachedEnd(subscription: String): Boolean = setOf(0, 1).all { partition ->
        val end = appender.ends[partition] ?: 0L
        end == 0L || checkpoints.loadCheckpoint(testGroup("group"), subscription, partition)?.position == end
    }

    @Test
    fun `an attempt within its timeout succeeds`(): Unit = runBlocking {
        val handled = Handled()
        val quick = Subscription(
            "quick",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(timeout = 5.seconds),
        ) { entry -> handled.record(entry) }
        val runtime = runtime(listOf(quick))
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { handled.size == 1 }
        runtime.stop()
        (ledger.parked(SubscriptionId("shop", "quick"), cart("x")) != null).assert().isFalse()
    }

    @Test
    fun `the host's budget overrides the handler's setting by setting`() {
        val annotated = Subscription(
            "annotated",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(maxAttempts = 7, timeout = 2.seconds),
        ) {}
        val plain = Subscription("plain", SubscriptionFilter("shop")) {}
        val global = RetryPolicy(maxAttempts = 3, initialBackoff = 10.milliseconds, maxBackoff = 1.seconds)
        val options = SubscriptionOptions(
            retry = global,
            retries = mapOf(
                SubscriptionId("shop", "annotated") to HandlerRetry(timeout = 30.seconds, multiplier = 3.0),
                SubscriptionId("shop", "plain") to HandlerRetry(maxAttempts = 1),
            ),
        )

        options.retryOf(annotated).assert().isEqualTo(
            global.copyWith(maxAttempts = 7, multiplier = 3.0, timeout = 30.seconds),
        )
        options.retryOf(plain).assert().isEqualTo(global.copyWith(maxAttempts = 1))
        SubscriptionOptions(retry = global).retryOf(annotated).assert()
            .isEqualTo(global.copyWith(maxAttempts = 7, timeout = 2.seconds))
        SubscriptionOptions(retry = global).retryOf(plain).assert().isEqualTo(global)
        global.timeout.assert().isEqualTo(Duration.INFINITE)
    }

    @Test
    fun `a handler's failure should be parked as its own, not as the copy coroutines make across its timeout`(): Unit =
        runBlocking {
            // A failure thrown after the handler suspended: coroutines' stack-trace recovery, on with assertions as in
            // tests, copies it as it leaves the timeout's scope, the original its cause. One handler gives its own
            // timeout, the other has the runtime's default, which testOptions keeps.
            val names = listOf("bounded", "defaulted")
            val subscriptions = names.map { name ->
                val retry = HandlerRetry(maxAttempts = 1, timeout = if (name == "bounded") 5.seconds else null)
                Subscription(name, SubscriptionFilter("shop"), retry = retry) {
                    delay(1.milliseconds)
                    throw Refused("x is refused")
                }
            }
            val runtime = runtime(subscriptions)
            runtime.options.retry.timeout.assert().isEqualTo(5.minutes)
            appender.append("x")
            runtime.start(setOf(0, 1))
            eventually { names.all { ledger.parked(SubscriptionId("shop", it), cart("x")) != null } }
            runtime.stop()
            names.forEach { name ->
                ledger.parked(SubscriptionId("shop", name), cart("x"))!!.reason.assert().describedAs(name)
                    .isEqualTo(Refused::class.java.name)
            }
        }

    /** A handler's own failure, which coroutines can copy: it has a constructor of its message. */
    class Refused(message: String) : IllegalStateException(message)

    @Test
    fun `a stop should give up an attempt its watch timed out, not wait out the stop timeout`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val hung = Subscription(
            "hung",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(maxAttempts = 10, timeout = 300.milliseconds),
        ) {
            entered.complete(Unit)
            awaitCancellation()
        }
        val runtime = runtime(listOf(hung), testOptions(stopTimeout = 10.seconds))
        appender.append("x")
        runtime.start(setOf(0, 1))
        withTimeout(10.seconds) { entered.await() }
        // The stop forgets the lanes, then waits for the attempts running: the watch still times this one out, and
        // its retry is given up as the worker stops, so the stop ends long before its 10 seconds.
        val took = measureTime { runtime.stop() }
        took.assert().isLessThan(5.seconds)
    }

    /** A failure a handler wraps its cancellation in, which its budget takes for unrecoverable. */
    class Wrapped(cause: Throwable) : RuntimeException(cause)

    @Test
    fun `a handler that wraps the cancellation of its timeout should still time out, retried`(): Unit = runBlocking {
        val attempts = AtomicInteger()
        val wrapping = Subscription(
            "wrapping",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(
                maxAttempts = 2,
                timeout = 100.milliseconds,
                unrecoverable = listOf(Wrapped::class.java),
            ),
        ) {
            attempts.incrementAndGet()
            try {
                delay(1.minutes)
            } catch (cancelled: CancellationException) {
                throw Wrapped(cancelled)
            }
        }
        val runtime = runtime(listOf(wrapping))
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { ledger.parked(SubscriptionId("shop", "wrapping"), cart("x")) != null }
        runtime.stop()
        // A timeout, retried once, not the handler's Wrapped, which would have parked it after its first attempt. Exact:
        // the attempts run one after the other in the aggregate's lane, and the second one's failure parks it.
        attempts.get().assert().isEqualTo(2)
        ledger.parked(SubscriptionId("shop", "wrapping"), cart("x"))!!.reason.assert()
            .startsWith(HandlerTimeoutException::class.java.name)
    }

    @Test
    fun `a handler whose budgets give no timeout should have five minutes an attempt, unless one asks for none`() {
        val plain = Subscription("plain", SubscriptionFilter("shop")) {}
        val unbounded = Subscription(
            "unbounded",
            SubscriptionFilter("shop"),
            retry = HandlerRetry.of(timeout = "0"),
        ) {}
        val options = SubscriptionOptions()
        options.retry.timeout.assert().isEqualTo(5.minutes)
        options.retryOf(plain).timeout.assert().isEqualTo(5.minutes)
        options.retryOf(unbounded).timeout.assert().isEqualTo(Duration.INFINITE)
        val none = mapOf(SubscriptionId("shop", "plain") to HandlerRetry(timeout = Duration.INFINITE))
        SubscriptionOptions(retries = none).retryOf(plain).timeout.assert().isEqualTo(Duration.INFINITE)
        // A retry policy of its own, a read's or a timer's, applies no timeout: it keeps none.
        RetryPolicy().timeout.assert().isEqualTo(Duration.INFINITE)
        RetryPolicy.of().timeout.assert().isEqualTo(Duration.INFINITE)
        options.readRetry.timeout.assert().isEqualTo(Duration.INFINITE)
    }

    @Test
    fun `a longer initial backoff raises the maximum unless the budget gives one`() {
        val global = RetryPolicy(initialBackoff = 100.milliseconds, maxBackoff = 5.seconds)
        global.with(HandlerRetry(initialBackoff = 10.seconds)).maxBackoff.assert().isEqualTo(10.seconds)
        global.with(HandlerRetry(initialBackoff = 1.seconds)).maxBackoff.assert().isEqualTo(5.seconds)
        global.with(null).assert().isSameAs(global)
        global.with(HandlerRetry.NONE).assert().isSameAs(global)
    }

    @Test
    fun `a budget that does not add up fails the runtime's assembly`() {
        val subscription = Subscription(
            "broken",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(initialBackoff = 10.seconds, maxBackoff = 1.seconds),
        ) {}
        assertThrows<IllegalArgumentException> { runtime(listOf(subscription)) }
            .message.assert().contains("broken")
        assertThrows<IllegalArgumentException> { RetryPolicy(timeout = Duration.ZERO) }
    }

    private companion object {
        /** More busy rounds than the three attempts of the budget. */
        const val BUSY_ROUNDS = 6
    }
}
