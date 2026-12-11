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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.result.FunctionKind
import org.junit.jupiter.api.Test

/** Shared ordered saga subscriptions in the Manifest: serialization, references, peer contracts, peer sources, merge. */
class SharedSubscriptionManifestTest {
    private fun sharedSubscription(
        handlers: List<SubscriptionHandlerManifest> = listOf(
            SubscriptionHandlerManifest(
                name = "OrderSaga.onCreated",
                events = listOf("OrderCreated"),
                derives = listOf(Manifest.schemaRef("sample.ReserveStock")),
                schedules = listOf(Manifest.schemaRef("sample.CancelOrder")),
                calls = listOf(Manifest.schemaRef("sample.CheckLimit")),
            ),
            SubscriptionHandlerManifest(
                name = "OrderSaga.onCancelled",
                events = listOf("OrderCancelled"),
                derives = listOf(Manifest.schemaRef("sample.ReleaseStock")),
            ),
        ),
        eventSchemas: List<String> = emptyList(),
    ): SubscriptionManifest = SubscriptionManifest(
        name = "OrderSaga.stock",
        kind = SubscriptionKind.SAGA,
        source = SubscriptionSource(
            context = if (eventSchemas.isEmpty()) "shop" else null,
            aggregates = if (eventSchemas.isEmpty()) listOf("order") else emptyList(),
            events = listOf("OrderCancelled", "OrderCreated"),
            eventSchemas = eventSchemas,
        ),
        function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "stock"),
        derives = listOf(Manifest.schemaRef("sample.ReleaseStock"), Manifest.schemaRef("sample.ReserveStock")),
        start = SubscriptionStart.END,
        schedules = listOf(Manifest.schemaRef("sample.CancelOrder")),
        calls = listOf(Manifest.schemaRef("sample.CheckLimit")),
        handlers = handlers,
    )

    @Test
    fun `ManifestTree should round-trip shared subscription handlers without requires marker`() {
        val subscription = sharedSubscription()
        val manifest = Manifest(
            contexts = listOf(ContextManifest("shop", subscriptions = listOf(subscription))),
            defs = mapOf(
                "sample.ReserveStock" to mapOf("type" to "object", "x-wow-class" to "sample.ReserveStock"),
                "sample.ReleaseStock" to mapOf("type" to "object", "x-wow-class" to "sample.ReleaseStock"),
                "sample.CancelOrder" to mapOf("type" to "object", "x-wow-class" to "sample.CancelOrder"),
                "sample.CheckLimit" to mapOf("type" to "object", "x-wow-class" to "sample.CheckLimit"),
            ),
        )
        val tree = ManifestTree.write(manifest)
        tree.containsKey("requires").assert().isFalse()
        val read = ManifestTree.read(tree, ManifestTree.REFUSE)
        read.contexts.single().subscriptions.single().assert().isEqualTo(subscription)
        read.requires.assert().isEmpty()

        // Single-handler subscription omits handlers in JSON and reads back emptyList().
        val standalone = subscription.copyWith(name = "OrderSaga.solo", handlers = emptyList())
        val standaloneTree = ManifestTree.write(
            Manifest(contexts = listOf(ContextManifest("shop", subscriptions = listOf(standalone)))),
        )

        @Suppress("UNCHECKED_CAST")
        val subJson = ((standaloneTree["contexts"] as List<Map<String, Any?>>).single()["subscriptions"] as List<Map<String, Any?>>).single()
        subJson.containsKey("handlers").assert().isFalse()
        ManifestTree.read(standaloneTree, ManifestTree.REFUSE).contexts.single().subscriptions.single().handlers
            .assert().isEmpty()
    }

    @Test
    fun `SubscriptionHandlerManifest value semantics and copyWith should work`() {
        val handler = SubscriptionHandlerManifest(
            name = "OrderSaga.onCreated",
            events = listOf("OrderCreated"),
            derives = listOf("inv.stock.Reserve"),
            schedules = listOf("shop.order.Expire"),
            calls = listOf("risk.check.Check"),
        )
        handler.copyWith().assert().isEqualTo(handler)
        handler.copyWith().hashCode().assert().isEqualTo(handler.hashCode())
        handler.toString().assert().contains("OrderSaga.onCreated")
        handler.copyWith(events = listOf("Other")).assert().isNotEqualTo(handler)
    }

    private fun peerCommandsManifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "inventory",
                aggregates = listOf(
                    AggregateManifest(
                        name = "stock",
                        state = StateManifest(Manifest.schemaRef("inv.StockState")),
                        commands = listOf(
                            CommandManifest("ReserveStock", schema = Manifest.schemaRef("sample.ReserveStock")),
                            CommandManifest("ReleaseStock", schema = Manifest.schemaRef("sample.ReleaseStock")),
                        ),
                    ),
                ),
            ),
            ContextManifest(
                name = "risk",
                aggregates = listOf(
                    AggregateManifest(
                        name = "check",
                        state = StateManifest(Manifest.schemaRef("risk.CheckState")),
                        commands = listOf(
                            CommandManifest("CheckLimit", schema = Manifest.schemaRef("sample.CheckLimit")),
                        ),
                    ),
                ),
            ),
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(Manifest.schemaRef("shop.OrderState")),
                        commands = listOf(
                            CommandManifest("CancelOrder", schema = Manifest.schemaRef("sample.CancelOrder")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "inv.StockState" to mapOf("type" to "object"),
            "risk.CheckState" to mapOf("type" to "object"),
            "shop.OrderState" to mapOf("type" to "object"),
            "sample.ReserveStock" to mapOf("type" to "object", "x-wow-class" to "sample.ReserveStock"),
            "sample.ReleaseStock" to mapOf("type" to "object", "x-wow-class" to "sample.ReleaseStock"),
            "sample.CancelOrder" to mapOf("type" to "object", "x-wow-class" to "sample.CancelOrder"),
            "sample.CheckLimit" to mapOf("type" to "object", "x-wow-class" to "sample.CheckLimit"),
        ),
    )

    @Test
    fun `CommandReferences should resolve handler command references and prune unused defs`() {
        val subscription = sharedSubscription()
        val peer = peerCommandsManifest()
        val manifest = Manifest(
            contexts = listOf(ContextManifest("shop", subscriptions = listOf(subscription))),
            defs = mapOf(
                "sample.ReserveStock" to mapOf("type" to "object", "x-wow-class" to "sample.ReserveStock"),
                "sample.ReleaseStock" to mapOf("type" to "object", "x-wow-class" to "sample.ReleaseStock"),
                "sample.CancelOrder" to mapOf("type" to "object", "x-wow-class" to "sample.CancelOrder"),
                "sample.CheckLimit" to mapOf("type" to "object", "x-wow-class" to "sample.CheckLimit"),
            ),
        )
        manifest.schemaRefs.assert().contains(Manifest.schemaRef("sample.ReserveStock"))
        val resolved = CommandReferences(listOf(manifest, peer), emptyMap()).resolve(manifest)
        val resolvedSub = resolved.contexts.single().subscriptions.single()
        resolvedSub.derives.assert().containsExactly("inventory.stock.ReleaseStock", "inventory.stock.ReserveStock")
        resolvedSub.handlers[0].derives.assert().containsExactly("inventory.stock.ReserveStock")
        resolvedSub.handlers[0].schedules.assert().containsExactly("shop.order.CancelOrder")
        resolvedSub.handlers[0].calls.assert().containsExactly("risk.check.CheckLimit")
        resolvedSub.handlers[1].derives.assert().containsExactly("inventory.stock.ReleaseStock")
        resolved.defs.assert().isEmpty()
    }

    @Test
    fun `PeerContracts should keep handlers in contracts while withholding schedules`() {
        val subscription = sharedSubscription()
        val fragment = Manifest(
            contexts = listOf(ContextManifest("shop", subscriptions = listOf(subscription))),
            defs = mapOf(
                "sample.ReserveStock" to mapOf("type" to "object"),
                "sample.ReleaseStock" to mapOf("type" to "object"),
                "sample.CancelOrder" to mapOf("type" to "object"),
                "sample.CheckLimit" to mapOf("type" to "object"),
            ),
        )
        val contract = PeerContracts.contractOf(listOf(fragment), service = "shop-service")
        val sub = contract.contexts.single().subscriptions.single()
        sub.schedules.assert().isNull()
        sub.handlers.size.assert().isEqualTo(2)
        sub.handlers[0].schedules.assert().isNull()
        sub.handlers[0].derives.assert().containsExactly(Manifest.schemaRef("sample.ReserveStock"))
        sub.handlers[0].calls.assert().containsExactly(Manifest.schemaRef("sample.CheckLimit"))
        contract.defs.keys.assert().doesNotContain("sample.CancelOrder")
    }

    private fun peerEventsManifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "peer",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(Manifest.schemaRef("peer.Order")),
                        events = listOf(
                            EventManifest("OrderCreated", schema = Manifest.schemaRef("peer.OrderCreated")),
                            EventManifest("OrderCancelled", schema = Manifest.schemaRef("peer.OrderCancelled")),
                        ),
                    ),
                    AggregateManifest(
                        name = "payment",
                        state = StateManifest(Manifest.schemaRef("peer.Payment")),
                        events = listOf(
                            EventManifest("PaymentFailed", schema = Manifest.schemaRef("peer.PaymentFailed")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "peer.Order" to mapOf("type" to "object"),
            "peer.Payment" to mapOf("type" to "object"),
            "peer.OrderCreated" to mapOf("type" to "object", "x-wow-class" to "peer.OrderCreated"),
            "peer.OrderCancelled" to mapOf("type" to "object", "x-wow-class" to "peer.OrderCancelled"),
            "peer.PaymentFailed" to mapOf("type" to "object", "x-wow-class" to "peer.PaymentFailed"),
        ),
    )

    @Test
    fun `PeerSources should resolve shared subscription peer events of one aggregate and refuse multiple aggregates`() {
        val peer = peerEventsManifest()
        val ok = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    subscriptions = listOf(
                        sharedSubscription(
                            eventSchemas = listOf(
                                Manifest.schemaRef("peer.OrderCreated"),
                                Manifest.schemaRef("peer.OrderCancelled"),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "peer.OrderCreated" to mapOf("type" to "object", "x-wow-class" to "peer.OrderCreated"),
                "peer.OrderCancelled" to mapOf("type" to "object", "x-wow-class" to "peer.OrderCancelled"),
            ),
        )
        val resolved = PeerSources.resolve(ok, listOf(peer))
        val source = resolved.contexts.single().subscriptions.single().source
        source.context.assert().isEqualTo("peer")
        source.aggregates.assert().containsExactly("order")
        source.eventSchemas.assert().isEmpty()

        val multi = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    subscriptions = listOf(
                        sharedSubscription(
                            eventSchemas = listOf(
                                Manifest.schemaRef("peer.OrderCreated"),
                                Manifest.schemaRef("peer.PaymentFailed"),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "peer.OrderCreated" to mapOf("type" to "object", "x-wow-class" to "peer.OrderCreated"),
                "peer.PaymentFailed" to mapOf("type" to "object", "x-wow-class" to "peer.PaymentFailed"),
            ),
        )
        assertThrownBy<ContractException> { PeerSources.resolve(multi, listOf(peer)) }
            .message().contains("multiple aggregates")
    }

    @Test
    fun `ManifestMerger should refuse member name colliding with subscription or another member`() {
        val shared = sharedSubscription()
        val collidingTopLevel = shared.copyWith(name = "OrderSaga.onCreated", handlers = emptyList())
        assertThrownBy<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(
                    ManifestFragment(
                        "a",
                        Manifest(
                            contexts = listOf(
                                ContextManifest("shop", subscriptions = listOf(shared, collidingTopLevel)),
                            ),
                        ),
                    ),
                ),
            )
        }.message().contains("conflicts with subscription OrderSaga.onCreated")

        val duplicateMember = shared.copyWith(name = "OrderSaga.other")
        assertThrownBy<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(
                    ManifestFragment(
                        "a",
                        Manifest(
                            contexts = listOf(
                                ContextManifest("shop", subscriptions = listOf(shared, duplicateMember)),
                            ),
                        ),
                    ),
                ),
            )
        }.message().contains("member handler OrderSaga.onCreated of context shop is declared twice")
    }
}
