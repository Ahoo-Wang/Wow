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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * A write of the failure ledger that threw may have been applied, its answer lost: what a skip discarded is not handled
 * (#10877), a retry handles its events once, and a parking a worker wrote is its own (#10879). `x1` parks its
 * aggregate, its cause then mended; the parked retries are an hour away, so what handles it is the runtime's own doing.
 */
class LostLedgerAnswerTest {
    /** What befalls a write: applied and answered, applied and its answer lost, or refused. */
    enum class Fate { ANSWERED, LOST, REFUSED }

    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val handled = Handled()
    private val failing = AtomicBoolean(true)
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()
    private val notices = CopyOnWriteArrayList<ParkedNotice>()
    private val scans = AtomicInteger()

    /** What befalls the next resolve, and the next park, of the ledger. */
    private val resolveMeets = AtomicReference(Fate.ANSWERED)
    private val parkMeets = AtomicReference(Fate.ANSWERED)

    /** Run once, before the ledger is next told of an entry held back. */
    private val beforeHold = AtomicReference<(suspend () -> Unit)?>()

    /** An entry whose removal the next reads do not see yet, as many as [unseen] says: a write waits until it is seen. */
    @Volatile
    private var removed: ParkedAggregate? = null
    private val unseen = AtomicInteger()

    /** Run once, before the next read that sees the ledger as it is, and before a retry next reads the log. */
    private val beforeRead = AtomicReference<(suspend () -> Unit)?>()
    private val beforeLogRead = AtomicReference<(suspend () -> Unit)?>()

    /** While set, the scans wait for it. */
    private val scansWait = AtomicReference<CompletableDeferred<Unit>?>()

    /** How many reads miss the removal by the resolve whose answer is lost next. */
    private val unseenOnceLost = AtomicInteger()

    private suspend fun <T> befalling(fate: AtomicReference<Fate>, write: suspend () -> T): T {
        val befalls = fate.getAndSet(Fate.ANSWERED)
        if (befalls == Fate.REFUSED) error("The ledger refused the connection.")
        return write().also { if (befalls == Fate.LOST) error("The connection broke before the answer.") }
    }

    private val ledger = object : FailureLedger by inner {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> {
            scans.incrementAndGet()
            scansWait.get()?.await()
            return inner.due(subscription, partitions, now, after, limit)
        }

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            removed?.takeIf { unseen.getAndDecrement() > 0 }?.let { return it }
            beforeRead.getAndSet(null)?.invoke()
            return inner.row(subscription, ref)
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean = when {
            before == null && after != null -> befalling(parkMeets) { inner.replace(null, after) }
            before != null && endsParking(before, after) -> {
                unseen.set(0)
                befalling(resolveMeets) {
                    inner.replace(before, after).also { ok ->
                        if (ok) {
                            unseenOnceLost.getAndSet(0).takeIf { it > 0 }?.let {
                                removed = before
                                unseen.set(it)
                            }
                        }
                    }
                }
            }

            else -> inner.replace(before, after)
        }

        override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
            beforeHold.getAndSet(null)?.invoke()
            return inner.hold(subscription, ref, through)
        }
    }

    private val entries = object : EventLog by log {
        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
            beforeLogRead.getAndSet(null)?.invoke()
            emitAll(log.readEntries(ref, fromVersion, toVersion))
        }
    }

    /** A runtime whose scans run every [scan]: an hour for a test in which no scan may act. */
    private fun runtime(scan: Duration = 1.hours) = SubscriptionRuntime(
        testGroup("group"),
        entries,
        InMemoryCheckpointStore(),
        ledger,
        listOf(
            Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                if (entry.version == 1 && failing.get()) error("x1 is broken")
                handled.record(entry)
            },
        ),
        testOptions(maxAttempts = 1).copyWith(
            parked = ParkedRetryOptions(ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours), scanInterval = scan),
        ),
        notifier = ParkedNotifier { notices += it },
    ).also { started += it }

    @AfterEach
    fun stop(): Unit = runBlocking { started.forEach { it.stop() } }

    private suspend fun passed(runtime: SubscriptionRuntime) =
        eventually { runtime.positions().single().watermark >= appender.ends.getValue(0) }

    /** `x` parked from version 1 on [runtime], [held] of its later events held back behind it, its cause mended since. */
    private suspend fun parked(runtime: SubscriptionRuntime, held: Int = 1): ParkedAggregate {
        appender.append("x")
        runtime.start(setOf(0))
        eventually { inner.parked(ID, X) != null }
        repeat(held) { appender.append("x") }
        passed(runtime)
        failing.set(false)
        return checkNotNull(inner.parked(ID, X))
    }

    /** More scans than an aggregate that held an entry back waits for its next check. */
    private suspend fun afterScans() {
        val from = scans.get()
        eventually { scans.get() >= from + ParkStates.RECHECK.toInt() + 5 }
    }

    private suspend fun SubscriptionRuntime.operatorSkips(parking: ParkedAggregate): ParkedOps.Outcome =
        ParkedOps.of(listOf(this)).skip(ID, X, parking.parkingId)

    /** The operator's skip of [parking], which the ledger applies: the operator is told it failed. */
    private suspend fun SubscriptionRuntime.skipLosesItsAnswer(parking: ParkedAggregate) {
        resolveMeets.set(Fate.LOST)
        val failure = runCatching { operatorSkips(parking) }.exceptionOrNull()
        checkNotNull(failure).message.assert().isEqualTo("The connection broke before the answer.")
        inner.parked(ID, X).assert().isNull()
    }

    /** The operator's skip of [parking], which the ledger does not apply: the operator is told it failed. */
    private suspend fun SubscriptionRuntime.skipIsRefused(parking: ParkedAggregate) {
        resolveMeets.set(Fate.REFUSED)
        runCatching { operatorSkips(parking) }.isFailure.assert().isTrue()
        inner.parked(ID, X)!!.failedAt.assert().isEqualTo(parking.failedAt)
    }

    /** `x`'s next event is handled as it comes, and alone of what `x` had by then: nothing holds the aggregate back. */
    private suspend fun handlesOnly(runtime: SubscriptionRuntime, version: Int) {
        handled.versionsOf("x").assert().isEmpty()
        appender.append("x")
        passed(runtime)
        handled.versionsOf("x").assert().containsExactly(version)
        inner.parked(ID, X).assert().isNull()
    }

    @Test
    fun `a scan that finds the entry gone replays nothing of what the skip discarded`(): Unit = runBlocking {
        val runtime = runtime(scan = SCAN)
        val parking = parked(runtime)

        runtime.skipLosesItsAnswer(parking)
        // Asked again, the skip finds nothing parked, which is so: the first one took it.
        runtime.operatorSkips(parking).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        afterScans()

        handlesOnly(runtime, version = 3)
    }

    @Test
    fun `an entry whose removal is seen only later is taken for skipped once it is`(): Unit = runBlocking {
        val runtime = runtime(scan = SCAN)
        val parking = parked(runtime)
        // The reads after the write still see the entry, those of the scans among them.
        unseenOnceLost.set(Int.MAX_VALUE)
        runtime.skipLosesItsAnswer(parking)
        afterScans()
        unseen.set(0)
        afterScans()

        handlesOnly(runtime, version = 3)
    }

    @Test
    fun `the aggregate's next event finds the entry gone and is handled, without the one skipped`(): Unit = runBlocking {
        val runtime = runtime()
        val parking = parked(runtime, held = 0)

        runtime.skipLosesItsAnswer(parking)

        handlesOnly(runtime, version = 2)
    }

    @Test
    fun `an event that waited for the ledger as the skip failed is discarded, one taken since is handled`(): Unit =
        runBlocking {
            val runtime = runtime()
            val parking = parked(runtime, held = 0)
            val telling = CompletableDeferred<Unit>()
            val told = CompletableDeferred<Unit>()
            beforeHold.set {
                telling.complete(Unit)
                told.await()
            }
            appender.append("x")
            telling.await()

            runtime.skipLosesItsAnswer(parking)
            appender.append("x")
            eventually { runtime.positions().single().inFlight == 2 }
            told.complete(Unit)
            passed(runtime)

            handled.versionsOf("x").assert().containsExactly(3)
            inner.parked(ID, X).assert().isNull()
        }

    @Test
    fun `a second skip that finds the entry gone as it runs ends the first`(): Unit = runBlocking {
        val runtime = runtime()
        val parking = parked(runtime)
        runtime.skipLosesItsAnswer(parking)

        // Its reads still see the entry; its write waits for the first one's, and finds nothing.
        removed = parking
        unseen.set(Int.MAX_VALUE)
        runtime.operatorSkips(parking).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)

        handlesOnly(runtime, version = 3)
    }

    @Test
    fun `#10958 a second skip that meets another parking leaves it standing after an unanswered skip`(): Unit =
        runBlocking {
            val runtime = runtime()
            val parking = parked(runtime)
            runtime.skipLosesItsAnswer(parking)

            // Another parking lands before the second skip runs; the second skip's reads still see the first parking,
            // so it reaches ParkedSkipRun, whose write meets the new parking and must leave it standing.
            val newer = parking.copyWith(parkingId = "newer-parking-id", failedAt = parking.failedAt + 1)
            ParkedAggregates(inner).park(newer).changed.assert().isTrue()
            removed = parking
            unseen.set(Int.MAX_VALUE)
            runtime.operatorSkips(parking).assert().isEqualTo(ParkedOps.Outcome.STALE)

            appender.append("x")
            passed(runtime)
            handled.versionsOf("x").assert().isEmpty()
            inner.parked(ID, X)!!.failedAt.assert().isEqualTo(newer.failedAt)
            runtime.retry(NAME, X).assert().isEqualTo(RetryOutcome.RESOLVED)
            // x1, which the new parking names, and x3, which it held back; x2 stays skipped, as the first skip left it.
            handled.versionsOf("x").assert().containsExactly(1, 3)
        }

    /** What an operator's retry reads of the entry: [reads] times that it stands, then that it is gone, or nothing. */
    enum class RetryReads(val reads: Int, val fails: Boolean = false) {
        GONE(0),
        GONE_AS_IT_RUNS(2),
        FAILED_AS_IT_RUNS(2, fails = true),
    }

    @ParameterizedTest
    @EnumSource(RetryReads::class)
    fun `a retry that finds the entry gone handles nothing of what the skip discarded`(reads: RetryReads): Unit =
        runBlocking {
            val runtime = runtime()
            val parking = parked(runtime)
            runtime.skipLosesItsAnswer(parking)

            removed = parking
            unseen.set(reads.reads)
            if (reads.fails) beforeRead.set { error(UNREAD) }
            val retried = runCatching { runtime.retry(NAME, X) }
            retried.isFailure.assert().isEqualTo(reads.fails)
            retried.onSuccess { it.assert().isEqualTo(RetryOutcome.NOT_PARKED) }

            handlesOnly(runtime, version = 3)
        }

    private suspend fun resolveStanding() {
        inner.parked(ID, X)?.let { ParkedAggregates(inner).resolve(it.token) }
    }

    @Test
    fun `a skip of a parking put back holds though its replay cannot read the ledger`(): Unit = runBlocking {
        val runtime = runtime(scan = SCAN)
        parked(runtime, held = 0)
        val scanning = CompletableDeferred<Unit>()
        scansWait.set(scanning)
        val seen = scans.get()
        eventually { scans.get() > seen }
        // Gone behind the worker, which puts it back as the next event comes, to be replayed by the next scan.
        resolveStanding()
        appender.append("x")
        passed(runtime)
        runtime.skipLosesItsAnswer(checkNotNull(inner.parked(ID, X)))

        beforeRead.set { error(UNREAD) }
        scansWait.set(null)
        scanning.complete(Unit)
        eventually { beforeRead.get() == null }
        afterScans()

        handlesOnly(runtime, version = 3)
    }

    @Test
    fun `a skip the ledger refused discards nothing, though the entry goes later`(): Unit = runBlocking {
        val runtime = runtime()
        val parking = parked(runtime)
        runtime.skipIsRefused(parking)
        // The ledger is told of x3: the entry stands, so the skip did not take it off.
        appender.append("x")
        passed(runtime)

        resolveStanding()
        appender.append("x")
        passed(runtime)

        // Parked again, all of it, as any parking deleted behind the worker.
        inner.parked(ID, X)!!.fromVersion.assert().isEqualTo(1)
        runtime.retry(NAME, X).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    /** How the ledger is told of `x2` while a retry is about: asked before it was queued, as it runs, or parked anew. */
    enum class Told { ASKED_BEFORE, AS_IT_RUNS, BY_PARKING_ANEW }

    @ParameterizedTest
    @EnumSource(Told::class)
    fun `a skip the ledger refused discards nothing it was told of since, though a retry failed`(told: Told): Unit =
        runBlocking {
            val runtime = runtime()
            runtime.skipIsRefused(parked(runtime, held = 0))
            val (asking, ask) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            if (told == Told.ASKED_BEFORE) {
                beforeHold.set {
                    asking.complete(Unit)
                    ask.await()
                }
                appender.append("x")
                asking.await()
            }
            val (reading, read) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            beforeLogRead.set {
                reading.complete(Unit)
                read.await()
                error("The log did not answer.")
            }
            val retry = async { runCatching { runtime.retry(NAME, X) } }
            reading.await()
            if (told == Told.BY_PARKING_ANEW) resolveStanding()
            if (told == Told.ASKED_BEFORE) ask.complete(Unit) else appender.append("x")
            passed(runtime)
            read.complete(Unit)
            retry.await().isFailure.assert().isTrue()

            resolveStanding()
            appender.append("x")
            passed(runtime)

            inner.parked(ID, X)!!.fromVersion.assert().isEqualTo(1)
            runtime.retry(NAME, X).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `a retry that finds the entry gone replays it when the ledger answered since the refused skip`(): Unit =
        runBlocking {
            val runtime = runtime()
            val parking = parked(runtime, held = 0)
            runtime.skipIsRefused(parking)
            val (asking, ask) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            beforeHold.set {
                asking.complete(Unit)
                ask.await()
            }
            appender.append("x")
            asking.await()

            // The retry is queued by reads that find the entry; as it runs, the ledger has been told of x2, and the
            // entry then went.
            removed = parking
            unseen.set(RetryReads.GONE_AS_IT_RUNS.reads)
            beforeRead.set {
                ask.complete(Unit)
                passed(runtime)
                resolveStanding()
            }
            runtime.retry(NAME, X).assert().isEqualTo(RetryOutcome.RESOLVED)

            handled.versionsOf("x").assert().containsExactly(1, 2)
        }

    @ParameterizedTest
    @EnumSource(Fate::class)
    fun `a retry handles its events once, whatever befalls its resolve`(fate: Fate): Unit = runBlocking {
        val runtime = runtime(scan = SCAN)
        val parking = parked(runtime)
        resolveMeets.set(fate)

        runtime.retry(NAME, X, parking.parkingId).assert().isEqualTo(RetryOutcome.RESOLVED)
        afterScans()

        handled.versionsOf("x").assert().containsExactly(1, 2)
        inner.parked(ID, X).assert().isNull()
    }

    @ParameterizedTest
    @EnumSource(Fate::class)
    fun `a parking gone is replayed, whatever befalls the write a scan puts it back by`(fate: Fate) = runBlocking {
        val runtime = runtime(scan = SCAN)
        parked(runtime)
        parkMeets.set(fate)
        resolveStanding()

        eventually { handled.versionsOf("x") == listOf(1, 2) }
    }

    @ParameterizedTest
    @EnumSource(Fate::class)
    fun `a parking gone is replayed, whatever befalls the write an entry held back puts it back by`(fate: Fate): Unit =
        runBlocking {
            val runtime = runtime(scan = SCAN)
            parked(runtime, held = 0)
            parkMeets.set(fate)
            resolveStanding()
            appender.append("x")

            eventually { handled.versionsOf("x") == listOf(1, 2) }
        }

    @ParameterizedTest
    @EnumSource(Fate::class)
    fun `a new parking is told once, whatever befalls its write`(fate: Fate): Unit = runBlocking {
        parkMeets.set(fate)
        val runtime = runtime(scan = SCAN)
        parked(runtime)
        afterScans()

        notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
    }

    private companion object {
        const val NAME = "skipping"
        const val UNREAD = "The ledger did not answer the read."
        val SCAN = 5.milliseconds
        val ID = SubscriptionId("shop", NAME)
        val X = cart("x")
    }
}
