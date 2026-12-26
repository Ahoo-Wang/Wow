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
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.committed
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #7303 on the command topic, executed by the intake directly: a command whose body gives a property its command type
 * does not have is refused as a port refuses it, `wow.command.malformed` with the property's violation, to its wait and
 * with its receipt; it is never committed without the property.
 */
class MalformedTopicCommandsTest {
    private val cart = cartModel()
    private val log = InMemoryEventLog()
    private val origin = Origin(SHOP_SERVICE, "node-0")
    private val signalled = CopyOnWriteArrayList<WaitSignal>()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log)),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        SignalSender { _, signal, _ -> signalled += signal },
        Origin(SHOP_SERVICE, "node-1"),
        WaitOptions(),
        clock = clockOf { NOW },
    )
    private val topics = InMemoryTopics(1)
    private val sourceTopics = SourceTopics(topics, "", topics, intake = true)
    private val intake = CommandIntake(
        SHOP,
        listOf(cart),
        coordinator,
        sourceTopics,
        admissionOf(),
        clock = clockOf { NOW },
    )
    private val command = Command("c-1", "r-1", CART.ref(TENANT, "alice"), AddItems(listOf("apple")))

    /** The command as a newer sender writes it: its body gives a property this node's command type does not have. */
    private val newer: CommandWire = ClusterCodec.wire(
        "shop.cart.AddItems",
        command,
        ReplyTo("sales", "OrderSaga.onOrderPlaced", CART.ref(TENANT, "order-1"), 1, partition = 0),
    ).let { it.copyWith(body = ClusterCodec.mapper.readTree("""{"items":["apple"],"giftNote":"for you"}""")) }

    private val violation = Violation.of("giftNote", "unknown-property", "Not a property of its type.")

    @Test
    fun `a body with a property its command lacks is refused to its wait and sender, committing nothing`(): Unit =
        runBlocking {
            intake.execute(newer, WaitContext("w-1", origin, listOf(Hop.committed(SHOP), Hop.snapshot()), NOW + 1_000))

            val result = signalled.single().result
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.hop.assert().isEqualTo(Hop.committed(SHOP))
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            result.error!!.message.assert().isEqualTo("The body is not a shop.cart.AddItems.")
            result.error!!.violations.assert().containsExactly(violation)
            result.function.name.assert().isEqualTo("AddItems")
            val receipt = CommandMessages.rejectedOf(
                EnvelopeCodec.decode(topics.messages(sourceTopics.receiptsOf("sales")).single().value),
            )
            receipt.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            receipt.error.violations.assert().containsExactly(violation)
            log.findByRequestId(command.ref, command.requestId).assert().isNull()
            // The same command without the property is the sender's to send again: it is executed.
            intake.execute(ClusterCodec.wire(cart, command), null)
            log.findByRequestId(command.ref, command.requestId).committed()!!.version.assert().isEqualTo(1)
        }

    @Test
    fun `a body with a value its command cannot take is refused the same way, not failed`(): Unit = runBlocking {
        // Read leniently, it threw: a technical failure, retried and then parked, rather than the sender's mistake.
        val wrong = newer.copyWith(body = ClusterCodec.mapper.readTree("""{"items":{"apple":1}}"""))
        intake.execute(wrong, WaitContext("w-1", origin, listOf(Hop.committed(SHOP)), NOW + 1_000))
        val error = signalled.single().result.error!!
        error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        error.violations.single().path.assert().isEqualTo("items")
        log.findByRequestId(command.ref, command.requestId).assert().isNull()
    }

    private companion object {
        const val NOW = 1_000_000L
    }
}
