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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionWorker
import me.ahoo.wow.runtime.subscription.VersionGapException
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * The 512-version reorder window of a state-topic retry ([me.ahoo.wow.runtime.subscription.RetryWalk]):
 * late records within the window resolve in version order, records past it stop on automatic retries and accept the
 * gap on operator retries, duplicates do not spend window slots, undecodable barriers stop the read, and a normal
 * handler-failure park with an absent parked version matches `main` without a false gap.
 */
class TopicRetryWindowTest : TopicSubscriptionsFixtures() {
    init {
        topics.retention = 10_000
    }

    /** A node of [subscription] whose parked entries retry automatically every 10 ms, at most [retries] times. */
    private suspend fun startRetrying(
        retries: Int = 50,
        source: PartitionedSource = topics,
        subscription: Subscription = board,
    ) = TopicSubscriptions(
        service = SERVICE,
        topic = ORDER_TOPIC,
        node = "node-1",
        addressOf = { "node-1.internal:9090" },
        source = source,
        checkpoints = checkpoints,
        leases = leases,
        ledger = ledger,
        subscriptions = listOf(subscription),
        options = testOptions().copyWith(
            parked = ParkedRetryOptions(
                spec = ParkedRetrySpec(
                    maxRetries = retries,
                    initialBackoff = 10.milliseconds,
                    claimTtl = 10.milliseconds,
                ),
                scanInterval = 10.milliseconds,
            ),
        ),
        cluster = fastOptions(),
        observer = observer,
    ).also {
        started += it
        it.start()
        it.awaitStarted()
    }

    /** A [PartitionedSource] over [topics] counting messages of [key] emitted by bounded retry scans. */
    private fun countingSource(key: String, readCount: AtomicInteger): PartitionedSource =
        object : PartitionedSource by topics {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                topics.read(topic, partition, from, until).onEach {
                    if (until != null && it is SourceMessage && it.key == key) readCount.incrementAndGet()
                }
        }

    /** The first offset of [id]'s record at [version] in its partition. */
    private suspend fun offsetOf(id: String, version: Int): Long = topics.messages(ORDER_TOPIC).first {
        it.key == order(id).toString() && EnvelopeCodec.stateEventOf(it.value).version == version
    }.offset

    /** Another order id in the same partition as `"o-1"`. */
    private suspend fun peerInPartition(): String {
        val partition = partitionOf("o-1")
        return (2..200).map { "o-$it" }.first { partitionOf(it) == partition }
    }

    /**
     * Waits until automatic retry [retries] has finished, restored the worker's parked state, released its running
     * mark, and been scheduled as exhausted ([ParkedAggregate.NEVER]): never races an immediate operator retry
     * (#8605, #8686).
     */
    private suspend fun awaitAutomaticRetryExhausted(id: String = "o-1", retries: Int = 1) {
        eventually {
            ledger.parked(BOARD_ID, order(id))?.let {
                it.retries == retries && it.nextAttemptAt == ParkedAggregate.NEVER
            } == true
        }
    }

    @Test
    fun `a late record within the 512-version window resolves in order with duplicates and other aggregates between`():
        Unit = runBlocking {
        val failLate = AtomicBoolean(false)
        val versions = Subscription(BOARD, SubscriptionFilter(ORDER.context, setOf(ORDER.name))) { entry ->
            if (failLate.get() && entry.ref.id == "o-1" && entry.version == 2) error("o-1@2 fails")
            handled.record(entry)
        }
        val first = start("node-1", subscription = versions)
        val other = peerInPartition()
        topics.publish(orderRecord("o-1", 1))
        eventually { handled.versionsOf("o-1") == listOf(1) }

        // Publish exactly 512 distinct versions ahead of missing v2, plus duplicates of v3/v4 and 1,000 records of
        // another aggregate in the same partition: neither duplicates nor other aggregates consume window slots.
        failLate.set(true)
        val windowEnd = 2 + VersionPages.SIZE
        val batch = buildList {
            add(orderRecord("o-1", 3))
            // Duplicates of v3 and v4 must keep the lowest offset and not spend extra window slots.
            add(orderRecord("o-1", 3))
            for (v in 4..windowEnd) {
                add(orderRecord("o-1", v))
            }
            add(orderRecord("o-1", 4))
            for (n in 1..1_000) {
                add(orderRecord(other, n))
            }
            add(orderRecord("o-1", 2))
        }
        topics.publish(*batch.toTypedArray())
        val endOffset = topics.offsets(ORDER_TOPIC, partitionOf("o-1")).end
        eventually { ledger.parked(BOARD_ID, order("o-1"))?.fromVersion == 2 }
        eventually {
            checkpoints.loadCheckpoint(CheckpointGroup.of(topicGroup(SERVICE, ORDER_TOPIC)), BOARD, partitionOf("o-1"))?.position == endOffset
        }
        first.stop()
        started.remove(first)
        startRetrying(subscription = versions)

        // First retry hits late v2 and fails: reparks at v2 with fromPosition = offset(v3), the lowest unhandled offset.
        eventually { ledger.parked(BOARD_ID, order("o-1"))?.reason?.contains("IllegalStateException") == true }
        ledger.parked(BOARD_ID, order("o-1"))!!.let { reparked ->
            reparked.fromVersion.assert().isEqualTo(2)
            reparked.fromPosition.assert().isEqualTo(offsetOf("o-1", 3))
        }

        // Next retry succeeds and handles v2..v514 in strict version order.
        failLate.set(false)
        eventually { ledger.parked(BOARD_ID, order("o-1")) == null }
        handled.versionsOf("o-1").assert().containsExactly(*(1..windowEnd).toList().toTypedArray())
    }

