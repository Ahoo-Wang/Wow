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
import kotlinx.coroutines.CoroutineStart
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
import me.ahoo.wow.runtime.subscription.endsParking
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's skip acted on at once names the parking it discards ([ParkedOps.skip]'s `parkingId`, #7387). The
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

    /** Run once right before `ledger.resolve` for `x`, so a test can race another writer into the skip's write. */
    @Volatile
    private var beforeResolve: (suspend () -> Unit)? = null

    /** The reads of x's entry. */
    private val xReads = AtomicInteger()

    /** While set, x's entry reads as none: a retry asked then queues nothing, whatever the ledger holds. */
    @Volatile
    private var hidden = false

    private val ledger = object : FailureLedger by inner {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            if (ref == cart("x")) {
                xReads.incrementAndGet()
                if (hidden) return null
            }
            val found = inner.row(subscription, ref)
            if (ref == cart("x") && holdAt.get() >= 0 && holdAt.getAndDecrement() == 0) {
                readHeld.complete(Unit)
                proceed.await()
            }
            return found
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before != null && endsParking(before, after) && before.ref == cart("x")) {
                beforeResolve?.let { hook ->
                    beforeResolve = null
                    hook()
                }
            }
            return inner.replace(before, after)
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
                if (entry.version == failOn.get()) {
                    error("x${entry.version} is broken")
                }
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
    private suspend fun CoroutineScope.skipHeld(
        runtime: SubscriptionRuntime
    ): Pair<String, Deferred<ParkedOps.Outcome>> {
        appender.append("x")
        eventually { entry() != null }
        val f1 = entry()!!.parkingId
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
        val f2 = entry()!!.parkingId
        (f2 != f1).assert().isTrue()

        proceed.complete(Unit)
        skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        entry()!!.parkingId.assert().isEqualTo(f2)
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
        val f2 = entry()!!.parkingId
        (f2 != f1).assert().isTrue()

        proceed.complete(Unit)
        skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        entry()!!.parkingId.assert().isEqualTo(f2)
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
            val f1 = ParkedAggregate.of(ID, cart("x"), Partitioner.partitionOf(cart("x"), 2), 1, "elsewhere", now.get())
            ParkedAggregates(inner).park(f1)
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
            val skipping = async { ParkedOps.of(listOf(runtime)).skip(ID, cart("x"), f1.parkingId) }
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

    @Test
    fun `a skip whose resolve races a resolve and repark leaves the new parking standing (#8949)`(): Unit =
        runBlocking {
            val runtime = started()
            appender.append("x")
            eventually { entry() != null }
            val f1 = entry()!!
            val newer = ParkedAggregate.of(ID, cart("x"), f1.partition, 2, "newer", f1.failedAt + 1_000)

            beforeResolve = {
                ParkedAggregates(inner).resolve(inner.parked(ID, cart("x"))!!.token)
                ParkedAggregates(inner).park(newer)
            }

            ParkedOps.of(listOf(runtime)).skip(ID, cart("x"), f1.parkingId).assert()
                .isEqualTo(ParkedOps.Outcome.STALE)
            entry()!!.parkingId.assert().isEqualTo(newer.parkingId)
            entry()!!.fromVersion.assert().isEqualTo(2)
        }

    @Test
    fun `a retry naming a parking replaced before the worker runs is stale and does not handle the new one (#8996)`():
        Unit = runBlocking {
        val runtime = started()
        appender.append("x")
        eventually { entry() != null }
        val f1 = entry()!!.parkingId

        // Hold the retry after ParkedOps.locate read F1, before SubscriptionRuntime.retry reads it.
        holdAt.set(1)
        val ops = ParkedOps.of(listOf(runtime))
        val retrying = async { ops.retry(ID, cart("x"), f1) }
        withTimeout(10.seconds) { readHeld.await() }

        // Resolve F1, then park x2 at F2; the handler would succeed if called on x2!
        now.addAndGet(1_000)
        failOn.set(2)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        appender.append("x")
        eventually { entry() != null }
        val f2 = entry()!!.parkingId
        (f2 != f1).assert().isTrue()
        failOn.set(0)

        proceed.complete(Unit)
        retrying.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        entry()!!.parkingId.assert().isEqualTo(f2)
        handled.versionsOf("x").assert().containsExactly(1)

        // Retrying with the current parking handles x2 and resolves it.
        ops.retry(ID, cart("x"), f2).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        entry().assert().isNull()
        handled.versionsOf("x").assert().containsExactly(1, 2)
    }

    @Test
    fun `a retry naming a parking replaced while running leaves the new parking standing (#8996)`(): Unit =
        runBlocking {
            val runtime = started()
            appender.append("x")
            eventually { entry() != null }
            val f1Entry = entry()!!
            val f1 = f1Entry.failedAt
            val partition = f1Entry.partition

            // Hold right after ParkedRetryRun.currentEntry reads F1 (read #0 = placeOf, #1 = worker.retry, #2 = currentEntry).
            failOn.set(0)
            holdAt.set(2)
            val retrying = async { runtime.retry(NAME, cart("x"), f1Entry.parkingId) }
            withTimeout(10.seconds) { readHeld.await() }

            // While the retry is running against F1, F1 is replaced by F2 in the ledger.
            ParkedAggregates(inner).resolve(f1Entry.token)
            ParkedAggregates(inner).park(ParkedAggregate.of(ID, cart("x"), partition, 1, "newer", f1 + 500))

            proceed.complete(Unit)
            // writes.resolve(F1) refuses to delete F2, leaving F2 standing and answering PARKED.
            retrying.await().assert().isEqualTo(RetryOutcome.PARKED)
            entry()!!.failedAt.assert().isEqualTo(f1 + 500)
        }

    @Test
    fun `a queued fenced retry whose parking changed before ParkedRetryRun starts is stale (#8996)`(): Unit =
        runBlocking {
            val runtime = started()
            val partition = Partitioner.partitionOf(cart("x"), 2)

            // Park F1 externally in the ledger only (worker does not know it's parked yet), then hold x1 in the lane.
            val f1Entry = ParkedAggregate.of(ID, cart("x"), partition, 1, "external", now.get())
            ParkedAggregates(inner).park(f1Entry)
            val inLane = CompletableDeferred<Unit>()
            val releaseLane = CompletableDeferred<Unit>()
            failOn.set(1)
            onFailing = {
                inLane.complete(Unit)
                releaseLane.await()
            }
            appender.append("x")
            withTimeout(10.seconds) { inLane.await() }

            // Queue a fenced retry of F1 while x1 is still running in the lane. UNDISPATCHED runs synchronously
            // through locate, acts, placeOf, worker.retry (4 reads), and enqueue until result.await(); the
            // hidden-entry probe confirms the worker marked State.Retrying(failedAt = F1).
            val ops = ParkedOps.of(listOf(runtime))
            val readsBeforeQueue = xReads.get()
            val retrying = async(start = CoroutineStart.UNDISPATCHED) { ops.retry(ID, cart("x"), f1Entry.parkingId) }
            xReads.get().assert().isEqualTo(readsBeforeQueue + 4)
            hidden = true
            runtime.retry(NAME, cart("x"), parkingId = "stale-id").assert().isEqualTo(RetryOutcome.STALE)
            hidden = false

            // An unnamed retry arriving now joins the queued retry at result.await(); it must never receive STALE.
            val unnamedJoining = async(start = CoroutineStart.UNDISPATCHED) { runtime.retry(NAME, cart("x")) }
            unnamedJoining.isCompleted.assert().isFalse()

            // Replace F1 with F2 in the ledger before the lane moves to the queued retry.
            val f2FailedAt = f1Entry.failedAt + 1_000
            val f2Entry = ParkedAggregate.of(ID, cart("x"), partition, 1, "newer", f2FailedAt)
            ParkedAggregates(inner).resolve(f1Entry.token)
            ParkedAggregates(inner).park(f2Entry)

            // A valid fenced retry naming the standing F2 while R1(F1) is still active answers PARKED, not STALE.
            ops.retry(ID, cart("x"), f2Entry.parkingId).assert().isEqualTo(ParkedOps.Outcome.PARKED)

            // Release x1 so the lane runs the queued retry's ParkedRetryRun.currentEntry against F2.
            val readsBeforeRun = xReads.get()
            failOn.set(0)
            releaseLane.complete(Unit)

            retrying.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
            unnamedJoining.await().assert().isEqualTo(RetryOutcome.PARKED)
            xReads.get().assert().isGreaterThan(readsBeforeRun)
            entry()!!.failedAt.assert().isEqualTo(f2FailedAt)
            // x1 ran once as the live lane item; the stale retry did not run the handler a second time.
            handled.versionsOf("x").assert().containsExactly(1)
        }

    @Test
    fun `a queued fenced retry whose parking disappeared before ParkedRetryRun starts answers NOT_PARKED (#8996)`():
        Unit = runBlocking {
        val runtime = started()
        val partition = Partitioner.partitionOf(cart("x"), 2)

        val f1Entry = ParkedAggregate.of(ID, cart("x"), partition, 1, "external", now.get())
        ParkedAggregates(inner).park(f1Entry)
        val inLane = CompletableDeferred<Unit>()
        val releaseLane = CompletableDeferred<Unit>()
        failOn.set(1)
        onFailing = {
            inLane.complete(Unit)
            releaseLane.await()
        }
        appender.append("x")
        withTimeout(10.seconds) { inLane.await() }

        val ops = ParkedOps.of(listOf(runtime))
        val readsBeforeQueue = xReads.get()
        val retryingGone = async(start = CoroutineStart.UNDISPATCHED) { ops.retry(ID, cart("x"), f1Entry.parkingId) }
        xReads.get().assert().isEqualTo(readsBeforeQueue + 4)
        hidden = true
        runtime.retry(NAME, cart("x"), parkingId = "stale-id").assert().isEqualTo(RetryOutcome.STALE)
        hidden = false

        ParkedAggregates(inner).resolve(f1Entry.token)
        val readsBeforeRun = xReads.get()
        // Release x1 without failing so it does not re-park in the ledger before our queued retry runs.
        failOn.set(0)
        releaseLane.complete(Unit)

        retryingGone.await().assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        xReads.get().assert().isGreaterThan(readsBeforeRun)
        // Only the live x1 item ran; the NOT_PARKED retry did not run the handler again.
        handled.versionsOf("x").assert().containsExactly(1)
    }

    private companion object {
        const val NAME = "skipping"
        val ID = SubscriptionId("shop", NAME)
    }
}
