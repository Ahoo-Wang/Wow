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
import me.ahoo.wow.api.result.FunctionKind
import org.junit.jupiter.api.Test

/**
 * Peer contracts name subscription command references by wire name wherever the contract's own contexts, peer
 * contracts or system commands decide them, pruning schemas held only by rewritten pointers while keeping undecided
 * references with their schemas (#9260).
 */
class PeerContractCommandReferencesTest {
    private fun def(binary: String, properties: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        if (properties.isEmpty()) {
            mapOf("type" to "object", CLASS_KEYWORD to binary)
        } else {
            mapOf("type" to "object", "properties" to properties, CLASS_KEYWORD to binary)
        }

    private fun command(name: String, key: String) = CommandManifest(name, schema = Manifest.schemaRef(key))

    private fun singleCommandManifest(
        context: String,
        aggregate: String,
        stateBinary: String,
        vararg commands: Pair<String, String>,
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                context,
                aggregates = listOf(
                    AggregateManifest(
                        aggregate,
                        state = StateManifest(Manifest.schemaRef("$context.$aggregate")),
                        commands = commands.map { (name, _) -> command(name, "$context.$aggregate.$name") },
                    ),
                ),
            ),
        ),
        defs = buildMap {
            put("$context.$aggregate", def(stateBinary))
            commands.forEach { (name, binary) -> put("$context.$aggregate.$name", def(binary)) }
        },
    )

    private fun orderingFragment(): Manifest {
        val saga = SubscriptionManifest(
            name = "OrderSaga.onOrder",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource(),
            function = FunctionManifest(FunctionKind.SAGA, "ordering", "OrderSaga", "onOrder"),
            derives = listOf(
                Manifest.schemaRef("ordering.ReserveStock"),
                Manifest.schemaRef("ordering.TransferOwner"),
                Manifest.schemaRef("ordering.IssueInvoice"),
                Manifest.schemaRef("ordering.Unknown"),
            ),
            calls = listOf(Manifest.schemaRef("ordering.ReleaseStock")),
            rejected = listOf(Manifest.schemaRef("ordering.ReserveStock")),
            committed = listOf(Manifest.schemaRef("ordering.ReserveStock")),
            handlers = listOf(
                SubscriptionHandlerManifest(
                    name = "OrderSaga.step",
                    derives = listOf(Manifest.schemaRef("ordering.ReserveStock")),
                    calls = listOf(Manifest.schemaRef("ordering.ReleaseStock")),
                ),
            ),
        )
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    "ordering",
                    aggregates = listOf(
                        AggregateManifest("order", state = StateManifest(Manifest.schemaRef("ordering.order"))),
                    ),
                    subscriptions = listOf(saga),
                    published = listOf(PublishedManifest("order", "wow.ordering.order.state", includeState = false)),
                ),
            ),
            defs = mapOf(
                "ordering.order" to def("ordering.OrderState", mapOf("id" to mapOf("type" to "string"))),
                "ordering.ReserveStock" to def("inventory.api.ReserveStock"),
                "ordering.ReleaseStock" to def("inventory.api.ReleaseStock"),
                "ordering.TransferOwner" to def("me.ahoo.wow.api.lifecycle.TransferOwner"),
                "ordering.IssueInvoice" to def("billing.api.IssueInvoice"),
                "ordering.Unknown" to def("elsewhere.api.Unknown"),
            ),
        )
    }

    @Test
    fun `contractOf should resolve command references from own fragments, peers, and system commands`() {
        val peer = singleCommandManifest(
            "inventory",
            "stock",
            "inventory.StockState",
            "ReserveStock" to "inventory.api.ReserveStock",
            "ReleaseStock" to "inventory.api.ReleaseStock",
        )
        val sibling = singleCommandManifest(
            "billing",
            "invoice",
            "billing.InvoiceState",
            "IssueInvoice" to "billing.api.IssueInvoice",
        )
        val contract = PeerContracts.contractOf(
            fragments = listOf(orderingFragment(), sibling),
            service = "ordering-service",
            peers = listOf(peer),
            systemCommands = mapOf("me.ahoo.wow.api.lifecycle.TransferOwner" to "wow.lifecycle.TransferOwner"),
        )
        val resolvedSaga = contract.contexts.single { it.name == "ordering" }.subscriptions.single()
        resolvedSaga.derives.assert().containsExactly(
            Manifest.schemaRef("ordering.Unknown"),
            "billing.invoice.IssueInvoice",
            "inventory.stock.ReserveStock",
            "wow.lifecycle.TransferOwner",
        )
        resolvedSaga.calls.assert().containsExactly("inventory.stock.ReleaseStock")
        resolvedSaga.rejected.assert().containsExactly("inventory.stock.ReserveStock")
        resolvedSaga.committed.assert().containsExactly("inventory.stock.ReserveStock")
        resolvedSaga.handlers.single().derives.assert().containsExactly("inventory.stock.ReserveStock")
        resolvedSaga.handlers.single().calls.assert().containsExactly("inventory.stock.ReleaseStock")
        contract.defs["ordering.order"].assert().isEqualTo(mapOf("type" to "object"))
        contract.defs.keys.assert()
            .contains("ordering.Unknown", "billing.invoice.IssueInvoice")
            .doesNotContain(
                "ordering.ReserveStock",
                "ordering.ReleaseStock",
                "ordering.TransferOwner",
                "ordering.IssueInvoice",
            )
    }

    @Test
    fun `assemble should resolve command references across assembled contexts and system commands`() {
        val billing = ManifestFragment(
            "billing",
            singleCommandManifest(
                "billing",
                "invoice",
                "shared.InvoiceState",
                "IssueInvoice" to "shared.IssueInvoice",
            ),
        )
        val ordering = ManifestFragment(
            "ordering",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "ordering",
                        aggregates = listOf(
                            AggregateManifest(
                                "order",
                                state = StateManifest(Manifest.schemaRef("ordering.order")),
                                commands = listOf(command("PlaceOrder", "ordering.order.PlaceOrder")),
                            ),
                        ),
                        subscriptions = listOf(
                            SubscriptionManifest(
                                name = "OrderSaga.onPlaced",
                                kind = SubscriptionKind.SAGA,
                                source = SubscriptionSource(),
                                function = FunctionManifest(FunctionKind.SAGA, "ordering", "OrderSaga", "onPlaced"),
                                derives = listOf(
                                    Manifest.schemaRef("ordering.IssueInvoice"),
                                    Manifest.schemaRef("ordering.TransferOwner"),
                                ),
                            ),
                        ),
                    ),
                ),
                defs = mapOf(
                    "ordering.order" to def("shared.OrderState"),
                    "ordering.order.PlaceOrder" to def("shared.PlaceOrder"),
                    "ordering.IssueInvoice" to def("shared.IssueInvoice"),
                    "ordering.TransferOwner" to def("me.ahoo.wow.api.lifecycle.TransferOwner"),
                ),
            ),
        )
        val assembled = PeerContracts.assemble(
            ":shared-api",
            listOf(ordering, billing),
            systemCommands = mapOf("me.ahoo.wow.api.lifecycle.TransferOwner" to "wow.lifecycle.TransferOwner"),
        ) { it.startsWith("shared.") }!!
        assembled.contexts.single { it.name == "ordering" }.subscriptions.single().derives.assert()
            .containsExactly("billing.invoice.IssueInvoice", "wow.lifecycle.TransferOwner")
        assembled.defs.keys.assert()
            .contains("billing.invoice.IssueInvoice", "ordering.order.PlaceOrder")
            .doesNotContain("ordering.IssueInvoice", "ordering.TransferOwner")
    }
}
