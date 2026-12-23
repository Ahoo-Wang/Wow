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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.SubscriptionId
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
    private val ledger = object : FailureLedger by inner {
        override suspend fun park(entry: ParkedAggregate): Boolean =
            inner.park(entry).also { afterPark.getAndSet(null)?.invoke(it) }

        override suspend fun amend(
            subscription: SubscriptionId,
            ref: AggregateRef,
            amendment: ParkedAmendment,
        ): ParkedAggregate? {
            if (amendment == ParkedAmendment.Hold) beforeHold.getAndSet(null)?.invoke()
            return inner.amend(subscription, ref, amendment)
        }
    }

    private fun runtime(subscription: Subscription, log: EventLog = this.log) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 1, stopTimeout = 100.milliseconds)
            .copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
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
    private suspend fun resolvedElsewhere() = inner.resolveAnywhere(ID, cart("x")).assert().isNotNull()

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
    fun `an entry held back by a parking that is gone is passed only once its replay handled it`(): Unit = runBlocking {
        failing += 1
        val replaying = CompletableDeferred<Unit>()
        appender.append("x")
        val first = runtime(
            recording(Handled()) {
                if (failing.isEmpty()) {
                    replaying.complete(Unit)
                    awaitCancellation()
                }
            },
        )
        first.start(setOf(0))
        eventually { parked() != null }
        passed(first)
        failing.clear()
        resolvedElsewhere()
        val x2 = appender.append("x")

        eventually { replaying.isCompleted || first.positions().single().watermark >= x2 }
        first.positions().single().watermark.assert().isLessThan(x2)
        // So a stop before the replay ends leaves it to the next owner.
        first.stop()
        val handled = Handled()
        runtime(recording(handled)).start(setOf(0))
        eventually { handled.versionsOf("x") == listOf(2) }
    }

    @Test
    fun `a partition that stops replays nothing, and leaves what it held back to the next owner`(): Unit = runBlocking {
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
        checkpoints.load(testGroup("group"), NAME, 0)!!.assert().isLessThan(x2)
    }

    @Test
    fun `a replay whose entries end unrecorded goes on past what waited for it`(): Unit = runBlocking {
        failing += 1
        val handled = Handled()
        val runtime = runtime(
            Subscription.saga(NAME, SubscriptionFilter("shop")) { entry ->
                if (entry.version in failing) error("x-1 is broken")
                handled.record(entry)
                HandledEntry.UNRECORDED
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
        repeat(2) { appender.append("x") }
        holding.await()
        eventually { runtime.positions().single().inFlight == 2 }
        failing.clear()
        resolvedElsewhere()
        release.complete(Unit)

        // The replay takes x3 only once the checkpoint stored is past x2, which waits for the replay (#8967).
        passed(runtime)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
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

    @Test
    fun `a replay that fails again parks what it held back, and the checkpoint passes it`(): Unit = runBlocking {
        failing += 1
        val handled = Handled()
        val runtime = runtime(recording(handled))
        appender.append("x")
        runtime.start(setOf(0))
        eventually { parked() != null }
        passed(runtime)
        resolvedElsewhere()
        appender.append("x")
        passed(runtime)

        parked()!!.fromVersion.assert().isEqualTo(1)
        failing.clear()
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2)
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
    fun `an entry held back in its lane by a parking that is gone is handled by its replay`(lanes: Lanes): Unit =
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
            handled.versionsOf("x").assert().containsExactly(1, 2)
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
            val read = ParkedAggregate(ID, cart("x"), 0, fromVersion = 1, reason = "elsewhere", failedAt = 1L)
            inner.park(read)
            appender.append("x")
            passed(runtime)

            inner.resolve(ID, cart("x"), 0, read.failedAt, read.revision).assert().isNull()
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
            inner.park(ParkedAggregate(ID, cart("x"), 0, fromVersion = 1, reason = "elsewhere", failedAt = 1L))
            afterPark.set { changed ->
                changed.assert().isFalse()
                resolvedElsewhere()
            }
            appender.append("x")
            passed(runtime)

            parked()!!.fromVersion.assert().isEqualTo(2)
        }

    @Test
    fun `a skip that finds the parking gone discards nothing, and what it held back is replayed`(): Unit = runBlocking {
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
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    private companion object {
        const val NAME = "held"
        val ID = SubscriptionId("shop", NAME)
    }
}
