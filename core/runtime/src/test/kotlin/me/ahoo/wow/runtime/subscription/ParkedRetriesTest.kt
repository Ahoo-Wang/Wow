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

import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The long-horizon retries of parked entries: by their spec's backoff, on the partition's owner. */
class ParkedRetriesTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val clock = TestClock()
    private val handled = Handled()
    private val notices = CopyOnWriteArrayList<ParkedNotice>()
    private val notifier = ParkedNotifier { notices += it }

    /** The attempts at x's version 2, and how many of them fail before one succeeds. */
    private val attempts = AtomicInteger()
    private val failures = AtomicInteger(Int.MAX_VALUE)

    /** While set, an attempt at x's version 2 waits for it to complete. */
    private val gate = AtomicReference<CompletableDeferred<Unit>?>()
    private val waiting = AtomicBoolean()

    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        if (entry.ref.id == "x" && entry.version == 2) {
            val attempt = attempts.incrementAndGet()
            gate.get()?.let {
                waiting.set(true)
                it.await()
            }
            if (attempt <= failures.get()) error("x-2 fails (attempt $attempt)")
        }
        handled.record(entry)
    }

    private val spec = ParkedRetrySpec(maxRetries = 3, initialBackoff = 1.seconds, claimTtl = 1.seconds)

    /** The reads of the due entries the runtimes' scans made: each scan reads them at least once. */
    private val scans = AtomicInteger()

    private fun runtime(
        spec: ParkedRetrySpec = this.spec,
        ledger: FailureLedger = this.ledger,
        log: EventLog = this.log,
        checkpoints: CheckpointStore = this.checkpoints,
    ) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        scanned(ledger),
        listOf(subscription),
        testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 5.milliseconds)),
        clock,
        notifier = notifier,
    )

    private val all = setOf(0, 1)

    private suspend fun parked(): ParkedAggregate? = ledger.parked(SubscriptionId("shop", NAME), cart("x"))

    /** x1 x2 y1: x parks at version 2 after its one in-process attempt. */
    private suspend fun parkX(runtime: SubscriptionRuntime, partitions: Set<Int> = all) {
        listOf("x", "x", "y").forEach { appender.append(it) }
        runtime.start(partitions)
        eventually { parked() != null && attempts.get() == 1 }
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

    /**
     * Waits three more scans, then asserts x's version 2 was attempted [expected] times in all. Three, not two: a retry
     * a scan hands to the worker runs in its own coroutine, maybe after the next scan starts.
     */
    private suspend fun attemptedAfterScans(expected: Int) {
        val from = scans.get()
        eventually { scans.get() >= from + 3 }
        attempts.get().assert().isEqualTo(expected)
    }

    @Test
    fun `a handler that fails and then succeeds recovers automatically by the backoff after parking`(): Unit =
        runBlocking {
            failures.set(3)
            val runtime = runtime()
            parkX(runtime)
            parked()!!.retries.assert().isEqualTo(0)
            // The first retry is due a second after the failure: the scans schedule it, and pass it over until then.
            attemptedAfterScans(1)
            parked()!!.let { it.nextAttemptAt.assert().isEqualTo(it.failedAt + 1_000) }

            clock.advance(1.seconds)
            // Claimed, and parked anew: the scans schedule the next one only from then on.
            eventually { attempts.get() == 2 && parked()?.failedAt == clock.millis() }
            val first = parked()!!
            first.retries.assert().isEqualTo(1)
            first.lastRetryAt.assert().isEqualTo(clock.millis())
            first.nextRetryAt(spec).assert().isEqualTo(clock.millis() + 2_000)

            // The second is due two seconds after the first started, not one.
            clock.advance(1.seconds)
            attemptedAfterScans(2)
            parked()!!.nextAttemptAt.assert().isEqualTo(first.lastRetryAt!! + 2_000)
            clock.advance(1.seconds)
            eventually { attempts.get() == 3 && parked()?.retries == 2 }

            clock.advance(4.seconds)
            eventually { parked() == null }
            attempts.get().assert().isEqualTo(4)
            handled.versionsOf("x").assert().isEqualTo(listOf(1, 2))

            // Resolved: its later entries are handled again.
            appender.append("x")
            eventually { handled.versionsOf("x") == listOf(1, 2, 3) }
            runtime.stop()
            notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
        }

    @Test
    fun `an entry whose retries are spent waits for an operator, and is told once`(): Unit = runBlocking {
        val runtime = runtime(spec.copyWith(maxRetries = 2))
        parkX(runtime)
        eventually { notices.size == 1 }
        val parkedNotice = notices.single()
        parkedNotice.kind.assert().isEqualTo(ParkedNotice.Kind.PARKED)
        parkedNotice.group.assert().isEqualTo(testGroup("group"))
        parkedNotice.entry.ref.assert().isEqualTo(cart("x"))
        parkedNotice.nextRetryAt.assert().isEqualTo(parkedNotice.at + 1_000)

        clock.advance(1.seconds)
        eventually { attempts.get() == 2 }
        clock.advance(2.seconds)
        eventually { attempts.get() == 3 && notices.size == 2 }
        val exhausted = notices.last()
        exhausted.kind.assert().isEqualTo(ParkedNotice.Kind.EXHAUSTED)
        exhausted.entry.retries.assert().isEqualTo(2)
        exhausted.nextRetryAt.assert().isNull()
        parked()!!.exhausted(spec.copyWith(maxRetries = 2)).assert().isTrue()

        clock.advance(1_000.seconds)
        attemptedAfterScans(3)
        // Spent: scheduled never, so the scans no longer read it until an operator changes it.
        parked()!!.nextAttemptAt.assert().isEqualTo(ParkedAggregate.NEVER)

        // A spec with more retries an operator applies takes it up again.
        ParkedAggregates(ledger).applyRetrySpec(
            checkNotNull(parked()).token,
            spec.copyWith(maxRetries = 4),
        )
        eventually { attempts.get() == 4 }
        runtime.stop()
        parked()!!.retries.assert().isEqualTo(3)
    }

    @Test
    fun `an entry marked unrecoverable is not retried until it is marked recoverable again`(): Unit = runBlocking {
        failures.set(1)
        val runtime = runtime()
        parkX(runtime)
        ParkedAggregates(ledger).markRecoverable(
            checkNotNull(parked()).token,
            Recoverable.UNRECOVERABLE,
        )
        clock.advance(10.seconds)
        attemptedAfterScans(1)
        ParkedAggregates(ledger).markRecoverable(
            checkNotNull(parked()).token,
            Recoverable.RECOVERABLE,
        )
        eventually { parked() == null }
        attempts.get().assert().isEqualTo(2)
        runtime.stop()
    }

    @Test
    fun `a scan reads only the entries due in the partitions it runs`(): Unit = runBlocking {
        val runtime = runtime()
        parkX(runtime)
        attemptedAfterScans(1)
        val scheduled = parked()!!
        scheduled.nextAttemptAt.assert().isEqualTo(scheduled.failedAt + 1_000)
        // Not due yet: no scan reads it, so none rewrites it.
        ledger.due(SubscriptionId("shop", NAME), all, clock.millis()).assert().isEmpty()
        clock.advance(1.seconds)
        eventually { attempts.get() == 2 }
        runtime.stop()
    }

    @Test
    fun `automatic retries can be turned off`(): Unit = runBlocking {
        val runtime = runtime(spec.copyWith(maxRetries = 0))
        parkX(runtime)
        clock.advance(1_000.seconds)
        attemptedAfterScans(1)
        runtime.stop()
        parked()!!.retries.assert().isEqualTo(0)
    }

    @Test
    fun `the owner runs an operator's requests once, without counting a retry`(): Unit = runBlocking {
        val runtime = runtime(spec.copyWith(maxRetries = 0))
        parkX(runtime)
        // An operator's retry comes later than the failure it retries: failing again, it parks the aggregate anew at
        // its own failure time, another parking, which clears the request.
        clock.advance(1.seconds)
        ParkedAggregates(ledger).request(
            checkNotNull(parked()).token,
            LedgerRequest.RETRY,
        )
        eventually { attempts.get() == 2 && parked()?.request == null }
        parked()!!.retries.assert().isEqualTo(0)

        ParkedAggregates(ledger).request(
            checkNotNull(parked()).token,
            LedgerRequest.SKIP,
        )
        eventually { parked() == null }
        attempts.get().assert().isEqualTo(2)
        appender.append("x")
        eventually { handled.versionsOf("x") == listOf(1, 3) }
        runtime.stop()
    }

    @Test
    fun `a handoff in the middle of a retry leaves it to the next owner, after its backoff`(): Unit = runBlocking {
        val first = runtime()
        listOf("x", "x", "y").forEach { appender.append(it) }
        val xPartition = log.positionOf(cart("x"), 1)!!.partition
        first.start(all)
        eventually { parked() != null && attempts.get() == 1 }

        // The first retry hangs in the handler while the partition is handed off.
        gate.set(CompletableDeferred())
        clock.advance(1.seconds)
        eventually { waiting.get() }
        parked()!!.retries.assert().isEqualTo(1)
        first.stopPartition(xPartition)
        gate.set(null)
        failures.set(2)

        val second = runtime()
        second.start(setOf(xPartition))
        // The retry the former owner started counts: the next one is due its backoff after it started.
        clock.advance(1.seconds)
        attemptedAfterScans(2)
        parked()!!.retries.assert().isEqualTo(1)
        clock.advance(1.seconds)
        eventually { parked() == null }
        attempts.get().assert().isEqualTo(3)
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2))
        second.stop()
        first.stop()
    }

    /** One retry, whose lease lasts longer than its backoff, so a wait for one is told from a wait for the other. */
    private val once = spec.copyWith(maxRetries = 1, claimTtl = 5.seconds)

    /** [log], whose reads of an aggregate's entries, a retry's, [beforeRead] comes before. */
    private inner class ReadLog(private val beforeRead: suspend () -> Unit) : EventLog by log {
        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            log.readEntries(ref, fromVersion, toVersion).onStart { beforeRead() }
    }

    /** x's retry is leased from now on and spent none: it is due again when the lease ends. */
    private suspend fun leasedAndUnspent() {
        val leased = parked()!!
        leased.retries.assert().isEqualTo(0)
        leased.lastRetryAt.assert().isNull()
        leased.nextAttemptAt.assert().isEqualTo(clock.millis() + once.claimTtl.inWholeMilliseconds)
    }

    /** Parks x on a runtime of [once] whose first retry cannot read the log, and advances to the end of its lease. */
    private suspend fun retryThatCannotRead(): SubscriptionRuntime {
        val reads = AtomicInteger()
        val runtime = runtime(
            once,
            log = ReadLog {
                if (reads.incrementAndGet() == 1) throw StorageUnavailableException("The log is unavailable.")
            },
        )
        parkX(runtime)
        eventually { notices.size == 1 }
        attemptedAfterScans(1)
        clock.advance(1.seconds)
        eventually { reads.get() == 1 }
        // Neither tried again before the lease ends, nor told as exhausted.
        attemptedAfterScans(1)
        reads.get().assert().isEqualTo(1)
        leasedAndUnspent()
        notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
        clock.advance(once.claimTtl)
        return runtime
    }

    @Test
    fun `#10767 a retry that cannot read its entries spends none, and runs once its lease ends`(): Unit = runBlocking {
        failures.set(1)
        val runtime = retryThatCannotRead()
        eventually { parked() == null }
        runtime.stop()
        attempts.get().assert().isEqualTo(2)
        handled.versionsOf("x").assert().containsExactly(1, 2)
        notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
    }

    @Test
    fun `#10767 an entry is exhausted by the retry its handler failed, not by one that read no entry`(): Unit =
        runBlocking {
            val runtime = retryThatCannotRead()
            eventually { notices.size == 2 }
            attemptedAfterScans(2)
            runtime.stop()
            notices.map { it.kind }.assert()
                .containsExactly(ParkedNotice.Kind.PARKED, ParkedNotice.Kind.EXHAUSTED)
            notices.last().entry.retries.assert().isEqualTo(1)
            parked()!!.retries.assert().isEqualTo(1)
        }

    @Test
    fun `#10767 a stop between a retry's lease and its handler spends no retry`(): Unit = runBlocking {
        failures.set(1)
        val reading = CompletableDeferred<Unit>()
        val first = runtime(
            once,
            log = ReadLog {
                reading.complete(Unit)
                awaitCancellation()
            },
        )
        parkX(first)
        attemptedAfterScans(1)
        clock.advance(1.seconds)
        withTimeout(10.seconds) { reading.await() }
        first.stop()
        leasedAndUnspent()

        // The next owner waits for the lease alone, and has the one retry the spec allows.
        val second = runtime(once)
        second.start(all)
        attemptedAfterScans(1)
        clock.advance(once.claimTtl)
        eventually { parked() == null }
        second.stop()
        attempts.get().assert().isEqualTo(2)
        notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED)
    }

    @Test
    fun `#10767 of two owners that leased one retry after the other, one runs the handler`(): Unit = runBlocking {
        failures.set(1)
        val leasing = spec.copyWith(claimTtl = 5.seconds)
        val armed = AtomicBoolean()
        val leased = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // The former owner stalls right after its lease lands, past the lease's end.
        val stalling = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
                ledger.replace(before, after).also {
                    if (armed.compareAndSet(true, false)) {
                        leased.complete(Unit)
                        release.await()
                    }
                }
        }
        val former = runtime(leasing, ledger = stalling)
        parkX(former)
        // Scheduled: its next write is the lease.
        attemptedAfterScans(1)
        armed.set(true)
        clock.advance(1.seconds)
        withTimeout(10.seconds) { leased.await() }

        gate.set(CompletableDeferred())
        val next = runtime(leasing, checkpoints = InMemoryCheckpointStore())
        next.start(all)
        attemptedAfterScans(1)
        clock.advance(leasing.claimTtl)
        eventually { waiting.get() }
        parked()!!.let {
            it.retries.assert().isEqualTo(1)
            it.nextAttemptAt.assert().isNull()
        }

        // The former owner goes on while the next one's handler runs: it runs nothing, and its scans, done with the
        // entry, schedule what follows the retry the next one counted.
        release.complete(Unit)
        eventually { parked()?.nextAttemptAt != null }
        attempts.get().assert().isEqualTo(2)
        parked()!!.retries.assert().isEqualTo(1)
        former.stop()

        checkNotNull(gate.getAndSet(null)).complete(Unit)
        eventually { parked() == null }
        next.stop()
        attempts.get().assert().isEqualTo(2)
        handled.versionsOf("x").count { it == 2 }.assert().isEqualTo(1)
    }

    @Test
    fun `#10767 an entry whose worker is not here stays unscheduled, for the next scan to tell its worker`(): Unit =
        runBlocking {
            val id = SubscriptionId("shop", NAME)
            val retries =
                ParkedRetries({ testGroup("group") }, ledger, ParkedRetryOptions(spec), clock, ParkedNotifier.NONE)
            val entry = ParkedAggregate.of(id, cart("x"), 0, 2, "parked by another node", clock.millis())
            ParkedAggregates(ledger).park(entry).changed.assert().isTrue()
            val told = CopyOnWriteArrayList<ParkedAggregate>()
            val worker = mockk<SubscriptionWorker> {
                every { parkedExternally(capture(told), any()) } just Runs
            }
            val scope = CoroutineScope(SupervisorJob())
            try {
                retries.scan(scope, listOf(id), all) { entries -> entries.map { null } }
                parked().assert().isEqualTo(entry)

                retries.scan(scope, listOf(id), all) { entries -> entries.map { worker } }
                told.assert().containsExactly(entry)
                parked()!!.nextAttemptAt.assert().isEqualTo(clock.millis() + 1_000)
            } finally {
                scope.cancel()
            }
        }

    /**
     * A ledger whose next scan that finds entries due, once [armed], lets an operator change each of them right after
     * the owner read it: the owner then claims, takes or schedules at a revision the entry is no longer at.
     */
    private inner class ChangedAfterRead : FailureLedger by ledger {
        val armed = AtomicBoolean()

        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> = ledger.due(subscription, partitions, now, after, limit).also { page ->
            if (page.isNotEmpty() && armed.compareAndSet(true, false)) {
                page.forEach {
                    ParkedAggregates(ledger).markRecoverable(it.token, Recoverable.RECOVERABLE)
                }
            }
        }
    }

    @Test
    fun `an operator's request whose take lost to a later change is run by the next scan`(): Unit = runBlocking {
        failures.set(1)
        val changing = ChangedAfterRead()
        val runtime = runtime(ledger = changing)
        parkX(runtime)
        attemptedAfterScans(1)
        changing.armed.set(true)
        ParkedAggregates(ledger).request(
            checkNotNull(parked()).token,
            LedgerRequest.RETRY,
        )
        eventually { parked() == null }
        changing.armed.get().assert().isFalse()
        attempts.get().assert().isEqualTo(2)
        runtime.stop()
    }

    @Test
    fun `an operator's skip whose take lost to a later change is run by the next scan`(): Unit = runBlocking {
        val changing = ChangedAfterRead()
        val runtime = runtime(ledger = changing)
        parkX(runtime)
        attemptedAfterScans(1)
        changing.armed.set(true)
        ParkedAggregates(ledger).request(
            checkNotNull(parked()).token,
            LedgerRequest.SKIP,
        )
        eventually { parked() == null }
        changing.armed.get().assert().isFalse()
        attempts.get().assert().isEqualTo(1)
        runtime.stop()
    }

    @Test
    fun `an automatic retry whose claim lost to a later change is claimed by the next scan, counted once`(): Unit =
        runBlocking {
            failures.set(2)
            val changing = ChangedAfterRead()
            val runtime = runtime(ledger = changing)
            parkX(runtime)
            attemptedAfterScans(1)
            changing.armed.set(true)
            clock.advance(1.seconds)
            eventually { attempts.get() == 2 && parked()?.retries == 1 }
            changing.armed.get().assert().isFalse()
            parked()!!.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)
            runtime.stop()
        }

    @Test
    fun `an entry held back between a scan's read and its claim puts neither a retry nor a request off`(): Unit =
        runBlocking {
            failures.set(2)
            // As a steady stream of the parked aggregate's entries does: each read is behind by the time it is claimed at.
            val holding = object : FailureLedger by ledger {
                override suspend fun due(
                    subscription: SubscriptionId,
                    partitions: Collection<Int>,
                    now: Long,
                    after: DueCursor?,
                    limit: Int,
                ): List<ParkedAggregate> = ledger.due(subscription, partitions, now, after, limit).onEach {
                    ledger.hold(it.subscription, it.ref, through = 2L)
                }
            }
            val runtime = runtime(ledger = holding)
            parkX(runtime)
            clock.advance(1.seconds)
            // Claimed, and parked anew at its own failure time: a request made before that would go with the one before.
            eventually { attempts.get() == 2 && parked()?.failedAt == clock.millis() }
            parked()!!.retries.assert().isEqualTo(1)

            ParkedAggregates(ledger).request(
                checkNotNull(parked()).token,
                LedgerRequest.RETRY,
            )
            eventually { parked() == null }
            attempts.get().assert().isEqualTo(3)
            runtime.stop()
        }

    @Test
    fun `an operator's retry accepted while the owner computes a schedule is run by the next scan`(): Unit =
        runBlocking {
            // #5506: the owner's schedule, read before the request, must not hide it at NEVER.
            ownerScheduleRace { ops, id, ref ->
                ops.retry(id, ref).assert().isEqualTo(ParkedOps.Outcome.REQUESTED)
            }
        }

    @Test
    fun `a retry spec applied while the owner computes a schedule is retried by the next scan`(): Unit =
        runBlocking {
            // #5506, as HostParkedOpsTest met it: a spent entry given another retry while the owner scheduled it NEVER.
            ownerScheduleRace { ops, id, ref ->
                ops.applyRetrySpec(id, ref, ParkedRetrySpec(1, Duration.ZERO, Duration.ZERO)).assert().isNotNull()
            }
        }

    /**
     * Parks an aggregate of a subscription not retried automatically, holds the owner's first schedule of it (NEVER)
     * until [change], an operator's action through another node, is stored, then lets it land: it must not, and the
     * next scan must run the aggregate again.
     */
    private suspend fun ownerScheduleRace(change: suspend (ParkedOps, SubscriptionId, AggregateRef) -> Unit) {
        val name = "Audit.resume"
        val ref = cart("parked")
        val log = InMemoryEventLog(partitions = 1)
        val stored = InMemoryFailureLedger()
        val scheduling = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val held = AtomicBoolean()
        val stale = AtomicReference<Boolean?>()
        val ledger = object : FailureLedger by stored {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                val schedulingNever = before != null && after != null &&
                    after.nextAttemptAt == ParkedAggregate.NEVER &&
                    before.nextAttemptAt != ParkedAggregate.NEVER
                if (schedulingNever && held.compareAndSet(false, true)) {
                    // Only delays the owner's write; the condition is the store's.
                    scheduling.complete(Unit)
                    release.await()
                    return stored.replace(before, after).also { stale.set(it) }
                }
                return stored.replace(before, after)
            }
        }
        val broken = AtomicBoolean(true)
        val tried = AtomicInteger()
        val subscription = Subscription(name, SubscriptionFilter("shop")) {
            tried.incrementAndGet()
            check(!broken.get()) { "the downstream is temporarily broken" }
        }
        val options = testOptions(maxAttempts = 1).copyWith(
            parked = ParkedRetryOptions(spec = ParkedRetrySpec(maxRetries = 0), scanInterval = 5.milliseconds),
        )
        val owner =
            SubscriptionRuntime(
                testGroup("race"),
                log,
                InMemoryCheckpointStore(),
                ledger,
                listOf(subscription),
                options
            )
        // Another node: the same ledger, without the partition.
        val other =
            SubscriptionRuntime(
                testGroup("race"),
                log,
                InMemoryCheckpointStore(),
                stored,
                listOf(subscription),
                options
            )
        try {
            Appender(log).append(ref.id)
            owner.start(setOf(0))
            withTimeout(10.seconds) { scheduling.await() }
            broken.set(false)
            change(ParkedOps.of(listOf(other)), SubscriptionId("shop", name), ref)
            release.complete(Unit)
            // The schedule lost to the change, after which the entry is due: the next scan runs it.
            eventually { stored.parked(SubscriptionId("shop", name), ref) == null }
            stale.get().assert().isEqualTo(false)
            tried.get().assert().isEqualTo(2)
        } finally {
            release.complete(Unit)
            owner.stop()
            other.stop()
        }
    }

    @Test
    fun `an unknown request is neither scheduled as NEVER nor automatically retried while other entries proceed`(): Unit =
        runBlocking {
            val subscriptionId = SubscriptionId("shop", NAME)
            val unknownOnlyRef = cart("u-never")
            val unknownDueRef = cart("u-due")
            val normalRef = cart("x")
            // Park all three aggregates via a fresh in-memory ledger: two carry a 10.1 unknown request.
            val unretryable = ParkedAggregate.of(
                subscription = subscriptionId,
                ref = unknownOnlyRef,
                partition = 0,
                fromVersion = 1,
                reason = "boom",
                failedAt = clock.millis(),
                recoverable = Recoverable.UNRECOVERABLE,
                nextAttemptAt = null,
                unknownRequest = "later-request",
            )
            val retryDue = ParkedAggregate.of(
                subscription = subscriptionId,
                ref = unknownDueRef,
                partition = 0,
                fromVersion = 1,
                reason = "boom",
                failedAt = clock.millis() - 10_000,
                nextAttemptAt = null,
                unknownRequest = "later-request",
            )
            ParkedAggregates(ledger).park(unretryable).changed.assert().isTrue()
            ParkedAggregates(ledger).park(retryDue).changed.assert().isTrue()

            failures.set(1)
            val runtime = runtime()
            parkX(runtime)
            // Advance past normal x's first retry backoff so both u-due and x would be due for automatic retry.
            clock.advance(2.seconds)
            eventually { ledger.parked(subscriptionId, normalRef) == null }
            val from = scans.get()
            eventually { scans.get() >= from + 3 }

            // Neither unknown-request entry was scheduled (e.g. NEVER) or automatically retried/reparked.
            val keptUnretryable = ledger.parked(subscriptionId, unknownOnlyRef)!!
            keptUnretryable.nextAttemptAt.assert().isNull()
            keptUnretryable.retries.assert().isEqualTo(0)
            keptUnretryable.revision.assert().isEqualTo(0L)
            keptUnretryable.unknownRequest.assert().isEqualTo("later-request")

            val keptDue = ledger.parked(subscriptionId, unknownDueRef)!!
            keptDue.nextAttemptAt.assert().isNull()
            keptDue.retries.assert().isEqualTo(0)
            keptDue.revision.assert().isEqualTo(0L)
            keptDue.unknownRequest.assert().isEqualTo("later-request")
            runtime.stop()
        }

    @Test
    fun `an already due entry carrying an unknown request is left untouched by retry dispatch`(): Unit = runBlocking {
        val subscriptionId = SubscriptionId("shop", NAME)
        val unknownScheduledRef = cart("u-scheduled")
        val scheduledDue = ParkedAggregate.of(
            subscription = subscriptionId,
            ref = unknownScheduledRef,
            partition = 0,
            fromVersion = 1,
            reason = "boom",
            failedAt = clock.millis() - 10_000,
            nextAttemptAt = clock.millis() - 1_000,
            unknownRequest = "later-request",
        )
        ParkedAggregates(ledger).park(scheduledDue).changed.assert().isTrue()

        val runtime = runtime()
        runtime.start(all)
        val from = scans.get()
        eventually { scans.get() >= from + 3 }

        val kept = ledger.parked(subscriptionId, unknownScheduledRef)!!
        kept.retries.assert().isEqualTo(0)
        kept.revision.assert().isEqualTo(0L)
        kept.unknownRequest.assert().isEqualTo("later-request")
        runtime.stop()
    }

    private companion object {
        const val NAME = "retrying"
    }
}
