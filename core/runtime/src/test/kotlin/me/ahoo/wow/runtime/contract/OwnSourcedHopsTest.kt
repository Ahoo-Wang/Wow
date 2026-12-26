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

package me.ahoo.wow.runtime.contract

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.runtime.contract.ContractFixtures.shop
import me.ahoo.wow.runtime.contract.ContractFixtures.subscription
import me.ahoo.wow.runtime.wait.SourcedHops
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitChain
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * A hop that names one of the node's own sourced subscriptions, which read another context's published stream and run
 * apart from the log's subscriptions, is a known subscription at the node, as it is at every peer that holds the
 * node's contract (#7857). The node's runtime, which knows the subscriptions that read its log, still decides those:
 * one the Manifest lists but the node does not run stays unknown there.
 */
class OwnSourcedHopsTest {
    /** The shop Manifest: a projection of its carts, a saga on inventory's stock, and that saga's rejections alone. */
    private val manifest = shop(
        listOf(
            subscription("CartProjector.onCart", SubscriptionKind.PROJECTION),
            subscription("OrderSaga.onStock", source = INVENTORY_STOCK),
            subscription("StockBoard.onStock", SubscriptionKind.PROJECTION, source = INVENTORY_STOCK),
            subscription(
                "OrderSaga.onReserveRejected",
                source = INVENTORY_STOCK,
                rejected = listOf(Manifest.schemaRef("sample.inventory.ReserveStock")),
            ),
        ),
    )

    /** The shop node's own directory: a runtime that runs none of these subscriptions on its log. */
    private val own = ContractDirectory(manifest, ContractFixtures.peers).over(SubscriptionDirectory.NONE, SHOP)

    /** A peer's directory, which knows the shop's subscriptions from its contract alone. */
    private val peer = ContractDirectory(manifest, ContractFixtures.peers).over(SubscriptionDirectory.NONE, "")

    /** One row: a hop of the shop context, and the kind the shop node and a peer know it as. */
    private data class Row(val subscription: String, val kind: FunctionKind?)

    private val rows = listOf(
        Row("OrderSaga.onStock", FunctionKind.SAGA),
        Row("StockBoard.onStock", FunctionKind.PROJECT),
        // An @OnRejected handler alone is no hop, sourced or not.
        Row("OrderSaga.onReserveRejected", null),
        Row("Unknown.onStock", null),
    )

    @Test
    fun `the node should know its own sourced subscriptions as a peer knows them`() {
        rows.map { it.subscription to own.kindOf(SHOP, it.subscription) }
            .assert().isEqualTo(rows.map { it.subscription to it.kind })
        rows.map { it.subscription to peer.kindOf(SHOP, it.subscription) }
            .assert().isEqualTo(rows.map { it.subscription to it.kind })
    }

    @Test
    fun `a wait plan naming the node's own sourced subscription should be checked as at a peer`() {
        val stock = AggregateType("inventory", "stock")
        fun check(directory: SubscriptionDirectory, subscription: String): String? {
            val plan = WaitPlan.of(Hop.handled(subscription, SHOP))
            return (WaitChain.of(plan, stock, directory, MAX_HOPS) as? WaitChain.Invalid)?.reason
        }
        val atOwn = rows.map { it.subscription to check(own, it.subscription) }
        val atPeer = rows.map { it.subscription to check(peer, it.subscription) }
        atOwn.assert().isEqualTo(atPeer)
        atOwn.filter { it.second == null }.map { it.first }.assert()
            .containsExactly("OrderSaga.onStock", "StockBoard.onStock")
    }