    @Test
    fun `a late record past the 512-version window re-parks on automatic retry without reading past the window`():
        Unit = runBlocking {
        val readCount = AtomicInteger()
        startRetrying(retries = 1, source = countingSource(order("o-1").toString(), readCount))
        topics.publish(orderRecord("o-1", 1))
        eventually { handled.versionsOf("o-1") == listOf(1) }

        // 513 distinct versions (v3..v515) ahead of missing v2, followed by late v2 and v516..v600.
        val over = 2 + VersionPages.SIZE + 1
        val records = buildList {
            for (v in 3..over) add(orderRecord("o-1", v))
            add(orderRecord("o-1", 2))
            for (v in (over + 1)..600) add(orderRecord("o-1", v))
        }
        topics.publish(*records.toTypedArray())

        awaitAutomaticRetryExhausted()
        val parked = ledger.parked(BOARD_ID, order("o-1"))!!
        parked.fromVersion.assert().isEqualTo(2)
        parked.fromPosition.assert().isEqualTo(offsetOf("o-1", 3))
        parked.reason.assert().contains(VersionGapException.CODE)
        handled.versionsOf("o-1").assert().containsExactly(1)
        // Stopped at the 513th distinct version (v515); never read late v2 or v516..v600.
        readCount.get().assert().isEqualTo(VersionPages.SIZE + 1)
    }

    @Test
    fun `a truly missing version with a long history stops at the 512-version window on automatic retry`(): Unit =
        runBlocking {
            val readCount = AtomicInteger()
            startRetrying(retries = 1, source = countingSource(order("o-1").toString(), readCount))
            topics.publish(orderRecord("o-1", 1))
            eventually { handled.versionsOf("o-1") == listOf(1) }

            val records = (3..1_200).map { orderRecord("o-1", it) }
            topics.publish(*records.toTypedArray())

            awaitAutomaticRetryExhausted()
            val parked = ledger.parked(BOARD_ID, order("o-1"))!!
            parked.fromVersion.assert().isEqualTo(2)
            parked.fromPosition.assert().isEqualTo(offsetOf("o-1", 3))
            parked.reason.assert().contains(VersionGapException.CODE)
            readCount.get().assert().isEqualTo(VersionPages.SIZE + 1)
        }

    @Test
    fun `an operator retry past the 512-version window accepts the gap, drains the window, and streams the rest`():
        Unit = runBlocking {
        val subscriptions = start("node-1")
        topics.publish(orderRecord("o-1", 1), orderRecord("o-1", 3))
        eventually { ledger.parked(BOARD_ID, order("o-1"))?.fromVersion == 2 }

        // Publish v4..v1200, with a late v2 sitting past the 512-version window (after v515).
        val over = 2 + VersionPages.SIZE + 1
        val tail = buildList {
            for (v in 4..over) add(orderRecord("o-1", v))
            add(orderRecord("o-1", 2))
            for (v in (over + 1)..1_200) add(orderRecord("o-1", v))
        }
        topics.publish(*tail.toTypedArray())

        val logged = LoggedEvents.of<SubscriptionWorker>().use { events ->
            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            events.messages
        }
        ledger.parked(BOARD_ID, order("o-1")).assert().isNull()
        // Gap at v2 was accepted when v515 overflowed the window; late v2 after v515 was skipped; v3..v1200 handled.
        handled.versionsOf("o-1").assert().containsExactly(*(listOf(1) + (3..1_200)).toTypedArray())
        logged.assert().anyMatch { "goes on past versions 2 to 2" in it }
    }

