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
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.node.DurableDerivingParkFixtures
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedSubscription
import me.ahoo.wow.runtime.node.SAGA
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
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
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
@Suppress("LargeClass") // One fixture over every bound of durable skips across restarts, gaps, and retries.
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

        /** The versions the log lost since its tail was read: a retry, which reads the history, finds them gone. */
        val lost: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        private val losing = object : EventLog by log {
            override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                log.readEntries(ref, fromVersion, toVersion).filter { it.stream.version !in lost }

            override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
                if (version in lost) null else log.positionOf(ref, version)
        }

        override fun source(): EntrySource = LogSource(losing)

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

    private fun subscription(feed: Feed, coalescing: Boolean, saga: Boolean): Subscription {
        val filter = SubscriptionFilter(feed.context)
        return when {
            coalescing -> Subscription.coalescing(NAME, filter, FunctionKind.SYSTEM) { entry -> handle(entry) }
            saga -> Subscription.saga(NAME, filter) { entry ->
                handle(entry)
                HandledEntry.NOTHING
            }
            else -> Subscription(NAME, filter) { entry -> handle(entry) }
        }
    }

    /**
     * A node that starts on [feed], its scans every [scan]: an hour for a test in which no scan may act. One that is
     * [coalescing] is handed the latest alone of the entries that wait together; a [saga]'s aggregates are parked by
     * the rejections of what it sent, too.
     */
    private suspend fun start(
        feed: Feed,
        scan: Duration = 1.hours,
        maxInFlight: Int = 1_024,
        incarnation: String = "",
        coalescing: Boolean = false,
        saga: Boolean = false,
    ): SubscriptionRuntime = SubscriptionRuntime(
        groupOf(incarnation),
        feed.source(),
        checkpoints,
        ledger,
        listOf(subscription(feed, coalescing, saga)),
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

    /** A rejection, read late, of what the [version] of [feed]'s `x` derived. */
    private fun rejectionOf(feed: LogFeed, version: Int): ParkedAggregate = ParkedAggregate.of(
        idOf(feed),
        feed.ref("x"),
        0,
        fromVersion = version,
        reason = "rejected late at $version",
        failedAt = System.currentTimeMillis(),
    )

    /**
     * `x` of [feed]'s log parked from version 3 by a rejection read late, its versions 5 to 9 skipped before that, and
     * 10 and 11 held back behind it. Returns what was skipped.
     */
    private suspend fun parkedBelowSkipped(runtime: SubscriptionRuntime, feed: LogFeed): SkippedRange {
        repeat(4) { feed.append("x") }
        eventually { handled.versionsOf("x") == listOf(1, 2, 3, 4) }
        val through = parkX(runtime, feed, version = 5, held = 4)
        runtime.skip(NAME, feed.ref("x")).assert().isTrue()
        failing.clear()
        ParkedAggregates(inner).park(rejectionOf(feed, version = 3)).changed.assert().isTrue()
        // Scheduled once its worker is told of it: what comes from now on is held back behind it.
        eventually { parked(feed)?.nextAttemptAt != null }
        val before = told.get()
        feed.append("x")
        eventually { told.get() > before }
        feed.append("x")
        taken(runtime, feed)
        return SkippedRange.of(5, through)
    }

    /**
     * That `x` of [feed] is parked from [version], which the log lost, for a reason that names no value and tells
     * whether the version is still [owed]. Returns the parking.
     */
    private suspend fun parkedAtLoss(feed: LogFeed, version: Int, owed: Boolean): ParkedAggregate {
        val parking = checkNotNull(parked(feed))
        parking.fromVersion.assert().isEqualTo(version)
        parking.reason.assert().startsWith("${LogHistoryGapException::class.java.name}: expected version $version ")
            .doesNotContain(feed.ref("x").toString())
        VersionGaps.isSkippedHistoryPark(parking).assert().isEqualTo(!owed)
        return parking
    }

    @ParameterizedTest
    @ValueSource(ints = [5, 7, 9])
    fun `a retry stops at a version the log lost inside a skipped range and passes over it once restored`(lost: Int):
        Unit = runBlocking {
        val feed = LogFeed()
        holdY(feed)
        val runtime = start(feed, scan = SCAN)
        val range = parkedBelowSkipped(runtime, feed)
        feed.lost += lost

        // First stop reparks at the missing version inside the skipped range.
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.PARKED)
        parkedAtLoss(feed, lost, owed = false).skipped.assert().isEqualTo(range)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 3, 4)

        // A second stop while still lost keeps the non-owed answer.
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.PARKED)
        parkedAtLoss(feed, lost, owed = false)

        // Once restored, the skipped versions are still passed over and only 10 and 11 run.
        feed.lost -= lost
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 3, 4, 10, 11)
        keepsOnly(range, feed)
    }

    @Test
    fun `a version parked directly inside a skipped range is still handled once restored after a log loss`(): Unit =
        runBlocking {
            val feed = LogFeed()
            holdY(feed)
            val runtime = start(feed, scan = SCAN)
            // Skip v1..v2, handle v3..v4, skip v5..v6 -> merged skipped range covers [1..seq(v6)].
            parkX(runtime, feed, version = 1, held = 1)
            runtime.skip(NAME, feed.ref("x")).assert().isTrue()
            failing.clear()
            repeat(2) { feed.append("x") }
            eventually { handled.versionsOf("x") == listOf(3, 4) }
            val through = parkX(runtime, feed, version = 5, held = 1)
            runtime.skip(NAME, feed.ref("x")).assert().isTrue()
            failing.clear()
            val merged = SkippedRange.of(1, through)
            keepsOnly(merged, feed)

            // Late rejection parks x directly at v3 (inside the merged skipped range), and v7 is held behind it.
            ParkedAggregates(inner).park(rejectionOf(feed, version = 3)).changed.assert().isTrue()
            eventually { parked(feed)?.nextAttemptAt != null }
            val before = told.get()
            feed.append("x")
            eventually { told.get() > before }
            taken(runtime, feed)

            feed.lost += 3
            repeat(2) {
                runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.PARKED)
                parkedAtLoss(feed, 3, owed = true)
            }

            feed.lost -= 3
            runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(3, 4, 3, 7)
            keepsOnly(merged, feed)
        }

    @Test
    fun `a covered version inside a skipped range is still handled once restored after a log loss`(): Unit =
        runBlocking {
            val feed = LogFeed()
            holdY(feed)
            val runtime = start(feed, scan = SCAN)
            val range = parkedBelowSkipped(runtime, feed)
            // Park a late rejection of v7 first, then absorb it into the v3 parking so v7 is in coveredVersions.
            val current = checkNotNull(parked(feed))
            val at7 = rejectionOf(feed, version = 7)
            val at3 = rejectionOf(feed, version = 3).copyWith(heldThrough = current.heldThrough)
            ParkedAggregates(inner).resolve(current.token).changed.assert().isTrue()
            inner.replace(null, current.copyWith(parked = false, heldThrough = null, revision = 0)).assert().isTrue()
            ParkedAggregates(inner).takeOverRejection(at7, receipt = null).changed.assert().isTrue()
            ParkedAggregates(inner).takeOverRejection(at3, receipt = null).changed.assert().isTrue()
            checkNotNull(parked(feed)).awaited?.coveredVersions.assert().isEqualTo(setOf(7))

            feed.lost += 7
            // First stop parks at 7 (dropping 7 from coveredVersions); second stop must keep owed=true.
            repeat(2) {
                runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.PARKED)
                parkedAtLoss(feed, 7, owed = true)
            }

            feed.lost -= 7
            runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 3, 4, 7, 10, 11)
            keepsOnly(range, feed)
        }

    /**
     * Has a rejection of version 2 displace what parks `x` of [feed], as a node that reads its receipt does
     * ([me.ahoo.wow.runtime.node.DerivingPark]). Returns the versions the parking covers then.
     */
    private suspend fun displacedAt2(feed: LogFeed): Set<Int> {
        ParkedAggregates(inner).takeOverRejection(
            rejectionOf(feed, version = 2),
            receipt = null,
            displacedOwed = { !VersionGaps.isSkippedHistoryPark(it) },
        ).changed.assert().isTrue()
        val parking = checkNotNull(parked(feed))
        parking.fromVersion.assert().isEqualTo(2)
        return parking.awaited?.coveredVersions.orEmpty()
    }

    /** That [version], which the log loses, stops a retry of [feed]'s `x`, still [owed] or not. */
    private suspend fun stopsAtLoss(runtime: SubscriptionRuntime, feed: LogFeed, version: Int, owed: Boolean) {
        feed.lost += version
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.PARKED)
        parkedAtLoss(feed, version, owed)
    }

    @ParameterizedTest
    @ValueSource(ints = [5, 7])
    fun `a skipped version the log lost stays skipped once an earlier rejection displaces it`(lost: Int): Unit =
        runBlocking {
            val feed = LogFeed()
            holdY(feed)
            val runtime = start(feed, scan = SCAN)
            val range = parkedBelowSkipped(runtime, feed)
            stopsAtLoss(runtime, feed, lost, owed = false)
            handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 3, 4)

            displacedAt2(feed).assert().isEmpty()

            feed.lost -= lost
            runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
            // From version 2 on, but for all that was skipped, 5 to 9.
            handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 3, 4, 2, 3, 4, 10, 11)
            keepsOnly(range, feed)
        }

    @ParameterizedTest
    @CsvSource("3, true", "3, false", "7, true", "7, false")
    fun `a rejected version the log lost is handled once restored, though an earlier rejection displaced its parking`(
        rejected: Int,
        lostFirst: Boolean,
    ): Unit = runBlocking {
        val feed = LogFeed()
        holdY(feed)
        val runtime = start(feed, scan = SCAN)
        val range = parkedBelowSkipped(runtime, feed)
        // Parked for a rejection of its own, 7 inside what was skipped too: nothing but a retry handles it.
        ParkedAggregates(inner).repark(checkNotNull(parked(feed)).token, rejectionOf(feed, rejected))
            .changed.assert().isTrue()

        if (lostFirst) stopsAtLoss(runtime, feed, rejected, owed = true)
        displacedAt2(feed).assert().isEqualTo(setOf(rejected))
        if (!lostFirst) stopsAtLoss(runtime, feed, rejected, owed = true)

        feed.lost -= rejected
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        val again = listOf(2, 3, 4, 7, 10, 11).filter { it != 7 || rejected == 7 }
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 4) + again)
        keepsOnly(range, feed)
    }

    /**
     * `x1` to `x3` handled by the saga on [runtime], and `x3` skipped while [feed]'s log had lost it: parked there by a
     * retry of the rejections of what 2 and 3 sent. The log holds it again. Returns what was skipped.
     */
    private suspend fun skippedWhileLost(runtime: SubscriptionRuntime, feed: LogFeed): SkippedRange {
        repeat(3) { feed.append("x") }
        eventually { handled.versionsOf("x") == listOf(1, 2, 3) }
        listOf(2, 3).forEach { version ->
            ParkedAggregates(inner).takeOverRejection(rejectionOf(feed, version), receipt = null)
                .changed.assert().isTrue()
        }
        checkNotNull(parked(feed)).awaited?.coveredVersions.assert().isEqualTo(setOf(3))
        stopsAtLoss(runtime, feed, 3, owed = true)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 2)

        runtime.skip(NAME, feed.ref("x")).assert().isTrue()
        feed.lost -= 3
        val row = checkNotNull(row(feed))
        row.awaited?.skippedVersions.assert().isEqualTo(setOf(3))
        return checkNotNull(row.skipped)
    }

    @Test
    fun `a version skipped while the log had lost it is not handled by a retry from below it once restored`(): Unit =
        runBlocking {
            val feed = LogFeed()
            holdY(feed)
            val runtime = start(feed, saga = true)
            val range = skippedWhileLost(runtime, feed)
            // Nobody knew where it lies: only the version says that it was skipped.
            range.through.assert().isEqualTo(0L)

            // Version 1 sent something too, whose rejection is read late.
            ParkedAggregates(inner).takeOverRejection(rejectionOf(feed, version = 1), receipt = null)
                .changed.assert().isTrue()
            runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

            handled.versionsOf("x").assert().containsExactly(1, 2, 3, 2, 1, 2)
            keepsOnly(range, feed)
        }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a version skipped while the log had lost it is not owed when it is lost again, displaced meanwhile or not`(
        displaced: Boolean,
    ): Unit = runBlocking {
        val feed = LogFeed()
        holdY(feed)
        val runtime = start(feed, saga = true)
        skippedWhileLost(runtime, feed)
        feed.append("x")
        eventually { handled.versionsOf("x").last() == 4 }
        ParkedAggregates(inner).takeOverRejection(rejectionOf(feed, version = 1), receipt = null)
            .changed.assert().isTrue()

        stopsAtLoss(runtime, feed, 3, owed = false)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 2, 4, 1, 2)
        if (displaced) displacedAt2(feed).assert().isEmpty()

        feed.lost -= 3
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        val again = if (displaced) listOf(2, 4) else listOf(4)
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 2, 4, 1, 2) + again)
    }

    @Test
    fun `a version skipped by another owner while lost is not re-handled when a stale owner puts its parking back`():
        Unit = runBlocking {
        val feed = LogFeed()
        holdY(feed)
        val runtime = start(feed, saga = true)
        repeat(2) { feed.append("x") }
        eventually { handled.versionsOf("x") == listOf(1, 2) }
        listOf(1, 2).forEach { version ->
            ParkedAggregates(inner).takeOverRejection(rejectionOf(feed, version), receipt = null)
                .changed.assert().isTrue()
        }
        stopsAtLoss(runtime, feed, 2, owed = true)
        handled.versionsOf("x").assert().containsExactly(1, 2, 1)

        // Another owner skips version 2 while the log has lost it, leaving through = 0 and skippedVersions = {2}.
        val standing = checkNotNull(parked(feed))
        ParkedAggregates(inner).skipTo(standing.token, expiresAt = ParkWrites.AWAIT_TTL_MS) {
            SkippedRange.of(2L, 0L)
        }.changed.assert().isTrue()
        val range = checkNotNull(row(feed)?.skipped)
        range.through.assert().isEqualTo(0L)

        // Version 2 is restored; this stale owner still holds the pre-skip parking and retries it.
        feed.lost -= 2
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)

        handled.versionsOf("x").assert().containsExactly(1, 2, 1)
        keepsOnly(range, feed)
    }

    /** A node that reads the rejection of what version 1 of an order derived, over a ledger that parks it already. */
    private class RejectionReader : DurableDerivingParkFixtures() {
        /** What the order's parking from version 3 for [reason] is once the node parks it for the rejection. */
        suspend fun displaces(reason: String): ParkedAggregate {
            val reader = parkElsewhere()
            val partition = Partitioner.partitionOf(order, PARTITIONS)
            val parking = ParkedAggregate.of(SAGA, order, partition, fromVersion = 3, reason = reason, failedAt = 1L)
            ledger.inner.replace(null, parking).assert().isTrue()
            reader.parkRejectionOf("c-1", ReceiptMark.of(0, 1)).assert().isTrue()
            return checkNotNull(row())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a node that parks a rejection covers the version it displaces only while that is owed`(owed: Boolean) {
        val node = RejectionReader()
        try {
            val lost = LogHistoryGapException(from = 3, expected = 3, actual = null, owed = owed)
            val parking = runBlocking { node.displaces(lost.reason) }
            val covered = if (owed) setOf(3) else emptySet<Int>()
            parking.fromVersion.assert().isEqualTo(1)
            checkNotNull(parking.awaited).coveredVersions.assert().isEqualTo(covered)
        } finally {
            node.stop()
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [4, 10])
    fun `a retry stops at a version the log lost before or after what was skipped and handles it once restored`(
        lost: Int,
    ): Unit = runBlocking {
        val feed = LogFeed()
        holdY(feed)
        val runtime = start(feed, scan = SCAN)
        val range = parkedBelowSkipped(runtime, feed)
        feed.lost += lost

        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.PARKED)

        // Nobody skipped it, on either side of the range, so its reason must not tell an operator so.
        parkedAtLoss(feed, lost, owed = true).let {
            it.reason.assert().contains(LogHistoryGapException.OWED)
            it.skipped.assert().isEqualTo(range)
        }
        val again = listOf(3, 4).filter { it < lost }
        handled.versionsOf("x").assert().isEqualTo(listOf(1, 2, 3, 4) + again)

        feed.lost -= lost
        runtime.retry(NAME, feed.ref("x")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("x").assert().containsExactly(1, 2, 3, 4, 3, 4, 10, 11)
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
            ops.skip(id, x, parking.parkingId).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            val range = checkNotNull(checkNotNull(row(feed)).skipped)

            inner.list(id).assert().isEmpty()
            inner.count(id, 10).assert().isEqualTo(0)
            ops.get(id, x).assert().isNull()
            ops.list(id).entries.assert().isEmpty()
            ops.count(listed, 10).assert().isEqualTo(0)
            ops.skip(id, x, parking.parkingId).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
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
            ParkedOps.of(listOf(second)).skip(idOf(feed), feed.ref("x"), parking.parkingId).assert()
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
