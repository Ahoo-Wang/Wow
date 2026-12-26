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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * When the one retry a parked entry has is counted (#10767): as its handler starts, the partition's pause and throttle
 * passed. A stop before that spends nothing, and a count that got no answer strands nothing.
 */
class ParkedRetryCountTest {
    /** One partition, so what `y` does to it, `x`'s retry meets. */
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val clock = TestClock()
    private val notices = CopyOnWriteArrayList<ParkedNotice>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** The attempts at x's version 2, and how many of them fail before one succeeds. */
    private val attempts = AtomicInteger()
    private val failures = AtomicInteger(1)

    /** What the handler does with an entry of `y`. */
    @Volatile
    private var onY: suspend () -> Unit = {}

    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        if (entry.ref.id == "y") onY()
        if (entry.ref.id == "x" && entry.version == 2 && attempts.incrementAndGet() <= failures.get()) {
            error("x-2 fails")
        }
    }

    /** The reads of the due entries the scans made. */
    private val scans = AtomicInteger()

    /** How often x's version 2 was handed over to be handled, with the pause and the throttle still to pass. */
    private val handedOver = AtomicInteger()

    /** How the handlings of x's version 2 ended, where they named an outcome. */
    private val outcomes = CopyOnWriteArrayList<ObservedOutcome>()
    private val observer = object : Observer {
        override fun handling(
            group: CheckpointGroup,
            subscription: String,
            context: String,
            stream: EventStreamRecord,
            trace: Map<String, String>,
            topic: String?,
        ): Observation {
            if (stream.ref.id != "x" || stream.version != 2) return Observation.NONE
            handedOver.incrementAndGet()
            return object : Observation {
                override fun outcome(outcome: ObservedOutcome) {
                    outcomes += outcome
                }

                override fun failed(error: Throwable) {
                    outcomes += ObservedOutcome.ERROR
                }
            }
        }
    }

    private fun runtime(
        ledger: FailureLedger = this.ledger,
        log: EventLog = this.log,
        maxInFlight: Int = 8,
        backpressure: BackpressureOptions = BackpressureOptions(),
    ) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        scanned(ledger),
        listOf(subscription),
        testOptions(maxInFlight = maxInFlight, maxAttempts = 1, stopTimeout = 200.milliseconds).copyWith(
            parked = ParkedRetryOptions(SPEC, scanInterval = 5.milliseconds),
            // No probe ends a pause here.
            systemic = SystemicFailureOptions(initialBackoff = 1.hours, maxBackoff = 1.hours),
            backpressure = backpressure,
        ),
        clock,
        notifier = ParkedNotifier { notices += it },
        observer = observer,
    ).also { started += it }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    /** [ledger], its reads of the due entries counted in [scans]. */
    private fun scanned(ledger: FailureLedger): FailureLedger = object : FailureLedger by ledger {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> = ledger.due(subscription, partitions, now, after, limit).also {
            scans.incrementAndGet()
        }
    }

    /** [log], whose reads of an aggregate's entries, a retry's, [beforeRead] comes before. */
    private inner class ReadLog(private val beforeRead: suspend () -> Unit) : EventLog by log {
        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            log.readEntries(ref, fromVersion, toVersion).onStart { beforeRead() }
    }

    /** [ledger], whose first [times] counts of a retry throw: once stored when they [land], else nothing stored. */
    private inner class UnansweredCounts(
        private val times: Int,
        private val land: Boolean,
    ) : FailureLedger by ledger {
        val asked = AtomicInteger()

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            val counts = before != null && after != null && after.retries > before.retries
            if (!counts || asked.incrementAndGet() > times) return ledger.replace(before, after)
            if (land) ledger.replace(before, after).assert().isTrue()
            throw StorageUnavailableException("The count got no answer.")
        }
    }

    private suspend fun parked(): ParkedAggregate? = ledger.parked(ID, cart("x"))

    /** x1 x2: x parks at version 2 after its one in-process attempt, and its retry is scheduled. */
    private suspend fun parkX(runtime: SubscriptionRuntime) {
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { parked()?.nextAttemptAt != null && notices.size == 1 }
    }

    /** Waits three more scans: a retry one of them starts runs in its own coroutine, maybe after the next one began. */
    private suspend fun threeScans() {
        val from = scans.get()
        eventually { scans.get() >= from + 3 }
    }

    /** x's retry is leased from now on and spent none: it is due again when the lease ends. */
    private suspend fun leasedAndUnspent() {
        val leased = parked()!!
        leased.retries.assert().isEqualTo(0)
        leased.lastRetryAt.assert().isNull()
        leased.nextAttemptAt.assert().isEqualTo(clock.millis() + SPEC.claimTtl.inWholeMilliseconds)
        attempts.get().assert().isEqualTo(1)
    }

    private fun told(vararg kinds: ParkedNotice.Kind) {
        notices.filter { it.entry.ref == cart("x") }.map { it.kind }.assert().containsExactly(*kinds)
    }

    /** Stops [first], whose retry of x waits: it spent none, so the next owner runs it once the lease has ended. */
    private suspend fun stopSpendsNone(first: SubscriptionRuntime) {
        first.stop()
        leasedAndUnspent()
        told(ParkedNotice.Kind.PARKED)

        onY = {}
        val next = runtime()
        next.start(setOf(0))
        threeScans()
        attempts.get().assert().isEqualTo(1)
        clock.advance(SPEC.claimTtl)
        eventually { parked() == null }
        attempts.get().assert().isEqualTo(2)
        told(ParkedNotice.Kind.PARKED)
    }

    /**
     * Parks x and leases its retry, whose read of its entries is held until `y` paused the partition; the read then
     * goes on after [read].
     */
    private suspend fun retryOnPausedPartition(read: suspend () -> Unit = {}): SubscriptionRuntime {
        val reading = CompletableDeferred<Unit>()
        val paused = CompletableDeferred<Unit>()
        val runtime = runtime(
            log = ReadLog {
                reading.complete(Unit)
                paused.await()
                read()
            },
        )
        parkX(runtime)
        clock.advance(SPEC.initialBackoff)
        withTimeout(10.seconds) { reading.await() }
        onY = { throw StorageUnavailableException("What the handler depends on is down.") }
        appender.append("y")
        eventually { runtime.paused().isNotEmpty() }
        paused.complete(Unit)
        return runtime
    }

    @Test
    fun `#10767 a stop while a retry waits for a paused partition spends none, and the next owner runs it`(): Unit =
        runBlocking {
            val first = retryOnPausedPartition()
            // Its live attempt, and its retry, which now waits for the partition to run.
            eventually { handedOver.get() == 2 }
            stopSpendsNone(first)
        }

    @Test
    fun `#10767 a stop while a retry waits under the throttle spends none, and the next owner runs it`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val yAttempts = AtomicInteger()
            onY = {
                when (yAttempts.incrementAndGet()) {
                    1 -> error("y fails")
                    2 -> throw CommandBusyException(cart("y"), "c-1", "busy")
                    else -> {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
            val first = runtime(
                maxInFlight = 2,
                backpressure = BackpressureOptions(
                    initialBackoff = 1.milliseconds,
                    maxBackoff = 1.milliseconds,
                    jitter = 0.0,
                ),
            )
            first.start(setOf(0))
            // Park y first, then x later: y's parked retry narrows the retry throttle to 1 and holds its only place.
            appender.append("y")
            eventually { ledger.parked(ID, cart("y"))?.nextAttemptAt != null }
            clock.advance(SPEC.initialBackoff / 2)
            repeat(2) { appender.append("x") }
            eventually { parked()?.nextAttemptAt != null }

            clock.advance(SPEC.initialBackoff / 2)
            withTimeout(10.seconds) { entered.await() }
            // Now x becomes due, takes the second retry permit, and waits behind y under the retry throttle.
            clock.advance(SPEC.initialBackoff / 2)
            eventually { handedOver.get() == 2 }
            stopSpendsNone(first)
        }

    @Test
    fun `#10767 a stop while a retry whose source is gone waits for a paused partition spends none`(): Unit =
        runBlocking {
            val gone = CompletableDeferred<Unit>()
            val first = retryOnPausedPartition {
                gone.complete(Unit)
                throw UnrecoverableException("The source holds the entries no more.")
            }
            withTimeout(10.seconds) { gone.await() }
            stopSpendsNone(first)
        }

    @Test
    fun `#10767 a retry whose lease is gone as its handler would start leaves its place under the throttle`(): Unit =
        runBlocking {
            val reads = AtomicInteger()
            // An operator changes the entry once the retry was leased, which takes the lease off: it is due at once.
            val runtime = runtime(
                log = ReadLog {
                    if (reads.incrementAndGet() == 1) {
                        ParkedAggregates(ledger).markRecoverable(parked()!!.token, Recoverable.RECOVERABLE)
                            .changed.assert().isTrue()
                    }
                },
                maxInFlight = 1,
            )
            parkX(runtime)
            clock.advance(SPEC.initialBackoff)
            // The next scan's retry gets the one place there is.
            eventually { parked() == null }
            reads.get().assert().isEqualTo(2)
            attempts.get().assert().isEqualTo(2)
            // The live attempt failed; the first retry was passed over, no handler run; the second succeeded.
            outcomes.assert().containsExactly(ObservedOutcome.ERROR, ObservedOutcome.SKIPPED)
            told(ParkedNotice.Kind.PARKED)
        }

    @Test
    fun `#10767 a retry whose source is gone after its lease is lost leaves the entry untouched`(): Unit =
        runBlocking {
            val reads = AtomicInteger()
            val runtime = runtime(
                log = ReadLog {
                    if (reads.incrementAndGet() == 1) {
                        ParkedAggregates(ledger).markRecoverable(parked()!!.token, Recoverable.RECOVERABLE)
                            .changed.assert().isTrue()
                        throw UnrecoverableException("The source holds the entries no more.")
                    }
                },
            )
            parkX(runtime)
            clock.advance(SPEC.initialBackoff)
            // First retry lost its lease before sourceGone counted, so skipOnly stays false and the next scan succeeds.
            eventually { parked() == null }
            reads.get().assert().isEqualTo(2)
            attempts.get().assert().isEqualTo(2)
            told(ParkedNotice.Kind.PARKED)
        }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `#10767 a last retry whose count got no answer runs its handler, and is told as exhausted when it fails`(
        landed: Boolean,
    ): Unit = runBlocking {
        failures.set(Int.MAX_VALUE)
        val runtime = runtime(ledger = UnansweredCounts(times = 1, land = landed))
        parkX(runtime)
        clock.advance(SPEC.initialBackoff)
        eventually { notices.size == 2 }
        threeScans()
        attempts.get().assert().isEqualTo(2)
        told(ParkedNotice.Kind.PARKED, ParkedNotice.Kind.EXHAUSTED)
        // Counted once, whether the first count landed or the second did.
        notices.last().entry.retries.assert().isEqualTo(1)
        parked()!!.retries.assert().isEqualTo(1)
    }

    @Test
    fun `#10767 a count the ledger cannot store is no failure of the handler nor of its partition`(): Unit =
        runBlocking {
            val unanswered = UnansweredCounts(times = 2, land = false)
            val runtime = runtime(ledger = unanswered, maxInFlight = 1)
            parkX(runtime)
            clock.advance(SPEC.initialBackoff)
            eventually { unanswered.asked.get() == 2 }
            threeScans()
            // Asked twice, no more; a storage failure of the handler's would have paused the partition.
            unanswered.asked.get().assert().isEqualTo(2)
            runtime.paused().assert().isEmpty()
            leasedAndUnspent()

            // Its place under the throttle was given back: the retry runs once the lease has ended.
            clock.advance(SPEC.claimTtl)
            eventually { parked() == null }
            attempts.get().assert().isEqualTo(2)
            told(ParkedNotice.Kind.PARKED)
        }

    private companion object {
        const val NAME = "retrying"
        val ID = SubscriptionId("shop", NAME)

        /** One retry, its lease longer than its backoff, so a wait for one is told from a wait for the other. */
        val SPEC = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.seconds, claimTtl = 5.seconds)
    }
}
