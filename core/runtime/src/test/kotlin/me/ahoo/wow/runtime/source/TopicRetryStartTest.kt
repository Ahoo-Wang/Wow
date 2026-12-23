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
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.SourceMessage
import org.junit.jupiter.api.Test

/** On a topic, a retry starts once the subscription read its partition up to the offset parked at (#10759). */
class TopicRetryStartTest : TopicSubscriptionsFixtures() {
    /** What holds the subscriptions' reads, while set; a retry's bounded scan goes on. */
    private val gate = CompletableDeferred<Unit>()
    private val gated = object : PartitionedSource by topics {
        override fun read(topic: String, partition: Int, from: Long): Flow<SourceMessage> =
            topics.read(topic, partition, from).onStart { gate.await() }
    }

    @Test
    fun `a retry asked before the partition is read up to the parked offset starts nothing`(): Unit = runBlocking {
        topics.publish(orderRecord("o-1", 1), orderRecord("o-1", 2), orderRecord("o-1", 3))
        val second = topics.messages(ORDER_TOPIC).single { EnvelopeCodec.stateEventOf(it.value).version == 2 }.offset
        ledger.park(
            ParkedAggregate(
                BOARD_ID,
                order("o-1"),
                partitionOf("o-1"),
                fromVersion = 2,
                reason = "failed",
                failedAt = 1L,
                fromPosition = second,
            ),
        ).assert().isTrue()
        val subscriptions = start("node-1", source = gated)

        subscriptions.retry(BOARD, order("o-1")).assert().isEqualTo(RetryOutcome.NOT_HERE)
        handled.versionsOf("o-1").assert().isEmpty()

        gate.complete(Unit)
        eventually { subscriptions.retry(BOARD, order("o-1")) == RetryOutcome.RESOLVED }
        handled.versionsOf("o-1").assert().containsExactly(1, 2, 3)
    }
}
