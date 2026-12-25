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

package me.ahoo.wow.runtime.node

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.contract.ContractDirectory
import org.junit.jupiter.api.Test

/** Unit tests for [NodeRouteCommandNames] across local decided/mounted models, peer contracts, and Manifest-only mode (#11094). */
class NodeRouteCommandNamesTest {
    private data class AddItem(val sku: String)
    private data class Checkout(val note: String)
    private data class ImportCart(val note: String)
    private data class ReserveStock(val sku: String)
    private data class MoveStock(val sku: String)
    private data class SharedCommand(val value: String)
    private data class UnknownCommand(val value: String)
    private data class CartState(val id: String)

    private val cartType = AggregateType("shop", "cart")
    private val orderType = AggregateType("shop", "order")
    private val stockType = AggregateType("inventory", "stock")

    private val cartModel = aggregate<CartState>("shop", "cart") {
        initial { CartState(it.id) }
        decide<AddItem>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
        decide<Checkout> { _, _ -> Decision.NoOp }
        alias<Checkout>("shop.cart.CloseCart")
        alias<Checkout>("shop.cart.FinishCart")
        mount<ImportCart>()
        alias<ImportCart>("shop.cart.LegacyImport")
        decide<SharedCommand> { _, _ -> Decision.NoOp }
    }

    private val orderModel = aggregate<CartState>("shop", "order") {
        initial { CartState(it.id) }
        decide<SharedCommand> { _, _ -> Decision.NoOp }
    }

    private fun defOf(cls: Class<*>) = mapOf("type" to "object", "x-wow-class" to cls.name)

