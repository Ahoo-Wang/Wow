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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.command.TooFewPartitions
import me.ahoo.wow.runtime.command.UndeliverableReceiptException
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureDescription
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.Test

/**
 * A receipt the intake could not write while the broker answered the node (#7804) is the command's own failure, not
 * the outage its cause says, and its reason names the topic and what to do, never the command it was for.
 */
class UndeliverableReceiptFailureTest {
    private val unavailable = TransportUnavailableException("Kafka is unavailable; retry later.")

    @Test
    fun `it should be recoverable, though its cause alone pauses the partition`() {
        val failure = UndeliverableReceiptException("wow.sales.receipts", "c-1", missing = true, unavailable)
        RuntimeFailures.DEFAULT.classify(failure, null).assert().isEqualTo(FailureClass.RECOVERABLE)
        RuntimeFailures.DEFAULT.classify(unavailable, null).assert().isEqualTo(FailureClass.SYSTEMIC)
    }

    @Test
    fun `its reason should name the topic and what to do, not the command`() {
        val failure = UndeliverableReceiptException("wow.sales.receipts", "c-1", missing = true, unavailable)
        RuntimeFailures.DEFAULT.reasonOf(failure).assert().isEqualTo(
            "${UndeliverableReceiptException::class.java.name}: receipts topic 'wow.sales.receipts' is missing while " +
                "the broker answers create it then retry; caused by ${TransportUnavailableException::class.java.name}",
        )
        val refused = UndeliverableReceiptException("wow.sales.receipts", "c-1", missing = false, unavailable)
        RuntimeFailures.DEFAULT.reasonOf(refused).assert().isEqualTo(
            "${UndeliverableReceiptException::class.java.name}: receipts topic 'wow.sales.receipts' does not take " +
                "writes of this node while the broker answers grant this node write on it or wait until its " +
                "partitions take writes again then retry; caused by ${TransportUnavailableException::class.java.name}",
        )
        val short = UndeliverableReceiptException(
            "wow.sales.receipts",
            "c-1",
            missing = false,
            unavailable,
            TooFewPartitions(partitions = 2, partition = 5),
        )
        RuntimeFailures.DEFAULT.classify(short, null).assert().isEqualTo(FailureClass.RECOVERABLE)
        RuntimeFailures.DEFAULT.reasonOf(short).assert().isEqualTo(
            "${UndeliverableReceiptException::class.java.name}: receipts topic 'wow.sales.receipts' has too few " +
                "partitions 2 while the receipt goes to partition 5 give it at least as many as the log of the " +
                "context that reads it then retry; caused by ${TransportUnavailableException::class.java.name}",
        )
        short.message.assert().contains("too few partitions, 2,", "partition 5")
    }

    @Test
    fun `a topic longer than a name should be left out of the reason, the rest kept`() {
        val topic = "wow." + "a".repeat(FailureDescription.MAX_NAME_LENGTH) + ".receipts"
        val failure = UndeliverableReceiptException(topic, "c-1", missing = true, unavailable)
        RuntimeFailures.DEFAULT.reasonOf(failure).assert()
            .contains("receipts topic is missing while the broker answers")
            .doesNotContain(topic)
    }
}
