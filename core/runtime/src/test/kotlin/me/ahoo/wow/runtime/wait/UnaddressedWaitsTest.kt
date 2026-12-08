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

package me.ahoo.wow.runtime.wait

import ch.qos.logback.classic.Level
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardEndpoint
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.source.ORDER_TOPIC
import me.ahoo.wow.runtime.source.TopicEntries
import me.ahoo.wow.runtime.source.orderRecord
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * A wait read from a record or a forward whose origin names no host and port (#7788): the record is read and handled,
 * its wait left out with one WARN naming the origin's node and service, never the address; nothing is ever signalled
 * there. A wait is transport metadata, not a fact: unlike a wait that names no node, it does not make the record one
 * this version cannot read, so a command runs and a projection does not stall on it. A node of the release before took
 * an address with a path after its port (`10.0.0.5:9191/`), and its records are handled.
 */
class UnaddressedWaitsTest {
    private val topics = InMemoryTopics(1)
    private val logged = LoggedEvents.of<OriginAddresses>()
    private val trace = mapOf("traceparent" to "00-1-2-01")

    @AfterEach
    fun close() {
        logged.close()
    }

    private fun waitOf(address: String, vararg hops: Hop = arrayOf(Hop.committed(STOCK))) =
        WaitContext(
            "w-1",
            Origin(SALES_SERVICE, "sales-1", address),
            hops.toList(),
            System.currentTimeMillis() + 60_000
        )

    /** The one WARN of a wait left out: its wait, node and service, never [address]. */
    private fun assertWarnedOnce(address: String) {
        val warnings = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
        warnings.assert().hasSize(1)
        warnings.single().assert().contains("wait w-1", "node sales-1", "service $SALES_SERVICE")
            .doesNotContain(address)
    }

    private fun SourcedEntry.assertLeftOut(address: String) {
        transport!!.wait.assert().isNull()
        transport!!.trace.assert().isEqualTo(trace)
        assertWarnedOnce(address)
    }

    @ParameterizedTest
    @ValueSource(strings = [ISSUE, ROLLOUT, USER_INFO, "my_host:9090"])
    fun `a command of the command topic should be read and handled without its wait`(address: String): Unit =
        runBlocking {
            topics.create(COMMANDS, 1)
            topics.send(COMMANDS, CommandMessages.command(wire("c-1"), 0, waitOf(address), trace))

            val entry = MessageEntries.commands(COMMANDS, topics, 1).tail(0, null).first()

            // Handled as the command it is, never parked as a record this version cannot read.
            (entry.message as CommandWire).id.assert().isEqualTo("c-1")
            entry.assertLeftOut(address)
        }

    @Test
    fun `a command whose origin names a host and a port should keep its wait, with no WARN`(): Unit = runBlocking {
        topics.create(COMMANDS, 1)
        val wait = waitOf("sales-1.internal:9090")
        topics.send(COMMANDS, CommandMessages.command(wire("c-1"), 0, wait, trace))

        MessageEntries.commands(COMMANDS, topics, 1).tail(0, null).first().transport!!.wait.assert().isEqualTo(wait)
        logged.events.assert().isEmpty()
    }

    @Test
    fun `a receipt of the receipts topic should be read and handled without its wait`(): Unit = runBlocking {
        topics.create(RECEIPTS, 1)
        val execution = ExecutionId(SALES, "OrderSaga.onOrderPlaced", AggregateType(SALES, "order").ref("t", "o-1"), 3)
        val rejected = CommandReceipt.Rejected<Any>(
            "c-2",
            "stock.item.Reserve",
            ITEM,
            ErrorInfo("e", "m"),
            Causation("a", "b"),
            execution,
        )
        topics.send(RECEIPTS, CommandMessages.receipt(rejected, trace, waitOf(ISSUE, Hop.handled("sales.saga", SALES))))

        val entry = MessageEntries.receipts(RECEIPTS, topics, 1).tail(0, null).first()

        entry.message.assert().isEqualTo(rejected)
        entry.assertLeftOut(ISSUE)
    }

    @ParameterizedTest
    @ValueSource(strings = [ISSUE, ROLLOUT])
    fun `a record of a published stream should be read and handled without its wait`(address: String): Unit =
        runBlocking {
            topics.create(ORDER_TOPIC, 1)
            val wait = waitOf(address, Hop.handled("stock.board", STOCK))
            val record = orderRecord("o-1", 1).copyWith(transport = Transport(wait = wait, trace = trace))
            topics.send(ORDER_TOPIC, EnvelopeCodec.placed(record, 1))

            val entry = TopicEntries(ORDER_TOPIC, topics, 1).tail(0, null).take(1).toList().single()

            entry.published!!.version.assert().isEqualTo(1)
            entry.stream.version.assert().isEqualTo(1)
            entry.assertLeftOut(address)
        }

    @ParameterizedTest
    @ValueSource(strings = [ISSUE, ROLLOUT])
    fun `a forwarded command should run without its wait, which its log entry then does not carry`(address: String):
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val signalled = mutableListOf<Origin>()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender { to, _, _ -> signalled += to },
            Origin(SHOP_SERVICE, "shop-1", "shop-1.internal:9090"),
            WaitOptions(),
        )
        val cart = cartModel()
        val command = Command("c-1", "r-1", CART.ref(TENANT, "alice"), AddItems(listOf("apple")))
        val wait = WaitContext(
            "w-1",
            Origin(SALES_SERVICE, "sales-1", address),
            listOf(Hop.committed(SHOP), Hop.handled("shop.projector", SHOP)),
            System.currentTimeMillis() + 60_000,
        )
        val forward = ForwardCommand(
            command = ClusterCodec.wire(cart, command),
            transport = Transport(wait = wait, trace = trace),
            deadline = System.currentTimeMillis() + 60_000,
        )

        val reply = ForwardEndpoint(coordinator, listOf(cart), emptyList()).forward(forward)

        reply.result!!.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        log.tail(0, null).first().decodedTransport?.wait.assert().isNull()
        signalled.assert().isEmpty()
        assertWarnedOnce(address)
        coordinator.close()
    }

    @Test
    fun `a transport without a wait, or with one that names an address, should be kept as it is`() {
        OriginAddresses.addressed(null) { "nowhere" }.assert().isNull()
        val plain = Transport(trace = trace)
        OriginAddresses.addressed(plain) { "nowhere" }.assert().isSameAs(plain)
        val addressed = Transport(wait = waitOf("[fd00::7]:9090"), trace = trace)
        OriginAddresses.addressed(addressed) { "nowhere" }.assert().isSameAs(addressed)
        logged.events.assert().isEmpty()
    }

    private fun wire(id: String): CommandWire = ClusterCodec.wire(
        "stock.item.Reserve",
        Command(id, id, ITEM, Reserve(1))
    )

    data class Reserve(val quantity: Int)

    private companion object {
        const val COMMANDS = "wow.stock.commands"
        const val RECEIPTS = "wow.sales.receipts"
        const val SALES = "sales"
        const val STOCK = "stock"
        const val SALES_SERVICE = "sales-service"

        /** The issue's address: a path and a query after the port. */
        const val ISSUE = "10.0.0.9:6379/x?"

        /** What a node of the release before took and wrote: its address with a trailing `/`. */
        const val ROLLOUT = "10.0.0.5:9191/"

        /** User info before the host, which the WARN never repeats. */
        const val USER_INFO = "user:secret@10.0.0.5:9191"

        val ITEM = AggregateType(STOCK, "item").ref("t", "i-1")
    }
}
