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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.ledger.tokenAsRead
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The checkpoint passes an entry held back behind a parked aggregate only while the ledger parks it, and whoever takes
 * that parking off has handled the entry (#10760): the entry is never left neither handled nor parked, whichever node
 * resolves the parking, and whenever the one that held it back stops. No scan runs in these tests.
 */
class HeldEntriesTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val checkpoints = InMemoryCheckpointStore()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** Fails the versions of `x` it holds. */
    private val failing = CopyOnWriteArrayList<Int>()

    /** Run once, after the next park of `x`, with whether the ledger changed. */
    private val afterPark = AtomicReference<(suspend (Boolean) -> Unit)?>()

    /** Run once, before the ledger is next told of an entry held back. */
    private val beforeHold = AtomicReference<(suspend () -> Unit)?>()

    /** Run once, after the ledger was next told of an entry held back, with whether the entry stood. */
    private val afterHold = AtomicReference<(suspend (Boolean) -> Unit)?>()
    private val ledger = object : FailureLedger by inner {
        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
            inner.replace(before, after).also { ok ->
                if (before == null && after != null) afterPark.getAndSet(null)?.invoke(ok)
            }

        override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
            beforeHold.getAndSet(null)?.invoke()
            return inner.hold(subscription, ref, through).also { afterHold.getAndSet(null)?.invoke(it) }
        }
    }

    private val fatals = NodeFatals("node-1")

    private fun runtime(subscription: Subscription, log: EventLog = this.log) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 1, stopTimeout = 100.milliseconds)
            .copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
        fatals = fatals,
    ).also { started += it }

    /** Each entry handled alone, recorded in [handled], `x` failing at [failing] and held in its handler by [before]. */
    private fun recording(handled: Handled, before: suspend (SubscribedEntry) -> Unit = {}) =
        Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            before(entry)
            if (entry.ref.id == "x" && entry.version in failing) error("x-${entry.version} is broken")
            handled.record(entry)
        }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    private suspend fun passed(runtime: SubscriptionRuntime) =
        eventually { runtime.positions().single().watermark >= appender.ends.getValue(0) }

    private suspend fun parked(): ParkedAggregate? = inner.parked(ID, cart("x"))

    /** Takes `x`'s parking off behind the worker, as an owner before that handled what it had read of it does. */
    private suspend fun resolvedElsewhere() =
        ParkedAggregates(inner).resolve(checkNotNull(parked()).token).removedOrNull.assert().isNotNull()

    /** The log as a node that stalled reads it: its tail ends at [through], while a retry reads on from the store. */
    private fun stalledAt(through: Long): EventLog = object : EventLog by log {
        override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
            log.tail(partition, after).filter { it.position.sequence <= through }
    }

    @Test
    fun `an old owner's late retry handles what the next owner held back before it takes the parking off`(): Unit =
        runBlocking {
            failing += 1
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val oldHandled = Handled()
            val x1 = appender.append("x")
            val old = runtime(
                recording(oldHandled) {
                    if (failing.isEmpty()) {
                        entered.complete(Unit)
                        release.await()
                    }
                },
                stalledAt(x1),
            )
            old.start(setOf(0))
            eventually { parked() != null }
            failing.clear()
            val retrying = async { old.retry(NAME, cart("x")) }
            entered.await()

            // Its lease lapsed: the next owner reads the partition, and its checkpoint passes x2, parked with x1.
            val next = runtime(recording(Handled()))
            next.start(setOf(0))
            appender.append("x")
            passed(next)
            release.complete(Unit)

            retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
            parked().assert().isNull()
            oldHandled.versionsOf("x").assert().containsExactly(1, 2)
        }

    @Test
    fun `an entry held back by a parking that is gone is parked again with it, for whoever runs the partition next`():
        Unit = runBlocking {
        failing += 1
        appender.append("x")
        val first = runtime(recording(Handled()))
        first.start(setOf(0))
        eventually { parked() != null }
        passed(first)
        val gone = checkNotNull(ParkedAggregates(inner).resolve(checkNotNull(parked()).token).removedOrNull)
        val x2 = appender.append("x")
        passed(first)

        // From where it was, for its reason, with a new parkingId and later failedAt, which ops would else take it for.
        parked()!!.let {
            it.assert().isEqualTo(
                gone.copyWith(parkingId = it.parkingId, failedAt = it.failedAt, revision = 0, heldThrough = x2),
            )
            it.parkingId.assert().isNotEqualTo(gone.parkingId)
            it.failedAt.assert().isGreaterThan(gone.failedAt)
        }
        first.stop()
        failing.clear()
        val handled = Handled()
        val next = runtime(recording(handled))
        next.start(setOf(0))
        next.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2)
        parked().assert().isNull()
    }

    @Test
    fun `a parking put back starts its retries anew, without what was asked of the one resolved`(): Unit =
        runBlocking {
            val spec = ParkedRetrySpec(maxRetries = 3)
            val before = ParkedAggregate.of(
                ID,
                cart("x"),
                0,
                fromVersion = 1,
                reason = "elsewhere",
                failedAt = System.currentTimeMillis() + 1.hours.inWholeMilliseconds,
                retries = 3,
                lastRetryAt = 5L,
                retrySpec = spec,
                recoverable = Recoverable.UNRECOVERABLE,
                request = LedgerRequest.SKIP,
                nextAttemptAt = ParkedAggregate.NEVER,
            )
            ParkedAggregates(inner).park(before)
            val runtime = runtime(recording(Handled()))
            runtime.start(setOf(0))
            resolvedElsewhere()
            val x1 = appender.append("x")
            passed(runtime)

            // By a clock behind the one that parked it, too, it gets a fresh parkingId and strictly later failedAt.
            val reparked = checkNotNull(parked())
            reparked.parkingId.assert().isNotEqualTo(before.parkingId)
            reparked.failedAt.assert().isEqualTo(before.failedAt + 1)
            reparked.assert().isEqualTo(
                before.copyWith(
                    parkingId = reparked.parkingId,
                    failedAt = reparked.failedAt,
                    retries = 0,
                    lastRetryAt = null,
                    request = null,
                    nextAttemptAt = null,
                    // How far this worker holds entries back, which the ledger was told of the one resolved, if at all.
                    heldThrough = x1,
                ),
            )
        }

    @Test
    fun `a parking landed after the ledger answered that there is none is not taken for the one gone`(): Unit =
        runBlocking {
            failing += listOf(1, 3)
            val attempts = CopyOnWriteArrayList<Int>()
            val sent = CopyOnWriteArrayList<String>()
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                ledger,
                listOf(recording(Handled()) { attempts += it.version }),
                testOptions(maxAttempts = 1, stopTimeout = 100.milliseconds)
                    .copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
                signals = SignalSender { _, signal, _ -> sent += signal.waitId },
            ).also { started += it }
            appender.append("x")
            runtime.start(setOf(0))
            eventually { parked() != null }
            passed(runtime)
            val holding = CompletableDeferred<Unit>()
            val resolved = CompletableDeferred<Unit>()
            val answered = CompletableDeferred<Boolean>()
            val parkedAnew = CompletableDeferred<Unit>()
            beforeHold.set {
                holding.complete(Unit)
                resolved.await()
            }
            afterHold.set {
                answered.complete(it)
                parkedAnew.await()
            }
            // x2 waits for the ledger, while the worker's own retry handles x1 and x2 and resolves the parking.
            appender.append("x")
            holding.await()
            failing -= 1
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            resolved.complete(Unit)
            answered.await().assert().isFalse()

            // Then x3 parks x anew, before the worker takes up that answer: its wait is told once it did.
            val waits = WaitContext("w-3", Origin("shop", "node-1"), listOf(Hop.handled(NAME, "shop")), Long.MAX_VALUE)
            appender.append("x", transport = Transport(waits))
            eventually { "w-3" in sent }
            val anew = parked()!!
            parkedAnew.complete(Unit)
            passed(runtime)
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)

            // One attempt as it came, and the one just asked for.
            anew.fromVersion.assert().isEqualTo(3)
            attempts.assert().containsExactly(1, 1, 2, 3, 3)
        }

    @Test
    fun `a ledger call that ends the loop of what is held back takes the node's liveness down`(): Unit = runBlocking {
        failing += 1
        val runtime = runtime(recording(Handled()))
        appender.append("x")
        runtime.start(setOf(0))
        eventually { parked() != null }
        passed(runtime)
        // A cancellation of its own, as of a timeout that escaped a service's ledger, while the partition runs.
        beforeHold.set { throw CancellationException("a timeout that escaped") }
        appender.append("x")

        eventually { fatals.endedLoop != null }
        fatals.endedLoop!!.loop.assert().isEqualTo("entries held back by $NAME in partition 0")
    }

    @Test
    fun `a partition that stops puts nothing back, and leaves what it held back to the next owner`(): Unit = runBlocking {
        failing += 1
        val handled = Handled()
        val holding = CompletableDeferred<Unit>()
        val stopping = CompletableDeferred<Unit>()
        val runtime = runtime(
            Subscription.coalescing(
                NAME,
                SubscriptionFilter("shop"),
                FunctionKind.SYSTEM,
                stops = object : SubscriptionStops {
                    override fun stopping(partitions: Set<Int>) {
                        stopping.complete(Unit)
                    }

                    override fun stopped(partitions: Set<Int>) = Unit
                },
            ) { entry ->
                // y runs until the stop gives it up: meanwhile the stopping worker still could open a lane.
                if (entry.ref.id == "y") awaitCancellation()
                if (entry.version in failing) error("x-1 is broken")
                handled.record(entry)
            },
        )
        appender.append("x")
        runtime.start(setOf(0))
        eventually { parked() != null }
        passed(runtime)
        beforeHold.set {
            holding.complete(Unit)
            stopping.await()
        }
        appender.append("y")
        val x2 = appender.append("x")
        holding.await()
        failing.clear()
        resolvedElsewhere()

        LoggedEvents.of<SubscriptionWorker>().use { told ->
            runtime.stop()
            told.messages.filter { "resolved elsewhere" in it }.assert().isEmpty()
        }

        handled.versionsOf("x").assert().isEmpty()
        checkpoints.loadCheckpoint(testGroup("group"), NAME, 0)?.position!!.assert().isLessThan(x2)
    }

    @Test
    fun `a retry waits for nothing held back that it, or one before it, handled`(): Unit = runBlocking {
        failing += listOf(1, 4)
        val handled = Handled()
        val runtime = runtime(
            Subscription.saga(NAME, SubscriptionFilter("shop")) { entry ->
                if (failing.remove(entry.version)) error("x-${entry.version} is broken once")
                handled.record(entry)
                if (entry.version < 4) HandledEntry.NOTHING else HandledEntry.UNRECORDED
            },
        )
        appender.append("x")
        runtime.start(setOf(0))
        eventually { parked() != null }
        passed(runtime)
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeHold.set {
            holding.complete(Unit)
            release.await()
        }
        repeat(4) { appender.append("x") }
        holding.await()
        eventually { runtime.positions().single().inFlight == 4 }

        // The first handles x2 and x3 and stops at x4. The second goes on from there, and takes x5 only once the
        // checkpoint stored is past x4 (#8967), so past x2 and x3 too, which wait for the ledger's answer.
        withTimeout(10.seconds) {
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 5)
        release.complete(Unit)
        passed(runtime)
    }

    @Test
    fun `a retry that waits for the checkpoint to pass an entry it handled does not hold that entry back`(): Unit =
        runBlocking {
            failing += 1
            val handled = Handled()
            val x1 = appender.append("x")
            val tail = CompletableDeferred<Unit>()
            val reading = CompletableDeferred<Unit>()
            // Behind a backlog: the retry reads x2 and x3 from the store before the tail brings them.
            val behind = object : EventLog by log {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
                    log.tail(partition, after).onEach { if (it.position.sequence > x1) tail.await() }

                override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                    log.readEntries(ref, fromVersion, toVersion)
                        .onEach { if (it.stream.version == 3) reading.complete(Unit) }
            }
            val runtime = runtime(
                Subscription.saga(NAME, SubscriptionFilter("shop")) { entry ->
                    if (entry.version in failing) error("x-1 is broken")
                    handled.record(entry)
                    HandledEntry.UNRECORDED
                },
                behind,
            )
            runtime.start(setOf(0))
            eventually { parked() != null }
            passed(runtime)
            failing.clear()
            repeat(2) { appender.append("x") }
            val retrying = async { runtime.retry(NAME, cart("x")) }
            // It takes x3 only once the checkpoint stored is past x2 (#8967), whose parking goes before the tail is there.
            reading.await()
            resolvedElsewhere()
            tail.complete(Unit)

            withTimeout(10.seconds) { retrying.await() }.assert().isEqualTo(RetryOutcome.RESOLVED)
            passed(runtime)
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    /** How a lane hands its entries to the subscription. */
    enum class Lanes {
        ALONE, COALESCING, BATCHING;

        internal fun subscription(handler: suspend (SubscribedEntry) -> Unit): Subscription = when (this) {
            ALONE -> Subscription(NAME, SubscriptionFilter("shop")) { handler(it) }
            COALESCING ->
                Subscription.coalescing(NAME, SubscriptionFilter("shop"), FunctionKind.SYSTEM, handler = handler)

            BATCHING -> Subscription.batching(
                NAME,
                SubscriptionFilter("shop"),
                maxRun = 1,
                runHandler = { run ->
                    runCatching { handler(run.single().entry) }
                        .fold({ RunHandled(1, null) }, { RunHandled(0, it) })
                },
                handler = handler,
            )
        }
    }

    @ParameterizedTest
    @EnumSource
    fun `an entry held back in its lane by a parking that is gone is parked again with it`(lanes: Lanes): Unit =
        runBlocking {
            failing += 1
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val handled = Handled()
            val runtime = runtime(
                lanes.subscription { entry ->
                    if (entry.version in failing) {
                        entered.complete(Unit)
                        release.await()
                        error("x-1 is broken")
                    }
                    handled.record(entry)
                },
            )
            // Parked here, and resolved by the partition's next owner before this one, late, comes to x2 in its lane.
            afterPark.set {
                failing.clear()
                resolvedElsewhere()
            }
            appender.append("x")
            runtime.start(setOf(0))
            entered.await()
            appender.append("x")
            eventually { runtime.positions().single().inFlight == 2 }
            release.complete(Unit)

            passed(runtime)
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(1, 2)
        }

    @Test
    fun `an entry held back behind a retry asked for is handled when the parking that retry names is gone`(): Unit =
        runBlocking {
            failing += 1
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val handled = Handled()
            val runtime = runtime(
                Lanes.BATCHING.subscription { entry ->
                    if (entry.version in failing) {
                        entered.complete(Unit)
                        release.await()
                        error("x-1 is broken")
                    }
                    handled.record(entry)
                },
            )
            appender.append("x")
            runtime.start(setOf(0))
            entered.await()
            // Another owner parked x1 as well, unknown to this worker, whose run of x1 goes on: the retry waits for it.
            val elsewhere = ParkedAggregate.of(ID, cart("x"), 0, fromVersion = 1, reason = "elsewhere", failedAt = 1L)
            ParkedAggregates(inner).park(elsewhere)
            val retrying = async { runtime.retry(NAME, cart("x"), parkingId = elsewhere.parkingId) }
            // Queued once there is one to wait for.
            eventually {
                launch(start = CoroutineStart.UNDISPATCHED) { runtime.awaitRetry(NAME, 0, cart("x")) }.isActive
            }

            // Resolved there before the run ends undone at x1, which is then held back, by the retry queued alone.
            resolvedElsewhere()
            failing.clear()
            release.complete(Unit)

            retrying.await().assert().isEqualTo(RetryOutcome.NOT_PARKED)
            passed(runtime)
            handled.versionsOf("x").assert().containsExactly(1)
        }

    @Test
    fun `an entry that fails behind another writer's parking voids a resolve that had not read it`(): Unit =
        runBlocking {
            failing += 2
            val runtime = runtime(recording(Handled()))
            appender.append("x")
            runtime.start(setOf(0))
            passed(runtime)
            // Another owner parked x1, and a retry of it read the source before x2 came.
            val read = ParkedAggregate.of(ID, cart("x"), 0, fromVersion = 1, reason = "elsewhere", failedAt = 1L)
            ParkedAggregates(inner).park(read)
            appender.append("x")
            passed(runtime)

            ParkedAggregates(inner).resolve(read.tokenAsRead).removedOrNull
                .assert().isNull()
            parked()!!.fromVersion.assert().isEqualTo(1)
        }

    @Test
    fun `an entry that fails behind another writer's parking parks when that one is resolved meanwhile`(): Unit =
        runBlocking {
            failing += 2
            val runtime = runtime(recording(Handled()))
            appender.append("x")
            runtime.start(setOf(0))
            passed(runtime)
            ParkedAggregates(inner).park(
                ParkedAggregate.of(ID, cart("x"), 0, fromVersion = 1, reason = "elsewhere", failedAt = 1L),
            )
            afterPark.set { changed ->
                changed.assert().isFalse()
                resolvedElsewhere()
            }
            appender.append("x")
            passed(runtime)

            parked()!!.fromVersion.assert().isEqualTo(2)
        }

    @Test
    fun `a skip that finds the parking gone discards nothing, and what it held back is parked again`(): Unit = runBlocking {
        failing += 1
        val handled = Handled()
        val runtime = runtime(recording(handled))
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { parked() != null }
        passed(runtime)
        failing.clear()
        resolvedElsewhere()

        runtime.skip(NAME, cart("x")).assert().isFalse()
        appender.append("x")
        passed(runtime)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `#10958 a park whose earlier parking or lost write was resolved records a fresh parkingId`(): Unit =
        runBlocking {
            // 1) Another writer's parking ahead of the clock is resolved before hold: re-parked with a fresh parkingId.
            failing += 2
            val first = runtime(recording(Handled()))
            appender.append("x")
            first.start(setOf(0))
            passed(first)
            val ahead = System.currentTimeMillis() + 1.hours.inWholeMilliseconds
            val aheadEntry = ParkedAggregate.of(ID, cart("x"), 0, fromVersion = 1, reason = "ahead", failedAt = ahead)
            ParkedAggregates(inner).park(aheadEntry)
            beforeHold.set { resolvedElsewhere() }
            appender.append("x")
            passed(first)
            parked()!!.let {
                it.fromVersion.assert().isEqualTo(2)
                it.parkingId.assert().isNotEqualTo(aheadEntry.parkingId)
                it.failedAt.assert().isEqualTo(ahead + 1)
            }
            first.stop()

            // 2) A park whose answer is lost and whose entry is resolved meanwhile re-parks with a fresh parkingId.
            resolvedElsewhere()
            failing.clear()
            failing += 3
            val second = runtime(recording(Handled()))
            second.start(setOf(0))
            var firstParked: ParkedAggregate? = null
            afterPark.set { changed ->
                changed.assert().isTrue()
                firstParked = checkNotNull(
                    ParkedAggregates(inner).resolve(checkNotNull(parked()).token).removedOrNull,
                )
                error("The connection broke before the answer.")
            }
            appender.append("x")
            passed(second)
            parked()!!.let {
                it.fromVersion.assert().isEqualTo(3)
                it.parkingId.assert().isNotEqualTo(checkNotNull(firstParked).parkingId)
                it.failedAt.assert().isGreaterThan(checkNotNull(firstParked).failedAt)
            }
        }

    @Test
    fun `a failed retry reparking an ahead-of-clock entry retains the bumped failedAt for later putBack`(): Unit =
        runBlocking {
            failing += 1
            appender.append("x")
            val ahead = System.currentTimeMillis() + 1.hours.inWholeMilliseconds
            val aheadEntry = ParkedAggregate.of(ID, cart("x"), 0, fromVersion = 1, reason = "ahead", failedAt = ahead)
            ParkedAggregates(inner).park(aheadEntry)
            val runtime = runtime(recording(Handled()))
            runtime.start(setOf(0))
            passed(runtime)

            // Failed retry reparks via ParkWrites.standing; worker must retain the ledger-bumped failedAt (ahead + 1).
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
            val reparked = checkNotNull(parked())
            reparked.failedAt.assert().isEqualTo(ahead + 1)

            // Resolve elsewhere, then append v2 so putBack runs using the worker's retained standing entry.
            resolvedElsewhere()
            appender.append("x")
            passed(runtime)
            val putBack = checkNotNull(parked())
            putBack.parkingId.assert().isNotEqualTo(reparked.parkingId)
            putBack.failedAt.assert().isEqualTo(ahead + 2)
        }

    private companion object {
        const val NAME = "held"
        val ID = SubscriptionId("shop", NAME)
    }
}
