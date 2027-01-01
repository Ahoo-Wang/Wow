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

import com.fasterxml.jackson.annotation.JsonProperty
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.CartState
import me.ahoo.wow.runtime.binding.ItemsAdded
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Release N+1's `AddItems`: a note release N's [AddItems] does not have, unset unless a sender gives it. */
data class NotedItems(val items: List<String>, val giftNote: String? = null)

/** Release N+1's `AddItems` with a computed getter release N's [AddItems] does not have. */
data class CountedItems(val items: List<String>) {
    val count: Int get() = items.size
}

/** Release N+1's `AddItems` with a defaulted property release N's [AddItems] does not have. */
data class PrioritisedItems(val items: List<String>, val priority: Int = 0)

/** An `AddItems` of one release with a write-only property (#7574). */
data class PinnedItems(
    val items: List<String>,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = "none",
)

/** An `AddItems` of one release with a write-only property that has no default (#7574). */
data class RequiredPinItems(
    val items: List<String>,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String,
)

/**
 * #7534 on the command topic during a rollout: another context's saga, or a timer of another context, sends `AddItems`
 * built as release N+1's object to the shop, whose intake runs release N. A property nobody gave is not on the wire as a
 * value: an unset nullable one is `null`, which the intake reads as absent, and a computed getter is not written. A
 * value a sender gave is still refused, never committed without it; a default is a value its class gives, refused as
 * well. Within one release a write-only property reaches the intake through the topic (#7574); a schedule refuses one.
 */
