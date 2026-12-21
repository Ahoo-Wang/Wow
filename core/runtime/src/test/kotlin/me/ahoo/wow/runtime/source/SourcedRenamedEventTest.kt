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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A handler of another context's event renamed with `@Alias` (#7567): the consumer holds the new contract, while the
 * topic still holds records under the former name, those published before the rename and those a node of the
 * producer's earlier code publishes until it is upgraded. Each reaches the handler as the renamed event, at the
 * contract's revision; at another revision it parks the aggregate, as a record under the current name does (#7604).
 */
class SourcedRenamedEventTest {
    /** The sales context's event, `Shipped` since it was renamed from `Dispatched`. */
    data class Shipped(val n: Int)

    private val topics = InMemoryTopics(2).also { it.create(TOPIC, 2) }
    private val channel = LoopbackClusterChannel()
    private val seen = CopyOnWriteArrayList<StateEvent<Any?>>()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private val shipping = ProcessorBinding.project<Any?>(
        "Shipping",
        "onShipped",
        null,
        aggregates = listOf("sales.order"),
        eventType = Shipped::class.java,
    ) { event, _ -> seen += event }

    /** The same handler as a saga's, which the sourced subscriptions run by another branch. */
    private val dispatching = ProcessorBinding.saga<Any?>(
        "Shipping",
        "onShipped",
        null,
        startFrom = StartFrom.BEGINNING,
        aggregates = listOf("sales.order"),
        eventType = Shipped::class.java,
    ) { event, _ ->
        seen += event
        emptyList()
    }

    private fun manifest(kind: SubscriptionKind): Manifest = accountsManifest(BANK).let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map {
                it.copyWith(
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "Shipping.onShipped",
                            kind = kind,
                            source = SubscriptionSource("sales", listOf("order"), nullableState = true),
                            function = FunctionManifest(
                                if (kind == SubscriptionKind.SAGA) FunctionKind.SAGA else FunctionKind.PROJECT,
                                BANK,
                                "Shipping",
                                "onShipped",
                            ),
                        ),
                    ),
                )
            },
        )
    }

    private fun node(
        handler: ProcessorBinding<*> = shipping,
        kind: SubscriptionKind = SubscriptionKind.PROJECTION,
    ): ServiceNode = ServiceNode(
        NODE_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(accountModel(BANK)),
        manifest(kind),
        InMemoryBackends(),
        channel,
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(BANK to listOf(handler))),
        contracts = ContractDirectory(manifest(kind), listOf(SALES)),
        topics = SourceTopics(topics, PREFIX),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private fun record(version: Int, name: String, revision: Int) = orderRecord("o-1", version, withState = false)
        .copyWith(events = listOf(StateEventPayload(name, revision, WowJson.mapper.readTree("""{"n":$version}"""))))

    @Test
    fun `a record under the former name should reach the handler of the renamed event, at the contract's revision`(): Unit =
        runBlocking { formerNamesReach(node()) }

    @Test
    fun `a record under the former name should reach a saga's handler of the renamed event too`(): Unit =
        runBlocking { formerNamesReach(node(dispatching, SubscriptionKind.SAGA)) }

    private suspend fun formerNamesReach(node: ServiceNode) {
        node.start()
        node.topicSubscriptions.getValue(TOPIC).awaitStarted()
        topics.publish(
            record(1, "sales.order.Dispatched", 2),
            record(2, "sales.order.Shipped", 2),
            // The former name at another revision than the contract's is what the current name there is (#7604): the
            // handler of Shipped cannot read it, so the aggregate parks, naming it.
            record(3, "sales.order.Dispatched", 1),
            topic = TOPIC,
        )
        // One aggregate's records are handled in order: once the third parks, the first two were handled.
        eventually { node.parked.get(SHIPPING, order("o-1")) != null }
        seen.map { it.version }.assert().containsExactly(1, 2)
        seen.map { it.events.single() }.assert().containsExactly(Shipped(1), Shipped(2))
        node.parked.get(SHIPPING, order("o-1"))!!.entry.let {
            it.fromVersion.assert().isEqualTo(3)
            it.reason.assert()
                .contains(
                    "'sales.order.Dispatched' is at revision 1 while the contract declares revision 2 whose class " +
                        "reads from revision 2 take a contract whose class carries an upgrade from it then retry or " +
                        "skip the entry or read it with a handler of the whole stream",
                )
        }
    }

    private companion object {
        const val BANK = "bank"
        val SHIPPING = SubscriptionId(BANK, "Shipping.onShipped")
        const val PREFIX = "test."
        const val TOPIC = PREFIX + ORDER_TOPIC

        /** The sales service's new contract: its order's `Shipped`, formerly `Dispatched`, at revision 2. */
        val SALES = ManifestFragment(
            "sales-api.jar!/META-INF/wow/contract.json",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "sales",
                        aggregates = listOf(
                            AggregateManifest(
                                "order",
                                state = StateManifest(Manifest.schemaRef("sales.order")),
                                events = listOf(
                                    EventManifest(
                                        name = "Shipped",
                                        aliases = listOf("Dispatched"),
                                        revision = 2,
                                        schema = Manifest.schemaRef("sales.order.Shipped"),
                                    ),
                                ),
                            ),
                        ),
                        published = listOf(PublishedManifest("order", ORDER_TOPIC, includeState = false)),
                    ),
                ),
                defs = mapOf(
                    "sales.order" to mapOf("type" to "object", CLASS_KEYWORD to "sales.Order"),
                    "sales.order.Shipped" to mapOf("type" to "object", CLASS_KEYWORD to Shipped::class.java.name),
                ),
            ),
        )
    }
}
