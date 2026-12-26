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
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/** Every sender of a command names its partition, by the lane its key names and the partitions of its topic. */
class CommandPlacementTest {
    private val topics = InMemoryTopics(1)

    @Test
    fun `a topic whose partitions are no log's should be refused with its cause, and asked again by the next send`():
        Unit = runBlocking {
        topics.create(COMMANDS, 3)
        val sender = CommandSender(ContractDirectory(stockManifest()), SourceTopics(topics, PREFIX, topics))
        val command = Command("c-1", "r-1", ITEM.ref(TENANT, "i-1"), Reserve(1))
        assertThrows<IllegalStateException> { runBlocking { sender.send(command) } }.message.assert()
            .contains("Topic $COMMANDS has 3 partitions, which no log has")
            .contains("probably created by the broker's topic auto-creation (num.partitions)")
        topics.messages(COMMANDS).assert().isEmpty()

        topics.grow(COMMANDS, PARTITIONS)
        sender.send(command)
        topics.messages(COMMANDS).assert().hasSize(1)
        topics.offsets(COMMANDS, Partitioner.partitionOf(command.ref, PARTITIONS)).end.assert().isEqualTo(1L)
    }

    @Test
    fun `a routed command's key and partition should be one lane's, whether or not it names its aggregate`(): Unit =
        runBlocking {
            val sent = CopyOnWriteArrayList<TopicMessage>()
            val producer = object : TopicProducer {
                override suspend fun send(topic: String, messages: List<TopicMessage>) {
                    sent += messages
                }
            }
            val router = TopicRouter(setOf(ITEM), COMMANDS, PARTITIONS, producer)
            val model = StockItems().model
            repeat(REQUESTS) {
                router.send(model, Command("c-n-$it", "r-n-$it", ITEM.ref(TENANT, "i-$it"), Reserve(1)), null)
                router.send(model, Command("c-u-$it", "r-u-$it", ITEM.unassigned(TENANT), Reserve(1)), null)
            }
            sent.size.assert().isEqualTo(2 * REQUESTS)
            sent.forEach { message ->
                val lane = CommandMessages.laneOf(CommandMessages.commandOf(EnvelopeCodec.decode(message.value)))
                message.key.assert().isEqualTo(lane.toString())
                message.partition.assert().isEqualTo(Partitioner.partitionOf(lane, PARTITIONS))
            }
            // The commands without an id spread by their requests, rather than meet in the partition of `(none)`.
            sent.filter { "r-u-" in it.key }
                .map { it.partition }.toSet().size.assert().isGreaterThan(1)
        }

    private companion object {
        const val PARTITIONS = 4
        const val REQUESTS = 16
        const val COMMANDS = PREFIX + "wow.stock.commands"
    }
}
