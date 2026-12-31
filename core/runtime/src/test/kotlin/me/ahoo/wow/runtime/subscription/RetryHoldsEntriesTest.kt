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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * While a parked aggregate is retried from its ledger entry, its new entries are held as a parked aggregate's are, so
 * a slow retry no longer stalls its partition (#9782): the retry reads on to them before it resolves, and a retry
 * that fails or stops leaves them parked by the ledger entry, from which the next retry handles them.
 */
class RetryHoldsEntriesTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val checkpoints = InMemoryCheckpointStore()
    private val handled = Handled()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** Fails `x`'s version 2 while set. */
    private val failing = AtomicBoolean(true)

    /** When set, `x`'s version 2 completes the first on entering its handler and waits for the second. */
    private val holding = AtomicReference<Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>?>()

    private fun runtime(log: EventLog = this.log, scan: Duration = 1.hours) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        ledger,
        listOf(
            Subscription(NAME, SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "x" && entry.version == 2) {
                    holding.getAndSet(null)?.let { (entered, release) ->
                        entered.complete(Unit)
                        release.await()
                    }
                    if (failing.get()) error("x-2 is broken")
                }
                handled.record(entry)
            },
        ),
        testOptions(maxInFlight = 4, maxAttempts = 1, stopTimeout = 100.milliseconds)
            .copyWith(parked = ParkedRetryOptions(scanInterval = scan)),
    ).also { started += it }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
    }

    /** x1 x2 on a started [runtime], `x` parked from version 2; then x2's handler waits for the release returned. */
    private suspend fun parked(
        runtime: SubscriptionRuntime
    ): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        repeat(2) { appender.append("x") }
        runtime.start(setOf(0))
        eventually { ledger.parked(ID, cart("x")) != null }
        return (CompletableDeferred<Unit>() to CompletableDeferred<Unit>()).also(holding::set)
    }

    @Test
    fun `#9782 a slow retry holds its aggregate's new entries and the partition goes on`(): Unit = runBlocking {
        val runtime = runtime()
        val (entered, release) = parked(runtime)
        failing.set(false)
        val retrying = async { runtime.retry(NAME, cart("x")) }
        entered.await()

        // x3 arrives during the retry, then more entries of y than the window holds.
        appender.append("x")
        repeat(8) { appender.append("y") }
        eventually { handled.versionsOf("y") == (1..8).toList() }

        // The retry reads on to x3, which it held, and handles it after x2.
        release.complete(Unit)
        retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        ledger.parked(ID, cart("x")).assert().isNull()

        // An entry after the retry is handled live.
        appender.append("x")
        eventually { 4 in handled.versionsOf("x") }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    @Test
    fun `#9782 a retry that fails leaves what it held parked by its ledger entry, and the next retry handles it`():
        Unit = runBlocking {
        val runtime = runtime()
        val (entered, release) = parked(runtime)
        val retrying = async { runtime.retry(NAME, cart("x")) }
        entered.await()
        appender.append("x")
        repeat(8) { appender.append("y") }
        eventually { handled.versionsOf("y") == (1..8).toList() }

        release.complete(Unit)
        retrying.await().assert().isEqualTo(RetryOutcome.PARKED)
        handled.versionsOf("x").assert().containsExactly(1)
        ledger.parked(ID, cart("x"))!!.fromVersion.assert().isEqualTo(2)

        failing.set(false)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `#9782 a stop while a retry holds entries leaves them parked by its ledger entry for the next owner`():
        Unit = runBlocking {
        val first = runtime()
        val (entered, _) = parked(first)
        failing.set(false)
        val retrying = async { first.retry(NAME, cart("x")) }
        entered.await()
        val x3 = appender.append("x")
        repeat(8) { appender.append("y") }
        eventually { handled.versionsOf("y") == (1..8).toList() }
        // The checkpoint passes x3, which the retry held and has not handled.
        eventually { first.positions().single().watermark > x3 }

        first.stop()
        retrying.await().assert().isEqualTo(RetryOutcome.NOT_HERE)
        handled.versionsOf("x").assert().containsExactly(1)
        ledger.parked(ID, cart("x"))!!.fromVersion.assert().isEqualTo(2)

        val next = runtime()
        next.start(setOf(0))
        next.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `#9782 a skip asked for while a retry holds entries is refused, and the retry handles them`(): Unit =
        runBlocking {
            val runtime = runtime()
            val (entered, release) = parked(runtime)
            failing.set(false)
            val retrying = async { runtime.retry(NAME, cart("x")) }
            entered.await()
            val x3 = appender.append("x")
            eventually { runtime.positions().single().watermark >= x3 }

            runtime.skip(NAME, cart("x")).assert().isFalse()
            release.complete(Unit)
            retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `#9782 a retry whose read on finds nothing it held parks at the version the log left out, and the next retry handles it`():
        Unit = runBlocking {
        // A log whose reads by aggregate leave x3 out while hidden, though its tail delivers it.
        val hiding = AtomicBoolean(true)
        val hidden = object : EventLog by log {
            override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                log.readEntries(ref, fromVersion, toVersion).filter { !hiding.get() || it.stream.version != 3 }
        }
        val runtime = runtime(hidden)
        val (entered, release) = parked(runtime)
        failing.set(false)
        val retrying = async { runtime.retry(NAME, cart("x")) }
        entered.await()
        val x3 = appender.append("x")
        eventually { runtime.positions().single().watermark >= x3 }

        release.complete(Unit)
        retrying.await().assert().isEqualTo(RetryOutcome.PARKED)
        checkNotNull(ledger.parked(ID, cart("x"))).let {
            it.fromVersion.assert().isEqualTo(3)
            it.reason.assert()
                .startsWith(LogHistoryGapException::class.java.name)
                .contains(LogHistoryGapException.OWED)
        }
        handled.versionsOf("x").assert().containsExactly(1, 2)

        hiding.set(false)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        ledger.parked(ID, cart("x")).assert().isNull()
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `#10760 a slow replay of a parking resolved elsewhere holds its aggregate's entries and the partition goes on`():
        Unit = runBlocking {
        val runtime = runtime(scan = 5.milliseconds)
        val (entered, release) = parked(runtime)
        failing.set(false)
        ParkedAggregates(ledger).resolve(checkNotNull(ledger.parked(ID, cart("x"))).token)
            .removedOrNull.assert().isNotNull()

        // x3 finds the parking gone, and the replay from x2 waits in its handler: more of y than the window holds.
        appender.append("x")
        repeat(8) { appender.append("y") }
        entered.await()
        eventually { handled.versionsOf("y") == (1..8).toList() }
        val x4 = appender.append("x")
        repeat(8) { appender.append("y") }
        eventually { handled.versionsOf("y") == (1..16).toList() }
        eventually { runtime.positions().single().watermark > x4 }

        release.complete(Unit)
        eventually { ledger.parked(ID, cart("x")) == null }
        eventually { handled.versionsOf("x").size == 4 }
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
    }

    /** `x`'s retry waiting in x2's handler, its parking then resolved elsewhere, x3 and more of y after that. */
    private suspend fun retryingWhatIsGone(
        runtime: SubscriptionRuntime,
        scope: CoroutineScope,
    ): Pair<Deferred<RetryOutcome>, CompletableDeferred<Unit>> {
        val (entered, release) = parked(runtime)
        val retrying = scope.async { runtime.retry(NAME, cart("x")) }
        entered.await()
        ParkedAggregates(ledger).resolve(checkNotNull(ledger.parked(ID, cart("x"))).token)
            .removedOrNull.assert().isNotNull()
        val x3 = appender.append("x")
        repeat(8) { appender.append("y") }
        eventually { handled.versionsOf("y") == (1..8).toList() }
        eventually { runtime.positions().single().watermark > x3 }
        // The checkpoint passed x3: the ledger parks it, for whoever comes next.
        ledger.parked(ID, cart("x"))!!.fromVersion.assert().isEqualTo(2)
        return retrying to release
    }

    @Test
    fun `#10760 a retry whose parking is resolved elsewhere meanwhile holds on, and resolves the one put back`(): Unit =
        runBlocking {
            val (retrying, release) = retryingWhatIsGone(runtime(), this)
            failing.set(false)
            release.complete(Unit)

            retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
            ledger.parked(ID, cart("x")).assert().isNull()
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `#10760 a retry that fails after its parking was resolved elsewhere leaves the one put back where it failed`():
        Unit = runBlocking {
        val runtime = runtime()
        val (retrying, release) = retryingWhatIsGone(runtime, this)
        val again = ledger.parked(ID, cart("x"))!!
        release.complete(Unit)

        retrying.await().assert().isEqualTo(RetryOutcome.PARKED)
        ledger.parked(ID, cart("x"))!!.let {
            it.fromVersion.assert().isEqualTo(2)
            // Its own failure, written over the parking put back, not beside it.
            it.revision.assert().isGreaterThan(again.revision)
        }
        failing.set(false)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `#10760 a stop while a retry runs whose parking was resolved elsewhere leaves all it holds to the next owner`():
        Unit = runBlocking {
        val first = runtime()
        val (retrying, _) = retryingWhatIsGone(first, this)
        first.stop()
        retrying.await().assert().isEqualTo(RetryOutcome.NOT_HERE)
        failing.set(false)

        val next = runtime()
        next.start(setOf(0))
        next.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    private companion object {
        const val NAME = "held"
        val ID = SubscriptionId("shop", NAME)
    }
}