    private val localManifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "cart",
                        state = StateManifest(Manifest.schemaRef("CartState")),
                        commands = listOf(
                            CommandManifest("AddItem", schema = Manifest.schemaRef("AddItem")),
                            CommandManifest(
                                "Checkout",
                                schema = Manifest.schemaRef("Checkout"),
                                aliases = listOf("CloseCart", "FinishCart"),
                            ),
                            CommandManifest(
                                "ImportCart",
                                schema = Manifest.schemaRef("ImportCart"),
                                aliases = listOf("LegacyImport"),
                                mounted = true,
                            ),
                            CommandManifest("SharedCommand", schema = Manifest.schemaRef("SharedCommand")),
                        ),
                    ),
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(Manifest.schemaRef("CartState")),
                        commands = listOf(
                            CommandManifest("SharedCommand", schema = Manifest.schemaRef("SharedCommand")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "CartState" to defOf(CartState::class.java),
            "AddItem" to defOf(AddItem::class.java),
            "Checkout" to defOf(Checkout::class.java),
            "ImportCart" to defOf(ImportCart::class.java),
            "SharedCommand" to defOf(SharedCommand::class.java),
        ),
    )

    private val peerManifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "inventory",
                aggregates = listOf(
                    AggregateManifest(
                        name = "stock",
                        state = StateManifest(Manifest.schemaRef("CartState")),
                        commands = listOf(
                            CommandManifest(
                                "ReserveStock",
                                schema = Manifest.schemaRef("ReserveStock"),
                                aliases = listOf("OldReserve", "MidReserve"),
                            ),
                            CommandManifest(
                                "MoveStock",
                                schema = Manifest.schemaRef("MoveStock"),
                                aliases = listOf("warehouse.bin.Transfer"),
                            ),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "CartState" to defOf(CartState::class.java),
            "ReserveStock" to defOf(ReserveStock::class.java),
            "MoveStock" to defOf(MoveStock::class.java),
        ),
    )

    @Test
    fun `resolves local decided, DSL alias, mounted alias, peer alias, dotted alias, and shared classes`() {
        val names = NodeRouteCommandNames(
            ModelRegistry(listOf(cartModel, orderModel)),
            ContractDirectory(localManifest, listOf(ManifestFragment("peer", peerManifest))),
        )
        // Local decided (untyped and typed)
        names.nameOf(null, AddItem::class.java).assert().isEqualTo("shop.cart.AddItem")
        names.nameOf(cartType, AddItem::class.java).assert().isEqualTo("shop.cart.AddItem")
        // Local DSL alias (first alias wins)
        names.nameOf(null, Checkout::class.java).assert().isEqualTo("shop.cart.CloseCart")
        names.nameOf(cartType, Checkout::class.java).assert().isEqualTo("shop.cart.CloseCart")
        // Mounted command with alias (untyped and typed)
        names.nameOf(null, ImportCart::class.java).assert().isEqualTo("shop.cart.LegacyImport")
        names.nameOf(cartType, ImportCart::class.java).assert().isEqualTo("shop.cart.LegacyImport")
        // Peer command with simple and dotted aliases (untyped and typed)
        names.nameOf(null, ReserveStock::class.java).assert().isEqualTo("inventory.stock.OldReserve")
        names.nameOf(stockType, ReserveStock::class.java).assert().isEqualTo("inventory.stock.OldReserve")
        names.nameOf(null, MoveStock::class.java).assert().isEqualTo("warehouse.bin.Transfer")
        names.nameOf(stockType, MoveStock::class.java).assert().isEqualTo("warehouse.bin.Transfer")
        // Shared class across two aggregates: untyped is ambiguous (null), explicit target resolves
        names.nameOf(null, SharedCommand::class.java).assert().isNull()
        names.nameOf(cartType, SharedCommand::class.java).assert().isEqualTo("shop.cart.SharedCommand")
        names.nameOf(orderType, SharedCommand::class.java).assert().isEqualTo("shop.order.SharedCommand")
        // Unknown class or unknown local target returns null
        names.nameOf(null, UnknownCommand::class.java).assert().isNull()
        names.nameOf(cartType, UnknownCommand::class.java).assert().isNull()
        names.nameOf(AggregateType("shop", "missing"), AddItem::class.java).assert().isNull()
        names.nameOf(orderType, AddItem::class.java).assert().isNull()
    }

    @Test
    fun `a node hosting no local contexts still resolves peer contract commands`() {
        val emptyLocal = Manifest(contexts = emptyList())
        val names = NodeRouteCommandNames(
            ModelRegistry(emptyList()),
            ContractDirectory(emptyLocal, listOf(ManifestFragment("peer", peerManifest))),
        )
        names.nameOf(null, ReserveStock::class.java).assert().isEqualTo("inventory.stock.OldReserve")
        names.nameOf(stockType, ReserveStock::class.java).assert().isEqualTo("inventory.stock.OldReserve")
        names.nameOf(null, MoveStock::class.java).assert().isEqualTo("warehouse.bin.Transfer")
        names.nameOf(null, UnknownCommand::class.java).assert().isNull()
    }

    private data class DecidedAndMounted(val value: String)

    @Test
    fun `a class decided on one aggregate and mounted on another is ambiguous untyped and resolves per target`() {
        val decider = aggregate<CartState>("shop", "cart") {
            initial { CartState(it.id) }
            decide<DecidedAndMounted>(Creation.ALLOWED) { _, _ -> Decision.NoOp }
            alias<DecidedAndMounted>("shop.cart.OldDecided")
        }
        val mounter = aggregate<CartState>("shop", "order") {
            initial { CartState(it.id) }
            mount<DecidedAndMounted>()
            alias<DecidedAndMounted>("shop.order.OldMounted")
        }
        val names = NodeRouteCommandNames(
            ModelRegistry(listOf(decider, mounter)),
            ContractDirectory(localManifest),
        )
        names.nameOf(null, DecidedAndMounted::class.java).assert().isNull()
        names.nameOf(cartType, DecidedAndMounted::class.java).assert().isEqualTo("shop.cart.OldDecided")
        names.nameOf(orderType, DecidedAndMounted::class.java).assert().isEqualTo("shop.order.OldMounted")
    }

    @Test
    fun `local models are authoritative for local contexts and do not fall back to local manifest contracts`() {
        val names = NodeRouteCommandNames(
            ModelRegistry(listOf(orderModel)),
            ContractDirectory(localManifest),
        )
        // shop.cart is declared in localManifest (local context "shop"), but absent from ModelRegistry:
        // both explicit target (isLocal guard in nameOf) and untyped lookup (isLocal guard in aggregatesOf) return null.
        names.nameOf(cartType, AddItem::class.java).assert().isNull()
        names.nameOf(null, AddItem::class.java).assert().isNull()
    }
}
