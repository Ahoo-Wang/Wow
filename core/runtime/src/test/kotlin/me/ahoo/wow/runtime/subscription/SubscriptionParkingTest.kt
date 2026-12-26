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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class SubscriptionParkingTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val checkpoints = RecordingCheckpoints()
    private val ledger = InMemoryFailureLedger()
    private val clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC)
    private val handled = Handled()
    private val failing = AtomicBoolean(true)
    private val attempts = AtomicInteger()
    private val handlerDelay = AtomicInteger()
    private val failAt = AtomicInteger(2)

    /** Fails x's version [failAt] while [failing]; records only what it handled successfully. */
    private val subscription = Subscription("parking", SubscriptionFilter("shop")) { entry ->
        if (entry.ref.id == "x" && entry.version == failAt.get()) {
            attempts.incrementAndGet()
            if (failing.get()) error("x-${entry.version} is broken")
        }
        if (entry.ref.id == "x") delay(handlerDelay.get().toLong())
        handled.record(entry)
    }

    private fun runtime(ledger: FailureLedger = this.ledger, log: EventLog = this.log) = SubscriptionRuntime(
        testGroup("group"),
        log,
        checkpoints,
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 3),
        clock,
    )

    private val all = setOf(0, 1)

    /** x1 y1 x2 y2 x3 y3 x4: x parks at version 2. */
    private suspend fun parkX(runtime: SubscriptionRuntime) {
        listOf("x", "y", "x", "y", "x", "y", "x").forEach { appender.append(it) }
        runtime.start(all)
        eventually {
            ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null && handled.versionsOf("y").size == 3
        }
        eventually { checkpointsReachEnd() }
    }

    private suspend fun checkpointsReachEnd(subscription: String = "parking"): Boolean = all.all { partition ->
        val end = appender.ends[partition] ?: 0L
        end == 0L || checkpoints.loadCheckpoint(testGroup("group"), subscription, partition)?.position == end
    }

    @Test
    fun `a rejection should park its aggregate at once, without a retry`(): Unit = runBlocking {
        val rejections = AtomicInteger()
        val rejecting = Subscription("rejecting", SubscriptionFilter("shop")) { entry ->
            if (entry.ref.id == "x") {
                rejections.incrementAndGet()
                throw HandlingRejectedException(ErrorInfo("cart.forbidden", "No."), "x is refused.")
            }
        }
        val runtime =
            SubscriptionRuntime(testGroup("group"), log, checkpoints, ledger, listOf(rejecting), testOptions(), clock)
        appender.append("x")
        runtime.start(all)
        eventually { ledger.parked(SubscriptionId("shop", "rejecting"), cart("x")) != null }
        runtime.stop()
        // Decision D153: a business outcome does not change on a retry.
        rejections.get().assert().isEqualTo(1)
        ledger.parked(SubscriptionId("shop", "rejecting"), cart("x"))!!.reason.assert().contains("x is refused.")
    }

    @Test
    fun `a failing aggregate is parked after its retries and the others move on`(): Unit = runBlocking {
        val runtime = runtime()
        parkX(runtime)
        runtime.stop()

        attempts.get().assert().isEqualTo(3)
        val parked = ledger.parked(SubscriptionId("shop", "parking"), cart("x"))!!
        parked.fromVersion.assert().isEqualTo(2)
        parked.reason.assert().isEqualTo("java.lang.IllegalStateException")
        parked.failedAt.assert().isEqualTo(clock.millis())
        handled.versionsOf("x").assert().isEqualTo(listOf(1))
        handled.versionsOf("y").assert().isEqualTo(listOf(1, 2, 3))
    }

    @Test
    fun `retry handles the parked aggregate from its parked version, then its new entries`(): Unit = runBlocking {
        val runtime = runtime()
        parkX(runtime)
        failing.set(false)
        runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        (ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null).assert().isFalse()
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 4))
        // Retrying reads the entries with their positions, as the tail hands them over.
        handled.entries.filter { it.first == "x" && it.second >= 2 }
            .map { it.third }
            .assert().isEqualTo((2..4).map { log.positionOf(cart("x"), it)?.sequence })

        appender.append("x")
        eventually { handled.versionsOf("x").size == 5 }
        runtime.stop()
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 4, 5))
    }

    @Test
    fun `retry while new entries arrive handles every version once, in order`(): Unit = runBlocking {
        val runtime = runtime()
        parkX(runtime)
        failing.set(false)
        handlerDelay.set(1)
        val writer = launch(Dispatchers.Default) {
            repeat(60) {
                appender.append("x")
                yield()
            }
        }
        val retried = async(Dispatchers.Default) { runtime.retry("parking", cart("x")) }
        writer.join()
        retried.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        eventually { handled.versionsOf("x").lastOrNull() == 64 }
        // Every entry taken is done with, a copy of what the retry handled among them: none can be handled after.
        eventually { runtime.positions().all { it.watermark == (appender.ends[it.partition] ?: 0L) } }
        runtime.stop()
        handled.versionsOf("x").assert().isEqualTo((1..64).toList())
    }

    @Test
    fun `a retry that fails again keeps the aggregate parked`(): Unit = runBlocking {
        val runtime = runtime()
        parkX(runtime)
        runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
        ledger.parked(SubscriptionId("shop", "parking"), cart("x"))!!.fromVersion.assert().isEqualTo(2)
        appender.append("x")
        appender.append("y")
        eventually { handled.versionsOf("y").size == 4 }
        eventually { checkpointsReachEnd() }
        handled.versionsOf("x").assert().isEqualTo(listOf(1))
        runtime.stop()
    }

    @Test
    fun `a retry that fails further on keeps the aggregate parked from there, with the new reason`(): Unit =
        runBlocking {
            val runtime = runtime()
            parkX(runtime)
            failAt.set(3)
            runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
            val parked = ledger.parked(SubscriptionId("shop", "parking"), cart("x"))!!
            parked.fromVersion.assert().isEqualTo(3)
            // #6588: the failure's class; its message, which may quote a value, is in the log alone.
            parked.reason.assert().isEqualTo("java.lang.IllegalStateException")
            handled.versionsOf("x").assert().isEqualTo(listOf(1, 2))

            // A new entry of x is skipped while it is parked; the next retry starts at version 3, not 2.
            appender.append("x")
            appender.append("y")
            eventually { handled.versionsOf("y").size == 4 }
            failing.set(false)
            runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 4, 5))
            runtime.stop()
        }

    @Test
    fun `skip resolves the aggregate without handling what was skipped`(): Unit = runBlocking {
        val runtime = runtime()
        parkX(runtime)
        runtime.skip("parking", cart("x")).assert().isTrue()
        runtime.skip("parking", cart("x")).assert().isFalse()
        (ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null).assert().isFalse()
        appender.append("x")
        eventually { handled.versionsOf("x") == listOf(1, 5) }
        runtime.stop()
    }

    @Test
    fun `an entry taken once a skip has answered is handled, however late the skip's lane goes on`(): Unit =
        runBlocking {
            // #5743: the skip answered before it settled the aggregate, so an entry taken in between was held back as
            // a parked one, and nothing parked it: it was never handled.
            val taken = CompletableDeferred<Unit>()
            val watched = object : EventLog by log {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
                    log.tail(partition, after).transform { entry ->
                        // The tail hands an entry to the workers inline: once it emitted it, the worker has taken it.
                        emit(entry)
                        if (entry.stream.ref == cart("x") && entry.stream.version == 5) {
                            taken.complete(Unit)
                        }
                    }
            }
            val runtime = runtime(log = watched)
            parkX(runtime)
            val skipped = withContext(Dispatchers.Unconfined) {
                runtime.skip("parking", cart("x")).also {
                    // Resumed in the skip's lane as the skip answers: the lane goes on only once version 5 is taken.
                    appender.append("x")
                    runBlocking { withTimeout(10.seconds) { taken.await() } }
                }
            }
            skipped.assert().isTrue()
            (ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null).assert().isFalse()
            eventually { checkpointsReachEnd() }
            handled.versionsOf("x").assert().isEqualTo(listOf(1, 5))
            runtime.stop()
        }

    @Test
    fun `#9783 a skip the runtime stops while it resolves answers false, and the aggregate stays parked`(): Unit =
        runBlocking {
            val resolving = CompletableDeferred<Unit>()
            val hanging = object : FailureLedger by ledger {
                override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                    if (endsParking(before, after)) {
                        resolving.complete(Unit)
                        awaitCancellation()
                    }
                    return ledger.replace(before, after)
                }
            }
            val runtime = runtime(hanging)
            parkX(runtime)
            val skipped = async { runCatching { runtime.skip("parking", cart("x")) } }
            resolving.await()
            runtime.stop()
            skipped.await().getOrThrow().assert().isFalse()
            (ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null).assert().isTrue()
        }

    @Test
    fun `a retry while a skip resolves the aggregate starts nothing, so the skipped entries are never handled`(): Unit =
        runBlocking {
            // #5466: the skip holds the aggregate across its ledger write; a retry meanwhile finds it being skipped.
            val resolving = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val gate = AtomicBoolean(true)
            val gated = object : FailureLedger by ledger {
                override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                    if (endsParking(before, after) && gate.compareAndSet(true, false)) {
                        resolving.complete(Unit)
                        release.await()
                    }
                    return ledger.replace(before, after)
                }
            }
            val runtime = runtime(gated)
            parkX(runtime)
            failing.set(false)
            withTimeout(10.seconds) {
                val skipped = async { runtime.skip("parking", cart("x")) }
                resolving.await()
                runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.PARKED)
                runtime.skip("parking", cart("x")).assert().isFalse()
                release.complete(Unit)
                skipped.await().assert().isTrue()
            }
            handled.versionsOf("x").assert().isEqualTo(listOf(1))
            (ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null).assert().isFalse()
            appender.append("x")
            eventually { handled.versionsOf("x") == listOf(1, 5) }
            runtime.stop()
        }

    @Test
    fun `a skip and the first failure of an aggregate held nowhere leave the ledger and the worker agreeing`(): Unit =
        runBlocking {
            // Review of #5577: the failure has written its parking, not yet held the aggregate, when a skip comes.
            val written = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val gated = object : FailureLedger by ledger {
                override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
                    ledger.replace(before, after).also {
                        if (before == null && after != null) {
                            written.complete(Unit)
                            hold.await()
                        }
                    }
            }
            val first = Subscription("first", SubscriptionFilter("shop")) { entry ->
                check(entry.version != 2) { "x-2 is broken" }
                handled.record(entry)
            }
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                gated,
                listOf(first),
                testOptions(maxAttempts = 1),
                clock,
            )
            appender.append("x")
            runtime.start(all)
            eventually { handled.versionsOf("x") == listOf(1) }
            appender.append("x")
            withTimeout(10.seconds) {
                written.await()
                // Run as far as it goes at once: it either resolves now, or waits for the failure in its lane.
                val skipped = async(start = CoroutineStart.UNDISPATCHED) { runtime.skip("first", cart("x")) }
                hold.complete(Unit)
                // The skip resolved the parking the failure wrote, after it.
                skipped.await().assert().isTrue()
            }
            appender.append("x")
            eventually { checkpointsReachEnd("first") }
            // Agreeing: neither parked in the ledger nor held by the worker.
            (ledger.parked(SubscriptionId("shop", "first"), cart("x")) != null).assert().isFalse()
            handled.versionsOf("x").assert().isEqualTo(listOf(1, 3))
            runtime.stop()
        }

    @Test
    fun `a skip of an entry moved to another partition resolves nothing in the old partition, and keeps the aggregate held`(): Unit =
        runBlocking {
            // #5481: the worker skips in its own partition; an entry moved to another partition is not resolved by it.
            val runtime = runtime()
            parkX(runtime)
            val parked = ledger.parked(SubscriptionId("shop", "parking"), cart("x"))!!
            val other = (parked.partition + 1) % all.size
            // Stop the destination partition so this runtime owns only the old partition, not the moved one.
            runtime.stopPartition(other)
            val moved = parked.copyWith(
                partition = other,
                reason = "moved to another partition",
                fromPosition = null,
                skipOnly = true,
            )
            ParkedAggregates(ledger).repark(
                checkNotNull(ledger.parked(parked.subscription, parked.ref)).token,
                moved,
            ).changed.assert().isTrue()
            runtime.skip("parking", cart("x")).assert().isFalse()
            ledger.parked(SubscriptionId("shop", "parking"), cart("x"))!!.copyWith(revision = 0).assert()
                .isEqualTo(moved.copyWith(revision = 0))
            appender.append("x")
            eventually { checkpointsReachEnd() }
            handled.versionsOf("x").assert().isEqualTo(listOf(1))
            runtime.stop()
        }

    @Test
    fun `a retry that handled everything after its entry moved to another partition resolves nothing`(): Unit =
        runBlocking {
            movedDuringRetry(succeeds = true)
        }

    @Test
    fun `a retry that failed again after its entry moved to another partition writes nothing over it`(): Unit =
        runBlocking {
            movedDuringRetry(succeeds = false)
        }

    @Test
    fun `a retry that handled everything after another node resolved its entry is resolved`(): Unit = runBlocking {
        movedDuringRetry(succeeds = true) { parked ->
            // As another node's skip does when it does not run the aggregate's partition.
            ParkedAggregates(ledger).resolve(
                checkNotNull(ledger.parked(parked.subscription, parked.ref)).token,
            )
            null
        }
    }

    /**
     * #5481: x's retry runs in the partition it parked in when another write moves the entry to another partition;
     * the retry then ends, having handled x's parked version or failed on it again.
     */
    private suspend fun movedDuringRetry(
        succeeds: Boolean,
        /** What happens to the entry while the retry runs; returns the entry it leaves, null for none. */
        meanwhile: suspend (ParkedAggregate) -> ParkedAggregate? = { parked ->
            val elsewhere = (parked.partition + 1) % all.size
            val moved = parked.copyWith(
                partition = elsewhere,
                reason = "moved to another partition",
                fromPosition = null,
                skipOnly = true,
            )
            ParkedAggregates(ledger).repark(
                checkNotNull(ledger.parked(parked.subscription, parked.ref)).token,
                moved,
            ).changed.assert().isTrue()
            moved
        },
    ) {
        val retrying = CompletableDeferred<Unit>()
        val end = CompletableDeferred<Unit>()
        val broken = AtomicBoolean(true)
        val held = Subscription("held", SubscriptionFilter("shop")) { entry ->
            if (entry.version == 2 && broken.get()) {
                error("x-2 is broken")
            }
            if (entry.version == 2) {
                retrying.complete(Unit)
                end.await()
                check(succeeds) { "x-2 is broken again" }
            }
            handled.record(entry)
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(held),
            testOptions(maxAttempts = 1),
            clock
        )
        appender.append("x")
        appender.append("x")
        runtime.start(all)
        eventually { ledger.parked(SubscriptionId("shop", "held"), cart("x")) != null }
        val parked = ledger.parked(SubscriptionId("shop", "held"), cart("x"))!!
        broken.set(false)
        withTimeout(10.seconds) {
            val retried = async { runtime.retry("held", cart("x")) }
            retrying.await()
            val left = meanwhile(parked)
            end.complete(Unit)
            retried.await().assert().isEqualTo(if (left == null) RetryOutcome.RESOLVED else RetryOutcome.PARKED)
            // The entry stays as the other owner left it; this one still holds x back, unless it is resolved.
            ledger.parked(
                SubscriptionId("shop", "held"),
                cart("x")
            )?.copyWith(revision = 0, heldThrough = null).assert()
                .isEqualTo(left?.copyWith(revision = 0, heldThrough = null))
        }
        val resolved = ledger.parked(SubscriptionId("shop", "held"), cart("x")) == null
        appender.append("x")
        eventually { checkpointsReachEnd("held") }
        val expected = listOf(1) + (if (succeeds) listOf(2) else emptyList()) + (if (resolved) listOf(3) else emptyList())
        handled.versionsOf("x").assert().isEqualTo(expected)
        runtime.stop()
    }

    @Test
    fun `a skip whose ledger write fails leaves the aggregate parked, for a retry`(): Unit = runBlocking {
        val broken = AtomicBoolean(true)
        val flaky = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (endsParking(before, after)) {
                    check(!broken.get()) { "the ledger is unavailable" }
                }
                return ledger.replace(before, after)
            }
        }
        val runtime = runtime(flaky)
        parkX(runtime)
        assertThrows<IllegalStateException> { runBlocking { runtime.skip("parking", cart("x")) } }
        // Still parked: its new entry is skipped, and a retry handles it with the others.
        appender.append("x")
        eventually { checkpointsReachEnd() }
        handled.versionsOf("x").assert().isEqualTo(listOf(1))
        failing.set(false)
        broken.set(false)
        runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 4, 5))
        runtime.stop()
    }

    @Test
    fun `a parked aggregate stays parked across a restart`(): Unit = runBlocking {
        val first = runtime()
        parkX(first)
        first.stop()

        val second = runtime()
        second.start(all)
        appender.append("x")
        appender.append("y")
        eventually { handled.versionsOf("y").size == 4 }
        eventually { checkpointsReachEnd() }
        handled.versionsOf("x").assert().isEqualTo(listOf(1))

        failing.set(false)
        second.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 4, 5))
        second.stop()
    }

    @Test
    fun `retry of an aggregate that is not parked changes nothing`(): Unit = runBlocking {
        val runtime = runtime()
        appender.append("x")
        runtime.start(all)
        eventually { handled.versionsOf("x") == listOf(1) }
        runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.NOT_PARKED)
        runtime.skip("parking", cart("x")).assert().isFalse()
        runtime.stop()
        // Not running the partition: neither acts, and nothing is resolved behind its owner, which takes a request.
        runtime.retry("parking", cart("x")).assert().isEqualTo(RetryOutcome.NOT_HERE)
        ParkedAggregates(
            ledger
        ).park(ParkedAggregate.of(SubscriptionId("shop", "parking"), cart("x"), 0, 1, "manual", 0))
        runtime.skip("parking", cart("x")).assert().isFalse()
        (ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null).assert().isTrue()
    }

    @Test
    fun `the checkpoint waits while parking throws and advances once the parking is stored`(): Unit = runBlocking {
        val blockPark = AtomicBoolean(true)
        val parkAttempts = AtomicInteger()
        val flaky = object : FailureLedger by ledger {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (before == null && after != null && blockPark.get()) {
                    parkAttempts.incrementAndGet()
                    error("the ledger is unavailable")
                }
                return ledger.replace(before, after)
            }
        }
        appender.append("x")
        appender.append("x")
        val x1 = checkNotNull(log.positionOf(cart("x"), 1))
        val x2 = checkNotNull(log.positionOf(cart("x"), 2))
        val peer = (1..100).map { "peer-$it" }.first {
            Partitioner.partitionOf(cart(it), log.partitions) == x2.partition
        }
        appender.append(peer)

        val runtime = runtime(flaky)
        runtime.start(all)
        try {
            eventually {
                parkAttempts.get() >= 3 &&
                    handled.versionsOf(peer) == listOf(1) &&
                    checkpoints.loadCheckpoint(testGroup("group"), "parking", x2.partition)?.position == x1.sequence
            }
            val seen = parkAttempts.get()
            eventually { parkAttempts.get() >= seen + 10 }
            ledger.parked(SubscriptionId("shop", "parking"), cart("x")).assert().isNull()
            checkpoints.savesOf("parking", x2.partition).none { it >= x2.sequence }.assert().isTrue()
            (checkpoints.loadCheckpoint(testGroup("group"), "parking", x2.partition)?.position ?: 0L)
                .assert().isEqualTo(x1.sequence)

            blockPark.set(false)
            eventually { ledger.parked(SubscriptionId("shop", "parking"), cart("x")) != null }
            eventually { checkpointsReachEnd() }
        } finally {
            runtime.stop()
        }
    }
}