    @Test
    fun `an undecodable barrier stops reading past the barrier for both automatic and operator retries`(): Unit =
        runBlocking {
            val readCount = AtomicInteger()
            val first = start("node-1")
            topics.publish(*(1..4).map { orderRecord("o-1", it) }.toTypedArray())
            eventually { handled.versionsOf("o-1") == listOf(1, 2, 3, 4) }

            // Publish v6, undecodable BAD, then late v5 and v7..v200 in one atomic send so the retry sees all of them.
            val partition = partitionOf("o-1")
            val messages = buildList {
                add(EnvelopeCodec.placed(orderRecord("o-1", 6), PARTITIONS))
                add(TopicMessage.of(order("o-1").toString(), BAD.toByteArray(), partition = partition))
                add(EnvelopeCodec.placed(orderRecord("o-1", 5), PARTITIONS))
                for (v in 7..200) add(EnvelopeCodec.placed(orderRecord("o-1", v), PARTITIONS))
            }
            topics.send(ORDER_TOPIC, messages)
            val endOffset = topics.offsets(ORDER_TOPIC, partition).end
            eventually { ledger.parked(BOARD_ID, order("o-1"))?.fromVersion == 5 }
            eventually {
                checkpoints.loadCheckpoint(CheckpointGroup.of(topicGroup(SERVICE, ORDER_TOPIC)), BOARD, partition)?.position == endOffset
            }
            first.stop()
            started.remove(first)

            // Automatic retry stops at BAD (reads only v6 + BAD = 2 records), never reading v5 or v7..v200.
            val subscriptions = startRetrying(retries = 1, source = countingSource(order("o-1").toString(), readCount))
            awaitAutomaticRetryExhausted()
            val autoParked = ledger.parked(BOARD_ID, order("o-1"))!!
            autoParked.fromVersion.assert().isEqualTo(5)
            autoParked.fromPosition.assert().isEqualTo(offsetOf("o-1", 6))
            autoParked.reason.assert().contains(VersionGapException.CODE)
            readCount.get().assert().isEqualTo(2)

            // Operator retry accepts gap 5..5, handles v6, stops at BAD without reading past it, and reparks at BAD.
            readCount.set(0)
            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
            handled.versionsOf("o-1").assert().containsExactly(1, 2, 3, 4, 6)
            val badOffset = topics.messages(ORDER_TOPIC).single { String(it.value) == BAD }.offset
            val opParked = ledger.parked(BOARD_ID, order("o-1"))!!
            opParked.fromPosition.assert().isEqualTo(badOffset)
            opParked.reason.assert().contains("UndecodableEntryException")
            readCount.get().assert().isEqualTo(2)
        }

    @Test
    fun `a normal handler-failure park whose parked version is absent drains past 512 without a false gap`(): Unit =
        runBlocking {
            // strictFirst == false: parked at v5 with a handler failure (not a gap park), topic starts at v6..v600.
            val partition = partitionOf("o-1")
            topics.publish(*(6..600).map { orderRecord("o-1", it) }.toTypedArray())
            val startOffset = offsetOf("o-1", 6)
            ParkedAggregates(ledger).park(
                ParkedAggregate.of(
                    BOARD_ID,
                    order("o-1"),
                    partition,
                    fromVersion = 5,
                    reason = "java.lang.IllegalStateException",
                    failedAt = 1L,
                    fromPosition = startOffset,
                ),
            )

            // Automatic retry (acceptGaps = false) must NOT invent VersionGapException(5): matches main.
            startRetrying(retries = 5)
            eventually { ledger.parked(BOARD_ID, order("o-1")) == null }
            handled.versionsOf("o-1").assert().containsExactly(*(6..600).toList().toTypedArray())
        }

    @Test
    fun `a normal handler-failure park still catches a genuine gap after the first handled version past 512`(): Unit =
        runBlocking {
            val readCount = AtomicInteger()
            val partition = partitionOf("o-1")
            // Absent v5, present v6 (first handled -> last=6, expected=7), then missing v7 and v8..v600 (593 records).
            val records = listOf(orderRecord("o-1", 6)) + (8..600).map { orderRecord("o-1", it) }
            topics.publish(*records.toTypedArray())
            ParkedAggregates(ledger).park(
                ParkedAggregate.of(
                    BOARD_ID,
                    order("o-1"),
                    partition,
                    fromVersion = 5,
                    reason = "java.lang.IllegalStateException",
                    failedAt = 1L,
                    fromPosition = offsetOf("o-1", 6),
                ),
            )

            startRetrying(retries = 1, source = countingSource(order("o-1").toString(), readCount))
            awaitAutomaticRetryExhausted()
            val parked = ledger.parked(BOARD_ID, order("o-1"))!!
            handled.versionsOf("o-1").assert().containsExactly(6)
            parked.fromVersion.assert().isEqualTo(7)
            parked.fromPosition.assert().isEqualTo(offsetOf("o-1", 8))
            parked.reason.assert().contains(VersionGapException.CODE)
            // v6 + 512 buffered (v8..v519) + 1 overflowing (v520) = 514 records read, stopping before v521..v600.
            readCount.get().assert().isEqualTo(VersionPages.SIZE + 2)
        }

