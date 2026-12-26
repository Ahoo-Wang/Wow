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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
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
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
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
 * nothing. A handler's attempt past its timeout is its aggregate's own failure (#8467) and counts toward no pause,
 * while a store's own timeout still does. The clock stands still unless the test moves it, so the window counts every
 * failure and only the test's move runs a pause out.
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
        testGroup("group"),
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
                eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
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
            eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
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
            eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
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
            eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `three hung aggregates each time out and park, pausing nothing`(): Unit = runBlocking {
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
            // Each hangs in its own lane: its timeouts are its own, and count toward no pause.
            withTimeout(10.seconds) { together.await() }
            eventually { POISONED.all { ledger.parked(id, cart(it)) != null } }
            eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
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
                eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
            } finally {
                runtime.stop()
            }

            POISONED.forEach {
                ledger.parked(id, cart(it))!!.reason.assert().startsWith(StorageTimeoutException::class.java.name)
            }
            observer.events.assert().containsExactly("paused", "resumed")
        }

    @Test
    fun `a hung aggregate in a partition paused on an outage spends its budget, the pause held`(): Unit =
        runBlocking {
            val down = AtomicBoolean(true)
            val handled = Handled()
            val hung = AtomicInteger()
            val probes = AtomicInteger()
            val projection = Subscription(
                "projection",
                SubscriptionFilter("shop"),
                retry = HandlerRetry.of(timeout = "200ms"),
            ) { entry ->
                if (entry.ref.id == "h") {
                    hung.incrementAndGet()
                    awaitCancellation()
                }
                if (down.get()) {
                    probes.incrementAndGet()
                    throw StorageUnavailableException("The view store is unavailable; retry later.")
                }
                handled.record(entry)
            }
            val runtime = runtime(projection)
            listOf("a", "h").forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                withTimeout(10.seconds) { observer.paused.await() }
                // Its probes time out as its own failures: it spends its budget, while a's systemic ones hold the
                // pause. Its parking is written once the partition runs again: the ledger may be what is down.
                eventually { hung.get() == MAX_ATTEMPTS }
                val before = probes.get()
                eventually { probes.get() >= before + PROBES }
                // Exact: its budget spent, h waits to be parked and attempts no more.
                hung.get().assert().isEqualTo(MAX_ATTEMPTS)
                runtime.paused().assert().isNotEmpty()
                observer.events.assert().containsExactly("paused")
                down.set(false)
                eventually { ledger.parked(id, cart("h")) != null }
                eventually { handled.size == 1 }
                eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
            } finally {
                runtime.stop()
            }

            ledger.parked(id, cart("a")).assert().isNull()
            ledger.parked(id, cart("h"))!!.reason.assert().startsWith(HandlerTimeoutException::class.java.name)
            observer.events.assert().containsExactly("paused", "resumed")
        }

    @Test
    fun `a store back while a hung aggregate holds the probe resumes the partition once that attempt times out`(): Unit =
        runBlocking {
            val down = AtomicBoolean(true)
            val handled = Handled()
            val attempts = AtomicInteger()
            val holds = CompletableDeferred<Unit>()
            val projection = Subscription(
                "projection",
                SubscriptionFilter("shop"),
                retry = HandlerRetry.of(timeout = "500ms"),
            ) { entry ->
                if (entry.ref.id == "h") {
                    when (attempts.incrementAndGet()) {
                        // The partition's failure, once paused: its next attempt is a probe.
                        1 -> {
                            observer.paused.await()
                            error("h meets the outage too")
                        }

                        2 -> try {
                            holds.complete(Unit)
                            awaitCancellation()
                        } finally {
                            observer.events += "timed out"
                        }
                    }
                } else if (down.get()) {
                    throw StorageUnavailableException("The view store is unavailable; retry later.")
                }
                handled.record(entry)
            }
            val runtime = runtime(projection)
            listOf("a", "h").forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                withTimeout(10.seconds) { holds.await() }
                // The store is back while h holds the probe: a waits for its turn until h's attempt times out.
                down.set(false)
                eventually { handled.size == 2 }
            } finally {
                runtime.stop()
            }

            // Exact: no lane attempts while h holds the probe, so the resume, a's success, comes after h's timeout,
            // and the clock that stands still never runs the pause out.
            observer.events.assert().containsExactly("paused", "timed out", "resumed")
            listOf("a", "h").forEach { ledger.parked(id, cart(it)).assert().isNull() }
        }

    @Test
    fun `an aggregate that spends its attempts on its own timeouts in a paused partition parks once the bound passed`(): Unit =
        runBlocking {
            val attempts = AtomicInteger()
            val spent = CompletableDeferred<Unit>()
            observer.ended = { _, failed -> if (failed) spent.complete(Unit) }
            val projection = Subscription(
                "projection",
                SubscriptionFilter("shop"),
                retry = HandlerRetry.of(timeout = "200ms"),
            ) {
                if (attempts.incrementAndGet() == 1) {
                    throw StorageUnavailableException("The view store is unavailable; retry later.")
                }
                awaitCancellation()
            }
            val runtime = runtime(projection)
            appender.append("h")
            runtime.start(setOf(0))
            try {
                // No attempt is left that could end the pause (#10762): h waits for the partition to run, to be parked.
                withTimeout(10.seconds) { spent.await() }
                runtime.paused().assert().isNotEmpty()
                ledger.parked(id, cart("h")).assert().isNull()
                clock.advance(PAST_THE_BOUND)
                eventually { ledger.parked(id, cart("h")) != null }
                eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
                // Asked before the stop: a stopped runtime names no pause.
                runtime.paused().assert().isEmpty()
            } finally {
                runtime.stop()
            }

            ledger.parked(id, cart("h"))!!.reason.assert().startsWith(HandlerTimeoutException::class.java.name)
            // Exact: the systemic failure spent nothing, each timeout one of h's attempts, and its first parked retry
            // is due 3 minutes after it failed, past the 2 the clock moved.
            attempts.get().assert().isEqualTo(1 + MAX_ATTEMPTS)
            observer.events.assert().containsExactly("paused", "resumed")
        }

    @Test
    fun `a window full of aggregates out of attempts in a paused partition parks each once the bound passed`(): Unit =
        runBlocking {
            val handled = Handled()
            val attempts = AtomicInteger()
            val spent = ConcurrentHashMap.newKeySet<String>()
            observer.ended = { stream, failed -> if (failed) spent.add(stream.ref.id) }
            val projection = Subscription(
                "projection",
                SubscriptionFilter("shop"),
                retry = HandlerRetry.of(timeout = "200ms"),
            ) { entry ->
                val ref = entry.ref.id
                if (ref in POISONED) {
                    attempts.incrementAndGet()
                    if (ref == "a" && tried.add(ref)) {
                        throw StorageUnavailableException("The view store is unavailable; retry later.")
                    }
                    awaitCancellation()
                }
                handled.record(entry)
            }
            // The window holds a, b and c: d, which would end the pause, is taken only once a's slot pops.
            val runtime = runtime(projection, options.copyWith(maxInFlight = POISONED.size))
            (POISONED + "d").forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                // Their attempts take turns at the paused partition's one probe: about 7 turns of up to 300 ms.
                eventually(20.seconds) { spent.containsAll(POISONED) }
                runtime.paused().assert().isNotEmpty()
                handled.size.assert().isZero()
                POISONED.forEach { ledger.parked(id, cart(it)).assert().isNull() }
                clock.advance(PAST_THE_BOUND)
                eventually { POISONED.all { ledger.parked(id, cart(it)) != null } }
                eventually { handled.size == 1 }
                eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
                runtime.paused().assert().isEmpty()
            } finally {
                runtime.stop()
            }

            POISONED.forEach {
                ledger.parked(id, cart(it))!!.reason.assert().startsWith(HandlerTimeoutException::class.java.name)
            }
            handled.entries.map { it.first }.assert().containsExactly("d")
            // Exact: a's systemic failure spent nothing, and every other attempt was its aggregate's own.
            attempts.get().assert().isEqualTo(1 + POISONED.size * MAX_ATTEMPTS)
            // One of the three waits ends the pause, and tells it once.
            observer.events.assert().containsExactly("paused", "resumed")
        }

    @Test
    fun `an operator's retry that spends its attempts in a paused partition answers once the bound passed`(): Unit =
        runBlocking {
            val attempts = AtomicInteger()
            val spent = CompletableDeferred<Unit>()
            observer.ended = { _, failed -> if (failed) spent.complete(Unit) }
            val projection = Subscription(
                "projection",
                SubscriptionFilter("shop"),
                retry = HandlerRetry.of(timeout = "200ms"),
            ) {
                if (attempts.incrementAndGet() == 1) {
                    throw StorageUnavailableException("The view store is unavailable; retry later.")
                }
                awaitCancellation()
            }
            val runtime = runtime(projection)
            appender.append("p")
            // Failed a second ago: its automatic retry is due after 3 minutes, past the 2 the clock moves.
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(id, cart("p"), 0, 1, "p was broken", clock.millis() - 1_000))
            runtime.start(setOf(0))
            try {
                // The partition is read past p's entry, which its parking holds back: a retry may start.
                eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
                attempts.get().assert().isZero()
                val retrying = async { runtime.retry("projection", cart("p")) }
                withTimeout(10.seconds) { spent.await() }
                runtime.paused().assert().isNotEmpty()
                retrying.isCompleted.assert().isFalse()
                clock.advance(PAST_THE_BOUND)
                withTimeout(10.seconds) { retrying.await() }.assert().isEqualTo(RetryOutcome.PARKED)
                runtime.paused().assert().isEmpty()
            } finally {
                runtime.stop()
            }

            ledger.parked(id, cart("p"))!!.reason.assert().startsWith(HandlerTimeoutException::class.java.name)
            attempts.get().assert().isEqualTo(1 + MAX_ATTEMPTS)
            observer.events.assert().containsExactly("paused", "resumed")
        }

    @Test
    fun `a hung aggregate waiting to be parked never ends the pause of an outage another still meets`(): Unit =
        runBlocking {
            val down = AtomicBoolean(true)
            val handled = Handled()
            val hung = AtomicInteger()
            val probes = AtomicInteger()
            val spent = CompletableDeferred<Unit>()
            observer.ended = { stream, failed -> if (failed && stream.ref.id == "h") spent.complete(Unit) }
            val projection = Subscription(
                "projection",
                SubscriptionFilter("shop"),
                // Well above what a's probe takes, so that a's failures stay systemic on a loaded machine.
                retry = HandlerRetry.of(timeout = "500ms"),
            ) { entry ->
                if (entry.ref.id == "h") {
                    hung.incrementAndGet()
                    awaitCancellation()
                }
                if (down.get()) {
                    if (spent.isCompleted) {
                        // As a broker's send that fails only after minutes: the bound passes while this probe runs,
                        // and h's wait asks for it several times before the probe fails.
                        clock.advance(PAST_THE_BOUND)
                        delay(RECHECKED)
                        probes.incrementAndGet()
                    }
                    throw StorageUnavailableException("The view store is unavailable; retry later.")
                }
                handled.record(entry)
            }
            val runtime = runtime(projection)
            listOf("a", "h").forEach { appender.append(it) }
            runtime.start(setOf(0))
            try {
                withTimeout(10.seconds) { spent.await() }
                // One more than PROBES: a's next attempt starts only once its failure before was taken.
                eventually { probes.get() > PROBES }
                runtime.paused().assert().isNotEmpty()
                observer.events.assert().containsExactly("paused")
                ledger.parked(id, cart("h")).assert().isNull()
                // Exact: its budget spent, h waits to be parked and attempts no more.
                hung.get().assert().isEqualTo(MAX_ATTEMPTS)
                down.set(false)
                eventually { ledger.parked(id, cart("h")) != null }
                eventually { handled.size == 1 }
                eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
            } finally {
                runtime.stop()
            }

            ledger.parked(id, cart("a")).assert().isNull()
            ledger.parked(id, cart("h"))!!.reason.assert().startsWith(HandlerTimeoutException::class.java.name)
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
            group: CheckpointGroup,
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

        /** Several times the longest probe backoff here, 10 ms: a wait asks for the bound at least that often. */
        val RECHECKED = 50.milliseconds
        val POISONED = listOf("a", "b", "c")

        /** Past the default [SystemicFailureOptions.maxInferredPause]. */
        val PAST_THE_BOUND = 2.minutes
    }
}
