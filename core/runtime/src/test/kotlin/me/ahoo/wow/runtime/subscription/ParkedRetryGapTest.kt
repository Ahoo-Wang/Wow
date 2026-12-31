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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.NonContiguousHistoryException
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.source.ORDER_TOPIC
import me.ahoo.wow.runtime.source.TopicEntries
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Local-log parked retries must stop at missing or duplicate versions and stay parked rather than silently skipping
 * past a history gap.
 *
 * The subscription reads the log whole as it is committed, and parks the aggregate; the log loses a version after that,
 * so only a retry, which reads the aggregate's own history, meets it.
 */
class ParkedRetryGapTest {
    /** [inner], whose reads of [target]'s history give what [holds] makes of all that was ever committed of it. */
    private class LosingLog(
        private val target: AggregateRef,
        private val inner: EventLog,
    ) : EventLog by inner {
        @Volatile
        var holds: (List<LogEntry>) -> List<LogEntry> = { it }

        /** Comes before each read of [target]'s entries, a retry's. */
        @Volatile
        var beforeRead: suspend () -> Unit = {}

        /** Whether a read of [target]'s entries starts at its first version, whichever was asked for. */
        @Volatile
        var fromStart = false

        fun lose(version: Int) {
            holds = { all -> all.filter { it.stream.version != version } }
        }

        private suspend fun held(): List<LogEntry> = holds(inner.readEntries(target).toList())

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> {
            if (ref != target) return inner.readEntries(ref, fromVersion, toVersion)
            return flow {
                beforeRead()
                val from = if (fromStart) 1 else fromVersion
                emitAll(held().filter { it.stream.version in from..toVersion }.asFlow())
            }
        }

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
            if (ref != target) {
                inner.positionOf(ref, version)
            } else {
                held().firstOrNull { it.stream.version == version }?.position
            }
    }

    private val base = InMemoryEventLog(partitions = 1)
    private val appender = Appender(base)
    private val log = LosingLog(cart(CART_ID), base)
    private val innerLedger = InMemoryFailureLedger()

    /** Hook before [FailureLedger.replace] ends a parking (`before?.parked == true && after == null`). */
    @Volatile
    private var beforeResolve: suspend () -> Unit = {}

    /** Hook before [FailureLedger.hold] tells the ledger of an entry the worker holds back already. */
    @Volatile
    private var beforeHold: suspend () -> Unit = {}

