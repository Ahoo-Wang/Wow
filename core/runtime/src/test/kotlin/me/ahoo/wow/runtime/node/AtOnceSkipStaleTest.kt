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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.Handled
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's skip acted on at once names the parking it discards ([ParkedOps.skip]'s `failedAt`, #7387). The
 * parking can change between the check of that time, as `locate` reads the entry, and the skip's resolve in the
 * aggregate's lane (#7412): a retry may resolve it and a new failure park the aggregate again, or a retry fail again
 * and park it anew. The skip then discards a parking nobody looked at. It must answer STALE and leave it parked.
 */
class AtOnceSkipStaleTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val inner = InMemoryFailureLedger()
    private val handled = Handled()
    private val now = AtomicLong(1_700_000_000_000L)
    private var runtime: SubscriptionRuntime? = null

    /** The version of x that fails; 0 for none. */
    private val failOn = AtomicInteger(1)

    /** How many reads of x's entry pass before the next one is held at [readHeld] until [proceed]; -1 for none. */
    private val holdAt = AtomicInteger(-1)
    private val readHeld = CompletableDeferred<Unit>()
    private val proceed = CompletableDeferred<Unit>()

    /** Run as x's version [failOn] is handled, before it fails: a test holds the lane there. */
    @Volatile
    private var onFailing: (suspend () -> Unit)? = null

    /** The reads of x's entry. */
    private val xReads = AtomicInteger()

    /** While set, x's entry reads as none: a retry asked then queues nothing, whatever the ledger holds. */
    @Volatile
    private var hidden = false

    private val ledger = object : FailureLedger by inner {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            if (ref == cart("x")) {
                xReads.incrementAndGet()
                if (hidden) return null
            }
            val found = inner.parked(subscription, ref)
            if (ref == cart("x") && holdAt.get() >= 0 && holdAt.getAndDecrement() == 0) {
                readHeld.complete(Unit)
                proceed.await()
            }
            return found
        }
    }

    @AfterEach
    fun stop(): Unit = runBlocking { runtime?.stop() }

    private suspend fun started(): SubscriptionRuntime {
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x" && entry.version == failOn.get()) {
                onFailing?.let { hold ->
                    onFailing = null
                    hold()
                }
                error("x${entry.version} is broken")
            }
            handled.record(entry)
        }
        // Nothing retries on its own: the test's retries are an operator's.
        val spec = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours)
        val options = testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours))
        val clock = clockOf { now.get() }
        val checkpoints = InMemoryCheckpointStore()
        return SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(subscription),
            options,
            clock
        ).also {
            runtime = it
            it.start(setOf(0, 1))
        }
    }

    private suspend fun entry(): ParkedAggregate? = inner.parked(ID, cart("x"))

    /** Waits until [runtime] has passed every entry appended so far, handled or held back. */
    private suspend fun passed(runtime: SubscriptionRuntime) =
        eventually { runtime.positions().all { it.watermark == (appender.ends[it.partition] ?: 0L) } }

    /** x1 parked at F1 on [runtime], and an operator's skip of it, held at its read of x's entry after `locate`. */
    private suspend fun CoroutineScope.skipHeld(runtime: SubscriptionRuntime): Pair<Long, Deferred<ParkedOps.Outcome>> {
        appender.append("x")
        eventually { entry() != null }
        val f1 = entry()!!.failedAt
        holdAt.set(1)
        val ops = ParkedOps.of(listOf(runtime))
        val skipping = async { ops.skip(ID, cart("x"), f1) }
        withTimeout(10.seconds) { readHeld.await() }
        // What parks from now on parks at another time than F1.
        now.addAndGet(1_000)
        return f1 to skipping
    }

    @Test
    fun `a skip of a parking that a retry resolved, the aggregate parked again since, is stale and discards nothing`():
        Unit = runBlocking {
        val runtime = started()
        val (f1, skipping) = skipHeld(runtime)

        // Meanwhile x1 passes: a retry resolves F1. Then x2 fails, live, and parks at F2.
        failOn.set(2)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        appender.append("x")
        eventually { entry() != null }
        val f2 = entry()!!.failedAt
        (f2 != f1).assert().isTrue()

        proceed.complete(Unit)
        skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        entry()!!.failedAt.assert().isEqualTo(f2)
        // x2 stays parked: x3 waits behind it, and a retry takes both, in order.
        appender.append("x")
        passed(runtime)
        handled.versionsOf("x").assert().containsExactly(1)
        failOn.set(0)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a skip of a parking that a failed retry parked anew is stale and leaves it parked`(): Unit = runBlocking {
        val runtime = started()
        val (f1, skipping) = skipHeld(runtime)

        // Meanwhile a retry fails again: x1 is parked anew, at F2.
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
        val f2 = entry()!!.failedAt
        (f2 != f1).assert().isTrue()

        proceed.complete(Unit)
        skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        entry()!!.failedAt.assert().isEqualTo(f2)
    }

    @Test
    fun `a skip that finds the aggregate parked behind it, in its lane, at another time is stale and keeps it parked`():
        Unit = runBlocking {
        val runtime = started()
        val (_, skipping) = skipHeld(runtime)

        // A retry resolves F1; x2 then runs in the lane, held as it fails, so the skip queues behind it.
        failOn.set(2)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        val failing = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        onFailing = {
            failing.complete(Unit)
            fail.await()
        }
        appender.append("x")
        withTimeout(10.seconds) { failing.await() }
        proceed.complete(Unit)
        // The skip claims the aggregate, no parking held, and waits in the lane: a retry asked now answers PARKED, as
        // it does while a skip runs, where it answered NOT_PARKED before. x2 then fails and parks at F2.
        eventually { runtime.retry(NAME, cart("x")) == RetryOutcome.PARKED }
        fail.complete(Unit)

        skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        // The newer parking, x2's at F2, is what the ledger holds and what an operator is shown.
        val f2 = entry()!!
        f2.fromVersion.assert().isEqualTo(2)
        ParkedOps.of(listOf(runtime)).get(ID, cart("x"))!!.entry.failedAt.assert().isEqualTo(f2.failedAt)
        // x2 is held parked: x3 waits behind it, and a retry takes both, in order.
        appender.append("x")
        passed(runtime)
        handled.versionsOf("x").assert().containsExactly(1)
        failOn.set(0)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a skip of the parking still there resolves it as before, a live entry's parking behind it included`(): Unit =
        runBlocking {
            val runtime = started()
            // Another writer parks x at F1 from version 1, which this worker does not hold: x1 then runs in the lane.
            val f1 = ParkedAggregate(ID, cart("x"), Partitioner.partitionOf(cart("x"), 2), 1, "elsewhere", now.get())
            inner.park(f1)
            val failing = CompletableDeferred<Unit>()
            val fail = CompletableDeferred<Unit>()
            onFailing = {
                failing.complete(Unit)
                fail.await()
            }
            appender.append("x")
            withTimeout(10.seconds) { failing.await() }
            now.addAndGet(1_000)
            val reads = xReads.get()
            val skipping = async { ParkedOps.of(listOf(runtime)).skip(ID, cart("x"), f1.failedAt) }
            // Its three reads of the entry done (`locate`, and each lookup of the worker), the skip claims the
            // aggregate, with no parking held, and waits in the lane behind x1. A retry asked with the entry hidden
            // answers PARKED once it has, as during a skip, and NOT_PARKED before, queueing nothing either way.
            eventually { xReads.get() >= reads + 3 }
            hidden = true
            eventually { runtime.retry(NAME, cart("x")) == RetryOutcome.PARKED }
            hidden = false
            // x1 then fails and parks: the ledger keeps F1, from the same version, and the skip of F1 resolves it, the
            // parking of x1 behind it with it.
            fail.complete(Unit)

            skipping.await().assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            entry().assert().isNull()
            ParkedOps.of(listOf(runtime)).get(ID, cart("x")).assert().isNull()
            // Nothing stays parked: x2 is handled as it comes; x1 went with F1.
            failOn.set(0)
            appender.append("x")
            eventually { handled.versionsOf("x").isNotEmpty() }
            handled.versionsOf("x").assert().containsExactly(2)
        }

    private companion object {
        const val NAME = "skipping"
        val ID = SubscriptionId("shop", NAME)
    }
}
