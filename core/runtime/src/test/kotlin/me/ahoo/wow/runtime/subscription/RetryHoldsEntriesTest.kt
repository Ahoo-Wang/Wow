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
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

    private fun runtime(log: EventLog = this.log) = SubscriptionRuntime(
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
        testOptions(maxInFlight = 4, maxAttempts = 1, stopTimeout = 100.milliseconds),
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
    fun `#9782 a retry whose read on finds nothing it held leaves the aggregate parked by its ledger entry`(): Unit =
        runBlocking {
            // A log whose reads by aggregate leave x3 out, though its tail delivers it.
            val hiding = object : EventLog by log {
                override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                    log.readEntries(ref, fromVersion, toVersion).filter { it.stream.version != 3 }
            }
            val runtime = runtime(hiding)
            val (entered, release) = parked(runtime)
            failing.set(false)
            val retrying = async { runtime.retry(NAME, cart("x")) }
            entered.await()
            val x3 = appender.append("x")
            eventually { runtime.positions().single().watermark >= x3 }

            release.complete(Unit)
            retrying.await().assert().isEqualTo(RetryOutcome.PARKED)
            ledger.parked(ID, cart("x"))!!.fromVersion.assert().isEqualTo(2)
            handled.versionsOf("x").assert().containsExactly(1, 2)
        }

    private companion object {
        const val NAME = "held"
        val ID = SubscriptionId("shop", NAME)
    }
}
