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
import me.ahoo.wow.api.result.Hop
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
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #8089: a command record whose fields the types it is built into refuse is the sender's mistake, refused and settled
 * by the intake, never thrown to be retried and then parked with the aggregate's later commands behind it.
 */
class RefusedCommandWireTest {
    private val cart = cartModel()
    private val log = InMemoryEventLog()
    private val origin = Origin(SHOP_SERVICE, "node-0", "node-0:9090")
    private val signalled = CopyOnWriteArrayList<WaitSignal>()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log)),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        SignalSender { _, signal, _ -> signalled += signal },
        Origin(SHOP_SERVICE, "node-1", "node-1:9090"),
        WaitOptions(),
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
    private val wire: CommandWire = ClusterCodec.wire(
        "shop.cart.AddItems",
        command,
        ReplyTo("sales", "OrderSaga.onOrderPlaced", CART.ref(TENANT, "order-1"), 1),
    )
    private val wait = WaitContext("w-1", origin, listOf(Hop.committed(SHOP)), NOW + 1_000)

    @Test
    fun `a record with a blank command id is settled, answering nothing it could not key`(): Unit = runBlocking {
        intake.execute(wire.copyWith(id = ""), wait).assert().isEqualTo(HandledEntry.UNRECORDED)

        signalled.assert().isEmpty()
        topics.messages(sourceTopics.receiptsOf("sales")).assert().isEmpty()
        log.findByRequestId(command.ref, command.requestId).assert().isNull()
    }

    private companion object {
        const val NOW = 1_000_000L
    }
}