class NewerSenderTopicTest {
    private val log = InMemoryEventLog()
    private val origin = Origin("sales-service", "sales-1")
    private val signalled = CopyOnWriteArrayList<WaitSignal>()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log)),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        SignalSender { _, signal, _ -> signalled += signal },
        Origin(SHOP_SERVICE, "shop-1"),
        WaitOptions(),
    )
    private val topics = InMemoryTopics(1).also { it.create(COMMANDS, 1) }
    private val sourceTopics = SourceTopics(topics, "", topics, intake = true)
    private val received = CopyOnWriteArrayList<Any>()

    /** The shop's cart of release N, or of whichever release decides [C] as `AddItems`. */
    private inline fun <reified C : Any> cart(): AggregateModel<CartState> = aggregate(SHOP, "cart") {
        initial { CartState() }
        decide<C>(Creation.ALLOWED, name = "$SHOP.cart.AddItems") { _, body ->
            received += body
            Decision.events(ItemsAdded(listOf("apple")))
        }
        evolve<ItemsAdded> { items = items + it.items }
    }

    private fun intakeOf(model: AggregateModel<*>): CommandIntake =
        CommandIntake(SHOP, listOf(model), coordinator, sourceTopics, admissionOf())

    /** The sender's contract: the shop's `AddItems` is its class [command]. */
    private fun senderOf(command: Class<*>): CommandSender = CommandSender(
        ContractDirectory(
            Manifest(
                service = ServiceInfo(SHOP_SERVICE),
                contexts = listOf(
                    ContextManifest(
                        SHOP,
                        aggregates = listOf(
                            AggregateManifest(
                                "cart",
                                state = StateManifest(Manifest.schemaRef("$SHOP.cart")),
                                commands = listOf(
                                    CommandManifest(
                                        "AddItems",
                                        schema = Manifest.schemaRef("$SHOP.cart.AddItems"),
                                        creation = Creation.ALLOWED,
                                    ),
                                ),
                                events = listOf(
                                    EventManifest(
                                        "ItemsAdded",
                                        schema = Manifest.schemaRef("$SHOP.cart.ItemsAdded"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
                defs = mapOf(
                    "$SHOP.cart" to mapOf("type" to "object", CLASS_KEYWORD to CartState::class.java.name),
                    "$SHOP.cart.AddItems" to mapOf("type" to "object", CLASS_KEYWORD to command.name),
                    "$SHOP.cart.ItemsAdded" to mapOf("type" to "object", CLASS_KEYWORD to ItemsAdded::class.java.name),
                ),
            ),
        ),
        sourceTopics,
    )

    private val target = CART.ref(TENANT, "alice")

    /** Sends [body] as a saga sends a command to another context, and runs what the topic holds on [intake]. */
    private suspend fun sendAndRun(body: Any, intake: CommandIntake) {
        senderOf(body.javaClass).send(Command("c-1", "r-1", target, body))
        runTopic(intake)
    }

    /** Fires a timer of another context whose stored body is [body] as its schedule wrote it, and runs the topic. */
    private suspend fun fireAndRun(body: Any, intake: CommandIntake) {
        val sender = senderOf(body.javaClass)
        val firer = ContextTimerFirer(emptyList(), coordinator, admissionOf(), sender)
        firer.fire(
            Timer(
                id = "t-1",
                owner = AggregateType("sales", "order").ref(TENANT, "o-1"),
                key = "add",
                version = 1,
                partition = 0,
                rule = ScheduleRule.At(0),
                dueAt = 0,
                target = target,
                commandType = "shop.cart.AddItems",
                body = WowJson.mapper.writeValueAsString(
                    EventCodec().commandBody(target.type, "shop.cart.AddItems", body) { _, _ -> null }
                ),
                sourceRequestId = "req-t-1",
                sourceAppendId = "append-1",
            ),
        )
        runTopic(intake)
    }

    private suspend fun runTopic(intake: CommandIntake) {
        // The message this test sent last: the topic has one partition, in the order it was written.
        val message = topics.messages(COMMANDS).last()
        val wire = CommandMessages.commandOf(EnvelopeCodec.decode(message.value))
        intake.execute(wire, WaitContext("w-1", origin, listOf(Hop.committed(SHOP)), Long.MAX_VALUE))
    }

    private fun assertRefused(property: String) {
        val result = signalled.single().result
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        result.error!!.violations.assert()
            .containsExactly(Violation.of(property, "unknown-property", "Not a property of its type."))
        received.assert().isEmpty()
    }

    @Test
    fun `a saga's command with a property the intake's release lacks, left unset, commits there`(): Unit =
        runBlocking {
            sendAndRun(NotedItems(listOf("apple")), intakeOf(cart<AddItems>()))

            received.assert().containsExactly(AddItems(listOf("apple")))
        }

    @Test
    fun `the property given a value is refused by the intake, never committed without it`(): Unit = runBlocking {
        sendAndRun(NotedItems(listOf("apple"), "for you"), intakeOf(cart<AddItems>()))

        assertRefused("giftNote")
    }

    @Test
    fun `a computed getter the intake's release lacks is not written, and the command commits there`(): Unit =
        runBlocking {
            sendAndRun(CountedItems(listOf("apple")), intakeOf(cart<AddItems>()))

            received.assert().containsExactly(AddItems(listOf("apple")))
        }

    @Test
    fun `a defaulted property the intake's release lacks is a value its class gives, still refused`(): Unit =
        runBlocking {
            sendAndRun(PrioritisedItems(listOf("apple")), intakeOf(cart<AddItems>()))

            assertRefused("priority")
        }

    @Test
    fun `a timer's stored command with the property left unset commits at the intake of release N`(): Unit =
        runBlocking {
            fireAndRun(NotedItems(listOf("apple")), intakeOf(cart<AddItems>()))

            received.assert().containsExactly(AddItems(listOf("apple")))
        }

    @Test
    fun `a timer to another context whose command has a computed getter commits at an intake of release N`(): Unit =
        runBlocking {
            fireAndRun(CountedItems(listOf("apple")), intakeOf(cart<AddItems>()))

            received.assert().containsExactly(AddItems(listOf("apple")))
        }

    @Test
    fun `a write-only property reaches the intake of the same release through the topic`(): Unit = runBlocking {
        sendAndRun(PinnedItems(listOf("apple"), "1234"), intakeOf(cart<PinnedItems>()))

        received.assert().containsExactly(PinnedItems(listOf("apple"), "1234"))
    }

    @Test
    fun `a write-only property with no default reaches the intake of the same release through the topic`(): Unit =
        runBlocking {
            sendAndRun(RequiredPinItems(listOf("apple"), "1234"), intakeOf(cart<RequiredPinItems>()))

            received.assert().containsExactly(RequiredPinItems(listOf("apple"), "1234"))
        }

    private companion object {
        const val COMMANDS = "wow.shop.commands"
    }
}
