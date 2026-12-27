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
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.contract.PeerRevisionException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The three classes of a handler's failure (decisions D229 G-6, D243): an unrecoverable one parks the aggregate at
 * once, a recoverable one is retried within its budget and then parks it, a systemic one pauses the partition until
 * a handling succeeds, charging and parking no aggregate and writing no ledger entry meanwhile.
 */
class SubscriptionPauseTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val ledger = RecordingLedger(InMemoryFailureLedger())
    private val checkpoints = RecordingCheckpoints()
    private val pauses = RecordingPauses()
    private val options = testOptions(maxAttempts = MAX_ATTEMPTS).copyWith(
        systemic = SystemicFailureOptions(initialBackoff = 2.milliseconds, maxBackoff = 10.milliseconds),
    )

    private fun runtime(
        subscription: Subscription,
        classification: FailureClassification = RuntimeFailures.DEFAULT,
        options: SubscriptionOptions = this.options,
    ) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        ledger,
        listOf(subscription),
        options,
        Clock.systemUTC(),
        observer = pauses,
        classification = classification,
    ).also { ledger.runtime.set(it) }

    @Test
    fun `a downstream outage of a few seconds pauses the partition and resumes it without parking`(): Unit =
        runBlocking {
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
            // The default budget, spent in about 1.5 s; probes at most every 500 ms.
            val defaults = options.copyWith(
                retry = RetryPolicy(),
                systemic = SystemicFailureOptions(initialBackoff = 250.milliseconds, maxBackoff = 500.milliseconds),
            )
            val runtime = runtime(projection, options = defaults)
            listOf("x", "y", "z").forEach { appender.append(it) }
            runtime.start(setOf(0))
            eventually { runtime.paused().isNotEmpty() }
            runtime.paused().single().assert().satisfies({
                it.group.assert().isEqualTo(testGroup("group"))
                it.subscription.assert().isEqualTo("projection")
                it.partition.assert().isEqualTo(0)
                it.reason.assert().contains(StorageUnavailableException::class.java.name)
            })
            delay(OUTAGE)
            down.set(false)
            eventually { handled.size == 3 }
            eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
            runtime.stop()

            // More attempts than all three budgets together, and none parked.
            attempts.get().assert().isGreaterThan(RetryPolicy().maxAttempts + 3)
            ledger.parks.assert().isEmpty()
            runtime.paused().assert().isEmpty()
            pauses.events.assert().containsExactly("paused projection@0", "resumed projection@0")
        }

    @Test
    fun `many aggregates failing alike within the window pause the partition`(): Unit = runBlocking {
        val down = AtomicBoolean(true)
        val attempts = AtomicInteger()
        val handled = Handled()
        val reactor = Subscription("reactor", SubscriptionFilter("shop")) { entry ->
            attempts.incrementAndGet()
            check(!down.get()) { "The carrier answers 503." }
            handled.record(entry)
        }
        // Slow enough that every lane fails once before any spends its budget.
        val slowRetries = options.copyWith(
            retry = RetryPolicy(maxAttempts = MAX_ATTEMPTS, initialBackoff = 200.milliseconds, maxBackoff = 1.seconds)
        )
        val runtime = runtime(reactor, options = slowRetries)
        listOf("x", "y", "z").forEach { appender.append(it) }
        runtime.start(setOf(0))
        eventually { runtime.paused().isNotEmpty() }
        eventually { attempts.get() > 4 * MAX_ATTEMPTS * 3 }
        runtime.paused().single().reason.assert().contains("3 aggregates failed within 10s")
        down.set(false)
        eventually { handled.size == 3 }
        runtime.stop()

        ledger.parks.assert().isEmpty()
        pauses.events.assert().containsExactly("paused reactor@0", "resumed reactor@0")
    }

    @Test
    fun `an aggregate's own unrecoverable failure parks only it, without a retry`(): Unit = runBlocking {
        val attempts = AtomicInteger()
        val handled = Handled()
        val projection = Subscription(
            "projection",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(unrecoverable = listOf(IllegalArgumentException::class.java)),
        ) { entry ->
            if (entry.ref.id == "x") {
                attempts.incrementAndGet()
                throw IllegalArgumentException("x holds an invalid address")
            }
            handled.record(entry)
        }
        val runtime = runtime(projection)
        listOf("x", "y", "x", "y").forEach { appender.append(it) }
        runtime.start(setOf(0))
        eventually { ledger.parked(SubscriptionId("shop", "projection"), cart("x")) != null && handled.size == 2 }
        eventually { checkpoints.loadCheckpoint(testGroup("group"), "projection", 0)?.position == appender.ends[0] }
        runtime.stop()

        attempts.get().assert().isEqualTo(1)
        handled.versionsOf("y").assert().containsExactly(1, 2)
        ledger.parks.map { it.ref.id }.assert().containsExactly("x")
        // Not retried automatically either (9.x RecoverableType.UNRECOVERABLE).
        ledger.parked(
            SubscriptionId("shop", "projection"),
            cart("x")
        )!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        pauses.events.assert().isEmpty()
    }

    @Test
    fun `a pause spends nothing of the budget of the aggregate that failed in it`(): Unit = runBlocking {
        val yHandled = AtomicBoolean(false)
        val systemic = AtomicInteger()
        val own = AtomicInteger()
        val projection = Subscription("projection", SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "y") {
                yHandled.set(true)
                return@Subscription
            }
            if (!yHandled.get()) {
                systemic.incrementAndGet()
                throw StorageUnavailableException("The view store is unavailable; retry later.")
            }
            own.incrementAndGet()
            error("x is broken on its own")
        }
        val runtime = runtime(projection)
        appender.append("x")
        runtime.start(setOf(0))
        eventually { runtime.paused().isNotEmpty() && systemic.get() > 2 * MAX_ATTEMPTS }
        // y's handling succeeds and resumes the partition; x then fails on its own.
        appender.append("y")
        eventually { ledger.parked(SubscriptionId("shop", "projection"), cart("x")) != null }
        runtime.stop()

        own.get().assert().isEqualTo(MAX_ATTEMPTS)
        ledger.parked(SubscriptionId("shop", "projection"), cart("x"))!!.assert().satisfies({
            it.reason.assert().isEqualTo("java.lang.IllegalStateException")
            it.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        })
        pauses.events.assert().containsExactly("paused projection@0", "resumed projection@0")
    }

    @Test
    fun `nothing is parked while the partition is paused, an unrecoverable failure included`(): Unit = runBlocking {
        val down = AtomicBoolean(true)
        val unrecoverable = AtomicInteger()
        val projection = Subscription(
            "projection",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(unrecoverable = listOf(IllegalArgumentException::class.java)),
        ) { entry ->
            if (entry.ref.id == "u") {
                unrecoverable.incrementAndGet()
                throw IllegalArgumentException("u holds an invalid address")
            }
            if (down.get()) {
                throw StorageUnavailableException("The view store is unavailable; retry later.")
            }
        }
        val runtime = runtime(projection)
        appender.append("x")
        runtime.start(setOf(0))
        eventually { runtime.paused().isNotEmpty() }
        appender.append("u")
        eventually { unrecoverable.get() >= 2 }
        ledger.parks.assert().isEmpty()
        down.set(false)
        eventually { ledger.parked(SubscriptionId("shop", "projection"), cart("u")) != null }
        runtime.stop()

        ledger.parks.map { it.ref.id }.assert().containsExactly("u")
        ledger.parkedWhilePaused.get().assert().isZero()
        (ledger.parked(SubscriptionId("shop", "projection"), cart("x")) != null).assert().isFalse()
    }

    @Test
    fun `a handler that takes a systemic failure for recoverable retries and parks its aggregate`(): Unit =
        runBlocking {
            val attempts = AtomicInteger()
            val projection = Subscription(
                "projection",
                SubscriptionFilter("shop"),
                retry = HandlerRetry(recoverable = listOf(StorageUnavailableException::class.java)),
            ) {
                attempts.incrementAndGet()
                throw StorageUnavailableException("The view store is unavailable; retry later.")
            }
            val runtime = runtime(projection)
            appender.append("x")
            runtime.start(setOf(0))
            eventually { ledger.parked(SubscriptionId("shop", "projection"), cart("x")) != null }
            runtime.stop()

            attempts.get().assert().isEqualTo(MAX_ATTEMPTS)
            pauses.events.assert().isEmpty()
        }

    @Test
    fun `an application's classifier is asked for the failure and its causes`(): Unit = runBlocking {
        val down = AtomicBoolean(true)
        val handled = Handled()
        val reactor = Subscription("reactor", SubscriptionFilter("shop")) { entry ->
            if (down.get()) {
                throw IllegalStateException("The carrier call failed.", CarrierDownException())
            }
            handled.record(entry)
        }
        val classifier = FailureClassifier { if (it is CarrierDownException) FailureClass.SYSTEMIC else null }
        val runtime = runtime(reactor, RuntimeFailures.of(listOf(classifier)))
        appender.append("x")
        runtime.start(setOf(0))
        eventually { runtime.paused().isNotEmpty() }
        runtime.paused().single().reason.assert().contains("java.lang.IllegalStateException", "CarrierDownException")
            .doesNotContain("The carrier call failed.")
        down.set(false)
        eventually { handled.size == 1 }
        runtime.stop()

        ledger.parks.assert().isEmpty()
        pauses.events.assert().containsExactly("paused reactor@0", "resumed reactor@0")
    }

    @Test
    fun `the parked retries of a paused partition wait for it to run again`(): Unit = runBlocking {
        val down = AtomicBoolean(true)
        val handled = Handled()
        val projection = Subscription("projection", SubscriptionFilter("shop")) { entry ->
            if (down.get() && entry.ref.id == "x") {
                throw StorageUnavailableException("The view store is unavailable; retry later.")
            }
            handled.record(entry)
        }
        val scanning = options.copyWith(
            parked = ParkedRetryOptions(
                spec = ParkedRetrySpec(initialBackoff = 1.milliseconds),
                scanInterval = 5.milliseconds
            ),
        )
        val runtime = runtime(projection, options = scanning)
        appender.append("p")
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(
                SubscriptionId("shop", "projection"),
                cart("p"),
                0,
                1,
                "IllegalStateException: p was broken",
                0L,
            ),
        )
        ledger.parks.clear()
        appender.append("x")
        runtime.start(setOf(0))
        eventually { runtime.paused().isNotEmpty() }
        // Three scans, not two: a retry a scan dispatches claims its entry in its own coroutine, maybe after the next
        // scan starts.
        val scans = ledger.scans.get()
        eventually { ledger.scans.get() >= scans + 3 }
        ledger.claims.get().assert().isZero()
        down.set(false)
        eventually { ledger.parked(SubscriptionId("shop", "projection"), cart("p")) == null }
        runtime.stop()

        ledger.claims.get().assert().isPositive()
        handled.versionsOf("p").assert().containsExactly(1)
        handled.versionsOf("x").assert().containsExactly(1)
    }

    @Test
    fun `peer revision mismatches across several aggregates park each aggregate without pausing the partition`():
        Unit = runBlocking {
        // #10765: PeerRevisionException is an aggregate's own failure (published-streams.md), so several aggregates
        // hitting it park individually while other aggregates continue without pausing the partition.
        val handled = Handled()
        val projection = Subscription(
            "projection",
            SubscriptionFilter("shop"),
            retry = HandlerRetry(systemic = listOf(IllegalStateException::class.java)),
        ) { entry ->
            if (entry.ref.id.startsWith("bad-")) {
                throw PeerRevisionException("shop.order.Placed", 2, 1, String::class.java)
            }
            handled.record(entry)
        }
        val runtime = runtime(projection)
        (1..4).forEach { appender.append("bad-$it") }
        appender.append("good")
        runtime.start(setOf(0))
        eventually { (1..4).all { ledger.parked(SubscriptionId("shop", "projection"), cart("bad-$it")) != null } }
        eventually { handled.versionsOf("good") == listOf(1) }
        runtime.stop()

        pauses.events.assert().isEmpty()
    }

    private fun ownLogDecodeFailureShapes(): List<Pair<String, (AggregateRef) -> Throwable>> {
        val codec = EventCodec()
        val model = aggregate<String>("shop", "cart") {
            initial { "" }
            evolve<String> { }
        }
        val newerRecord = EventRecord("shop.cart.String", 2, "\"v2\"")
        val unknownRecord = EventRecord("shop.cart.AddedLater", 1, "{}")
        val bareNewer =
            checkNotNull(runCatching { codec.decode(model, newerRecord) }.exceptionOrNull()) as RuntimeException
        val bareUnknown =
            checkNotNull(runCatching { codec.decode(model, unknownRecord) }.exceptionOrNull()) as RuntimeException
        fun problemOf(unreadable: UnreadableEventException) = WowProblemException(
            FrameworkCodes.COMMAND_FAILED,
            500,
            RetryAdvice.NONE,
            null,
            "failed",
            cause = unreadable,
        )
        return listOf(
            "bare-newer" to { bareNewer },
            "bare-unknown" to { bareUnknown },
            "unreadable-newer" to { ref -> UnreadableEventException(ref, 1, newerRecord.name, 2, bareNewer) },
            "unreadable-unknown" to { ref -> UnreadableEventException(ref, 1, unknownRecord.name, 1, bareUnknown) },
            "problem-newer" to { ref -> problemOf(UnreadableEventException(ref, 1, newerRecord.name, 2, bareNewer)) },
            "problem-unknown" to { ref ->
                problemOf(UnreadableEventException(ref, 1, unknownRecord.name, 1, bareUnknown))
            },
        )
    }

    @Test
    fun `own-log newer-revision and unknown-event decode failures park each aggregate without pausing the partition`():
        Unit = runBlocking {
        // #11074: rolling-upgrade own-log decode failures (bare, wrapped in UnreadableEventException, or wrapped in a
        // local command WowProblemException) park each failing aggregate without pausing the partition, even when
        // @Retry(systemic) names IllegalStateException and IllegalArgumentException.
        ownLogDecodeFailureShapes().forEach { (label, failureFor) ->
            val handled = Handled()
            val subName = "projection-$label"
            val projection = Subscription(
                subName,
                SubscriptionFilter("shop"),
                retry = HandlerRetry(
                    systemic = listOf(IllegalStateException::class.java, IllegalArgumentException::class.java),
                ),
            ) { entry ->
                if (entry.ref.id.startsWith("$label-bad-")) {
                    throw failureFor(entry.ref)
                }
                handled.record(entry)
            }
            val runtime = runtime(projection)
            (1..4).forEach { appender.append("$label-bad-$it") }
            appender.append("$label-good")
            runtime.start(setOf(0))
            eventually {
                (1..4).all { ledger.parked(SubscriptionId("shop", subName), cart("$label-bad-$it")) != null }
            }
            eventually { handled.versionsOf("$label-good") == listOf(1) }
            runtime.stop()
        }

        pauses.events.assert().isEmpty()
    }

    @Test
    fun `aggregates waiting for a pause's probe run as soon as an earlier attempt resumes the partition`(): Unit =
        runBlocking {
            val earlyEntered = CompletableDeferred<Unit>()
            val releaseEarly = CompletableDeferred<Unit>()
            val probeEntered = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Unit>()
            val waiterEnteredHandling = CompletableDeferred<Unit>()
            val probeFailedOnce = AtomicBoolean(false)
            pauses.onHandling = { id -> if (id == "waiter") waiterEnteredHandling.complete(Unit) }
            val handled = Handled()
            val projection = Subscription("projection", SubscriptionFilter("shop")) { entry ->
                when (entry.ref.id) {
                    "early" -> {
                        earlyEntered.complete(Unit)
                        releaseEarly.await()
                    }
                    "probe" -> {
                        if (probeFailedOnce.compareAndSet(false, true)) {
                            throw StorageUnavailableException("The view store is unavailable.")
                        }
                        probeEntered.complete(Unit)
                        releaseProbe.await()
                    }
                }
                handled.record(entry)
            }
            val runtime = runtime(
                projection,
                options = options.copyWith(
                    retry = RetryPolicy(maxAttempts = MAX_ATTEMPTS, timeout = 30.seconds),
                    systemic = SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 5.milliseconds),
                ),
            )
            appender.append("early")
            runtime.start(setOf(0))
            withTimeout(10.seconds) { earlyEntered.await() }

            // `probe` fails systemically (pausing the partition), then takes the probe and hangs in its handler.
            appender.append("probe")
            withTimeout(10.seconds) { probeEntered.await() }
            runtime.paused().assert().hasSize(1)

            // `waiter` arrives while paused and queues behind `probe` in PartitionPause.admit.
            appender.append("waiter")
            withTimeout(10.seconds) { waiterEnteredHandling.await() }
            delay(50.milliseconds)
            handled.versionsOf("waiter").assert().isEmpty()

            // `early` (begun before the pause) succeeds and resumes the partition while `probe` is still hung.
            releaseEarly.complete(Unit)
            eventually { runtime.paused().isEmpty() }
            // `waiter` must proceed immediately without waiting for `probe` to finish.
            eventually { handled.versionsOf("waiter") == listOf(1) }
            handled.versionsOf("probe").assert().isEmpty()

            releaseProbe.complete(Unit)
            eventually { handled.versionsOf("probe") == listOf(1) }
            runtime.stop()
            ledger.parks.assert().isEmpty()
        }

    private class CarrierDownException : RuntimeException("The carrier is unreachable.")

    /** Hears the pauses and resumes. */
    private class RecordingPauses : Observer {
        val events = CopyOnWriteArrayList<String>()

        @Volatile
        var onHandling: (String) -> Unit = {}

        override fun handling(
            group: CheckpointGroup,
            subscription: String,
            context: String,
            stream: EventStreamRecord,
            trace: Map<String, String>,
            topic: String?,
        ): Observation {
            onHandling(stream.ref.id)
            return Observation.NONE
        }

        override fun observed(event: ObservedEvent) {
            when (event) {
                is ObservedEvent.PartitionPaused -> events += "paused ${event.subscription}@${event.partition}"
                is ObservedEvent.PartitionResumed -> events += "resumed ${event.subscription}@${event.partition}"
                else -> Unit
            }
        }
    }

    /**
     * Records each entry parked, and whether the partition was paused then; counts the retries leased, or scheduled,
     * and the reads of the due entries, at least one a scan.
     */
    private class RecordingLedger(private val delegate: FailureLedger) : FailureLedger by delegate {
        val runtime = AtomicReference<SubscriptionRuntime>()
        val parks = CopyOnWriteArrayList<ParkedAggregate>()
        val parkedWhilePaused = AtomicInteger()
        val claims = AtomicInteger()
        val scans = AtomicInteger()

        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> = delegate.due(subscription, partitions, now, after, limit).also {
            scans.incrementAndGet()
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before == null && after != null) {
                if (runtime.get()?.paused()?.isNotEmpty() == true) {
                    parkedWhilePaused.incrementAndGet()
                }
                parks += after
            }
            if (before != null && after?.nextAttemptAt != null && after.nextAttemptAt != before.nextAttemptAt) {
                claims.incrementAndGet()
            }
            return delegate.replace(before, after)
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        val OUTAGE = 3.seconds
    }
}
