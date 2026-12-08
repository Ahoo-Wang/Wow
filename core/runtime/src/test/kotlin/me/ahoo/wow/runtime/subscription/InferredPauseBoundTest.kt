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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A pause taken because [SystemicFailureOptions.failingAggregates] aggregates failed recoverably is bounded (#8424): a
 * handler defect several aggregates meet parks each of them once [SystemicFailureOptions.maxInferredPause] passed with
 * no success, and the watermark moves, while an outage classified systemic still pauses without a bound and parks
 * nothing. A handler's attempt past its timeout is its aggregate's own failure (#8467) and counts toward no pause, while
 * a store's own timeout still does. The clock stands still unless the test moves it, so the window counts every failure and only the test's
 * move runs a pause out.
 */
class InferredPauseBoundTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val checkpoints = RecordingCheckpoints()
    private val clock = TestClock()
    private val observer = RecordingObserver()
    private val id = SubscriptionId("shop", "projection")
    private val options = testOptions(maxAttempts = MAX_ATTEMPTS).copyWith(
        systemic = SystemicFailureOptions(initialBackoff = 2.milliseconds, maxBackoff = 10.milliseconds),
    )

    private fun runtime(subscription: Subscription, options: SubscriptionOptions = this.options) = SubscriptionRuntime(
        "group",
        log,
        checkpoints,
        ledger,
        listOf(subscription),
        options,
        clock,
        observer = observer,
    )

    /**
     * A handler that fails for good on [poisoned]: each one's first attempt once [first] completes, every later one
     * only once the partition paused, so no aggregate spends a second attempt before the third first failure pauses it.
     */
    private fun poisoning(poisoned: Collection<String>, handled: Handled, first: CompletableDeferred<Unit>? = null) =
        Subscription("projection", SubscriptionFilter("shop")) { entry ->
            val ref = entry.ref.id
            if (ref in poisoned) {
                if (tried.add(ref)) first?.await() else observer.paused.await()
                error("$ref holds a shape the handler cannot read")
            }
            handled.record(entry)
        }

    private val tried = ConcurrentHashMap.newKeySet<String>()

    @Test
    fun `a handler failing for good on three aggregates behind a full window parks each and moves the watermark`(): Unit =
        runBlocking {
            val handled = Handled()
            // The window holds a, b, c and h1: once h1 is handled, nothing else is taken until a's slot pops.
            val window = CompletableDeferred<Unit>()
            observer.ended = { stream, failed -> if (stream.ref.id == "h1" && !failed) window.complete(Unit) }
            val runtime = runtime(poisoning(POISONED, handled, window), options.copyWith(maxInFlight = 4))
            (POISONED + listOf("h1", "h2", "h3", "h4")).forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                withTimeout(10.seconds) { observer.paused.await() }
                runtime.paused().single().reason.assert().startsWith("3 aggregates failed within 10s")
                clock.advance(PAST_THE_BOUND)
                eventually { POISONED.all { ledger.parked(id, cart(it)) != null } }
                eventually { checkpoints.load("group", "projection", 0) == appender.ends[0] }
            } finally {
                runtime.stop()
            }

            POISONED.forEach {
                ledger.parked(id, cart(it))!!.reason.assert().isEqualTo("java.lang.IllegalStateException")
            }
            handled.entries.map { it.first }.assert().containsExactlyInAnyOrder("h1", "h2", "h3", "h4")
            observer.events.assert().containsExactly("paused", "resumed")
        }

    @Test
    fun `a handler failing for good on three aggregates of a quiet partition parks each`(): Unit = runBlocking {
        val handled = Handled()
        val runtime = runtime(poisoning(POISONED, handled))
        POISONED.forEach { appender.append(it) }
        runtime.start(setOf(0))
        try {
            withTimeout(10.seconds) { observer.paused.await() }
            clock.advance(PAST_THE_BOUND)
            eventually { POISONED.all { ledger.parked(id, cart(it)) != null } }
            eventually { checkpoints.load("group", "projection", 0) == appender.ends[0] }
            // The partition runs: the next entry is handled at once.
            appender.append("h")
            eventually { handled.size == 1 }
        } finally {
            runtime.stop()
        }

        runtime.paused().assert().isEmpty()
        observer.events.assert().containsExactly("paused", "resumed")
    }

    @Test
    fun `a systemic outage past the bound stays paused, parks nothing and resumes once it ends`(): Unit = runBlocking {
        val down = AtomicBoolean(true)
        val attempts = AtomicInteger()
        val handled = Handled()
        val projection = Subscription("projection", SubscriptionFilter("shop")) { entry ->
            attempts.incrementAndGet()
            if (down.get()) {
                throw StorageUnavailableException("The view store is unavailable; retry later.")
            }
            handled.record(entry)
        }
        val runtime = runtime(projection)
        POISONED.forEach { appender.append(it) }
        runtime.start(setOf(0))
        try {
            withTimeout(10.seconds) { observer.paused.await() }
            stillPausedPastTheBound(runtime, attempts)
            down.set(false)
            eventually { handled.size == POISONED.size }
            eventually { checkpoints.load("group", "projection", 0) == appender.ends[0] }
        } finally {
            runtime.stop()
        }

        POISONED.forEach { ledger.parked(id, cart(it)).assert().isNull() }
        observer.events.assert().containsExactly("paused", "resumed")
    }

    @Test
    fun `a pause on failing aggregates whose probes then fail systemic stays paused while they do`(): Unit =
        runBlocking {
            val down = AtomicBoolean(true)
            val attempts = AtomicInteger()
            val handled = Handled()
            val projection = Subscription("projection", SubscriptionFilter("shop")) { entry ->
                val ref = entry.ref.id
                if (down.get()) {
                    if (tried.add(ref)) error("$ref: the carrier answers 503")
                    observer.paused.await()
                    attempts.incrementAndGet()
                    throw StorageUnavailableException("The carrier is unreachable.")
                }
                handled.record(entry)
            }
            val runtime = runtime(projection)
            POISONED.forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                withTimeout(10.seconds) { observer.paused.await() }
                runtime.paused().single().reason.assert().startsWith("3 aggregates failed within 10s")
                stillPausedPastTheBound(runtime, attempts)
                down.set(false)
                eventually { handled.size == POISONED.size }
            } finally {
                runtime.stop()
            }

            POISONED.forEach { ledger.parked(id, cart(it)).assert().isNull() }
            observer.events.assert().containsExactly("paused", "resumed")
        }

    @Test
    fun `a systemic blip during a pause defers its bound, then each poisoned aggregate parks`(): Unit = runBlocking {
        val blipped = CompletableDeferred<Unit>()
        val projection = Subscription("projection", SubscriptionFilter("shop")) { entry ->
            val ref = entry.ref.id
            if (tried.add(ref)) error("$ref holds a shape the handler cannot read")
            observer.paused.await()
            if (blipped.complete(Unit)) {
                throw StorageUnavailableException("The view store blinked.")
            }
            error("$ref holds a shape the handler cannot read")
        }
        val runtime = runtime(projection)
        POISONED.forEach { appender.append(it) }
        runtime.start(setOf(0))
        try {
            withTimeout(10.seconds) { blipped.await() }
            // Each step moves the clock past the bound: whenever the blip is taken, a later failure runs it out.
            eventually {
                clock.advance(PAST_THE_BOUND)
                POISONED.all { ledger.parked(id, cart(it)) != null }
            }
            eventually { checkpoints.load("group", "projection", 0) == appender.ends[0] }
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `three hung aggregates each time out and park, in parallel and pausing nothing`(): Unit = runBlocking {
        val handled = Handled()
        val attempts = AtomicInteger()
        val together = CompletableDeferred<Unit>()
        val hanging = Subscription(
            "projection",
            SubscriptionFilter("shop"),
            retry = HandlerRetry.of(timeout = "200ms"),
        ) { entry ->
            val ref = entry.ref.id
            if (ref in POISONED) {
                attempts.incrementAndGet()
                if (tried.add(ref) && tried.containsAll(POISONED)) together.complete(Unit)
                awaitCancellation()
            }
            handled.record(entry)
        }
        val runtime = runtime(hanging)
        (POISONED + listOf("h1", "h2")).forEach { appender.append(it) }
        runtime.start(setOf(0))
        try {
            // Each hangs in its own lane, the healthy entries handled beside them: their timeouts are theirs alone.
            withTimeout(10.seconds) { together.await() }
            eventually { POISONED.all { ledger.parked(id, cart(it)) != null } }
            eventually { checkpoints.load("group", "projection", 0) == appender.ends[0] }
        } finally {
            runtime.stop()
        }

        POISONED.forEach {
            ledger.parked(id, cart(it))!!.reason.assert().startsWith(HandlerTimeoutException::class.java.name)
        }
        // Exact: with no pause every attempt is charged to its aggregate, which parks once its budget is spent, and
        // its first parked retry is due minutes later on the clock that stands still.
        attempts.get().assert().isEqualTo(POISONED.size * MAX_ATTEMPTS)
        handled.entries.map { it.first }.assert().containsExactlyInAnyOrder("h1", "h2")
        runtime.paused().assert().isEmpty()
        observer.events.assert().isEmpty()
    }

    @Test
    fun `a store timing out for every aggregate still pauses on the count, and parks each once the pause runs out`(): Unit =
        runBlocking {
            val projection = Subscription("projection", SubscriptionFilter("shop")) { entry ->
                // Each aggregate's first attempt at once, every later one only once the partition paused.
                if (!tried.add(entry.ref.id)) observer.paused.await()
                throw StorageTimeoutException(java.time.Duration.ofSeconds(30))
            }
            val runtime = runtime(projection)
            POISONED.forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                withTimeout(10.seconds) { observer.paused.await() }
                runtime.paused().single().reason.assert().startsWith("3 aggregates failed within 10s")
                clock.advance(PAST_THE_BOUND)
                eventually { POISONED.all { ledger.parked(id, cart(it)) != null } }
                eventually { checkpoints.load("group", "projection", 0) == appender.ends[0] }
            } finally {
                runtime.stop()
            }

            POISONED.forEach {
                ledger.parked(id, cart(it))!!.reason.assert().startsWith(StorageTimeoutException::class.java.name)
            }
            observer.events.assert().containsExactly("paused", "resumed")
        }

    /**
     * Moves the clock past the bound and waits for three more attempts: a pause the bound wrongly ran out would have
     * resumed at the first failure past it. What decides it for certain is each test's last check of the events, by
     * when that failure has surely been taken; this check, taken now, almost always sees it already, as the next probe
     * starts only after the probe backoff, though its gate is passed before the previous one's failure is taken.
     */
    private suspend fun stillPausedPastTheBound(runtime: SubscriptionRuntime, attempts: AtomicInteger) {
        clock.advance(PAST_THE_BOUND)
        val before = attempts.get()
        eventually { attempts.get() >= before + PROBES }
        runtime.paused().assert().isNotEmpty()
        observer.events.assert().containsExactly("paused")
        POISONED.forEach { ledger.parked(id, cart(it)).assert().isNull() }
    }

    /** Hears the pauses and resumes, and the end of each handling. */
    private class RecordingObserver : Observer {
        val events = CopyOnWriteArrayList<String>()
        val paused = CompletableDeferred<Unit>()

        /** Told of each handling's end, after the worker took its success or failure, with whether it failed. */
        @Volatile
        var ended: (EventStreamRecord, Boolean) -> Unit = { _, _ -> }

        override fun observed(event: ObservedEvent) {
            when (event) {
                is ObservedEvent.PartitionPaused -> {
                    events += "paused"
                    paused.complete(Unit)
                }

                is ObservedEvent.PartitionResumed -> events += "resumed"
                else -> Unit
            }
        }

        override fun handling(
            group: String,
            subscription: String,
            context: String,
            stream: EventStreamRecord,
            trace: Map<String, String>,
            topic: String?,
        ): Observation = object : Observation {
            private var failed = false

            override fun failed(error: Throwable) {
                failed = true
            }

            override fun end() = ended(stream, failed)
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 3

        /** Probes seen failing after the clock moved past the bound. */
        const val PROBES = 3
        val POISONED = listOf("a", "b", "c")

        /** Past the default [SystemicFailureOptions.maxInferredPause]. */
        val PAST_THE_BOUND = 2.minutes
    }
}
