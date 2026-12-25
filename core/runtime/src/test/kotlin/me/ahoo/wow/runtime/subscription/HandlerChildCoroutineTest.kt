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
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.health.NodeFatal
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A coroutine a handler launches on its own context (`CoroutineScope(currentCoroutineContext()).launch`) is part of its
 * attempt (#10761): one that fails ends the attempt, never the lane's worker, so the entry is retried and parked as
 * after any failure and the aggregate does not stand still; and the attempt ends once it ended.
 */
class HandlerChildCoroutineTest {
    /** How the attempts run: within the default timeout, with none, and with none in an observer's context. */
    enum class Attempts(val timeout: Duration?, val observer: Observer) {
        WITHIN_THE_DEFAULT_TIMEOUT(null, Observer.NONE),
        WITH_NO_TIMEOUT(Duration.INFINITE, Observer.NONE),
        WITH_NO_TIMEOUT_OBSERVED(Duration.INFINITE, ContextObserver),
    }

    /** Observes each handling in a context of its own, as a tracing observer does. */
    private object ContextObserver : Observer {
        override fun handling(
            group: CheckpointGroup,
            subscription: String,
            context: String,
            stream: EventStreamRecord,
            trace: Map<String, String>,
            topic: String?,
        ): Observation = object : Observation {
            override val context: CoroutineContext = CoroutineName("handling")
        }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val checkpoints = RecordingCheckpoints()
    private val ledger = InMemoryFailureLedger()
    private val fatals = NodeFatals("node-1")
    private val id = SubscriptionId("shop", NAME)

    /** How often x's handler was called. */
    private val attempts = AtomicInteger()

    /** What the handler returned from normally, x's included: whether that attempt succeeded is not known by then. */
    private val returned = Handled()

    private var started: SubscriptionRuntime? = null

    @AfterEach
    fun stop(): Unit = runBlocking { started?.stop() }

    /** A runtime whose handler runs [onX] for x, and does nothing for any other aggregate. */
    private fun runtime(
        how: Attempts = Attempts.WITHIN_THE_DEFAULT_TIMEOUT,
        retry: HandlerRetry = HandlerRetry(maxAttempts = 2, timeout = how.timeout),
        onX: suspend () -> Unit,
    ): SubscriptionRuntime {
        val subscription = Subscription(NAME, SubscriptionFilter("shop"), retry = retry) { entry ->
            if (entry.ref.id == "x") {
                attempts.incrementAndGet()
                onX()
            }
            returned.record(entry)
        }
        return SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(subscription),
            testOptions(stopTimeout = 200.milliseconds),
            observer = how.observer,
            fatals = fatals,
        ).also { started = it }
    }

    /** Launches [work] on the handler's own context, outside any scope of the handler's making. */
    private suspend fun child(work: suspend CoroutineScope.() -> Unit): Job =
        CoroutineScope(currentCoroutineContext()).launch(block = work)

    private suspend fun parked(): Boolean = ledger.parked(id, cart("x")) != null

    private suspend fun reason(): String = ledger.parked(id, cart("x"))!!.reason

    private suspend fun checkpoint(): Long = checkpoints.loadCheckpoint(testGroup("group"), NAME, 0)?.position ?: 0L

    /** The lanes go on: x's later entry waits behind its park, y is handled, and the checkpoint passes them all. */
    private suspend fun lanesGoOn() {
        appender.append("x")
        val last = appender.append("y")
        eventually(WITHIN) { checkpoint() == last }
        returned.versionsOf("y").assert().contains(1)
        fatals.endedLoop.assert().isNull()
        fatals.isFatal.assert().isFalse()
    }

    @ParameterizedTest
    @EnumSource(Attempts::class)
    fun `row 1 - a child's failure the handler joined should be retried, then park its aggregate alone`(
        how: Attempts,
    ): Unit = runBlocking {
        val runtime = runtime(how) { child { error("child") }.join() }
        runtime.start(setOf(0))
        appender.append("x")

        eventually(WITHIN) { parked() }
        // Exact: the attempts run one after the other in x's lane, and the budget's last one parks it.
        attempts.get().assert().isEqualTo(2)
        // The child's own failure, neither a cancellation nor a timeout.
        reason().assert().isEqualTo("java.lang.IllegalStateException")
        lanesGoOn()
        attempts.get().assert().isEqualTo(2)
    }

    @ParameterizedTest
    @EnumSource(Attempts::class)
    fun `row 2 - a child that fails once the handler returned should fail its own attempt, and no other`(
        how: Attempts,
    ): Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        val runtime = runtime(how) {
            child {
                release.await()
                error("late child")
            }
        }
        runtime.start(setOf(0))
        appender.append("x")
        eventually(WITHIN) { returned.versionsOf("x").isNotEmpty() }
        appender.append("y")
        eventually(WITHIN) { returned.versionsOf("y").isNotEmpty() }
        // Only now, with x's handler returned and y's attempt over, does x's child fail.
        release.complete(Unit)

        eventually(WITHIN) { parked() }
        attempts.get().assert().isEqualTo(2)
        reason().assert().isEqualTo("java.lang.IllegalStateException")
        lanesGoOn()
        // Exact: y's attempts met no failure, so each of its entries was handed over once.
        returned.versionsOf("y").assert().containsExactly(1, 2)
    }

    @ParameterizedTest
    @EnumSource(Attempts::class)
    fun `row 3 - a child's fatal error should stop its lane as the node's, neither retried nor parked`(
        how: Attempts,
    ): Unit = runBlocking {
        val runtime = runtime(how) { child { throw OutOfMemoryError("not really") }.join() }
        runtime.start(setOf(0))
        val first = appender.append("x")
        appender.append("y")

        eventually(WITHIN) { fatals.isFatal && returned.versionsOf("y").isNotEmpty() }
        runtime.stop()
        started = null
        // Recorded by its lane, which names the subscription and the partition, as a handler's own fatal error is.
        fatals.first.assert().isEqualTo(
            NodeFatal(
                Component.SUBSCRIPTION,
                "group/$NAME",
                0,
                OutOfMemoryError::class.java.name,
                fatals.first!!.at,
            ),
        )
        attempts.get().assert().isEqualTo(1)
        parked().assert().isFalse()
        checkpoint().assert().isLessThan(first)
    }

    @ParameterizedTest
    @EnumSource(Attempts::class)
    fun `row 4 - a child's failure inside the handler's own coroutineScope should park as it always did`(
        how: Attempts,
    ): Unit = runBlocking {
        val runtime = runtime(how) { coroutineScope { launch { error("child") } } }
        runtime.start(setOf(0))
        appender.append("x")

        eventually(WITHIN) { parked() }
        attempts.get().assert().isEqualTo(2)
        // Its class, then maybe a cause: the handler's own scope threw the copy coroutines' stack-trace recovery makes.
        reason().assert().startsWith("java.lang.IllegalStateException")
        lanesGoOn()
    }

    @ParameterizedTest
    @EnumSource(Attempts::class)
    fun `a fatal error suppressed inside a handler's nested coroutineScope should stop the lane as fatal (#11166)`(
        how: Attempts,
    ): Unit =
        runBlocking {
            val runtime = runtime(how) {
                coroutineScope {
                    val armed = CompletableDeferred<Unit>()
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            armed.complete(Unit)
                            awaitCancellation()
                        } catch (_: CancellationException) {
                            throw OutOfMemoryError("nested handler oom")
                        }
                    }
                    launch {
                        armed.await()
                        throw Refused("first child failed")
                    }
                }
            }
            runtime.start(setOf(0))
            val first = appender.append("x")
            appender.append("y")

            eventually(WITHIN) { fatals.isFatal && returned.versionsOf("y").isNotEmpty() }
            runtime.stop()
            started = null
            fatals.first.assert().isEqualTo(
                NodeFatal(
                    Component.SUBSCRIPTION,
                    "group/$NAME",
                    0,
                    OutOfMemoryError::class.java.name,
                    fatals.first!!.at,
                ),
            )
            attempts.get().assert().isEqualTo(1)
            parked().assert().isFalse()
            checkpoint().assert().isLessThan(first)
        }

    /** A failure the handler's budget takes for unrecoverable. */
    class Refused(message: String) : IllegalStateException(message)

    @Test
    fun `row 5 - a child's failure should be classified as its own, an unrecoverable one parking at once`(): Unit =
        runBlocking {
            val retry = HandlerRetry(maxAttempts = 3, unrecoverable = listOf(Refused::class.java))
            val runtime = runtime(retry = retry) { child { throw Refused("x is refused") }.join() }
            runtime.start(setOf(0))
            appender.append("x")

            eventually(WITHIN) { parked() }
            // A timeout, or a cancellation, would have been retried.
            attempts.get().assert().isEqualTo(1)
            reason().assert().isEqualTo(Refused::class.java.name)
            lanesGoOn()
        }

    @Test
    fun `row 6 - a child that never ends should time its attempt out, though the handler returned`(): Unit =
        runBlocking {
            val retry = HandlerRetry(maxAttempts = 2, timeout = 50.milliseconds)
            val runtime = runtime(retry = retry) { child { awaitCancellation() } }
            runtime.start(setOf(0))
            appender.append("x")

            eventually(WITHIN) { parked() }
            attempts.get().assert().isEqualTo(2)
            reason().assert().isEqualTo("${HandlerTimeoutException::class.java.name}: timed out after 50 ms")
            lanesGoOn()
        }

    @Test
    fun `row 7 - an operator's retry whose child fails should answer as parked, and resolve once mended`(): Unit =
        runBlocking {
            val handling = AtomicInteger(BROKEN)
            val runtime = runtime(retry = HandlerRetry(maxAttempts = 1)) {
                when (handling.get()) {
                    BROKEN -> error("x is broken")
                    CHILD_BROKEN -> child { error("x's child is broken") }.join()
                }
            }
            runtime.start(setOf(0))
            appender.append("x")
            eventually(WITHIN) { parked() }

            handling.set(CHILD_BROKEN)
            withTimeout(WITHIN) { runtime.retry(NAME, cart("x")) }.assert().isEqualTo(RetryOutcome.PARKED)
            parked().assert().isTrue()

            handling.set(MENDED)
            withTimeout(WITHIN) { runtime.retry(NAME, cart("x")) }.assert().isEqualTo(RetryOutcome.RESOLVED)
            parked().assert().isFalse()
            returned.versionsOf("x").assert().containsExactly(1)
            fatals.endedLoop.assert().isNull()
        }

    @Test
    fun `row 8 - a stop while a child runs should leave the entry to the next owner, neither retried nor parked`():
        Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val runtime = runtime {
            child {
                entered.complete(Unit)
                awaitCancellation()
            }.join()
        }
        runtime.start(setOf(0))
        val first = appender.append("x")
        withTimeout(WITHIN) { entered.await() }

        withTimeout(WITHIN) { runtime.stop() }
        started = null
        attempts.get().assert().isEqualTo(1)
        parked().assert().isFalse()
        checkpoint().assert().isLessThan(first)
        fatals.endedLoop.assert().isNull()
        fatals.isFatal.assert().isFalse()
    }

    private companion object {
        const val NAME = "children"

        /** How long a row waits in real time for what nothing holds back any more. */
        val WITHIN = 5.seconds

        /** What x's handler does in row 7: fails itself, fails in a child, or neither. */
        const val BROKEN = 0
        const val CHILD_BROKEN = 1
        const val MENDED = 2
    }
}