    private val ledger = object : FailureLedger by innerLedger {
        override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean {
            beforeHold()
            return innerLedger.hold(subscription, ref, through)
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before?.parked == true && after == null) beforeResolve()
            return innerLedger.replace(before, after)
        }
    }
    private val clock = TestClock()
    private val handled = Handled()
    private val notices = CopyOnWriteArrayList<ParkedNotice>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** What the handler throws at a version, while it is there. */
    private val failing = ConcurrentHashMap<Int, Exception>()

    /** Scans that retry by [SPEC], as [clock] is moved on. */
    private val automatic = ParkedRetryOptions(SPEC, scanInterval = 5.milliseconds)

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    /** The versions handled by then, each time a retry did what its subscription does after one. */
    private val afterRetry = CopyOnWriteArrayList<List<Int>>()

    /** Whether what comes after a retry fails, once it was noted in [afterRetry]. */
    @Volatile
    private var afterRetryFails = false

    private val subscription = Subscription.builtIn(
        NAME,
        SubscriptionFilter("shop", events = setOf(TAKEN)),
        FunctionKind.PROJECT,
        { entry ->
            failing[entry.version]?.let { throw it }
            handled.record(entry)
        },
        afterRetry = {
            afterRetry += handled.versionsOf(CART_ID)
            check(!afterRetryFails) { "What comes after the retry is broken." }
        },
    )

    /** The subscription, on [log]: by default with its scans an hour apart, so that only an operator retries. */
    private fun runtime(
        parked: ParkedRetryOptions = ParkedRetryOptions(scanInterval = 1.hours),
    ) = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 1).copyWith(parked = parked),
        clock,
        notifier = ParkedNotifier { notices += it },
    ).also { started += it }

    private suspend fun parked(): ParkedAggregate? = ledger.parked(ID, cart(CART_ID))

    /**
     * Commits an event of each of [names] in turn, versions from 1 on, and parks the aggregate at version [at], which
     * fails; every later one is held back behind it, and the handler is mended.
     */
    private suspend fun SubscriptionRuntime.parkedAt(at: Int, vararg names: String): SubscriptionRuntime {
        failing[at] = IllegalStateException("version $at fails")
        names.forEach { appender.append(CART_ID, events = listOf(EventRecord(it, 1, "{}"))) }
        start(setOf(0))
        eventually { parked()?.fromVersion == at }
        eventually { positions().single().watermark == appender.ends.getValue(0) }
        failing.clear()
        return this
    }

    private suspend fun SubscriptionRuntime.retried(): RetryOutcome = retry(NAME, cart(CART_ID))

    /**
     * That the aggregate is parked from [version] for a break in its history the walk met, which names no aggregate and
     * says that [version] is still owed, as nothing of it was skipped.
     */
    private suspend fun parkedAtBreak(version: Int) {
        val parked = checkNotNull(parked())
        parked.fromVersion.assert().isEqualTo(version)
        parked.reason.assert().startsWith("${LogHistoryGapException::class.java.name}: expected version ")
            .endsWith("version $version ${LogHistoryGapException.OWED}")
            .doesNotContain(CART_ID)
        parked.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        parked.skipOnly.assert().isFalse()
        VersionGaps.isSkippedHistoryPark(parked).assert().isFalse()
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `a local-log parked retry stops at a missing version and stays parked, parked at v1 or v2`(at: Int): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(at, TAKEN, TAKEN, TAKEN)
            log.lose(2)

            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

            parkedAtBreak(2)
            // Before the missing version alone, whether the retry handled it or the live read did.
            handled.versionsOf(CART_ID).assert().containsExactly(1)
        }

    @Test
    fun `a local-log parked retry whose log ends before the parked version is parked anew in the ledger`(): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(2, TAKEN, TAKEN)
            val before = checkNotNull(parked())
            log.lose(2)

            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

            parkedAtBreak(2)
            checkNotNull(parked()).let {
                it.parkingId.assert().isNotEqualTo(before.parkingId)
                it.reason.assert().contains("expected version 2 of the log, got none")
            }
            handled.versionsOf(CART_ID).assert().containsExactly(1)
        }

    @Test
    fun `a local-log parked retry stops where the log starts before the parked version, and stays parked from it`():
        Unit = runBlocking {
        val runtime = runtime().parkedAt(2, TAKEN, TAKEN)
        log.fromStart = true

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        // Not from version 1, which was handled.
        parkedAtBreak(2)
        handled.versionsOf(CART_ID).assert().containsExactly(1)

        log.fromStart = false
        runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf(CART_ID).assert().containsExactly(1, 2)
    }

    @Test
    fun `a local-log parked retry stops at a held version lost at the tail of the log`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
        log.lose(3)

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        parkedAtBreak(3)
        handled.versionsOf(CART_ID).assert().containsExactly(1, 2)

        log.holds = { it }
        runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)
        parked().assert().isNull()
        handled.versionsOf(CART_ID).assert().containsExactly(1, 2, 3)
    }

    /** Parks the aggregate for a rejection, read late, of what its [version] derived. */
    private suspend fun rejectedLate(version: Int) {
        val rejected = ParkedAggregate.of(ID, cart(CART_ID), 0, version, "rejected late", failedAt = 100L + version)
        ParkedAggregates(innerLedger).takeOverRejection(rejected, receipt = null).changed.assert().isTrue()
    }

    @Test
    fun `a local-log parked retry ends though the log lost at its tail a version an operator skipped`(): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(2, TAKEN, TAKEN, TAKEN)
            runtime.skip(NAME, cart(CART_ID)).assert().isTrue()
            rejectedLate(1)
            log.lose(3)

            // Nothing of what is gone is owed, so nothing waits for it.
            runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)

            parked().assert().isNull()
            handled.versionsOf(CART_ID).assert().containsExactly(1, 1)
        }

    @Test
    fun `a local-log parked retry stops at a covered version lost at the tail of the log, though none was held`():
        Unit = runBlocking {
        val runtime = runtime()
        repeat(2) { appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}"))) }
        runtime.start(setOf(0))
        eventually { handled.versionsOf(CART_ID) == listOf(1, 2) }
        // Both were handled; then what each of them had sent is rejected, the first one's read first.
        listOf(1, 2).forEach { rejectedLate(it) }
        checkNotNull(parked()).let {
            it.fromVersion.assert().isEqualTo(1)
            it.heldThrough.assert().isNull()
            it.awaited?.coveredVersions.assert().isEqualTo(setOf(2))
        }
        log.lose(2)

        // Twice: once parked at the version, nothing covers it any more, and it is still owed.
        repeat(2) {
            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)
            parkedAtBreak(2)
            checkNotNull(parked()).reason.assert().contains("expected version 2 of the log, got none")
            handled.versionsOf(CART_ID).assert().containsExactly(1, 2, 1)
        }

        log.holds = { it }
        runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)
        parked().assert().isNull()
        handled.versionsOf(CART_ID).assert().containsExactly(1, 2, 1, 2)
    }

    @Test
    fun `a local-log parked retry stops when a version held just before resolve is lost`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN)
        val injected = AtomicBoolean(false)
        beforeResolve = {
            if (injected.compareAndSet(false, true)) {
                val seq = appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}")))
                log.lose(2)
                innerLedger.hold(ID, cart(CART_ID), seq).assert().isTrue()
            }
        }

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        parkedAtBreak(2)
        handled.versionsOf(CART_ID).assert().containsExactly(1)
    }

    @Test
    fun `a local-log parked retry stops at a lost version held back before the ledger was told of it`(): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(1, TAKEN)
            val telling = CompletableDeferred<Unit>()
            val told = CompletableDeferred<Unit>()
            beforeHold = {
                telling.complete(Unit)
                told.await()
            }
            try {
                val sequence = appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}")))
                withTimeout(10.seconds) { telling.await() }
                // Only the worker knows by now that it holds version 2 back.
                (checkNotNull(parked()).heldThrough ?: 0L).assert().isLessThan(sequence)
                log.lose(2)

                runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

                parkedAtBreak(2)
                handled.versionsOf(CART_ID).assert().containsExactly(1)
            } finally {
                told.complete(Unit)
            }

            eventually { runtime.positions().single().watermark == appender.ends.getValue(0) }
            log.holds = { it }
            runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)
            parked().assert().isNull()
            handled.versionsOf(CART_ID).assert().containsExactly(1, 2)
        }

    @Test
    fun `an operator ledger retry request settles when the log ends before the parked version`(): Unit = runBlocking {
        val reads = AtomicInteger()
        val longBackoff = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.hours, claimTtl = 5.seconds)
        runtime(ParkedRetryOptions(longBackoff, scanInterval = 5.milliseconds)).parkedAt(2, TAKEN, TAKEN)
        val before = checkNotNull(parked())
        log.lose(2)
        log.beforeRead = { reads.incrementAndGet() }

        ParkedAggregates(ledger).request(before.token, LedgerRequest.RETRY).changed.assert().isTrue()
        eventually { parked()?.request == null && parked()?.parkingId != before.parkingId }

        parkedAtBreak(2)
        checkNotNull(parked()).retries.assert().isEqualTo(0)
        // Advancing past claimTtl must not re-run the settled operator request.
        repeat(2) {
            clock.advance(longBackoff.claimTtl + 1.seconds)
            kotlinx.coroutines.delay(30)
        }
        reads.get().assert().isEqualTo(1)

        // Automatic retry still runs on schedule and exhausts.
        clock.advance(longBackoff.initialBackoff)
        exhausted()
        reads.get().assert().isEqualTo(2)
    }

    @Test
    fun `an empty local-log read with a concurrently held entry counts the retry and settles an operator request`():
        Unit = runBlocking {
        val runtime = runtime(automatic).parkedAt(2, TAKEN, TAKEN)
        val before = checkNotNull(parked())
        log.holds = { all -> all.filter { it.stream.version < 2 } }
        val heldLive = AtomicBoolean(false)
        log.beforeRead = {
            if (heldLive.compareAndSet(false, true)) {
                appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}")))
                eventually { runtime.positions().single().watermark == appender.ends.getValue(0) }
            }
        }

        ParkedAggregates(ledger).request(before.token, LedgerRequest.RETRY).changed.assert().isTrue()
        eventually { parked()?.request == null && parked()?.parkingId != before.parkingId }
        parkedAtBreak(2)
        checkNotNull(parked()).retries.assert().isEqualTo(0)

        heldLive.set(false)
        clock.advance(SPEC.initialBackoff + 1.seconds)
        exhausted()
        parkedAtBreak(2)
    }

    @Test
    fun `a local-log retry stops when a concurrently held entry disappears before read-on`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN)
        val appended = AtomicBoolean(false)
        log.beforeRead = {
            if (appended.compareAndSet(false, true)) {
                appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}")))
                eventually { runtime.positions().single().watermark == appender.ends.getValue(0) }
                log.lose(2)
            }
        }

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        parkedAtBreak(2)
        handled.versionsOf(CART_ID).assert().containsExactly(1)
    }

    @Test
    fun `a local-log retry stops at a gap encountered when reading on to a concurrently held entry`(): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(1, TAKEN)
            val appended = AtomicBoolean(false)
            log.beforeRead = {
                if (appended.compareAndSet(false, true)) {
                    appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}")))
                    appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}")))
                    eventually { runtime.positions().single().watermark == appender.ends.getValue(0) }
                    log.lose(2)
                }
            }

            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

            parkedAtBreak(2)
            handled.versionsOf(CART_ID).assert().containsExactly(1)
        }

    @ParameterizedTest
    @ValueSource(strings = [TAKEN, PASSED_OVER])
    fun `a local-log parked retry stops at a version that comes twice, taken by the subscription or not`(
        second: String,
    ): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, second)
        log.holds = { all -> all + all.last() }

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        parkedAtBreak(2)
        handled.versionsOf(CART_ID).assert().isEqualTo(if (second == TAKEN) listOf(1, 2) else listOf(1))
    }

    @Test
    fun `a version the subscription does not take is no gap, and one missing after it is`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, PASSED_OVER, TAKEN, TAKEN)
        log.lose(3)

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        parkedAtBreak(3)
        handled.versionsOf(CART_ID).assert().containsExactly(1)
    }

    @Test
    fun `an undecodable entry past a missing version parks the aggregate at the missing one`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
        log.holds = { all -> listOf(all[0], all[2].copyWith(transport = "{not-json".toByteArray())) }

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        parkedAtBreak(2)
        handled.versionsOf(CART_ID).assert().containsExactly(1)
    }

    /** Waits until the one automatic retry is spent, and told as such: no scan runs another. */
    private suspend fun exhausted() {
        eventually { notices.any { it.kind == ParkedNotice.Kind.EXHAUSTED } }
        eventually { parked()?.nextAttemptAt == ParkedAggregate.NEVER }
        notices.map { it.kind }.assert().containsExactly(ParkedNotice.Kind.PARKED, ParkedNotice.Kind.EXHAUSTED)
        checkNotNull(parked()).retries.assert().isEqualTo(1)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `an automatic retry that meets a missing version is counted, and the last one exhausts them`(at: Int): Unit =
        runBlocking {
            runtime(automatic).parkedAt(at, TAKEN, TAKEN, TAKEN)
            log.lose(2)
            clock.advance(SPEC.initialBackoff)

            exhausted()

            parkedAtBreak(2)
            handled.versionsOf(CART_ID).assert().containsExactly(1)
        }

    @Test
    fun `an automatic retry whose log ends before the parked version is counted, unless its lease is gone`(): Unit =
        runBlocking {
            val reads = AtomicInteger()
            runtime(automatic).parkedAt(2, TAKEN, TAKEN)
            log.lose(2)
            // An operator changes the entry once the first retry was leased, which takes the lease off.
            log.beforeRead = {
                if (reads.incrementAndGet() == 1) {
                    ParkedAggregates(ledger).markRecoverable(checkNotNull(parked()).token, Recoverable.RECOVERABLE)
                        .changed.assert().isTrue()
                }
            }
            clock.advance(SPEC.initialBackoff)

            // The first spent none, so the next scan's was the one that did.
            exhausted()

            reads.get().assert().isEqualTo(2)
            checkNotNull(parked()).let {
                it.fromVersion.assert().isEqualTo(2)
                it.reason.assert().startsWith(LogHistoryGapException::class.java.name).doesNotContain(CART_ID)
            }
            handled.versionsOf(CART_ID).assert().containsExactly(1)
        }

    @Test
    fun `an operator's retry, which accepts a gap of a topic, never passes one of the log`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
        log.lose(2)

        repeat(3) {
            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)
            parkedAtBreak(2)
        }

        handled.versionsOf(CART_ID).assert().containsExactly(1)
    }

    @Test
    fun `a missing version that is restored lets the next retry handle it and what follows, in order`(): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
            log.lose(2)
            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

            log.holds = { it }
            runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)

            parked().assert().isNull()
            handled.versionsOf(CART_ID).assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `a retry that stops at a missing version does what comes after the entries it handled`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
        log.lose(2)

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        // The next retry starts past version 1, so nothing else would do it.
        parkedAtBreak(2)
        afterRetry.assert().containsExactly(listOf(1))

        // One that handles nothing before the gap owes nothing after it.
        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)
        parkedAtBreak(2)
        afterRetry.assert().hasSize(1)

        log.holds = { it }
        runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)
        afterRetry.assert().containsExactly(listOf(1), listOf(1, 2, 3))
    }

    @Test
    fun `a retry whose log ends too early does what comes after the entries it handled`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
        log.lose(3)

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        parkedAtBreak(3)
        afterRetry.assert().containsExactly(listOf(1, 2))
    }

    @Test
    fun `a retry that stops at a missing version parks at the last entry handled when what comes after it fails`():
        Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
        log.lose(2)
        afterRetryFails = true

        repeat(2) { times ->
            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)
            checkNotNull(parked()).let {
                it.fromVersion.assert().isEqualTo(1)
                it.reason.assert().startsWith(IllegalStateException::class.java.name)
            }
            afterRetry.assert().hasSize(times + 1)
        }

        afterRetryFails = false
        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)
        parkedAtBreak(2)
        afterRetry.assert().hasSize(3)

        log.holds = { it }
        runtime.retried().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf(CART_ID).assert().containsExactly(1, 1, 1, 2, 3)
    }

    @Test
    fun `a retry whose handler fails does nothing of what comes after a retry`(): Unit = runBlocking {
        val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
        failing[2] = IllegalStateException("version 2 fails")

        runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

        checkNotNull(parked()).fromVersion.assert().isEqualTo(2)
        handled.versionsOf(CART_ID).assert().containsExactly(1)
        afterRetry.assert().isEmpty()
    }

    @Test
    fun `a missing version is skipped with what was held back behind it, and what comes after is handled`(): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
            log.lose(2)
            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

            runtime.skip(NAME, cart(CART_ID)).assert().isTrue()
            parked().assert().isNull()
            appender.append(CART_ID, events = listOf(EventRecord(TAKEN, 1, "{}")))

            eventually { handled.versionsOf(CART_ID).size == 2 }
            handled.versionsOf(CART_ID).assert().containsExactly(1, 4)
        }

    @Test
    fun `a handler that fails on another aggregate's broken history parks its own at the entry it handled`(): Unit =
        runBlocking {
            val runtime = runtime().parkedAt(1, TAKEN, TAKEN, TAKEN)
            failing[2] = NonContiguousHistoryException(cart("other"), expected = 7, actual = 9)

            runtime.retried().assert().isEqualTo(RetryOutcome.PARKED)

            // The handler's failure, told apart from a break the walk met in this aggregate's own history.
            checkNotNull(parked()).let {
                it.fromVersion.assert().isEqualTo(2)
                it.reason.assert().startsWith(NonContiguousHistoryException::class.java.name).doesNotContain(CART_ID)
            }
            handled.versionsOf(CART_ID).assert().containsExactly(1)
        }

    @Test
    fun `only the context's own log holds the history its retries read`() {
        val topics = InMemoryTopics(1)
        LogSource(base).holdsHistory.assert().isTrue()
        MessageEntries.commands("shop.commands", topics, 1).holdsHistory.assert().isFalse()
        MessageEntries.receipts("shop.receipts", topics, 1, 1).holdsHistory.assert().isFalse()
        TopicEntries(ORDER_TOPIC, topics, 1).holdsHistory.assert().isFalse()
    }

    /**
     * A parking of a version that was not owed is told by the reason stored with it alone, which an earlier release or
     * another node may have written: the strings are written out here, so that no change of the wording goes unseen.
     */
    @Test
    fun `a stored reason tells a lost version that was not owed, by a wording that must not change`() {
        val notOwed = "me.ahoo.wow.runtime.subscription.LogHistoryGapException: expected version 5 of the log, " +
            "got 6; version 5 is not owed, and passed over where an operator skipped it"
        val owed = "me.ahoo.wow.runtime.subscription.LogHistoryGapException: expected version 5 of the log, " +
            "got 6; version 5 is still owed, and handled once the log is whole"
        fun isSkipped(reason: String) =
            VersionGaps.isSkippedHistoryPark(ParkedAggregate.of(ID, cart(CART_ID), 0, 5, reason, failedAt = 100L))

        isSkipped(notOwed).assert().isTrue()
        isSkipped(owed).assert().isFalse()
        // Only this exception says it: not a handler's failure on a history it read, whatever its message holds.
        val handlers = "me.ahoo.wow.kernel.NonContiguousHistoryException"
        isSkipped("$handlers: The history of shop.cart/t/other is not contiguous: expected version 5, got 6.")
            .assert().isFalse()
        isSkipped("$handlers: version 5 is not owed, and passed over where an operator skipped it").assert().isFalse()

        // What a retry stores is what is read here.
        LogHistoryGapException(from = 5, expected = 5, actual = 6, owed = false).reason.assert().isEqualTo(notOwed)
        LogHistoryGapException(from = 5, expected = 5, actual = 6, owed = true).reason.assert().isEqualTo(owed)
    }

    private companion object {
        const val NAME = "gap-retry"
        const val CART_ID = "cart-in-question"

        /** The event the subscription takes, and one it passes over. */
        const val TAKEN = "shop.cart.Added"
        const val PASSED_OVER = "shop.cart.Removed"
        val ID = SubscriptionId("shop", NAME)

        /** One automatic retry, leased for longer than its backoff. */
        val SPEC = ParkedRetrySpec(maxRetries = 1, initialBackoff = 1.seconds, claimTtl = 5.seconds)
    }
}
