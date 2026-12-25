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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A parking whose ledger entry is removed behind its worker (#7309): by an old owner that stalled past its lease and
 * finished a skip late, which the ledger does not fence, or by hand. The worker, which holds the aggregate parked and
 * so holds its entries back, notices as it next does, or at a scan, and parks it again until it has replayed it, or
 * clears one that can only be skipped.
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

    /** Run after each read of `x`'s entry, with what it found. */
    @Volatile
    private var afterRead: ((ParkedAggregate?) -> Unit)? = null

    /** What the runtime told of its parkings. */
    private val notices = CopyOnWriteArrayList<ParkedNotice>()

    /** Run once, before the next park of `x` is written: another writer's park, for a test that races one. */
    @Volatile
    private var beforePark: (suspend () -> Unit)? = null

    /** Run once, before a replay of `x` that failed writes where it is parked now. */
    @Volatile
    private var beforeRepark: (suspend () -> Unit)? = null

    /** Run once, right after a replay of `x` that failed wrote that: holds the window before restoreParked. */
    @Volatile
    private var afterRepark: (suspend () -> Unit)? = null

    /** The parks of `x` written, the one [beforePark] races included. */
    private val xParks = AtomicInteger()

    /** How many reads of `x`'s entry pass before [afterCheck] runs: a retry's lookup reads it before the worker does. */
    @Volatile
    private var skipReads = 0

    /** Run once after a read of `x`'s entry returns, past [skipReads] reads: a test holds the reader there. */
    @Volatile
    private var afterCheck: (suspend () -> Unit)? = null

    /** The aggregate whose next ledger read fails once, as of a ledger that does not answer it. */
    @Volatile
    private var failReadOf: AggregateRef? = null

    /** Whether the ledger takes no park of `x`, which it then counts in [refused]. */
    @Volatile
    private var refusing = false
    private val refused = AtomicInteger()

    /** The aggregates whose [failingVersion] fails while [failing] is set. */
    @Volatile
    private var failingIds = setOf("x")

    @Volatile
    private var failingVersion = 1

    private val ledger = object : FailureLedger by inner {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> =
            inner.due(subscription, partitions, now, after, limit).also { scans.incrementAndGet() }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean = when {
            before == null && after != null -> {
                if (after.ref == cart("x")) {
                    beforePark?.let { racing ->
                        beforePark = null
                        racing()
                    }
                    if (refusing) {
                        refused.incrementAndGet()
                        error("The ledger is unavailable.")
                    }
                }
                inner.replace(null, after).also { if (after.ref == cart("x")) xParks.incrementAndGet() }
            }

            before != null && after != null -> {
                beforeRepark?.let { racing ->
                    beforeRepark = null
                    racing()
                }
                inner.replace(before, after).also {
                    afterRepark?.let { hold ->
                        afterRepark = null
                        hold()
                    }
                }
            }

            else -> inner.replace(before, after)
        }

        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            if (ref == cart("x")) {
                onCheck?.let { hold ->
                    onCheck = null
                    hold()
                }
            }
            if (ref == failReadOf) {
                failReadOf = null
                error("The ledger is unavailable.")
            }
            val found = inner.parked(subscription, ref)
            if (ref == cart("x")) {
                afterRead?.invoke(found)
                if (afterCheck != null && skipReads-- <= 0) {
                    afterCheck?.let { hold ->
                        afterCheck = null
                        hold()
                    }
                }
            }
            return found
        }
    }

    /** A runtime whose scans run every [scan]: an hour for a test that no check may race. */
    private fun runtime(scan: Duration = SCAN): SubscriptionRuntime {
        val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id in failingIds && entry.version == failingVersion && failing.get()) error("it is broken")
            handled.record(entry)
        }
        val options = testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(SPEC, scanInterval = scan))
        val told = ParkedNotifier { notices += it }
        return SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(subscription),
            options,
            notifier = told,
        ).also { started += it }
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
    fun `a parking resolved behind its worker is replayed once it holds back an entry, all it held back in order`(): Unit =
        runBlocking {
            parked(runtime())
            failing.set(false)
            // Resolved behind it, as a stalled old owner's late skip does; x3 then held back, which marks the parking.
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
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
    fun `a replay that fails again parks the aggregate anew, told as a live park, and its retry handles all in order`():
        Unit = runBlocking {
        val runtime = runtime()
        parked(runtime)
        val first = checkNotNull(inner.parked(ID, cart("x")))
        ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
        appender.append("x")

        // Parked again as the worker finds it gone, and from its own failure once the replay fails, which it tells.
        untilOrScans(SCANS) { notices.size == 2 }

        val again = checkNotNull(inner.parked(ID, cart("x")))
        again.fromVersion.assert().isEqualTo(1)
        again.reason.assert().isEqualTo("java.lang.IllegalStateException")
        again.assert().isNotEqualTo(first)
        handled.versionsOf("x").assert().isEmpty()
        // Told as a live park is: the console may have shown the parking before resolved.
        untilOrScans(SCANS) { notices.any { it.entry.failedAt == again.failedAt } }
        notices.single { it.entry.failedAt == again.failedAt }.kind.assert().isEqualTo(ParkedNotice.Kind.PARKED)
        // Once the cause is gone, a retry of the new parking handles everything it held back, in order, and resolves it.
        failing.set(false)
        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        inner.parked(ID, cart("x")).assert().isNull()
    }

    @Test
    fun `a retry arriving after a failed replay writes its new parking but before restoreParked runs its own retry (#8119)`():
        Unit = runBlocking {
        val runtime = runtime()
        parked(runtime)
        val parkedInLedger = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        afterRepark = {
            parkedInLedger.complete(Unit)
            proceed.await()
        }
        ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
        appender.append("x")

        parkedInLedger.await()
        // Where it failed is visible in the ledger, while the failed replay is still held before restoreParked.
        val retryReadLedger = CompletableDeferred<Unit>()
        afterRead = { found -> if (found != null) retryReadLedger.complete(Unit) }
        failing.set(false)
        val retried = async { runtime.retry(NAME, cart("x")) }
        retryReadLedger.await()
        // Release the failed replay; the operator's retry must run its own retry and resolve rather than join and return PARKED.
        proceed.complete(Unit)
        retried.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        inner.parked(ID, cart("x")).assert().isNull()
    }

    @Test
    fun `a retry arriving before a failed replay writes its new parking runs its own retry (#8119)`(): Unit =
        runBlocking {
            val runtime = runtime()
            parked(runtime)
            val beforeLedgerWrite = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            beforeRepark = {
                beforeLedgerWrite.complete(Unit)
                proceed.await()
            }
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
            appender.append("x")

            beforeLedgerWrite.await()
            val read = CompletableDeferred<Unit>()
            afterRead = { read.complete(Unit) }
            failing.set(false)
            val retried = async { runtime.retry(NAME, cart("x")) }
            read.await()
            proceed.complete(Unit)
            // Asked for once the replay had failed: never answered with that failure.
            retried.await().assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `a skip of the worker's own between the check's read and its decision wins, and nothing is replayed`(): Unit = runBlocking {
        val runtime = runtime()
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { inner.parked(ID, cart("x"))?.nextAttemptAt != null }
        failing.set(false)
        // x2 held back, and the ledger told of it: it marks the parking, which a scan checks, now and at the re-check.
        appender.append("x")
        passed(runtime)
        val read = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        // Held at the check's read, which finds the entry gone, as one resolved behind the worker would be.
        onCheck = {
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
            read.complete(Unit)
            proceed.await()
        }

        // Ended either way: the check read the entry, or enough scans ran that it should have.
        untilOrScans(SCANS) { read.isCompleted }
        read.isCompleted.assert().isTrue()
        // Meanwhile the worker's own state moves on: an operator's skip of the parking it read.
        ParkedAggregates(inner).park(ParkedAggregate(ID, cart("x"), partitionOfX(), 1, "again", 1))
        val skipping = async { runtime.skip(NAME, cart("x")) }
        skipping.await().assert().isTrue()
        proceed.complete(Unit)

        // Two scans after: a replay would have handled x1 and x2 by then, which the skip discarded.
        untilOrScans(2) { false }
        handled.versionsOf("x").assert().isEmpty()
        warnings.messages.filter { "resolved elsewhere" in it }.assert().isEmpty()
    }

    @Test
    fun `a parking resolved behind its worker after its last check is replayed within the re-check bound`(): Unit =
        runBlocking {
            parked(runtime())
            // A check reads the entry while it is still there, for x2's mark: nothing to replay.
            val present = CompletableDeferred<Unit>()
            afterRead = { found -> if (found != null) present.complete(Unit) }
            untilOrScans(SCANS) { present.isCompleted }
            present.isCompleted.assert().isTrue()
            failing.set(false)
            // Then resolved behind the worker, and no further entry of x comes to mark it again.
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))

            untilOrScans(ParkStates.RECHECK.toInt() + SCANS) { handled.versionsOf("x").size == 2 }
            handled.versionsOf("x").assert().containsExactly(1, 2)
            inner.parked(ID, cart("x")).assert().isNull()
        }

    @Test
    fun `a live park that finds the aggregate parked already, by another writer, tells nothing`(): Unit = runBlocking {
        val runtime = runtime()
        runtime.start(setOf(0, 1))
        // Another writer parks x first, as an owner the partition moved from would.
        beforePark = { ParkedAggregates(inner).park(elsewhere()) }
        appender.append("x")

        untilOrScans(SCANS) { xParks.get() >= 1 }
        // Two scans: a notice of the park would have been told by then.
        untilOrScans(2) { false }
        notices.assert().isEmpty()
        inner.parked(ID, cart("x"))!!.reason.assert().isEqualTo("elsewhere")
    }

    @Test
    fun `a parking gone that another writer parks meanwhile stands, neither put back nor told`(): Unit = runBlocking {
        parked(runtime())
        beforePark = { ParkedAggregates(inner).park(elsewhere()) }
        ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
        appender.append("x")

        untilOrScans(SCANS) { xParks.get() >= 2 }
        untilOrScans(2) { false }
        // The first park's notice alone.
        notices.map { it.entry.reason }.assert().containsExactly("java.lang.IllegalStateException")
        inner.parked(ID, cart("x"))!!.reason.assert().isEqualTo("elsewhere")
        warnings.messages.filter { "resolved elsewhere" in it }.assert().isEmpty()
    }

    @Test
    fun `a replay that fails on an aggregate another writer parked anew meanwhile tells nothing`(): Unit =
        runBlocking {
            parked(runtime())
            val raced = CompletableDeferred<Unit>()
            beforeRepark = {
                val standing = checkNotNull(inner.parked(ID, cart("x")))
                ParkedAggregates(inner).repark(elsewhere().copyWith(failedAt = standing.failedAt + 1)).changed
                    .assert().isTrue()
                raced.complete(Unit)
            }
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
            appender.append("x")

            raced.await()
            untilOrScans(2) { false }
            // The first park's notice alone.
            notices.map { it.entry.reason }.assert().containsExactly("java.lang.IllegalStateException")
            inner.parked(ID, cart("x"))!!.reason.assert().isEqualTo("elsewhere")
        }

    @Test
    fun `a retry whose ledger read found nothing leaves the park that landed after its read`(): Unit = runBlocking {
        failingVersion = 2
        val runtime = runtime()
        appender.append("x")
        runtime.start(setOf(0, 1))
        eventually { handled.versionsOf("x") == listOf(1) }
        // The retry's own read of the ledger (after its lookup's) finds nothing, and is held once it has read.
        val read = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        skipReads = 1
        afterCheck = {
            read.complete(Unit)
            proceed.await()
        }
        val retrying = async { runtime.retry(NAME, cart("x")) }
        untilOrScans(SCANS) { read.isCompleted }
        read.isCompleted.assert().isTrue()
        // Meanwhile x2 fails and parks, and x3 is held back behind it.
        appender.append("x")
        eventually { inner.parked(ID, cart("x")) != null }
        appender.append("x")
        passed(runtime)
        proceed.complete(Unit)

        retrying.await().assert().isEqualTo(RetryOutcome.NOT_PARKED)
        // The park stands: x4 is held back too, the ledger parks x from version 2.
        appender.append("x")
        passed(runtime)
        handled.versionsOf("x").assert().containsExactly(1)
        inner.parked(ID, cart("x"))!!.fromVersion.assert().isEqualTo(2)
    }

    @Test
    fun `a retry that finds the entry of the parking it holds gone replays it, as the check does`(): Unit =
        runBlocking {
            // No check runs: the operator's retry is what finds the entry gone.
            val runtime = runtime(scan = 1.hours)
            parked(runtime)
            // x2 held back: the worker holds the parking in memory, which it writes after the ledger's entry.
            passed(runtime)
            failing.set(false)
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))

            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            handled.versionsOf("x").assert().containsExactly(1, 2)
            warnings.messages.single { "resolved elsewhere" in it }.assert().contains("It is replayed")
        }

    @Test
    fun `a retry whose put-back the ledger refuses fails with it, and writes nothing more on its own`(): Unit =
        runBlocking {
            val runtime = runtime(scan = 1.hours)
            parked(runtime)
            passed(runtime)
            failing.set(false)
            refusing = true
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))

            val failure = runCatching { withTimeout(10.seconds) { runtime.retry(NAME, cart("x")) } }.exceptionOrNull()
            checkNotNull(failure).message.assert().isEqualTo("The ledger is unavailable.")
            refused.get().assert().isEqualTo(1)
            inner.parked(ID, cart("x")).assert().isNull()

            refusing = false
            runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(1, 2)
        }

    @Test
    fun `a check whose read of one aggregate fails puts off that aggregate alone, to the next scan`(): Unit =
        runBlocking {
            val y = besideX()
            failingIds = setOf("x", y)
            val runtime = runtime()
            appender.append("x")
            appender.append(y)
            runtime.start(setOf(0, 1))
            eventually {
                inner.parked(ID, cart("x"))?.nextAttemptAt != null &&
                    inner.parked(ID, cart(y))?.nextAttemptAt != null
            }
            failing.set(false)
            // Both resolved behind the worker once they held an entry back, as the check reads x, which fails.
            onCheck = {
                ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
                ParkedAggregates(inner).resolveAnywhere(ID, cart(y))
                failReadOf = cart("x")
            }
            appender.append(y)
            appender.append("x")

            val failed = "Failed to read the ledger entry of ${cart("x")}"
            untilOrScans(SCANS) { warnings.messages.any { failed in it } }
            // Within a few scans, not the thirty a re-check waits.
            untilOrScans(4) { handled.versionsOf("x").size == 2 }
            handled.versionsOf("x").assert().containsExactly(1, 2)
            warnings.messages.single { failed in it }
            // y at that check, or, read before x in it, at its re-check.
            untilOrScans(ParkStates.RECHECK.toInt() + SCANS) { handled.versionsOf(y).size == 2 }
            handled.versionsOf(y).assert().containsExactly(1, 2)
        }

    @Test
    fun `a parking whose put-back keeps failing holds up no other aggregate, and is put back at a later scan`(): Unit =
        runBlocking {
            val y = besideX()
            failingIds = setOf("x", y)
            val runtime = runtime()
            listOf("x", y).forEach { appender.append(it) }
            runtime.start(setOf(0, 1))
            eventually { inner.parked(ID, cart("x")) != null && inner.parked(ID, cart(y)) != null }
            failing.set(false)
            listOf("x", y).forEach { appender.append(it) }
            // The ledger is told of x2 and y2: only a scan finds a parking gone from here on.
            passed(runtime)
            refusing = true
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
            eventually { refused.get() > 0 }

            ParkedAggregates(inner).resolveAnywhere(ID, cart(y))
            eventually { handled.versionsOf(y) == listOf(1, 2) }
            handled.versionsOf("x").assert().isEmpty()

            refusing = false
            eventually { handled.versionsOf("x") == listOf(1, 2) }
        }

    @Test
    fun `a put-back a scan began is not tried again once its partition stopped`(): Unit = runBlocking {
        val runtime = runtime()
        parked(runtime)
        passed(runtime)
        val writing = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        // The write fails once, after the partition stopped: the ledger would take the next one.
        beforePark = {
            writing.complete(Unit)
            stopped.await()
            error("The ledger is unavailable.")
        }
        ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
        writing.await()

        runtime.stopPartition(partitionOfX())
        stopped.complete(Unit)

        untilOrScans(2) { false }
        inner.parked(ID, cart("x")).assert().isNull()
    }

    @Test
    fun `a check whose read a stop cancels tells no failed read`(): Unit = runBlocking {
        val runtime = runtime()
        parked(runtime)
        passed(runtime)
        eventually { inner.parked(ID, cart("x"))?.nextAttemptAt != null }
        val reading = CompletableDeferred<Unit>()
        onCheck = {
            reading.complete(Unit)
            awaitCancellation()
        }
        // x3 held back marks the parking due: the next scan's check reads its entry, and is held there.
        appender.append("x")
        reading.await()

        runtime.stop()

        warnings.messages.filter { "Failed to read the ledger entry" in it }.assert().isEmpty()
    }

    @Test
    fun `a retry that finds the entry of a parking it holds that can only be skipped gone clears it, not replayed`():
        Unit = runBlocking {
        // Parked by an earlier run as skip-only: the start reads it so, and x1 is held back.
        appender.append("x")
        ParkedAggregates(inner).park(ParkedAggregate(ID, cart("x"), partitionOfX(), 1, "gone", 0, skipOnly = true))
        // No check runs: the operator's retry is what finds the entry gone.
        val runtime = runtime(scan = 1.hours)
        runtime.start(setOf(0, 1))
        failing.set(false)
        passed(runtime)
        ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))

        runtime.retry(NAME, cart("x")).assert().isEqualTo(RetryOutcome.NOT_PARKED)

        warnings.messages.single { "resolved elsewhere" in it }.assert()
            .contains("not replayed, since it can only be skipped")
        // What it held back is not handled; what comes after is, as it comes.
        appender.append("x")
        eventually { handled.versionsOf("x").isNotEmpty() }
        handled.versionsOf("x").assert().containsExactly(2)
    }

    @Test
    fun `a partition stopped between the check's read and its decision replays nothing, and says nothing`(): Unit =
        runBlocking {
            val runtime = runtime()
            appender.append("x")
            runtime.start(setOf(0, 1))
            eventually { inner.parked(ID, cart("x"))?.nextAttemptAt != null }
            failing.set(false)
            // The ledger is told of x2 before a check finds the entry gone: at the next scan, or at the re-check.
            appender.append("x")
            passed(runtime)
            val read = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            // Held at the check's read, which finds the entry gone.
            onCheck = {
                ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
                read.complete(Unit)
                proceed.await()
            }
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
            ParkedAggregates(inner).park(ParkedAggregate(ID, cart("x"), partitionOfX(), 1, "gone", 0, skipOnly = true))
            val runtime = runtime()
            runtime.start(setOf(0, 1))
            failing.set(false)
            passed(runtime)
            // A scan checks x1's mark while the entry is still there: nothing to do.
            untilOrScans(2) { false }
            ParkedAggregates(inner).resolveAnywhere(ID, cart("x"))
            // x2 held back: the next scan finds the entry gone, and clears the parking.
            appender.append("x")
            untilOrScans(SCANS) { warnings.messages.any { "resolved elsewhere" in it } }
            appender.append("x")
            eventually { handled.versionsOf("x").isNotEmpty() }

            // What it held back while the ledger parked it is not handled again; what came since is (#10760).
            eventually { handled.versionsOf("x").size == 2 }
            handled.versionsOf("x").assert().containsExactly(2, 3)
            warnings.messages.single { "resolved elsewhere" in it }.assert()
                .contains("not replayed, since it can only be skipped").contains("are not handled")
        }

    /** The id of an aggregate in `x`'s partition. */
    private fun besideX(): String = generateSequence(0) { it + 1 }.map { "y-$it" }
        .first { Partitioner.partitionOf(cart(it), 2) == Partitioner.partitionOf(cart("x"), 2) }

    private suspend fun partitionOfX(): Int = checkNotNull(log.positionOf(cart("x"), 1)).partition

    /** x parked from version 1 by another writer, now: its first automatic retry is an hour away. */
    private fun elsewhere() = ParkedAggregate(
        ID,
        cart("x"),
        Partitioner.partitionOf(cart("x"), 2),
        1,
        "elsewhere",
        System.currentTimeMillis(),
    )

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
