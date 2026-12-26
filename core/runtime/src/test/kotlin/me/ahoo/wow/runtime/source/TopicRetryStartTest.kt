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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.UnrecoverableException
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.NullSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/** On a topic, a retry starts once the subscription read its partition up to the offset parked at (#10759). */
class TopicRetryStartTest : TopicSubscriptionsFixtures() {
    /** What holds the subscriptions' reads, while set; a retry's bounded scan goes on. */
    private val gate = CompletableDeferred<Unit>()

    /** The incarnation the topic is now, none told by default. */
    private var incarnation: String? = null

    /** What was told of the parked entries of a node started by [startScanning]. */
    private val notices = CopyOnWriteArrayList<ParkedNotice>()

    /** How often it was asked what the partition of `o-1` holds. */
    private val offsetsAsked = AtomicInteger()
    private val gated = object : PartitionedSource by topics {
        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
            if (until == null) {
                topics.read(topic, partition, from).onStart { gate.await() }
            } else {
                topics.read(topic, partition, from, until)
            }

        override suspend fun incarnation(topic: String): String? = incarnation

        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets {
            if (partition == partitionOf("o-1")) offsetsAsked.incrementAndGet()
            return topics.offsets(topic, partition)
        }

        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
            if (partitionOf("o-1") in partitions) offsetsAsked.incrementAndGet()
            return topics.offsets(topic, partitions)
        }
    }

    private suspend fun publish() =
        topics.publish(orderRecord("o-1", 1), orderRecord("o-1", 2), orderRecord("o-1", 3))

    /** Parks `o-1` in the ledger from version 2, at that record's offset. */
    private suspend fun park(skipOnly: Boolean = false) {
        val second = topics.messages(ORDER_TOPIC).single { EnvelopeCodec.stateEventOf(it.value).version == 2 }.offset
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(
                BOARD_ID,
                order("o-1"),
                partitionOf("o-1"),
                fromVersion = 2,
                reason = "failed",
                failedAt = 1L,
                fromPosition = second,
                skipOnly = skipOnly,
            ),
        ).changed.assert().isTrue()
    }

    @Test
    fun `a retry asked before the partition is read up to the parked offset starts nothing`(): Unit = runBlocking {
        publish()
        park()
        val subscriptions = start("node-1", source = gated)

        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.NOT_HERE)
        handled.versionsOf("o-1").assert().isEmpty()

        gate.complete(Unit)
        eventually { subscriptions.retry(BOARD, order("o-1")) == RetryOutcome.RESOLVED }
        handled.versionsOf("o-1").assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `a retry of an entry that can only be skipped is refused at once, however far the partition is read`(): Unit =
        runBlocking {
            publish()
            park(skipOnly = true)
            // Not here would leave a request, which the next scan takes off without a word.
            start("node-1", source = gated).retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
        }

    @Test
    fun `a retry of an entry of another incarnation is refused at once, its offset naming another record`(): Unit =
        runBlocking {
            incarnation = "b"
            publish()
            val subscriptions = start("node-1", source = gated)
            // After the start, which marks those it finds: a node still on the topic before parked it.
            park()

            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
            ledger.parked(BOARD_ID, order("o-1"))!!.skipOnly.assert().isTrue()
        }

    @Test
    fun `a retry of an offset read past does not ask the topic how far it goes, but for its own scan`(): Unit =
        runBlocking {
            gate.complete(Unit)
            publish()
            val subscriptions = start("node-1", source = gated)
            eventually { handled.versionsOf("o-1").size == 3 }
            park()
            val asked = offsetsAsked.get()

            subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.RESOLVED)
            (offsetsAsked.get() - asked).assert().isEqualTo(1)
        }

    /** Drops the records of `o-1`'s partition before [from], as the topic's retention does. */
    private suspend fun retain(from: Long) = topics.retain(ORDER_TOPIC, partitionOf("o-1"), from)

    private suspend fun TopicSubscriptions.refuses(reason: String) {
        retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)
        val parked = ledger.parked(BOARD_ID, order("o-1"))!!
        parked.skipOnly.assert().isTrue()
        parked.reason.assert().contains(reason)
        handled.versionsOf("o-1").assert().isEmpty()
    }

    @Test
    fun `a retry after a crash below a parked offset whose partition retention emptied is refused at once (#10793)`():
        Unit = runBlocking {
        publish()
        park()
        val partition = partitionOf("o-1")
        // Checkpoint stopped at offset 0 (sequence 1), before parked offset 1; retention then empties the partition.
        checkpoints.saveAll(
            CheckpointGroup.of(topicGroup(SERVICE, ORDER_TOPIC)),
            listOf(Checkpoint(BOARD, partition, 1L)),
        )
        retain(3)

        // Started on the live topic (no gate): nothing arrives to move cursor past 1, yet retry refuses immediately.
        start("node-1", source = topics).refuses("no longer retains offset 1; it starts at 3")
    }

    @Test
    fun `a retry of an offset retention dropped is refused at once, before the partition is read up to it (#10793)`():
        Unit = runBlocking {
        publish()
        // Started before retention goes on: a first start after it would begin past the parked offset.
        val subscriptions = start("node-1", source = gated)
        park()
        retain(3)

        subscriptions.refuses("no longer retains offset 1; it starts at 3")
    }

    @Test
    fun `a retry that waited is refused once retention drops its offset (#10793)`(): Unit = runBlocking {
        publish()
        val subscriptions = start("node-1", source = gated)
        park()
        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.NOT_HERE)
        // The first offset retained is the parked one: it still waits.
        retain(1)
        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.NOT_HERE)

        retain(2)
        subscriptions.refuses("no longer retains offset 1; it starts at 2")
    }

    @Test
    fun `a retry of an offset past the partition's end is refused, not resolved with nothing handled`(): Unit =
        runBlocking {
            val subscriptions = start("node-1", source = gated)
            publish()
            park()
            val cut = ledger.parked(BOARD_ID, order("o-1"))!!
            ParkedAggregates(ledger).repark(cut.token, cut.copyWith(fromPosition = 3)).changed.assert().isTrue()

            subscriptions.refuses("does not hold offset 3; it ends at 3")
        }

    /** Starts `node-1` on [gated], its scans often enough for a test, its parked entries retried by [spec]. */
    private suspend fun startScanning(spec: ParkedRetrySpec = ParkedRetrySpec()) {
        TopicSubscriptions(
            service = SERVICE,
            topic = ORDER_TOPIC,
            node = "node-1",
            addressOf = { "node-1.internal:9090" },
            source = gated,
            checkpoints = checkpoints,
            leases = leases,
            ledger = ledger,
            subscriptions = listOf(board),
            options = testOptions().copyWith(parked = ParkedRetryOptions(spec, scanInterval = 10.milliseconds)),
            cluster = fastOptions(),
            notifier = ParkedNotifier { notices += it },
        ).also {
            started += it
            it.start()
            it.awaitStarted()
        }
    }

    @Test
    fun `the last retry of an offset retention dropped is told as exhausted, its entry only to be skipped (#10767)`():
        Unit = runBlocking {
        publish()
        park()
        startScanning(ParkedRetrySpec(maxRetries = 1))
        retain(3)

        eventually { notices.isNotEmpty() }
        notices.single().let {
            it.kind.assert().isEqualTo(ParkedNotice.Kind.EXHAUSTED)
            it.entry.skipOnly.assert().isTrue()
            it.entry.retries.assert().isEqualTo(1)
        }
        ledger.parked(BOARD_ID, order("o-1"))!!.let {
            it.skipOnly.assert().isTrue()
            it.retries.assert().isEqualTo(1)
        }
        handled.versionsOf("o-1").assert().isEmpty()
    }

    @ParameterizedTest
    @EnumSource(LedgerRequest::class, names = ["RETRY"])
    @NullSource
    fun `a scan refuses what waited once retention drops its offset (#10793)`(request: LedgerRequest?): Unit =
        runBlocking {
            publish()
            park()
            request?.let {
                val parked = ledger.parked(BOARD_ID, order("o-1"))!!
                ParkedAggregates(ledger).request(parked.token, it).afterOrNull.assert().isNotNull()
            }
            val asRead = ledger.parked(BOARD_ID, order("o-1"))
            val asked = offsetsAsked.get()
            startScanning()
            // Asked by a scan: it waits, neither claimed nor spent.
            eventually { offsetsAsked.get() >= asked + 5 }
            ledger.parked(BOARD_ID, order("o-1")).assert().isEqualTo(asRead)

            retain(3)
            eventually { ledger.parked(BOARD_ID, order("o-1"))!!.skipOnly }
            ledger.parked(BOARD_ID, order("o-1"))!!.request.assert().isNull()
            handled.versionsOf("o-1").assert().isEmpty()
        }

    /** What a node reads a topic as. */
    enum class Read { STREAM, COMMANDS, RECEIPTS }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `every topic says the sequence of an offset it holds, and refuses one it does not (#10793)`(read: Read): Unit =
        runBlocking {
            var held = PartitionOffsets.of(0, 0)
            val source = object : PartitionedSource by topics {
                override suspend fun partitionOf(topic: String, key: String): Int = 0
                override suspend fun offsets(topic: String, partition: Int): PartitionOffsets = held
                override suspend fun offsets(topic: String, partitions: Collection<Int>) =
                    partitions.associateWith { held }
            }
            val entries = when (read) {
                Read.STREAM -> TopicEntries(ORDER_TOPIC, source, PARTITIONS)
                Read.COMMANDS -> MessageEntries.commands(ORDER_TOPIC, source, PARTITIONS)
                Read.RECEIPTS -> MessageEntries.receipts(ORDER_TOPIC, source, PARTITIONS)
            }
            val ref = order("o-1")
            val partition = entries.partitionOf(ref) ?: 0
            fun parkedAt(offset: Long?) = ParkedAggregate.of(BOARD_ID, ref, partition, 1, "r", 1L, offset)
            suspend fun sequenceOf(offset: Long?, readAt: Long, start: Long, end: Long): Long? {
                held = PartitionOffsets.of(start, end)
                return entries.sequenceOf(parkedAt(offset), readAt)
            }

            sequenceOf(null, readAt = 0, start = 0, end = 20).assert().isNull()
            sequenceOf(0, readAt = 0, start = 0, end = 0).assert().isNull()
            sequenceOf(10, readAt = 5, start = 20, end = 20).assert().isNull()
            sequenceOf(10, readAt = 5, start = 11, end = 20).assert().isNull()
            sequenceOf(10, readAt = 5, start = 10, end = 20).assert().isEqualTo(11)
            sequenceOf(10, readAt = 5, start = 0, end = 11).assert().isEqualTo(11)
            sequenceOf(10, readAt = 5, start = 0, end = 10).assert().isNull()
            sequenceOf(10, readAt = 10, start = 20, end = 20).assert().isNull()
            // Read past: answered by the cursor, whatever the partition holds.
            sequenceOf(10, readAt = 11, start = 20, end = 20).assert().isEqualTo(11)

            // retryEntries refuses both retention-dropped and past-the-end offsets across every topic type.
            held = PartitionOffsets.of(20, 20)
            assertThrows<UnrecoverableException> { runBlocking { entries.retryEntries(parkedAt(10)) } }
                .message.assert().contains("no longer retains offset 10; it starts at 20")
            held = PartitionOffsets.of(0, 10)
            assertThrows<UnrecoverableException> { runBlocking { entries.retryEntries(parkedAt(10)) } }
                .message.assert().contains("does not hold offset 10; it ends at 10")
        }
}
