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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The retry of a parked aggregate in its lane ([ParkedRetryRun]), where it starts from and how a stop ends it. */
class ParkedRetryRunTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val handled = Handled()
    private val failing = AtomicBoolean(true)
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** The ledger as the runtime reads it, with a hook on each read of `x`'s entry. */
    private var onRead: suspend (Int) -> Unit = {}
    private val reads = AtomicInteger()
    private val ledger = object : FailureLedger by inner {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            if (ref == cart("x")) onRead(reads.incrementAndGet())
            return inner.row(subscription, ref)
        }
    }

    /** When set, `x`'s version 1 completes it on entering its handler and waits there until cancelled. */
    private var holdingOne: CompletableDeferred<Unit>? = null

    /** A subscription of [filter] that fails `x`'s version 2 while [failing]. */
    private fun subscription(filter: SubscriptionFilter) = Subscription(NAME, filter) { entry ->
        if (entry.ref.id == "x" && entry.version == 1) {
            holdingOne?.let {
                it.complete(Unit)
                awaitCancellation()
            }
        }
        if (entry.ref.id == "x" && entry.version == 2 && failing.get()) error("x-2 is broken")
        handled.record(entry)
    }

    private fun runtime(
        filter: SubscriptionFilter = SubscriptionFilter("shop"),
        onResolved: suspend (ParkedAggregate) -> Unit = {},
    ) = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription(filter)),
        testOptions(maxAttempts = 1, stopTimeout = 100.milliseconds),
        onResolved = onResolved,
    ).also { started += it }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    /** x1 x2 x3 and [more], `x` parked from version 2 on [runtime]. */
    private suspend fun parkedFromTwo(runtime: SubscriptionRuntime, more: suspend () -> Unit = {}) {
        repeat(3) { appender.append("x") }
        more()
        runtime.start(setOf(0, 1))
        eventually { inner.parked(ID, cart("x")) != null }
        failing.set(false)
    }

    @Test
    fun `a retry starts from the lowest version the ledger parks when it runs, not the one it was queued for`(): Unit =
        runBlocking {
            val runtime = runtime()
            parkedFromTwo(runtime)
            handled.versionsOf("x").assert().containsExactly(1)
            // The retry reads the entry three times: the runtime, looking up the worker of its partition; the worker,
            // as it queues the retry; and the run, in the lane. Before the third, a lower version of the aggregate
            // parks it, as one that failed while the retry waited would.
            reads.set(0)
            onRead = { read ->
                if (read == 3) {
                    val standing = checkNotNull(inner.parked(ID, cart("x")))
                    ParkedAggregates(inner).repark(standing.token, standing.copyWith(fromVersion = 1))
                }
            }

            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            handled.versionsOf("x").assert().containsExactly(1, 1, 2, 3)
        }

    @Test
    fun `a retry answers the parking made in its place while it waited, which it handles again (#8834)`(): Unit =
        runBlocking {
            val runtime = runtime()
            parkedFromTwo(runtime)
            val queued = checkNotNull(inner.parked(ID, cart("x")))
            // Before the run's own read in the lane (the third), the aggregate is parked anew in its place, as a
            // rejection read on another node parks it: what this run handles again answers that parking.
            reads.set(0)
            onRead = { read ->
                if (read == 3) {
                    val anew = queued.copyWith(
                        parkingId = "park-anew",
                        reason = "parked anew",
                        failedAt = queued.failedAt + 1,
                    )
                    ParkedAggregates(inner).repark(queued.token, anew).changed.assert().isTrue()
                }
            }

            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            inner.parked(ID, cart("x")).assert().isNull()
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `a retry leaves a parking made anew in another partition while it waited to that partition's worker`(): Unit =
        runBlocking {
            val runtime = runtime()
            parkedFromTwo(runtime)
            val queued = checkNotNull(inner.parked(ID, cart("x")))
            val elsewhere = queued.copyWith(
                parkingId = "park-elsewhere",
                partition = 1 - queued.partition,
                failedAt = queued.failedAt + 1,
            )
            reads.set(0)
            onRead = { read ->
                if (read == 3) {
                    ParkedAggregates(inner).repark(queued.token, elsewhere)
                        .changed.assert().isTrue()
                }
            }

            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)

            inner.parked(ID, cart("x"))!!.partition.assert().isEqualTo(elsewhere.partition)
            inner.parked(ID, cart("x"))!!.failedAt.assert().isEqualTo(elsewhere.failedAt)
        }

    @Test
    fun `a retry runs from the version it was queued for when the parking moved later meanwhile`(): Unit =
        runBlocking {
            val runtime = runtime()
            parkedFromTwo(runtime)
            val queued = checkNotNull(inner.parked(ID, cart("x")))
            // Before the run's own read, the parking it was queued for moves to a later version, at the same time.
            reads.set(0)
            onRead = { read ->
                if (read == 3) {
                    ParkedAggregates(inner).repark(queued.token, queued.copyWith(fromVersion = 3)).changed.assert()
                        .isTrue()
                }
            }

            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            inner.parked(ID, cart("x")).assert().isNull()
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `#9783 a retry a stop cancels answers not here and leaves the aggregate parked`(): Unit = runBlocking {
        val runtime = runtime()
        parkedFromTwo(runtime)
        val entered = CompletableDeferred<Unit>()
        // Held at the run's own read of the entry, in the lane (the third read): the stop cancels it there.
        reads.set(0)
        onRead = { read ->
            if (read == 3) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }

        val retrying = async { runCatching { runtime.retry(NAME, cart("x")) } }
        entered.await()
        runtime.stop()

        // As retry promises when the partition stops here: its caller leaves the request for the next owner.
        retrying.await().getOrThrow().assert().isEqualTo(RetryOutcome.NOT_HERE)
        inner.parked(ID, cart("x")).assert().isNotNull()
        handled.versionsOf("x").assert().containsExactly(1)
    }

    @Test
    fun `#10656 a retry a stop cancels while its resolution is told answers resolved, not parked again`(): Unit =
        runBlocking {
            val told = CompletableDeferred<ParkedAggregate>()
            val runtime = runtime(onResolved = {
                told.complete(it)
                awaitCancellation()
            })
            parkedFromTwo(runtime)
            val parked = checkNotNull(inner.parked(ID, cart("x")))

            val retrying = async { runCatching { runtime.retry(NAME, cart("x")) } }
            told.await().parkingId.assert().isEqualTo(parked.parkingId)
            // Told before it is answered: an operator's action that waits for the answer still holds the entry.
            retrying.isCompleted.assert().isFalse()
            runtime.stop()

            retrying.await().getOrThrow().assert().isEqualTo(RetryOutcome.RESOLVED)
            inner.parked(ID, cart("x")).assert().isNull()
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `#9783 a retry queued behind a running entry when the partition stops answers not here`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        holdingOne = entered
        val runtime = runtime()
        appender.append("x")
        runtime.start(setOf(0, 1))
        entered.await()
        // Parked by another writer while x's lane runs x1: the retry queues in that lane, behind x1.
        val partition = Partitioner.partitionOf(cart("x"), log.partitions)
        ParkedAggregates(inner).park(ParkedAggregate.of(ID, cart("x"), partition, 1, "parked elsewhere", 1)).changed
            .assert().isTrue()
        runtime.parkedExternally(ID, partition, cart("x"))
        val retrying = async { runCatching { runtime.retry(NAME, cart("x")) } }
        delay(200)
        retrying.isCompleted.assert().isFalse()
        runtime.stop()

        retrying.await().getOrThrow().assert().isEqualTo(RetryOutcome.NOT_HERE)
        inner.parked(ID, cart("x")).assert().isNotNull()
    }

    @Test
    fun `#10760 a named retry whose parking is resolved before it runs replays it, with the entries it held back`():
        Unit = runBlocking {
        val runtime = runtime()
        parkedFromTwo(runtime)
        val parkingId = inner.parked(ID, cart("x"))!!.parkingId
        val reached = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        // Held at the run's own read of the entry (the third read), which finds it resolved meanwhile.
        reads.set(0)
        onRead = { read ->
            if (read == 3) {
                reached.complete(Unit)
                go.await()
                ParkedAggregates(inner).resolve(checkNotNull(inner.parked(ID, cart("x"))).token)
            }
        }
        val retrying = async { runtime.retry(NAME, cart("x"), parkingId) }
        reached.await()
        // x4 arrives while the retry is queued: it waits behind it, never held by a parking nothing keeps (#9782).
        val x4 = appender.append("x")
        val partition = Partitioner.partitionOf(cart("x"), log.partitions)
        eventually {
            runtime.positions().first { it.partition == partition }.let { it.watermark >= x4 || it.inFlight > 0 }
        }
        go.complete(Unit)

        retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        eventually { 4 in handled.versionsOf("x") }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    @Test
    fun `#9782 a wait on an entry a running retry holds is answered as a parked aggregate's, and the retry handles it`():
        Unit = runBlocking {
        val sent = CopyOnWriteArrayList<WaitSignal>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sub = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x" && entry.version == 2) {
                if (failing.get()) error("x-2 is broken")
                entered.complete(Unit)
                release.await()
            }
            handled.record(entry)
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(sub),
            testOptions(maxAttempts = 1),
            signals = SignalSender { _, signal, _ -> sent += signal },
        ).also { started += it }
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0, 1))
        eventually { inner.parked(ID, cart("x")) != null }
        failing.set(false)
        val retrying = async { runtime.retry(NAME, cart("x")) }
        entered.await()

        val wait = Transport(
            WaitContext("w-3", Origin("shop", "node-1"), listOf(Hop.handled(NAME, "shop")), Long.MAX_VALUE),
        )
        appender.append("x", transport = wait)
        eventually { sent.any { it.waitId == "w-3" } }
        sent.single { it.waitId == "w-3" }.result.error!!.code.assert().isEqualTo(ResultCodes.SUBSCRIPTION_PARKED)

        release.complete(Unit)
        retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a retry whose run fails answers the failure, and its aggregate's lane goes on`(): Unit = runBlocking {
        val runtime = runtime()
        parkedFromTwo(runtime)
        // The run's own read of the entry, in the lane (the third read), fails once.
        reads.set(0)
        onRead = { read ->
            if (read == 3) {
                throw IllegalStateException("the ledger is unavailable")
            }
        }

        runCatching { runtime.retry(NAME, cart("x")) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java).hasMessage("the ledger is unavailable")
        inner.parked(ID, cart("x")).assert().isNotNull()

        // Bounded: a lane that ended would leave the next retry waiting.
        withTimeout(10.seconds) { runtime.retry(NAME, cart("x")) }.assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a retry does what its subscription does after it while the parking stands, and parks it again when that fails`():
        Unit = runBlocking {
        val after = CopyOnWriteArrayList<ParkedAggregate?>()
        val subscription = Subscription.builtIn(
            NAME,
            SubscriptionFilter("shop"),
            FunctionKind.SYSTEM,
            { entry ->
                if (entry.version == 2 && failing.get()) error("x-2 is broken")
                handled.record(entry)
            },
            afterRetry = { ref ->
                after += inner.parked(ID, ref)
                if (after.size == 1) error("what comes after it is broken")
            },
        )
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(subscription),
            testOptions(maxAttempts = 1),
        ).also { started += it }
        parkedFromTwo(runtime)
        // Only a retry does it.
        after.assert().isEmpty()

        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
        // Parked again from the last stream it handled, which the next retry handles again first.
        inner.parked(ID, cart("x"))!!.let {
            it.fromVersion.assert().isEqualTo(3)
            it.reason.assert().contains("IllegalStateException")
        }
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        after.map { it?.fromVersion }.assert().containsExactly(2, 3)
        inner.parked(ID, cart("x")).assert().isNull()
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 3)
    }

    @Test
    fun `what comes after a retry comes again once the retry read on to an entry held back meanwhile`(): Unit = runBlocking {
        // Another worker of the partition holds x4 back behind the parking, not taken off yet.
        comesAfterRetry { appender.append("x") }.assert().containsExactly(listOf(1, 2, 3), listOf(1, 2, 3, 4))
    }

    @Test
    fun `what comes after a retry comes once when the retry read on and found no further entry`(): Unit = runBlocking {
        comesAfterRetry {}.assert().containsExactly(listOf(1, 2, 3))
    }

    /**
     * The versions of `x` handled each time a retry did what its subscription does after one, the first of which comes
     * as [meanwhile] does and another worker says that it holds an entry back.
     */
    private suspend fun comesAfterRetry(meanwhile: suspend () -> Unit): List<List<Int>> {
        val after = CopyOnWriteArrayList<List<Int>>()
        val subscription = Subscription.builtIn(
            NAME,
            SubscriptionFilter("shop"),
            FunctionKind.SYSTEM,
            { entry ->
                if (entry.version == 2 && failing.get()) error("x-2 is broken")
                handled.record(entry)
            },
            afterRetry = { ref ->
                after += handled.versionsOf("x")
                if (after.size == 1) {
                    meanwhile()
                    inner.hold(ID, ref, through = 3L)
                }
            },
        )
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(subscription),
            testOptions(maxAttempts = 1),
        ).also { started += it }
        parkedFromTwo(runtime)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        inner.parked(ID, cart("x")).assert().isNull()
        return after
    }

    @Test
    fun `#10767 an entry held back between a retry's lease and its count is read before the parking is taken off`():
        Unit = runBlocking {
        val x4 = CompletableDeferred<Unit>()
        // This worker's own tail brings x4 only once told: what the ledger says is all its retry has to go by.
        val behind = object : EventLog by log {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> = log.tail(partition, after).onEach {
                if (it.stream.ref == cart("x") && it.stream.version == 4) x4.await()
            }
        }
        val counted = AtomicBoolean()
        val holding = object : FailureLedger by inner {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                val counts = before != null && after != null && after.retries == before.retries + 1
                if (counts && counted.compareAndSet(false, true)) {
                    // The retry has read x2 and x3 by now. Another worker of the partition holds x4 back.
                    inner.hold(ID, cart("x"), appender.append("x")).assert().isTrue()
                }
                return inner.replace(before, after)
            }
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            behind,
            InMemoryCheckpointStore(),
            holding,
            listOf(
                Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                    if (entry.version == 2 && failing.getAndSet(false)) error("x-2 fails once")
                    handled.record(entry)
                },
            ),
            testOptions(maxAttempts = 1).copyWith(
                parked = ParkedRetryOptions(
                    ParkedRetrySpec(initialBackoff = 1.milliseconds),
                    scanInterval = 5.milliseconds,
                ),
            ),
        ).also { started += it }
        repeat(3) { appender.append("x") }
        runtime.start(setOf(0, 1))

        eventually { counted.get() && inner.parked(ID, cart("x")) == null }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)

        // Its own copy, late, is one the retry handled.
        x4.complete(Unit)
        val partition = Partitioner.partitionOf(cart("x"), log.partitions)
        eventually { runtime.positions().first { it.partition == partition }.watermark >= appender.ends[partition]!! }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    @Test
    fun `a retry passes over a stream the subscription does not take, and handles those after it`(): Unit =
        runBlocking {
            val runtime = runtime(SubscriptionFilter("shop", events = setOf("$CART.Added")))
            // x4 is an event the subscription does not take; x5 one it does.
            parkedFromTwo(runtime) {
                appender.append("x", events = listOf(EventRecord("$CART.Removed", 1, "{}")))
                appender.append("x")
            }
            handled.versionsOf("x").assert().containsExactly(1)

            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            handled.versionsOf("x").assert().containsExactly(1, 2, 3, 5)
        }

    @Test
    fun `a live item popped as retry queues does not overtake the retry`(): Unit = runBlocking {
        val count = 64
        val ids = (1..count).map { "r-$it" }
        val failedOnce = ConcurrentHashMap.newKeySet<String>()
        val parked = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        ids.forEach { parked[it] = CompletableDeferred() }
        val raceLedger = object : FailureLedger by inner {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
                inner.replace(before, after).also {
                    if (before == null && after != null) parked[after.ref.id]?.complete(Unit)
                }
        }
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.version == 2 && failedOnce.add(entry.ref.id)) {
                error("${entry.ref.id}-2 fails once")
            }
            handled.record(entry)
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            raceLedger,
            listOf(subscription),
            testOptions(maxAttempts = 1, stopTimeout = 100.milliseconds).copyWith(
                systemic = SystemicFailureOptions(failingAggregates = Int.MAX_VALUE),
            ),
        ).also { started += it }
        // Queue v1..v4 together so v3 and v4 are already queued behind v2 in each aggregate's lane when v2 parks.
        ids.forEach { id -> repeat(4) { appender.append(id) } }
        runtime.start(setOf(0, 1))
        // Fire retry on Dispatchers.Default the instant each park hits the ledger, racing AggregateLanes popping v3.
        val retries = ids.map { id ->
            async(Dispatchers.Default) {
                parked.getValue(id).await()
                while (runtime.retry(NAME, cart(id)) != RetryOutcome.RESOLVED) {
                    // Wait if retry ran just before the worker recorded parking in memory.
                }
            }
        }
        withTimeout(10.seconds) { retries.awaitAll() }
        eventually { ids.all { handled.versionsOf(it).size >= 4 } }
        ids.forEach { id ->
            handled.versionsOf(id).assert().containsExactly(1, 2, 3, 4)
        }
    }

    @Test
    fun `a retry past an unrecorded entry runs after the earlier entry a catch-up brings (#8967)`(): Unit =
        runBlocking {
            repeat(3) { appender.append("x") }
            val partition = Partitioner.partitionOf(cart("x"), log.partitions)
            ParkedAggregates(inner).park(
                ParkedAggregate.of(ID, cart("x"), partition, fromVersion = 2, reason = "down", failedAt = 1L),
            )
            val tailGate = CompletableDeferred<Unit>()
            val gatedLog = object : EventLog by log {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
                    log.tail(partition, after).onStart { tailGate.await() }
            }
            val sub = Subscription.messages(NAME, "shop") { entry ->
                handled.record(entry)
                if (entry.ref.id == "x" && entry.version == 2) HandledEntry.UNRECORDED else HandledEntry.NOTHING
            }
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                gatedLog,
                InMemoryCheckpointStore(),
                ledger,
                listOf(sub),
                testOptions(maxAttempts = 1, checkpointInterval = 1.hours),
            ).also { started += it }
            runtime.start(setOf(0, 1))

            // Before the live tail emits v1, the retry starts nothing: v2 is never handled ahead of it (#10759).
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.NOT_HERE)
            handled.versionsOf("x").assert().isEmpty()

            // Then it runs v2 (unrecorded), waits for the checkpoint past it, runs v3 and resolves without deadlock.
            tailGate.complete(Unit)
            withTimeout(10.seconds) {
                while (runtime.retry(NAME, cart("x")) != RetryOutcome.RESOLVED) delay(2)
            }
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `an unrecorded retry signals its wait hop with what it derived and draining the queued copy sends nothing (#8967)`():
        Unit = runBlocking {
        val sent = CopyOnWriteArrayList<WaitSignal>()
        val signals = SignalSender { _, signal, _ -> sent += signal }
        val sub = Subscription.messages(NAME, "shop") { entry ->
            if (entry.ref.id == "x" && entry.version == 2 && failing.get()) error("x-2 is broken")
            handled.record(entry)
            if (entry.ref.id == "x" && entry.version == 3) {
                HandledEntry(derived = listOf("d-1"), unrecorded = true)
            } else {
                HandledEntry.NOTHING
            }
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(sub),
            testOptions(maxAttempts = 1, checkpointInterval = 1.hours),
            signals = signals,
        ).also { started += it }
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0, 1))
        eventually { inner.parked(ID, cart("x")) != null }
        failing.set(false)
        // Held at its own read of the entry, the third, the retry has not started: x's new entries queue behind it
        // rather than being held (#9782).
        val currentEntryReached = CompletableDeferred<Unit>()
        val currentEntryContinue = CompletableDeferred<Unit>()
        reads.set(0)
        onRead = { read ->
            if (read == 3) {
                currentEntryReached.complete(Unit)
                currentEntryContinue.await()
            }
        }
        val retrying = async { runtime.retry(NAME, cart("x")) }
        currentEntryReached.await()

        // Enqueue v3 (with a wait hop targeting this subscription) and v4 behind the active retry in x's lane.
        fun waitFor(waitId: String) =
            Transport(WaitContext(waitId, Origin("shop", "node-1"), listOf(Hop.handled(NAME, "shop")), Long.MAX_VALUE))
        appender.append("x", transport = waitFor("w-v3"))
        appender.append("x", transport = waitFor("w-v4"))
        val partition = Partitioner.partitionOf(cart("x"), log.partitions)
        eventually {
            runtime.positions().firstOrNull { it.partition == partition }?.inFlight == 2
        }

        currentEntryContinue.complete(Unit)
        withTimeout(10.seconds) { retrying.await() }.assert().isEqualTo(RetryOutcome.RESOLVED)
        eventually { sent.any { it.waitId == "w-v4" } }
        val v3Signals = sent.filter { it.waitId == "w-v3" }
        v3Signals.assert().hasSize(1)
        v3Signals.single().result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        v3Signals.single().result.derived.assert().containsExactly("d-1")
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    private companion object {
        const val NAME = "retrying"
        val ID = SubscriptionId("shop", NAME)
    }
}