    /**
     * A sourced subscription of the command's own context never handles the command's commits: as the command's own
     * HANDLED hop it stays refused, as it was before the node knew its sourced subscriptions; after a saga's hop, which
     * hands the chain to the commands the saga derives, it is a known hop.
     */
    @Test
    fun `the command's own hop should not name the node's own sourced subscription, a hop after a saga may`() {
        val cart = AggregateType(SHOP, "cart")
        // The shop node's runtime runs its cart saga on its log.
        val runtime = object : SubscriptionDirectory {
            override fun kindOf(context: String, subscription: String): FunctionKind? =
                FunctionKind.SAGA.takeIf { context == SHOP && subscription == "CartSaga.onCart" }

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
        val withSaga = shop(
            listOf(
                subscription("CartSaga.onCart"),
                subscription("StockBoard.onStock", SubscriptionKind.PROJECTION, source = INVENTORY_STOCK),
            ),
        )
        val node = ContractDirectory(withSaga, ContractFixtures.peers).over(runtime, SHOP)
        fun check(vararg hops: Hop): String? =
            (WaitChain.of(WaitPlan.of(*hops), cart, node, MAX_HOPS) as? WaitChain.Invalid)?.reason
        val board = Hop.handled("StockBoard.onStock", SHOP)
        check(board).assert().isEqualTo("Hop handled(shop/StockBoard.onStock) names an unknown subscription.")
        check(Hop.committed(SHOP), board).assert().isEqualTo(
            "Hop handled(shop/StockBoard.onStock) names an unknown subscription.",
        )
        // Followed by more hops, it is refused as unknown too, before its kind is asked to be a saga's.
        check(board, Hop.committed("inventory")).assert().isEqualTo(
            "Hop handled(shop/StockBoard.onStock) names an unknown subscription.",
        )
        check(Hop.handled("CartSaga.onCart", SHOP), board).assert().isNull()
    }

    @Test
    fun `the node should know a subscription only as sourced when it reads another context and its runtime does not`() {
        // A runtime that answers for one of the names: its answer comes first, as it does for the kind.
        val runtime = object : SubscriptionDirectory by SubscriptionDirectory.NONE {
            override fun kindOf(context: String, subscription: String): FunctionKind? =
                FunctionKind.SAGA.takeIf { context == SHOP && subscription == "OrderSaga.onStock" }
        }
        val node = ContractDirectory(manifest, ContractFixtures.peers).over(runtime, SHOP) as SourcedHops
        val rows = listOf(
            Triple(SHOP, "StockBoard.onStock", true),
            Triple(SHOP, "OrderSaga.onStock", false),
            Triple(SHOP, "CartProjector.onCart", false),
            Triple(SHOP, "Unknown.onStock", false),
            Triple("inventory", "StockBoard.onStock", false),
        )
        rows.map { (context, subscription, _) -> "$context/$subscription" to node.isSourcedOnly(context, subscription) }
            .assert().isEqualTo(rows.map { (context, subscription, sourced) -> "$context/$subscription" to sourced })
    }

    @Test
    fun `a subscription of the node's own log should be the runtime's to know, not the Manifest's`() {
        // The Manifest lists it, a peer knows it, but this node does not run it: a hop of it is never reached here.
        peer.kindOf(SHOP, "CartProjector.onCart").assert().isEqualTo(FunctionKind.PROJECT)
        own.kindOf(SHOP, "CartProjector.onCart").assert().isNull()
    }

    @Test
    fun `a sourced hop after a saga is refused at node and peer when the saga does not derive its source context (#8054)`() {
        val cart = AggregateType(SHOP, "cart")
        val runtime = object : SubscriptionDirectory {
            override fun kindOf(context: String, subscription: String): FunctionKind? =
                FunctionKind.SAGA.takeIf {
                    context == SHOP && subscription in setOf("LocalOnlySaga.onCart", "InventorySaga.onCart", "OpenSaga.onCart")
                }

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
        val withSagas = shop(
            listOf(
                subscription("LocalOnlySaga.onCart", derives = listOf("shop.cart.AddItem")),
                subscription("InventorySaga.onCart", derives = listOf("inventory.stock.ReserveStock")),
                subscription("OpenSaga.onCart", derives = null),
                subscription("StockBoard.onStock", SubscriptionKind.PROJECTION, source = INVENTORY_STOCK),
                subscription("CartProjector.onCart", SubscriptionKind.PROJECTION),
            ),
        )
        val contracts = ContractDirectory(withSagas, ContractFixtures.peers)
        val node = contracts.over(runtime, SHOP)
        val board = Hop.handled("StockBoard.onStock", SHOP)

        val peerDir = contracts.over(SubscriptionDirectory.NONE, "")
        listOf(node, peerDir).forEach { directory ->
            fun reason(vararg hops: Hop): String? =
                (WaitChain.of(WaitPlan.of(*hops), cart, directory, MAX_HOPS) as? WaitChain.Invalid)?.reason

            // Saga derives shop only, while StockBoard.onStock reads inventory -> refused at both node and peer.
            reason(Hop.handled("LocalOnlySaga.onCart", SHOP), board).assert().isEqualTo(
                "Hop handled(shop/StockBoard.onStock) reads inventory, but shop/LocalOnlySaga.onCart " +
                    "derives commands of [shop] only.",
            )
            // Saga derives inventory -> allowed.
            reason(Hop.handled("InventorySaga.onCart", SHOP), board).assert().isNull()
            // Saga declares no derives -> allowed.
            reason(Hop.handled("OpenSaga.onCart", SHOP), board).assert().isNull()
        }
        // Same-context log subscription after LocalOnlySaga stays allowed on peer directory too.
        val localChain = WaitPlan.of(
            Hop.handled("LocalOnlySaga.onCart", SHOP),
            Hop.handled("CartProjector.onCart", SHOP),
        )
        (WaitChain.of(localChain, cart, peerDir, MAX_HOPS) as? WaitChain.Invalid).assert()
            .isNull()
    }

    @Test
    fun `a root hop naming an OnCommitted receipt handler is refused at node, peer and ReceiptHops (#8054)`() {
        val cart = AggregateType(SHOP, "cart")
        val runtime = object : SubscriptionDirectory {
            override fun kindOf(context: String, subscription: String): FunctionKind? =
                FunctionKind.SAGA.takeIf { context == SHOP && subscription == "OrderSaga.onCart" }

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
        val withReceipts = shop(
            listOf(
                subscription("OrderSaga.onCart", derives = listOf("inventory.stock.ReserveStock")),
                subscription("OrderSaga.onReserved", committed = listOf("inventory.stock.ReserveStock")),
            ),
        )
        val contracts = ContractDirectory(withReceipts, ContractFixtures.peers)
        val receiptHops = me.ahoo.wow.runtime.wait.ReceiptHops(runtime, SHOP, setOf("OrderSaga.onReserved"))
        val node = contracts.over(receiptHops, SHOP)
        val rootPlan = WaitPlan.of(Hop.handled("OrderSaga.onReserved", SHOP))
        val chainedPlan = WaitPlan.of(Hop.handled("OrderSaga.onCart", SHOP), Hop.handled("OrderSaga.onReserved", SHOP))

        listOf(node, contracts.over(SubscriptionDirectory.NONE, ""), receiptHops).forEach { directory ->
            (WaitChain.of(rootPlan, cart, directory, MAX_HOPS) as WaitChain.Invalid).reason.assert()
                .contains("handles command receipts, not a root command's commits")
            (WaitChain.of(chainedPlan, cart, directory, MAX_HOPS) as? WaitChain.Invalid).assert().isNull()
        }
        // A peer node checking a shop command's own root receipt hop delegates to the contract and refuses it,
        // while a cross-context root hop (inventory command -> shop hop) is not refused on a peer copy.
        val otherContextNode = contracts.over(SubscriptionDirectory.NONE, "inventory")
        (WaitChain.of(rootPlan, cart, otherContextNode, MAX_HOPS) as WaitChain.Invalid)
            .reason.assert().contains("handles command receipts")
        (WaitChain.of(rootPlan, AggregateType("inventory", "stock"), otherContextNode, MAX_HOPS) as? WaitChain.Invalid)
            .assert().isNull()

        // ReceiptHops distinguishes its own receipt handlers from log subscriptions and other contexts.
        receiptHops.isReceiptHandler(SHOP, "OrderSaga.onReserved").assert().isTrue()
        receiptHops.isReceiptHandler(SHOP, "OrderSaga.onCart").assert().isFalse()
        receiptHops.isReceiptHandler("inventory", "OrderSaga.onReserved").assert().isFalse()
        // ContractDirectory returns false/null cleanly for unknown subscriptions and event-only sources.
        contracts.isReceiptHandler(SHOP, "Missing.handler").assert().isFalse()
        val byEvent = ContractDirectory(
            shop(
                listOf(
                    subscription("OrderSaga.onCart", derives = listOf("inventory.stock.ReserveStock")),
                    SubscriptionManifest(
                        "ByEvent.onAny",
                        SubscriptionKind.PROJECTION,
                        SubscriptionSource(events = listOf("OrderPlaced")),
                        FunctionManifest(FunctionKind.PROJECT, SHOP, "ByEvent", "onAny"),
                    ),
                ),
            ),
            ContractFixtures.peers,
        )
        byEvent.sourceContextOf(SHOP, "ByEvent.onAny").assert().isNull()
        // A SourcedHops implementation using default sourceContextOf / isReceiptHandler accepts valid chains.
        val defaultsOnly = object : SubscriptionDirectory, SourcedHops {
            override fun isSourcedOnly(context: String, subscription: String): Boolean = false

            override fun kindOf(context: String, subscription: String): FunctionKind? =
                FunctionKind.SAGA.takeIf { context == SHOP && subscription in setOf("Saga.a", "Saga.b") }

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
        (
            WaitChain.of(
                WaitPlan.of(Hop.handled("Saga.a", SHOP), Hop.handled("Saga.b", SHOP)),
                cart,
                defaultsOnly,
                MAX_HOPS,
            ) as? WaitChain.Invalid
            ).assert().isNull()
    }

    private companion object {
        const val SHOP = "shop"
        const val MAX_HOPS = 4
        val INVENTORY_STOCK = SubscriptionSource("inventory", listOf("stock"))
    }
}
