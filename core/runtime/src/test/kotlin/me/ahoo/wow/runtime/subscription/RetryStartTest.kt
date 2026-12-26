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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a retry of a parked aggregate starts behind (#10759): every entry of the aggregate before the parked one,
 * whether the source was not read up to it yet or its lane has not come to it. A parking the subscription did not make
 * in this run, an import's from 9.x say, stands in the ledger before the entries under it are handled.
 */
class RetryStartTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val handled = Handled()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** The scans' reads of what is due: one a scan. */
    private val scans = AtomicInteger()
    private val ledger = object : FailureLedger by inner {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> =
            inner.due(subscription, partitions, now, after, limit).also { scans.incrementAndGet() }
    }

    /** How often the log was asked where a version lies. */
    private val positionsAsked = AtomicInteger()
    private val counted = object : EventLog by log {
        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
            log.positionOf(ref, version).also { positionsAsked.incrementAndGet() }
    }

    /** What holds the log's tail, while set; reads of one aggregate go on. */
    private val gate = CompletableDeferred<Unit>()
    private val gated = object : EventLog by log {
        override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
            log.tail(partition, after).onStart { gate.await() }
    }

    private fun runtime(
        subscription: Subscription = subscription { },
        log: EventLog = this.log,
        maxInFlight: Int = 1_024,
        scan: Duration = 1.hours,
    ) = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        testOptions(maxInFlight = maxInFlight, maxAttempts = 1, stopTimeout = 100.milliseconds)
            .copyWith(parked = ParkedRetryOptions(scanInterval = scan)),
    ).also { started += it }

    /** Runs [before] on each entry, then records it as handled. */
    private fun subscription(before: suspend (SubscribedEntry) -> Unit) =
        Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            before(entry)
            handled.record(entry)
        }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    /** `x` parked from version [from], retried [retries] times, by a failure this subscription never met. */
    private fun parking(from: Int, retries: Int = 0) = ParkedAggregate.of(
        ID,
        cart("x"),
        partition = 0,
        fromVersion = from,
        reason = "imported",
        failedAt = 1L,
        retries = retries,
        lastRetryAt = 2L.takeIf { retries > 0 },
    )

    /** Appends `x` at 1 to [versions], parked in the ledger from version [from]. */
    private suspend fun parkedElsewhere(from: Int, versions: Int, retries: Int = 0) {
        repeat(versions) { appender.append("x") }
        ParkedAggregates(inner).park(parking(from, retries)).changed.assert().isTrue()
    }

    /** Waits until [runtime] took everything appended, whatever of it is not complete. */
    private suspend fun taken(runtime: SubscriptionRuntime) {
        val end = appender.ends.getValue(0)
        eventually { runtime.positions().single().let { it.watermark + it.inFlight >= end } }
    }

    /** Waits until a retry of `x` is in its lane: only then does what waits for it, as an external park does, suspend. */
    private suspend fun CoroutineScope.queued(runtime: SubscriptionRuntime) = eventually {
        launch(start = CoroutineStart.UNDISPATCHED) { runtime.awaitRetry(NAME, 0, cart("x")) }.isActive
    }

    @Test
    fun `a retry asked before the source is read up to the parked version starts nothing`(): Unit = runBlocking {
        parkedElsewhere(from = 2, versions = 3)
        val runtime = runtime(log = gated)
        runtime.start(setOf(0))

        // Left to a request, as a retry on a node that does not own the partition is.
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.NOT_HERE)
        handled.versionsOf("x").assert().isEmpty()
        inner.parked(ID, cart("x")).assert().isNotNull()

        gate.complete(Unit)
        taken(runtime)
        eventually { handled.versionsOf("x") == listOf(1) }
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    /** Waits until a scan that began after this ran whole, and what it started had a scan more to act. */
    private suspend fun scannedAgain() {
        val from = scans.get()
        eventually { scans.get() >= from + 3 }
    }

    /** `x`, due for a retry a scan starts, stays as it was read while `slow` fills the window before it. */
    private suspend fun leftAsReadWhileTheBacklogIsRead(retries: Int = 0, request: LedgerRequest? = null) {
        val slow = CompletableDeferred<Unit>()
        appender.append("slow")
        appender.append("a")
        parkedElsewhere(from = 2, versions = 3, retries = retries)
        request?.let {
            ParkedAggregates(inner).request(checkNotNull(inner.parked(ID, cart("x"))).token, it)
                .afterOrNull.assert().isNotNull()
        }
        val asRead = inner.parked(ID, cart("x"))
        val runtime = runtime(
            subscription { if (it.ref.id == "slow") slow.await() },
            log = counted,
            maxInFlight = 2,
            scan = 10.milliseconds,
        )
        runtime.start(setOf(0))
        eventually { handled.versionsOf("a").size == 1 }
        scannedAgain()

        // Neither claimed nor spent: the entry is the revision read before the runtime started.
        inner.parked(ID, cart("x")).assert().isEqualTo(asRead)
        handled.versionsOf("x").assert().isEmpty()
        // Where it lies never changes: no scan asks the log again.
        positionsAsked.get().assert().isEqualTo(1)

        slow.complete(Unit)
        eventually { inner.parked(ID, cart("x")) == null }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `an automatic retry that is due waits for the source to be read up to it, spending none`(): Unit =
        runBlocking { leftAsReadWhileTheBacklogIsRead(retries = 1) }

    @Test
    fun `an operator's request waits for the source to be read up to it, unclaimed`(): Unit =
        runBlocking { leftAsReadWhileTheBacklogIsRead(request = LedgerRequest.RETRY) }

    /** `x`, due for a retry a scan starts, stays as it was read while entries before it are in its lane. */
    private suspend fun leftAsReadWhileItsLaneIsBusy(retries: Int = 0, request: LedgerRequest? = null) {
        parkedElsewhere(from = 3, versions = 4, retries = retries)
        request?.let {
            ParkedAggregates(inner).request(checkNotNull(inner.parked(ID, cart("x"))).token, it)
                .afterOrNull.assert().isNotNull()
        }
        val asRead = checkNotNull(inner.parked(ID, cart("x")))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = runtime(
            subscription {
                if (it.version == 2) {
                    entered.complete(Unit)
                    release.await()
                }
            },
            scan = 10.milliseconds,
        )
        runtime.start(setOf(0))
        entered.await()
        taken(runtime)
        scannedAgain()

        // Were x2 to fail, it would park x anew: a retry leased by now would lose its lease, and run nothing. What x3
        // and x4 held back behind it changed is the revision, and how far it holds entries back.
        inner.parked(ID, cart("x"))!!.copyWith(revision = asRead.revision, heldThrough = asRead.heldThrough)
            .assert().isEqualTo(asRead)

        release.complete(Unit)
        eventually { inner.parked(ID, cart("x")) == null }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    @Test
    fun `an automatic retry that is due waits for the earlier entries in its lane, spending none`(): Unit =
        runBlocking { leftAsReadWhileItsLaneIsBusy(retries = 1) }

    @Test
    fun `an operator's request waits for the earlier entries in its lane, unclaimed`(): Unit =
        runBlocking { leftAsReadWhileItsLaneIsBusy(request = LedgerRequest.RETRY) }

    @Test
    fun `a retry runs behind the aggregate's earlier entries queued in its lane`(): Unit = runBlocking {
        parkedElsewhere(from = 3, versions = 4)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = runtime(
            subscription {
                if (it.version == 1) {
                    entered.complete(Unit)
                    release.await()
                }
            },
        )
        runtime.start(setOf(0))
        entered.await()
        taken(runtime)

        // x1 runs and x2 waits behind it as the retry is queued.
        val retrying = async { runtime.retry(NAME, cart("x")) }
        queued(runtime)
        release.complete(Unit)

        retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    @Test
    fun `a retry runs behind the earlier entries a run puts back in the lane`(): Unit = runBlocking {
        parkedElsewhere(from = 4, versions = 5)
        val takenAll = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val failed = AtomicBoolean()
        val subscription = Subscription.batching(
            NAME,
            SubscriptionFilter("shop"),
            maxRun = 8,
            runHandler = { run ->
                takenAll.await()
                if (run.size > 1 && failed.compareAndSet(false, true)) {
                    // The run ends at its first entry: the entries after it go back in the lane.
                    entered.complete(Unit)
                    release.await()
                    RunHandled(0, IllegalStateException("the run fails"))
                } else {
                    run.forEach { handled.record(it.entry) }
                    RunHandled(run.size, null)
                }
            },
        ) { handled.record(it) }
        val runtime = runtime(subscription)
        runtime.start(setOf(0))
        taken(runtime)
        takenAll.complete(Unit)
        entered.await()

        val retrying = async { runtime.retry(NAME, cart("x")) }
        queued(runtime)
        release.complete(Unit)

        retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 5)
    }

    @Test
    fun `an earlier entry that fails while the retry waits behind it is where the retry starts`(): Unit = runBlocking {
        parkedElsewhere(from = 3, versions = 4)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val failing = AtomicBoolean(true)
        val runtime = runtime(
            subscription {
                if (it.version == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                if (it.version == 2 && failing.compareAndSet(true, false)) error("x-2 fails once")
            },
        )
        runtime.start(setOf(0))
        entered.await()
        taken(runtime)

        val retrying = async { runtime.retry(NAME, cart("x")) }
        queued(runtime)
        release.complete(Unit)

        retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
        inner.parked(ID, cart("x")).assert().isNull()
    }

    @Test
    fun `a retry of a parking resolved elsewhere replays nothing before the source is read up to it`(): Unit =
        runBlocking {
            parkedElsewhere(from = 2, versions = 3)
            val runtime = runtime(log = gated, scan = 10.milliseconds)
            runtime.start(setOf(0))
            ParkedAggregates(inner).resolve(checkNotNull(inner.parked(ID, cart("x"))).token)
                .removedOrNull.assert().isNotNull()

            // Parked again as one resolved elsewhere is, it waits for the backlog as any retry does.
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.NOT_HERE)
            inner.parked(ID, cart("x"))!!.fromVersion.assert().isEqualTo(2)
            handled.versionsOf("x").assert().isEmpty()

            // The scan replays it once the source is read up to it.
            gate.complete(Unit)
            eventually { handled.versionsOf("x").size == 3 }
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `a retry whose turn comes as its worker stops answers not here, and runs nothing`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val worker = SubscriptionWorker(
                testGroup("group"),
                subscription { },
                partition = 0,
                LogSource(log),
                ledger,
                testOptions(),
                Clock.systemUTC(),
                scope,
                SignalSender.NONE,
                checkpoint = 0L,
                parked = emptyMap(),
            )
            // The stop emptied the lane, the entries before the retry with it: the next owner handles both in order.
            worker.abandon()
            val retry = LaneItem.Retry(parking(from = 2), CompletableDeferred(), acceptGaps = false)

            WorkerParkCoordinator(worker).wentBehindEarlier(retry, AggregateLanes.Lane(cart("x"), ArrayDeque()))
                .assert().isTrue()
            retry.result.await().assert().isEqualTo(RetryOutcome.NOT_HERE)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val NAME = "retried"
        val ID = SubscriptionId("shop", NAME)
    }
}