    @Test
    fun `an overflowing record lower than every buffered version stops on automatic retry and goes first on operator retry`():
        Unit = runBlocking {
        // Window holds v4..v515 (512 entries) waiting for v2; the 513th record is v3 (lower than v4).
        val first = start("node-1")
        topics.publish(orderRecord("o-1", 1))
        eventually { handled.versionsOf("o-1") == listOf(1) }

        val windowEnd = 3 + VersionPages.SIZE
        val batch = buildList {
            for (v in 4..windowEnd) add(orderRecord("o-1", v))
            add(orderRecord("o-1", 3))
        }
        topics.publish(*batch.toTypedArray())
        val endOffset = topics.offsets(ORDER_TOPIC, partitionOf("o-1")).end
        eventually { ledger.parked(BOARD_ID, order("o-1"))?.fromVersion == 2 }
        eventually {
            checkpoints.loadCheckpoint(CheckpointGroup.of(topicGroup(SERVICE, ORDER_TOPIC)), BOARD, partitionOf("o-1"))?.position == endOffset
        }
        first.stop()
        started.remove(first)

        // Automatic retry hits the 512-entry window on v3 and re-parks at v2 from offset(v4), the lowest offset.
        val subscriptions = startRetrying(retries = 1)
        awaitAutomaticRetryExhausted()
        ledger.parked(BOARD_ID, order("o-1"))!!.let { parked ->
            parked.fromVersion.assert().isEqualTo(2)
            parked.fromPosition.assert().isEqualTo(offsetOf("o-1", 4))
            parked.reason.assert().contains(VersionGapException.CODE)
        }

        // Operator retry accepts gap 2..2 and handles v3 BEFORE v4..v515.
        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
        handled.versionsOf("o-1").assert().containsExactly(*(listOf(1) + (3..windowEnd)).toTypedArray())
    }

    @Test
    fun `an upgraded undecodable park with an out-of-order earlier version handles both in version order`(): Unit =
        runBlocking {
            // Offset k was undecodable (v6) ahead of late v5 at k+1; parked with placeholder fromVersion = 1.
            val partition = partitionOf("o-1")
            topics.publish(orderRecord("o-1", 6), orderRecord("o-1", 5))
            ParkedAggregates(ledger).park(
                ParkedAggregate.of(
                    BOARD_ID,
                    order("o-1"),
                    partition,
                    fromVersion = 1,
                    reason = "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version",
                    failedAt = 1L,
                    fromPosition = offsetOf("o-1", 6),
                ),
            )

            // Upgraded node decodes v6 then v5: buffers v6 in the window and handles v5 before v6 without dropping v5.
            startRetrying(retries = 5)
            eventually { ledger.parked(BOARD_ID, order("o-1")) == null }
            handled.versionsOf("o-1").assert().containsExactly(5, 6)
        }

    @Test
    fun `a handler failure while draining before an undecodable barrier keeps the lowest unhandled offset`(): Unit =
        runBlocking {
            // Parked at v5 (gap), topic holds v7 (off 0), v6 (off 1), BAD (off 2): operator retry accepts gap 5..5,
            // drains v6 before v7 and BAD, fails on v6 -> reparks at v6 with fromPosition = offset(v7), lowest of all.
            val partition = partitionOf("o-1")
            topics.send(
                ORDER_TOPIC,
                listOf(
                    EnvelopeCodec.placed(orderRecord("o-1", 7), PARTITIONS),
                    EnvelopeCodec.placed(orderRecord("o-1", 6), PARTITIONS),
                    TopicMessage.of(order("o-1").toString(), BAD.toByteArray(), partition = partition),
                ),
            )
            ParkedAggregates(ledger).park(
                ParkedAggregate.of(
                    BOARD_ID,
                    order("o-1"),
                    partition,
                    fromVersion = 5,
                    reason = "${VersionGapException::class.java.name}: '${VersionGapException.CODE}'",
                    failedAt = 1L,
                    fromPosition = offsetOf("o-1", 7),
                ),
            )
            failing = "o-1" to 6
            val subscriptions = start("node-1")

            // Once the partition is read up to the parked offset (#10759).
            eventually { subscriptions.retry(BOARD, order("o-1")) == RetryOutcome.PARKED }
            val parked = ledger.parked(BOARD_ID, order("o-1"))!!
            parked.fromVersion.assert().isEqualTo(6)
            parked.fromPosition.assert().isEqualTo(offsetOf("o-1", 7))
        }
}
