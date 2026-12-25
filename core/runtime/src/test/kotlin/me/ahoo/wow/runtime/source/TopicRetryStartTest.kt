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
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.SourceMessage
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** On a topic, a retry starts once the subscription read its partition up to the offset parked at (#10759). */
class TopicRetryStartTest : TopicSubscriptionsFixtures() {
    /** What holds the subscriptions' reads, while set; a retry's bounded scan goes on. */
    private val gate = CompletableDeferred<Unit>()

    /** The incarnation the topic is now, none told by default. */
    private var incarnation: String? = null

    /** How often it was asked what the partition of `o-1` holds. */
    private val offsetsAsked = AtomicInteger()
    private val gated = object : PartitionedSource by topics {
        override fun read(topic: String, partition: Int, from: Long): Flow<SourceMessage> =
            topics.read(topic, partition, from).onStart { gate.await() }

        override suspend fun incarnation(topic: String): String? = incarnation

        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets {
            if (partition == partitionOf("o-1")) offsetsAsked.incrementAndGet()
            return topics.offsets(topic, partition)
        }
    }

    private suspend fun publish() =
        topics.publish(orderRecord("o-1", 1), orderRecord("o-1", 2), orderRecord("o-1", 3))

    /** Parks `o-1` in the ledger from version 2, at that record's offset. */
    private suspend fun park(skipOnly: Boolean = false) {
        val second = topics.messages(ORDER_TOPIC).single { EnvelopeCodec.stateEventOf(it.value).version == 2 }.offset
        ParkedAggregates(ledger).park(
            ParkedAggregate(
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
}
