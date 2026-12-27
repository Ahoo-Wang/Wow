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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedSubscription
import me.ahoo.wow.runtime.source.ORDER
import me.ahoo.wow.runtime.source.ORDER_TOPIC
import me.ahoo.wow.runtime.source.TopicEntries
import me.ahoo.wow.runtime.source.order
import me.ahoo.wow.runtime.source.orderRecord
import me.ahoo.wow.runtime.source.publish
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * What an operator skipped is not handled after a restart below it either (#10763): the ledger keeps the range, in the
 * parking's place or beside a later one, until the stored checkpoint is past it.
 *
 * `y1` comes first and is held in its handler, so the checkpoint stays before everything of `x`, and a restart reads
 * `x` again from its first entry. Each row runs on a context's own log and on another context's state topic. The parked
 * retries are an hour away, so what handles an entry is the runtime's own doing or an operator's.
 */
class DurableSkipTest {
    /** Where the entries are read from. */
    enum class From { LOG, TOPIC }

    /** The entries a test reads: each aggregate's numbered from 1, all of them in one partition. */
    private interface Feed {
        val context: String

        /** The sequence of the last entry written. */
        val end: Long

        /** The source as a node that starts opens it: none of what an earlier one kept in memory. */
        fun source(): EntrySource

        fun ref(id: String): AggregateRef

        /** Writes the next entry of [id], and returns its sequence. */
        suspend fun append(id: String): Long

        /** Where a parking of the entry at [sequence] says it lies in the source ([EntrySource.sourcePosition]). */
        fun positionAt(sequence: Long): Long?
    }

    private class LogFeed : Feed {
        private val log = InMemoryEventLog(partitions = 1)
        private val appender = Appender(log)
        override val context: String get() = CART.context
        override val end: Long get() = appender.ends[0] ?: 0L

        override fun source(): EntrySource = LogSource(log)

        override fun ref(id: String): AggregateRef = cart(id)

        override suspend fun append(id: String): Long = appender.append(id)

        override fun positionAt(sequence: Long): Long? = null
    }

    private class TopicFeed(private val incarnation: String? = null) : Feed {
        private val topics = InMemoryTopics(1).also { it.create(ORDER_TOPIC, 1) }
        private val versions = HashMap<String, Int>()
        override val context: String get() = ORDER.context

        @Volatile
        override var end = 0L
            private set

        override fun source(): EntrySource = TopicEntries(ORDER_TOPIC, topics, 1, incarnation = incarnation)

        override fun ref(id: String): AggregateRef = order(id)

        override suspend fun append(id: String): Long {
            val version = (versions[id] ?: 0) + 1
            versions[id] = version
            topics.publish(orderRecord(id, version))
            end++
            return end
        }

        override fun positionAt(sequence: Long): Long = sequence - 1
    }

    private fun feed(from: From): Feed = when (from) {
        From.LOG -> LogFeed()
        From.TOPIC -> TopicFeed()
    }

    private val checkpoints = InMemoryCheckpointStore()
    private val inner = InMemoryFailureLedger()
    private val handled = Handled()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** The entries whose handling fails, as `x@1`. */
    private val failing = ConcurrentHashMap.newKeySet<String>()

    /** The entries held in their handler, as `y@1`, each until its gate opens. */
    private val holding = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /** The entries whose handling started, as `x@1`. */
    private val entered = ConcurrentHashMap.newKeySet<String>()

    /** While set, the ledger applies the next write that ends a parking, and its answer is lost. */
    private val answerLost = AtomicBoolean()

    /** How often the ledger answered that it parks an aggregate of which an entry was held back. */
    private val told = AtomicInteger()
    private val scans = AtomicInteger()

    /** The stored checkpoint each time an entry that parked nothing was deleted. */
    private val storedAtCollection = CopyOnWriteArrayList<Long>()

    private val ledger = object : FailureLedger by inner {
        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> =
            inner.due(subscription, partitions, now, after, limit).also { scans.incrementAndGet() }

        override suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean =
            inner.hold(subscription, ref, through).also { if (it) told.incrementAndGet() }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (before?.parked == false && after == null) storedAtCollection += stored()
            return inner.replace(before, after).also {
                if (endsParking(before, after) && answerLost.getAndSet(false)) error(LOST)
            }
        }
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        holding.values.forEach { it.complete(Unit) }
        started.forEach { it.stop() }
    }

    private fun groupOf(incarnation: String = "") = CheckpointGroup.of(testLeaseGroup("group"), incarnation)

    private suspend fun stored(): Long = checkpoints.loadCheckpoint(groupOf(), NAME, 0)?.position ?: 0L

    private suspend fun handle(entry: SubscribedEntry) {
        val name = "${entry.ref.id}@${entry.version}"
        entered += name
        holding[name]?.await()
        check(name !in failing) { "$name fails" }
        handled.record(entry)
    }

    private fun subscription(feed: Feed, coalescing: Boolean): Subscription {
        val filter = SubscriptionFilter(feed.context)
        return if (coalescing) {
            Subscription.coalescing(NAME, filter, FunctionKind.SYSTEM) { entry -> handle(entry) }
        } else {
            Subscription(NAME, filter) { entry -> handle(entry) }
        }
    }

    /**
     * A node that starts on [feed], its scans every [scan]: an hour for a test in which no scan may act. One that is
     * [coalescing] is handed the latest alone of the entries that wait together.
     */
    private suspend fun start(
        feed: Feed,
        scan: Duration = 1.hours,
        maxInFlight: Int = 1_024,
        incarnation: String = "",
        coalescing: Boolean = false,
    ): SubscriptionRuntime = SubscriptionRuntime(
        groupOf(incarnation),
        feed.source(),
        checkpoints,
        ledger,
        listOf(subscription(feed, coalescing)),
        testOptions(maxInFlight = maxInFlight, maxAttempts = 1, stopTimeout = 50.milliseconds).copyWith(
            parked = ParkedRetryOptions(ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours), scanInterval = scan),
        ),
    ).also {
        started += it
        it.start(setOf(0))
    }

    private fun idOf(feed: Feed) = SubscriptionId(feed.context, NAME)

    private suspend fun row(feed: Feed): ParkedAggregate? = inner.row(idOf(feed), feed.ref("x"))

    private suspend fun parked(feed: Feed): ParkedAggregate? = inner.parked(idOf(feed), feed.ref("x"))

    /** Waits until [runtime] took everything written to [feed] so far: handled, held back, or in its handler. */
    private suspend fun taken(runtime: SubscriptionRuntime, feed: Feed) = eventually {
        runtime.positions().singleOrNull()?.let { it.watermark + it.inFlight >= feed.end } == true
    }

    private suspend fun afterScans(count: Int = 5) {
        val from = scans.get()
        eventually { scans.get() >= from + count }
    }

    /** Writes `y1`, which is held in its handler, so the checkpoint stays before it until [releaseY]. */
    private suspend fun holdY(feed: Feed) {
        holding["y@1"] = CompletableDeferred()
        feed.append("y")
    }

    private fun releaseY() {
        checkNotNull(holding.remove("y@1")).complete(Unit)
    }

    /**
     * Writes `x`'s next entry, which fails and parks it on [runtime], and [held] more that are held back behind it.
     * Returns the sequence of the last.
     */
    private suspend fun parkX(runtime: SubscriptionRuntime, feed: Feed, version: Int = 1, held: Int = 1): Long {
        failing += "x@$version"
        var last = feed.append("x")
        eventually { parked(feed)?.fromVersion == version }
        repeat(held) { n ->
            val before = told.get()
            last = feed.append("x")
            // Held back at once from the first on: the worker knows by then that it parks x.
            if (n == 0) eventually { told.get() > before }
        }
        taken(runtime, feed)
        return last
    }

    /** `x1` parked behind `y1`, `x2` held back, both then skipped, their handler mended. Returns what was skipped. */
    private suspend fun skippedX(runtime: SubscriptionRuntime, feed: Feed): SkippedRange {
        val through = parkX(runtime, feed)
        runtime.skip(NAME, feed.ref("x")).assert().isTrue()
        failing.clear()
        return SkippedRange.of(1, through)
    }

    /** That [feed]'s `x` is parked by nothing, and [range] of it kept as skipped. */
    private suspend fun keepsOnly(range: SkippedRange, feed: Feed) {
        parked(feed).assert().isNull()
        checkNotNull(row(feed)).skipped.assert().isEqualTo(range)
    }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `#10763 what was skipped is not handled after a restart below it, and what came after it is`(from: From): Unit =
        runBlocking {
            val feed = feed(from)
            holdY(feed)
            val first = start(feed)
            val through = parkX(first, feed)
            // Read before the skip, and none of x's: what is skipped ends at what the parking held back.
            feed.append("z")
            taken(first, feed)
            first.skip(NAME, feed.ref("x")).assert().isTrue()
            keepsOnly(SkippedRange.of(1, through), feed)

            failing.clear()
            feed.append("x")
            eventually { handled.versionsOf("x") == listOf(3) }
            first.stop()
            stored().assert().isEqualTo(0L)

            releaseY()
            val second = start(feed)
            eventually { second.positions().single().watermark == feed.end }
            // x3 at least once, as any entry past the stored checkpoint; x1 and x2 never.
            handled.versionsOf("x").assert().containsExactly(3, 3)
            handled.versionsOf("y").assert().containsExactly(1)
        }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `an entry held back before a restart is skipped with its parking though it is not read again yet`(from: From):
        Unit = runBlocking {
        val feed = feed(from)
        holdY(feed)
        val first = start(feed)
        val through = parkX(first, feed)
        checkNotNull(parked(feed)).heldThrough.assert().isEqualTo(through)
        first.stop()
        stored().assert().isEqualTo(0L)
        failing.clear()

        // With room for y1 and x1 alone, x2 is not read again before y1 is done.
        val second = start(feed, maxInFlight = 2)
        eventually { second.positions().single().inFlight == 2 }
        second.skip(NAME, feed.ref("x")).assert().isTrue()
        keepsOnly(SkippedRange.of(1, through), feed)

        feed.append("x")
        releaseY()
        eventually { second.positions().single().watermark == feed.end }
        handled.versionsOf("x").assert().containsExactly(3)
    }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `what a later parking held back is skipped with the earlier one in its place, after a restart too`(from: From):
        Unit = runBlocking {
        val feed = feed(from)
        holdY(feed)
        val first = start(feed)
        val sequences = (1..2).map { feed.append("x") }
        eventually { handled.versionsOf("x") == listOf(1, 2) }
        val through = parkX(first, feed, version = 3, held = 0)
        // Another node reads a rejection of what x1 derived: x3 is held back by that parking now.
        val rejected = ParkedAggregate.of(
            idOf(feed),
            feed.ref("x"),
            0,
            fromVersion = 1,
            reason = "rejected late",
            failedAt = System.currentTimeMillis(),
            fromPosition = feed.positionAt(sequences[0]),
        )
        ParkedAggregates(inner).park(rejected).changed.assert().isTrue()
        checkNotNull(parked(feed)).heldThrough.assert().isEqualTo(through)
        first.stop()
        stored().assert().isEqualTo(0L)
        failing.clear()

        val second = start(feed, maxInFlight = 2)
        eventually { second.positions().single().inFlight == 2 }
        second.skip(NAME, feed.ref("x")).assert().isTrue()
        keepsOnly(SkippedRange.of(1, through), feed)

        feed.append("x")
        releaseY()
        eventually { second.positions().single().watermark == feed.end }
        handled.versionsOf("x").assert().containsExactly(1, 2, 4)
    }

    @Test
    fun `entries that failed as one batch are skipped together, after a restart too`(): Unit = runBlocking {
        val feed = feed(From.LOG)
        holdY(feed)
        val first = start(feed, coalescing = true)
        holding["x@1"] = CompletableDeferred()
        feed.append("x")
        eventually { "x@1" in entered }
        // They wait in the lane meanwhile, and the handler is then handed the latest for both.
        failing += "x@3"
        feed.append("x")
        val through = feed.append("x")
        taken(first, feed)
        checkNotNull(holding.remove("x@1")).complete(Unit)
        eventually { parked(feed) != null }
        checkNotNull(parked(feed)).let {
            it.fromVersion.assert().isEqualTo(2)
            it.heldThrough.assert().isEqualTo(through)
        }
        first.stop()
        stored().assert().isEqualTo(0L)
        failing.clear()

        // Room for y1, x1 and x2.
        val second = start(feed, maxInFlight = 3, coalescing = true)
        eventually { second.positions().single().inFlight == 3 }
        second.skip(NAME, feed.ref("x")).assert().isTrue()
        keepsOnly(SkippedRange.of(2, through), feed)

        feed.append("x")
        releaseY()
        eventually { second.positions().single().watermark == feed.end }
        handled.versionsOf("x").assert().containsExactly(1, 1, 4)
    }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `a later failure parks the aggregate beside what was skipped, and its retry handles nothing of that`(
        from: From,
    ): Unit = runBlocking {
        val feed = feed(from)
        holdY(feed)
        val first = start(feed)
        val range = skippedX(first, feed)
        failing += "x@3"
        feed.append("x")
        eventually { parked(feed) != null }
        checkNotNull(parked(feed)).let {
            it.fromVersion.assert().isEqualTo(3)
            it.skipped.assert().isEqualTo(range)
        }
        first.stop()
        stored().assert().isEqualTo(0L)
        failing.clear()

        val second = start(feed, scan = SCAN)
        taken(second, feed)
        handled.versionsOf("x").assert().isEmpty()
        checkNotNull(parked(feed)).skipped.assert().isEqualTo(range)

        second.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(3)
        // The retry took its own parking off, and what was skipped before it stays until no restart reads it again.
        keepsOnly(range, feed)
        afterScans()
        keepsOnly(range, feed)

        releaseY()
        eventually { row(feed) == null }
        handled.versionsOf("x").assert().containsExactly(3)
    }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `a retry from below what was skipped handles what comes before and after it alone`(from: From): Unit =
        runBlocking {
            val feed = feed(from)
            holdY(feed)
            val runtime = start(feed, scan = SCAN)
            val sequences = (1..4).map { feed.append("x") }
            eventually { handled.versionsOf("x") == listOf(1, 2, 3, 4) }
            val through = parkX(runtime, feed, version = 5, held = 4)
            runtime.skip(NAME, feed.ref("x")).assert().isTrue()
            failing.clear()
            val range = SkippedRange.of(5, through)
            keepsOnly(range, feed)

            // A rejection of what x3 derived is read late, and parks x from there.
            val rejected = ParkedAggregate.of(
                idOf(feed),
                feed.ref("x"),
                0,
                fromVersion = 3,
                reason = "rejected late",
                failedAt = System.currentTimeMillis(),
                fromPosition = feed.positionAt(sequences[2]),
            )
            ParkedAggregates(inner).park(rejected).changed.assert().isTrue()
            // Scheduled once its worker is told of it: x10 is held back behind it.
            eventually { parked(feed)?.nextAttemptAt != null }
            val before = told.get()
            feed.append("x")
            eventually { told.get() > before }
            checkNotNull(parked(feed)).skipped.assert().isEqualTo(range)

            runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 3, 4, 10)
            keepsOnly(range, feed)
        }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `what is kept as skipped is no parking, and goes once the stored checkpoint is past it`(from: From): Unit =
        runBlocking {
            val feed = feed(from)
            val id = idOf(feed)
            val x = feed.ref("x")
            holdY(feed)
            val runtime = start(feed, scan = SCAN)
            parkX(runtime, feed)
            val parking = checkNotNull(parked(feed))
            val ops = ParkedOps.of(listOf(runtime))
            val listed = ParkedSubscription(groupOf(), NAME)
            ops.count(listed, 10).assert().isEqualTo(1)
            ops.skip(id, x, parking.failedAt).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            val range = checkNotNull(checkNotNull(row(feed)).skipped)

            inner.list(id).assert().isEmpty()
            inner.count(id, 10).assert().isEqualTo(0)
            ops.get(id, x).assert().isNull()
            ops.list(id).entries.assert().isEmpty()
            ops.count(listed, 10).assert().isEqualTo(0)
            ops.skip(id, x, parking.failedAt).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
            ops.retry(id, x).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)

            // Read past already, but not stored: a restart would read it again.
            afterScans()
            keepsOnly(range, feed)
            storedAtCollection.assert().isEmpty()

            releaseY()
            eventually { row(feed) == null }
            storedAtCollection.assert().hasSize(1)
            storedAtCollection.first().assert().isGreaterThanOrEqualTo(range.through)
        }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `a skip before the partition is read up to the parking waits for it as a request`(from: From): Unit =
        runBlocking {
            val feed = feed(from)
            holdY(feed)
            val first = start(feed)
            parkX(first, feed, held = 0)
            first.stop()
            failing.clear()

            // With room for y1 alone, x1 is not read again before y1 is done.
            val second = start(feed, scan = SCAN, maxInFlight = 1)
            eventually { second.positions().single().inFlight == 1 }
            val parking = checkNotNull(parked(feed))
            second.skip(NAME, feed.ref("x")).assert().isFalse()
            ParkedOps.of(listOf(second)).skip(idOf(feed), feed.ref("x"), parking.failedAt).assert()
                .isEqualTo(ParkedOps.Outcome.REQUESTED)
            afterScans()
            checkNotNull(parked(feed)).let {
                it.request.assert().isEqualTo(LedgerRequest.SKIP)
                it.parkingId.assert().isEqualTo(parking.parkingId)
                it.skipped.assert().isNull()
            }

            releaseY()
            eventually { parked(feed) == null }
            feed.append("x")
            eventually { handled.versionsOf("x").isNotEmpty() }
            handled.versionsOf("x").assert().containsExactly(2)
        }

    /** What follows a skip whose answer was lost: the operator asks again, or the node starts again. */
    enum class Next { SKIPPED_AGAIN, RESTARTED }

    private suspend fun losesItsAnswer(from: From, next: Next) {
        val feed = feed(from)
        holdY(feed)
        val first = start(feed)
        val range = SkippedRange.of(1, parkX(first, feed))
        answerLost.set(true)
        val failure = runCatching { first.skip(NAME, feed.ref("x")) }.exceptionOrNull()
        checkNotNull(failure).message.assert().isEqualTo(LOST)
        keepsOnly(range, feed)
        failing.clear()

        when (next) {
            Next.SKIPPED_AGAIN -> first.skip(NAME, feed.ref("x")).assert().isTrue()
            Next.RESTARTED -> {
                first.stop()
                taken(start(feed), feed)
            }
        }
        feed.append("x")
        eventually { handled.versionsOf("x").isNotEmpty() }
        handled.versionsOf("x").assert().containsExactly(3)
        keepsOnly(range, feed)
    }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `a skip whose answer was lost is done once it is asked again, and nothing it discarded is handled`(
        from: From,
    ): Unit = runBlocking { losesItsAnswer(from, Next.SKIPPED_AGAIN) }

    @ParameterizedTest
    @EnumSource(From::class)
    fun `a skip whose answer was lost holds after a restart`(from: From): Unit =
        runBlocking { losesItsAnswer(from, Next.RESTARTED) }

    @Test
    fun `what was skipped of a topic passes over nothing of the topic created again`(): Unit = runBlocking {
        val a = TopicFeed("incarnation-a")
        holdY(a)
        val inA = start(a, incarnation = "incarnation-a")
        val range = skippedX(inA, a)
        keepsOnly(range, a)
        checkNotNull(row(a)).fromIncarnation.assert().isEqualTo("incarnation-a")
        inA.stop()
        holding.clear()

        // The same versions at the same offsets, and other records.
        val b = TopicFeed("incarnation-b")
        listOf("y", "x", "x", "x").forEach { b.append(it) }
        val inB = start(b, scan = SCAN, incarnation = "incarnation-b")
        eventually { inB.positions().single().watermark == b.end }

        handled.versionsOf("x").assert().containsExactly(1, 2, 3)
        // It names nothing this topic holds, so nothing waits for a checkpoint to be past it.
        eventually { row(b) == null }
    }

    private companion object {
        const val NAME = "skipping"
        const val LOST = "The connection broke before the answer."
        val SCAN = 5.milliseconds
    }
}
