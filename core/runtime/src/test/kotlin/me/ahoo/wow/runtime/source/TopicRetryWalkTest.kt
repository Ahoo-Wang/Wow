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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.VersionGapException
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.SkippedRange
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

/** What a retry of an aggregate parked on a topic walks over ([me.ahoo.wow.runtime.subscription.ParkedRetryRun]). */
class TopicRetryWalkTest : TopicSubscriptionsFixtures() {
    @Test
    fun `a retry handles a record the topic holds twice once`(): Unit = runBlocking {
        failing = "o-1" to 2
        val subscriptions = start("node-1")
        // Version 2 published twice, as a publisher that retried a send it did not see acknowledged does.
        topics.publish(orderRecord("o-1", 1), orderRecord("o-1", 2), orderRecord("o-1", 2))
        eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
        failing = null

        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)

        handled.versionsOf("o-1").assert().containsExactly(1, 2)
    }

    @Test
    fun `a reactor's retry passes over the records imported from 9_x, and handles those after them`(): Unit =
        runBlocking {
            failing = "o-1" to 1
            val filter = SubscriptionFilter(ORDER.context, setOf(ORDER.name))
            val reactor = Subscription(BOARD, filter, kind = FunctionKind.REACT) {
                val failure = failing
                if (failure != null && it.ref.id == failure.first && it.version >= failure.second) {
                    throw IllegalStateException("${it.ref}@${it.version} fails")
                }
                handled.record(it)
            }
            val subscriptions = start("node-1", reactor)
            val imported = orderRecord("o-1", 2).copyWith(imported = true)
            topics.publish(orderRecord("o-1", 1), imported, orderRecord("o-1", 3))
            eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
            failing = null

            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)

            // A reactor does not act again on what 9.x already acted on.
            handled.versionsOf("o-1").assert().containsExactly(1, 3)
        }

    @Test
    fun `a parking resolved elsewhere that the topic no longer retains stays parked, to be skipped (#10760)`(): Unit =
        runBlocking {
            failing = "o-1" to 1
            val subscriptions = TopicSubscriptions(
                service = SERVICE,
                topic = ORDER_TOPIC,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = topics,
                checkpoints = checkpoints,
                leases = leases,
                ledger = ledger,
                subscriptions = listOf(board),
                options = testOptions().copyWith(parked = ParkedRetryOptions(scanInterval = 10.milliseconds)),
                cluster = fastOptions(),
            ).also {
                started += it
                it.start()
                it.awaitStarted()
            }
            topics.publish(orderRecord("o-1", 1))
            eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
            failing = null
            // Retention dropped where it is parked; then its entry is resolved behind its worker.
            topics.retain(ORDER_TOPIC, partitionOf("o-1"), 1)
            val standing = checkNotNull(ledger.parked(BOARD_ID, order("o-1")))
            me.ahoo.wow.spi.ledger.ParkedAggregates(ledger).resolve(
                me.ahoo.wow.spi.ledger.ParkingToken(BOARD_ID, order("o-1"), standing.parkingId),
            )
            // o-1 v2 held back: parked again with v1, which the replay cannot read. Nobody knows whether it was handled.
            topics.publish(orderRecord("o-1", 2))
            eventually { ledger.parked(BOARD_ID, order("o-1"))?.skipOnly == true }
            ledger.parked(BOARD_ID, order("o-1"))!!.fromVersion.assert().isEqualTo(1)
            handled.versionsOf("o-1").assert().isEmpty()

            eventually { subscriptions.skip(BOARD, order("o-1")) }
            topics.publish(orderRecord("o-1", 3))
            eventually { handled.versionsOf("o-1").isNotEmpty() }
            handled.versionsOf("o-1").assert().containsExactly(3)
        }

    @Test
    fun `a retry past an operator-skipped undecodable barrier on a state topic still handles later held versions`():
        Unit = runBlocking {
        val partition = partitionOf("o-1")
        // Publish v4, an undecodable record (previously skipped by operator), then v5 and v6.
        topics.send(
            ORDER_TOPIC,
            listOf(
                EnvelopeCodec.placed(orderRecord("o-1", 4), PARTITIONS),
                TopicMessage.of(order("o-1").toString(), BAD.toByteArray(), partition = partition),
                EnvelopeCodec.placed(orderRecord("o-1", 5), PARTITIONS),
                EnvelopeCodec.placed(orderRecord("o-1", 6), PARTITIONS),
            ),
        )
        val startOffset = topics.messages(ORDER_TOPIC).first().offset
        val badOffset = topics.messages(ORDER_TOPIC).single { String(it.value) == BAD }.offset
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(
                BOARD_ID,
                order("o-1"),
                partition,
                fromVersion = 4,
                reason = "java.lang.IllegalStateException",
                failedAt = 1L,
                fromPosition = startOffset,
                skipped = SkippedRange(Long.MAX_VALUE, badOffset + 1),
            ),
        )
        val endOffset = topics.offsets(ORDER_TOPIC, partition).end
        val subscriptions = start("node-1")
        eventually {
            checkpoints.loadCheckpoint(CheckpointGroup.of(topicGroup(SERVICE, ORDER_TOPIC)), BOARD, partition)?.position == endOffset
        }

        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
        ledger.parked(BOARD_ID, order("o-1")).assert().isNull()
        handled.versionsOf("o-1").assert().containsExactly(4, 5, 6)
    }

    @Test
    fun `a retry passes over every skipped undecodable record, one after another or among the versions`(): Unit =
        runBlocking {
            val offsets = send(4, null, null, 5, null, 6)
            park(from = offsets[0], skippedThrough = offsets[4])

            startRetryingOnce()

            eventually { parking() == null }
            handled.versionsOf("o-1").assert().containsExactly(4, 5, 6)
        }

    @Test
    fun `a skipped undecodable record among versions out of order leaves the reorder window as it was`(): Unit =
        runBlocking {
            val offsets = send(4, 6, null, 5, 7)
            park(from = offsets[0], skippedThrough = offsets[2])

            // The one retry there is resolves it: a false gap at version 5 would have spent it.
            startRetryingOnce()

            eventually { parking() == null }
            handled.versionsOf("o-1").assert().containsExactly(4, 5, 6, 7)
        }

    @Test
    fun `a version missing where a skipped undecodable record lies is a gap, which an operator's retry accepts`(): Unit =
        runBlocking {
            // Nothing tells that the skipped record held version 7.
            val offsets = send(4, 5, 6, null, 8)
            park(from = offsets[0], skippedThrough = offsets[3])

            val subscriptions = startRetryingOnce()

            eventually { parking()?.let { it.retries == 1 && it.nextAttemptAt == ParkedAggregate.NEVER } == true }
            val gap = parking()!!
            gap.fromVersion.assert().isEqualTo(7)
            gap.fromPosition.assert().isEqualTo(offsets[4])
            gap.reason.assert().contains(VersionGapException.CODE)
            handled.versionsOf("o-1").assert().containsExactly(4, 5, 6)

            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            parking().assert().isNull()
            handled.versionsOf("o-1").assert().containsExactly(4, 5, 6, 8)
        }

    @Test
    fun `a handler that fails past a skipped undecodable record parks from the lowest offset not handled`(): Unit =
        runBlocking {
            val offsets = send(4, 6, null, 5, 7)
            park(from = offsets[0], skippedThrough = offsets[2])
            failing = "o-1" to 5
            val subscriptions = start("node-1")
            awaitRead()

            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
            val parked = parking()!!
            parked.fromVersion.assert().isEqualTo(5)
            // Version 6 was read ahead of version 5, and waits in the window.
            parked.fromPosition.assert().isEqualTo(offsets[1])
            handled.versionsOf("o-1").assert().containsExactly(4)

            failing = null
            // What was skipped stays skipped: the next retry reads the record again.
            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            handled.versionsOf("o-1").assert().containsExactly(4, 5, 6, 7)
        }

    @Test
    fun `an undecodable record nobody skipped still stops a retry that passed over a skipped one`(): Unit = runBlocking {
        val offsets = send(4, null, 5, null, 6)
        park(from = offsets[0], skippedThrough = offsets[1])
        val subscriptions = start("node-1")
        awaitRead()

        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)

        val parked = parking()!!
        parked.fromPosition.assert().isEqualTo(offsets[3])
        parked.reason.assert().contains("UndecodableEntryException")
        handled.versionsOf("o-1").assert().containsExactly(4, 5)
    }

    @Test
    fun `a retry streams more versions than its window holds past a skipped undecodable record`(): Unit = runBlocking {
        topics.retention = 10_000
        val last = 4 + 2 * VersionPages.SIZE
        val offsets = send(4, null, *(5..last).toList().toTypedArray())
        park(from = offsets[0], skippedThrough = offsets[1])

        startRetryingOnce()

        eventually { parking() == null }
        handled.versionsOf("o-1").assert().containsExactly(*(4..last).toList().toTypedArray())
    }

    @Test
    fun `what fails after a retry that ended at a skipped undecodable record parks from the last version handled`():
        Unit = runBlocking {
        val offsets = send(4, 5, null)
        park(from = offsets[0], skippedThrough = offsets[2])
        val broken = AtomicBoolean(true)
        val subscription = Subscription.builtIn(
            BOARD,
            SubscriptionFilter(ORDER.context, setOf(ORDER.name)),
            FunctionKind.SYSTEM,
            { handled.record(it) },
            afterRetry = { check(!broken.get()) { "What comes after the retry is broken." } },
        )
        val subscriptions = start("node-1", subscription)
        awaitRead()

        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
        // Not from the undecodable record, whose version is a placeholder and which no retry handles.
        val parked = parking()!!
        parked.fromVersion.assert().isEqualTo(5)
        parked.fromPosition.assert().isEqualTo(offsets[1])

        broken.set(false)
        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
        parking().assert().isNull()
        handled.versionsOf("o-1").assert().containsExactly(4, 5, 5)
    }

    @Test
    fun `what fails after a retry that stopped at a gap parks from the lowest offset not handled`(): Unit = runBlocking {
        // Version 6 lies before version 4, and waits in the window for version 5, which was not delivered.
        val offsets = send(6, 4)
        park(from = offsets[0], skippedThrough = -1L)
        val broken = AtomicBoolean(true)
        val subscription = Subscription.builtIn(
            BOARD,
            SubscriptionFilter(ORDER.context, setOf(ORDER.name)),
            FunctionKind.SYSTEM,
            { handled.record(it) },
            afterRetry = { check(!broken.get()) { "What comes after the retry is broken." } },
        )

        val subscriptions = startRetryingOnce(subscription)

        eventually { parking()?.let { it.retries == 1 && it.nextAttemptAt == ParkedAggregate.NEVER } == true }
        val parked = parking()!!
        parked.fromVersion.assert().isEqualTo(4)
        parked.fromPosition.assert().isEqualTo(offsets[0])
        handled.versionsOf("o-1").assert().containsExactly(4)

        broken.set(false)
        send(5)
        awaitRead()
        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
        parking().assert().isNull()
        handled.versionsOf("o-1").assert().containsExactly(4, 4, 5, 6)
    }

    @Test
    fun `a retry that ended at a skipped undecodable record reads on to a version held back meanwhile`(): Unit =
        runBlocking {
            val offsets = send(4, null)
            park(from = offsets[0], skippedThrough = offsets[1])
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val filter = SubscriptionFilter(ORDER.context, setOf(ORDER.name))
            val slow = Subscription(BOARD, filter) { entry ->
                if (entry.version == 4) {
                    entered.complete(Unit)
                    release.await()
                }
                handled.record(entry)
            }
            val subscriptions = start("node-1", slow)
            awaitRead()

            val retry = async { subscriptions.retry(BOARD, order("o-1")) }
            entered.await()
            // The retry has read how far the topic goes by now: version 5 is held back behind it.
            send(5)
            awaitRead()
            release.complete(Unit)

            retry.await().assert().isEqualTo(RetryOutcome.RESOLVED)
            parking().assert().isNull()
            handled.versionsOf("o-1").assert().containsExactly(4, 5)
        }

    @Test
    fun `a topic retry whose read on finds nothing it held leaves the aggregate parked at its ledger entry`(): Unit =
        runBlocking {
            val offsets = send(4)
            ParkedAggregates(ledger).park(
                ParkedAggregate.of(
                    BOARD_ID,
                    order("o-1"),
                    partitionOf("o-1"),
                    fromVersion = 4,
                    reason = "java.lang.IllegalStateException",
                    failedAt = 1L,
                    fromPosition = offsets[0],
                ),
            )
            val hiding = AtomicBoolean(true)
            val hiddenOffset = AtomicLong(-1L)
            val source = object : PartitionedSource by topics {
                override fun read(
                    topic: String,
                    partition: Int,
                    from: ReadPosition,
                    until: Long?,
                ): Flow<SourceSignal> = topics.read(topic, partition, from, until).filter { signal ->
                    !(until != null && hiding.get() && signal is SourceMessage && signal.offset == hiddenOffset.get())
                }
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val filter = SubscriptionFilter(ORDER.context, setOf(ORDER.name))
            val slow = Subscription(BOARD, filter) { entry ->
                if (entry.version == 4 && entered.complete(Unit)) {
                    release.await()
                }
                handled.record(entry)
            }
            val subscriptions = TopicSubscriptions(
                service = SERVICE,
                topic = ORDER_TOPIC,
                node = "node-1",
                addressOf = { "node-1.internal:9090" },
                source = source,
                checkpoints = checkpoints,
                leases = leases,
                ledger = ledger,
                subscriptions = listOf(slow),
                options = testOptions(),
                cluster = fastOptions(),
            ).also {
                started += it
                it.start()
                it.awaitStarted()
            }
            awaitRead()

            val retry = async { subscriptions.retry(BOARD, order("o-1")) }
            entered.await()
            hiddenOffset.set(send(5).single())
            awaitRead()
            release.complete(Unit)

            retry.await().assert().isEqualTo(RetryOutcome.PARKED)
            checkNotNull(parking()).fromVersion.assert().isEqualTo(4)
            handled.versionsOf("o-1").assert().containsExactly(4)

            hiding.set(false)
            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            parking().assert().isNull()
            handled.versionsOf("o-1").assert().containsExactly(4, 4, 5)
        }

    /** Publishes `o-1`'s records at [versions] in one send, null being an undecodable one, and returns their offsets. */
    private suspend fun send(vararg versions: Int?): List<Long> {
        val partition = partitionOf("o-1")
        val first = topics.offsets(ORDER_TOPIC, partition).end
        val messages = versions.map { version ->
            if (version == null) {
                TopicMessage.of(order("o-1").toString(), BAD.toByteArray(), partition = partition)
            } else {
                EnvelopeCodec.placed(orderRecord("o-1", version), PARTITIONS)
            }
        }
        topics.send(ORDER_TOPIC, messages)
        return messages.indices.map { first + it }
    }

    /** Parks `o-1` at version 4, which lies at [from], its undecodable records through [skippedThrough] skipped before. */
    private suspend fun park(from: Long, skippedThrough: Long) {
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(
                BOARD_ID,
                order("o-1"),
                partitionOf("o-1"),
                fromVersion = 4,
                reason = "java.lang.IllegalStateException",
                failedAt = 1L,
                fromPosition = from,
                skipped = SkippedRange(Long.MAX_VALUE, skippedThrough + 1),
            ),
        )
    }

    private suspend fun parking(): ParkedAggregate? = ledger.parked(BOARD_ID, order("o-1"))

    /** Waits until `o-1`'s partition is read to its end. */
    private suspend fun awaitRead() {
        val partition = partitionOf("o-1")
        val group = CheckpointGroup.of(topicGroup(SERVICE, ORDER_TOPIC))
        val end = topics.offsets(ORDER_TOPIC, partition).end
        eventually { checkpoints.loadCheckpoint(group, BOARD, partition)?.position == end }
    }

    /**
     * Starts a node that retries `o-1` by [subscription] automatically, once, after another one read its partition to
     * the end.
     */
    private suspend fun startRetryingOnce(subscription: Subscription = board): TopicSubscriptions {
        val reader = start("node-1", subscription)
        awaitRead()
        reader.stop()
        started.remove(reader)
        val spec = ParkedRetrySpec(maxRetries = 1, initialBackoff = 10.milliseconds, claimTtl = 10.milliseconds)
        return start("node-1", subscription, parked = ParkedRetryOptions(spec = spec, scanInterval = 10.milliseconds))
    }
}
