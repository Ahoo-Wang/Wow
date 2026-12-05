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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * #8127 (D518): a record on a context's command or receipts topic that decodes but cannot be built into an entry is an
 * undecodable record, as one that does not decode is: parked by its key, passed over without one. It never throws out
 * of the topic's read, which would stall every aggregate of its partition.
 */
class UnbuildableTopicRecordsTest : CommandIntakeFixtures() {
    @Test
    fun `a command record with a blank type should leave its partition's other aggregates running`(): Unit =
        runBlocking {
            stockNode().also { it.start() }
            val ref = ITEM.ref(TENANT, "i-blank")
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            topics.send(COMMANDS, blankTyped(ref, partition))
            val other = reserve("c-other", 1, item = itemIn(partition, except = ref))
            eventually { other.id in stock.decided }
        }

    /** A `stock.item.Reserve` record of [ref], keyed by it, whose command's `type` a producer wrote blank. */
    private fun blankTyped(ref: AggregateRef, partition: Int, key: String = ref.toString()): TopicMessage {
        val command = Command("c-${ref.id}", "r-c-${ref.id}", ref, Reserve(1))
        val replyTo = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-${ref.id}"), 1)
        val message = CommandMessages.command(ClusterCodec.wire("stock.item.Reserve", command, replyTo), partition)
        val tree = ClusterCodec.mapper.readTree(message.value) as ObjectNode
        (tree["payload"] as ObjectNode).put("type", "")
        return TopicMessage.of(key, ClusterCodec.mapper.writeValueAsBytes(tree), message.headers, partition)
    }

    /** An item of another id than [except] whose commands are in [partition]. */
    private fun itemIn(partition: Int, except: AggregateRef): String = generateSequence(0) { it + 1 }
        .map { "i-$it" }
        .first { it != except.id && Partitioner.partitionOf(ITEM.ref(TENANT, it), PARTITIONS) == partition }
}
