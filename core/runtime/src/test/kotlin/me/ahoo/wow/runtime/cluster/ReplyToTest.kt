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

package me.ahoo.wow.runtime.cluster

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import tools.jackson.databind.node.ObjectNode

/** #8133, D521 ①: a reply that cannot name its execution does not exist, refused where it is read. */
class ReplyToTest {
    private val order = AggregateType("sales", "order").ref("t", "o-1")
    private val replyTo = ReplyTo("sales", "OrderSaga.onOrderPlaced", order, 1, partition = 3)

    @Test
    fun `a reply its execution refuses is refused where it is built, by the execution's own rules`() {
        listOf("sales.x", "sales:x", "sales%x").forEach { context ->
            assertThrownBy<IllegalArgumentException> { replyTo.copyWith(context = context) }
                .hasMessage("An execution names its context, which holds no '.', ':' or '%': $context")
        }
        listOf(0, -1).forEach { version ->
            assertThrownBy<IllegalArgumentException> { replyTo.copyWith(version = version) }
                .hasMessage("A committed version starts at 1.")
        }
        // Its own rules come first, with their own words.
        assertThrownBy<IllegalArgumentException> { replyTo.copyWith(context = " ") }
            .hasMessage("A reply names its context.")
        assertThrownBy<IllegalArgumentException> { replyTo.copyWith(subscription = "") }
            .hasMessage("A reply names its subscription.")
        assertThrownBy<IllegalArgumentException> { replyTo.copyWith(partition = -1) }
            .hasMessage("A reply's partition is never negative: -1.")
    }

    @Test
    fun `its JSON is the same bytes, the execution neither written nor read by equals`() {
        val json = ClusterCodec.mapper.writeValueAsString(replyTo.copyWith(committed = true))
        json.assert().isEqualTo(
            """{"context":"sales","subscription":"OrderSaga.onOrderPlaced","ref":{"type":{"context":"sales",""" +
                """"name":"order"},"tenantId":"t","id":"o-1"},"version":1,"partition":3,"committed":true}""",
        )
        ClusterCodec.mapper.readValue(json, ReplyTo::class.java).assert().isEqualTo(replyTo.copyWith(committed = true))
        replyTo.executionId().assert().isEqualTo(ExecutionId.of("sales", "OrderSaga.onOrderPlaced", order, 1))
        val same = ReplyTo("sales", "OrderSaga.onOrderPlaced", order, 1, partition = 3)
        replyTo.assert().isEqualTo(same)
        replyTo.hashCode().assert().isEqualTo(same.hashCode())
        replyTo.copyWith(partition = 0).assert().isNotEqualTo(replyTo)
    }

    private val wire = CommandWire(
        type = "stock.item.Reserve",
        id = "c-1",
        requestId = "r-1",
        ref = AggregateType("stock", "item").ref("t", "i-1"),
        body = ClusterCodec.mapper.readTree("""{"quantity": 1}"""),
        replyTo = replyTo,
    )

    /** Decodes the forward of [wire] with its reply edited by [edit]. */
    private fun forwarded(edit: ObjectNode.() -> Unit): ForwardCommand {
        val forward = ClusterCodec.mapper.readTree(ClusterCodec.encode(ForwardCommand(command = wire, deadline = 1L)))
        ((forward["command"] as ObjectNode)["replyTo"] as ObjectNode).edit()
        return ClusterCodec.decodeCommand(ClusterCodec.mapper.writeValueAsBytes(forward))
    }

    /** Decodes the command record of [wire] with its reply edited by [edit], as the topic's intake does. */
    private fun recorded(edit: ObjectNode.() -> Unit): CommandWire {
        val record = ClusterCodec.mapper.readTree(CommandMessages.command(wire, 1).value)
        ((record["payload"] as ObjectNode)["replyTo"] as ObjectNode).edit()
        return CommandMessages.commandOf(EnvelopeCodec.decode(ClusterCodec.mapper.writeValueAsBytes(record)))
    }

    /** The decode of a forward and of a command record throw what their readers classify as malformed. */
    @Test
    fun `a forward or a command record whose reply names no execution does not decode`() {
        assertThrownBy<JacksonException> { forwarded { put("version", 0) } }
        assertThrownBy<JacksonException> { recorded { put("context", "sales.x") } }
    }

    /** Only the sender knows its log's partition count: a reply without a partition is refused, never read as 0. */
    @Test
    fun `a forward or a command record whose reply names no partition, or a negative one, does not decode`() {
        // The control: unedited, both read the partition the reply names.
        forwarded { }.command.replyTo!!.partition.assert().isEqualTo(3)
        recorded { }.replyTo!!.partition.assert().isEqualTo(3)
        listOf<ObjectNode.() -> Unit>(
            { remove("partition") },
            { putNull("partition") },
            { put("partition", -1) },
        ).forEach { edit ->
            assertThrownBy<JacksonException> { forwarded(edit) }
            assertThrownBy<JacksonException> { recorded(edit) }
        }
    }
}
