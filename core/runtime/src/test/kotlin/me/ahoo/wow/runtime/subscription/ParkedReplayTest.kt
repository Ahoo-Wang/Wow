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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * A parking whose ledger entry is removed behind its worker (#7309): by an old owner that stalled past its lease and
 * finished a skip late, which the ledger does not fence, or by hand. The worker, which holds the aggregate parked and
 * so passes its entries over, notices at its next scan and replays the parking, or clears one it cannot read again.
 */
class ParkedReplayTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val handled = Handled()
    private val failing = AtomicBoolean(true)
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()
    private val warnings = LoggedEvents.of<SubscriptionWorker>()

    /** The scans' reads of what is due: one a scan. */
    private val scans = AtomicInteger()

    /** Run on the first read of `x`'s entry after it is set: the check's read, for a test that holds it. */
    @Volatile
    private var onCheck: (suspend () -> Unit)? = null

    private val ledger = object : FailureLedger by inner {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: AggregateRef?,
            limit: Int,
        ): List<ParkedAggregate> =
            inner.due(subscription, partitions, now, after, limit).also { scans.incrementAndGet() }

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            if (ref == cart("x")) {
                onCheck?.let { hold ->
                    onCheck = null
                    hold()
                }
            }
            return inner.parked(subscription, ref)
        }
    }

    private fun runtime(): SubscriptionRuntime {
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x" && entry.version == 1 && failing.get()) error("x-1 is broken")
            handled.record(entry)
        }
        val options = testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(SPEC, scanInterval = SCAN))
        return SubscriptionRuntime("group", log, InMemoryCheckpointStore(), ledger, listOf(subscription), options)
            .also { started += it }
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        started.forEach { it.stop() }
        warnings.close()
    }

    /** `x` parked from version 1 on [runtime], which holds back x2. */
    private suspend fun parked(runtime: SubscriptionRuntime) {
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { inner.parked(ID, cart("x")) != null }
        appender.append("x")
    }

    /** Waits until [done], or until [count] more scans ran without it: whichever, the test then reads what happened. */
    private suspend fun untilOrScans(count: Int, done: suspend () -> Boolean) {
        val from = scans.get()
        eventually { done() || scans.get() >= from + count }
    }

    @Test
    fun `a parking resolved behind its worker is replayed at the next scan, with what it held back, in order`(): Unit =
        runBlocking {
            parked(runtime())
            failing.set(false)
            // Resolved behind it, as a stalled old owner's late skip does; x3 then held back, which marks the parking.
            inner.resolveAnywhere(ID, cart("x"))
            appender.append("x")

            untilOrScans(SCANS) { handled.versionsOf("x").size == 3 }

            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
            inner.parked(ID, cart("x")).assert().isNull()
            warnings.messages.single { "resolved elsewhere" in it }.assert()
                .contains("$NAME in partition").contains("parked from version 1").contains("It is replayed")
            // No longer parked: what comes after is handled as it comes.
            appender.append("x")
            untilOrScans(SCANS) { handled.versionsOf("x").size == 4 }
            handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4)
        }

    @Test
    fun `a replay that fails again parks the aggregate anew, an entry the operator sees`(): Unit = runBlocking {
        parked(runtime())
        val first = checkNotNull(inner.parked(ID, cart("x")))
        inner.resolveAnywhere(ID, cart("x"))
        appender.append("x")

        untilOrScans(SCANS) { inner.parked(ID, cart("x")) != null }

        val again = checkNotNull(inner.parked(ID, cart("x")))
        again.fromVersion.assert().isEqualTo(1)
        again.reason.assert().isEqualTo("java.lang.IllegalStateException")
        again.revision.assert().isEqualTo(0L)
        again.assert().isNotEqualTo(first)
        handled.versionsOf("x").assert().isEmpty()
    }

    @Test
    fun `a skip of the worker's own between the check's read and its decision wins, and nothing is replayed`(): Unit = runBlocking {
        val runtime = runtime()
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { inner.parked(ID, cart("x")) != null }
        failing.set(false)
        val read = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        // Held at the check's read, which finds the entry gone, as one resolved behind the worker would be.
        onCheck = {
            inner.resolveAnywhere(ID, cart("x"))
            read.complete(Unit)
            proceed.await()
        }
        // x2 held back: it marks the parking, which the next scan checks.
        appender.append("x")

        // Ended either way: the check read the entry, or enough scans ran that it should have.
        untilOrScans(SCANS) { read.isCompleted }
        read.isCompleted.assert().isTrue()
        // Meanwhile the worker's own state moves on: an operator's skip of the parking it read.
        inner.park(ParkedAggregate(ID, cart("x"), partitionOfX(), 1, "again", 1))
        val skipping = async { runtime.skip(NAME, cart("x")) }
        skipping.await().assert().isTrue()
        proceed.complete(Unit)

        // Two scans after: a replay would have handled x1 and x2 by then, which the skip discarded.
        untilOrScans(2) { false }
        handled.versionsOf("x").assert().isEmpty()
        warnings.messages.filter { "resolved elsewhere" in it }.assert().isEmpty()
    }

    @Test
    fun `a partition stopped between the check's read and its decision replays nothing, and says nothing`(): Unit =
        runBlocking {
            val runtime = runtime()
            appender.append("x")
            runtime.start(setOf(0, 1))
            eventually { inner.parked(ID, cart("x")) != null }
            failing.set(false)
            val read = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            // Held at the check's read, which finds the entry gone.
            onCheck = {
                inner.resolveAnywhere(ID, cart("x"))
                read.complete(Unit)
                proceed.await()
            }
            appender.append("x")
            untilOrScans(SCANS) { read.isCompleted }
            read.isCompleted.assert().isTrue()
            // Meanwhile the partition stops here, as a hand-off stops it: its worker is done with it.
            runtime.stopPartition(partitionOfX())
            proceed.complete(Unit)

            untilOrScans(2) { false }
            handled.versionsOf("x").assert().isEmpty()
            warnings.messages.filter { "resolved elsewhere" in it }.assert().isEmpty()
        }

    @Test
    fun `a parking that can only be skipped, resolved behind its worker, is cleared and said so, not replayed`(): Unit =
        runBlocking {
            // Parked by an earlier run as skip-only: the start reads it so, and x1 is held back.
            appender.append("x")
            inner.park(ParkedAggregate(ID, cart("x"), partitionOfX(), 1, "gone", 0, skipOnly = true))
            val runtime = runtime()
            runtime.start(setOf(0, 1))
            failing.set(false)
            passed(runtime)
            // A scan checks x1's mark while the entry is still there: nothing to do.
            untilOrScans(2) { false }
            inner.resolveAnywhere(ID, cart("x"))
            // x2 held back: the next scan finds the entry gone, and clears the parking.
            appender.append("x")
            untilOrScans(SCANS) { warnings.messages.any { "resolved elsewhere" in it } }
            appender.append("x")
            eventually { handled.versionsOf("x").isNotEmpty() }

            // What it held back is not handled again; what comes after is.
            handled.versionsOf("x").assert().containsExactly(3)
            warnings.messages.single { "resolved elsewhere" in it }.assert()
                .contains("not replayed, since it can only be skipped").contains("are not handled")
        }

    private suspend fun partitionOfX(): Int = checkNotNull(log.positionOf(cart("x"), 1)).partition

    /** Waits until [runtime] has passed every entry appended so far, handled or held back. */
    private suspend fun passed(runtime: SubscriptionRuntime) =
        eventually { runtime.positions().all { it.watermark == (appender.ends[it.partition] ?: 0L) } }

    private companion object {
        const val NAME = "replaying"
        const val SCANS = 50
        val ID = SubscriptionId("shop", NAME)
        val SCAN = 10.milliseconds
        val SPEC = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours)
    }
}
