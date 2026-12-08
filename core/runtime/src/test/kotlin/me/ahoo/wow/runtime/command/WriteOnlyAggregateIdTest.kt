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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.AggregateId
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

/** A recount of the stock item its write-only `@AggregateId` names, which Wow's JSON does not write (#7657). */
data class RecountItem(
    @AggregateId
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val item: String,
    val quantity: Int,
)

/** The first count of a stock item, which creates it: its write-only id, null while it has none. */
data class FirstCountItem(
    @AggregateId
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val item: String?,
    val quantity: Int,
)

/**
 * A command whose `@AggregateId` is write-only reaches the aggregate it names wherever a node reads the id from the
 * command object by its contract's property: the port relay of a peer's command and a saga's command to another
 * context that leaves its ref out, a creation among them. The id is read from the body as a node writes it
 * ([me.ahoo.wow.spi.json.CommandBodyJson]), which carries a write-only value that Wow's JSON leaves out. A decide
 * function's schedule of such a command is refused by the schedule's own rule: a stored command never holds a
 * write-only value.
 */
class WriteOnlyAggregateIdTest {
    private val topics = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val clerk = Caller(TENANT, Scope("clerk"), subject = "clerk")

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    /** The stock's contract as the sales service has it: its items take a recount and a first count. */
    private fun stockContract(): Manifest = stockManifest().let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            commands = aggregate.commands + listOf(
                                CommandManifest(
                                    "RecountItem",
                                    schema = Manifest.schemaRef("$STOCK.item.RecountItem"),
                                    idProperty = "item",
                                ),
                                CommandManifest(
                                    "FirstCountItem",
                                    schema = Manifest.schemaRef("$STOCK.item.FirstCountItem"),
                                    creation = Creation.ALLOWED,
                                    idProperty = "item",
                                ),
                            ),
                        )
                    },
                )
            },
            defs = manifest.defs + mapOf(
                "$STOCK.item.RecountItem" to mapOf("type" to "object", CLASS_KEYWORD to RecountItem::class.java.name),
                "$STOCK.item.FirstCountItem" to mapOf("type" to "object", CLASS_KEYWORD to FirstCountItem::class.java.name),
            ),
        )
    }

    private suspend fun salesNode(
        model: AggregateModel<*> = orderModel(),
        subscriptions: SubscriptionFactory = SubscriptionFactory.NONE,
    ): ServiceNode = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(model),
        salesManifest(),
        TimedBackends(PARTITIONS),
        channel,
        options = fastNodeOptions(),
        subscriptions = subscriptions,
        contracts = ContractDirectory(salesManifest(), listOf(peer(stockContract()))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    /** The refs of the commands the stock's command topic holds, in the order they were sent. */
    private fun sentRefs(): List<AggregateRef> = topics.messages(COMMANDS)
        .map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)).ref }

    @Test
    fun `the port relay of a peer's command reads its write-only id, and refuses a request that names another`(): Unit =
        runBlocking {
            val sales = salesNode()
            fun recount(item: String? = null) = ServerCommandRequest.of(
                STOCK,
                "item",
                "RecountItem",
                CommandBody.of("""{"item":"w-1-s-1","quantity":2}"""),
                caller = clerk,
                aggregateId = item,
                wait = WaitPlan.ACCEPTED,
            )

            val accepted = sales.gateway.execute(recount())

            accepted.status.assert().describedAs("${accepted.error}").isEqualTo(CommandResult.Status.SUCCEEDED)
            accepted.ref.assert().isEqualTo(ITEM.ref(TENANT, "w-1-s-1"))
            sentRefs().assert().containsExactly(ITEM.ref(TENANT, "w-1-s-1"))
            val refused = sales.gateway.execute(recount(item = "i-8"))
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            refused.error!!.message.assert()
                .isEqualTo("The request names the aggregate i-8, but the body of stock.item.RecountItem names w-1-s-1.")
        }

    @Test
    fun `a saga's command to another context that leaves its ref out goes to its write-only id, a creation too`(): Unit =
        runBlocking {
            val saga = ProcessorBinding.saga(
                "StockSaga",
                "onOrderPlaced",
                OrderState::class.java,
                derives = listOf(RecountItem::class.java, FirstCountItem::class.java),
            ) { event, _ ->
                if (event.events.any { it is OrderPlaced }) {
                    listOf(
                        RecountItem("w-1-s-1", 2).toCommandRequest(),
                        FirstCountItem("w-1-s-2", 1).toCommandRequest(),
                    )
                } else {
                    emptyList()
                }
            }
            val sales = salesNode(subscriptions = SubscriptionBindings(mapOf(SALES to listOf(saga))))
            val context = sales.context(SALES)

            context.coordinator.execute(
                context.models.first(),
                Command("o-1", "o-1", ORDER.ref(TENANT, "o-1"), PlaceOrder(2)),
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            eventually { topics.messages(COMMANDS).size == 2 }
            sentRefs().toSet().assert().containsExactlyInAnyOrder(
                ITEM.ref(TENANT, "w-1-s-1"),
                ITEM.ref(TENANT, "w-1-s-2"),
            )
        }

    @Test
    fun `a decide function's schedule of a peer's command with a write-only id is refused by the schedule's rule`(): Unit =
        runBlocking {
            // The order schedules a recount of the item named as the order is: its body names w-1-s-1, write-only.
            val model = aggregate<OrderState>(SALES, "order") {
                initial { OrderState() }
                decide<PlaceOrder>(Creation.REQUIRED) { _, body ->
                    schedule(
                        "recount",
                        ScheduleRule.after(1.hours),
                        RecountItem(command.ref.id, body.quantity),
                        ITEM.ref(command.ref.tenantId, command.ref.id),
                    )
                    Decision.events(OrderPlaced(body.quantity))
                }
                decide<CancelOrder> { _, _ -> Decision.events(OrderCancelled()) }
                decide<ConfirmOrder> { _, _ -> Decision.events(OrderConfirmed()) }
                evolve<OrderPlaced> { quantity = it.quantity }
                evolve<OrderCancelled> { cancelled = true }
                evolve<OrderConfirmed> { }
            }
            val context = salesNode(model).context(SALES)

            val failed = context.coordinator.execute(
                model,
                Command("w-1-s-1", "w-1-s-1", ORDER.ref(TENANT, "w-1-s-1"), PlaceOrder(2)),
            )

            // The decide function's mistake (Misuse), which the result does not spell out: nothing is committed.
            failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            failed.error!!.message.assert().contains("committed nothing")
            context.backends.log.read(ORDER.ref(TENANT, "w-1-s-1")).toList().assert().isEmpty()
        }

    private companion object {
        const val PARTITIONS = 2
        const val COMMANDS = PREFIX + "wow.stock.commands"
    }
}
