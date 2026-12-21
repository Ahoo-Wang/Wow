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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionHandlerManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SubscriptionStart
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import org.junit.jupiter.api.Test

/** `checkWowManifest` compatibility rules and `ContractSources.Wait` generation for shared saga subscriptions (#7453). */
class SharedSubscriptionCompatibilityTest {
    private val onA = SubscriptionManifest(
        name = "OrderSaga.onA",
        kind = SubscriptionKind.SAGA,
        source = SubscriptionSource("shop", listOf("cart"), listOf("ItemAdded")),
        function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "onA"),
        derives = listOf("shop.cart.Checkout"),
        calls = listOf("risk.check.Verify"),
        start = SubscriptionStart.END,
    )

    private val onB = SubscriptionManifest(
        name = "OrderSaga.onB",
        kind = SubscriptionKind.SAGA,
        source = SubscriptionSource("shop", listOf("cart"), listOf("ItemRemoved")),
        function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "onB"),
        derives = listOf("shop.cart.Clear"),
        start = SubscriptionStart.END,
    )

    private val onC = SubscriptionManifest(
        name = "OrderSaga.onC",
        kind = SubscriptionKind.SAGA,
        source = SubscriptionSource("shop", listOf("cart"), listOf("CartClosed")),
        function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "onC"),
        derives = listOf("shop.cart.Archive"),
        start = SubscriptionStart.END,
    )

    private val sharedAB = SubscriptionManifest(
        name = "OrderSaga.stock",
        kind = SubscriptionKind.SAGA,
        source = SubscriptionSource("shop", listOf("cart"), listOf("ItemAdded", "ItemRemoved")),
        function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "stock"),
        derives = listOf("shop.cart.Checkout", "shop.cart.Clear"),
        calls = listOf("risk.check.Verify"),
        start = SubscriptionStart.END,
        handlers = listOf(
            SubscriptionHandlerManifest(
                name = "OrderSaga.onA",
                events = listOf("ItemAdded"),
                derives = listOf("shop.cart.Checkout"),
                calls = listOf("risk.check.Verify"),
            ),
            SubscriptionHandlerManifest(
                name = "OrderSaga.onB",
                events = listOf("ItemRemoved"),
                derives = listOf("shop.cart.Clear"),
            ),
        ),
    )

    private fun manifestWith(vararg subscriptions: SubscriptionManifest): Manifest =
        BASELINE.context { it.copyWith(subscriptions = subscriptions.toList()) }

    @Test
    fun `moving standalone handlers into a new shared subscription should be additive`() {
        val report = ManifestCompatibility.compare(manifestWith(onA, onB), manifestWith(sharedAB))
        report.breaking.assert().isEmpty()
        report.additive.map { it.toString() }.assert().contains(
            "ADDITIVE contexts[shop].subscriptions[OrderSaga.onA]: handler moved into shared subscription OrderSaga.stock",
            "ADDITIVE contexts[shop].subscriptions[OrderSaga.onB]: handler moved into shared subscription OrderSaga.stock",
            "ADDITIVE contexts[shop].subscriptions[OrderSaga.stock]: subscription added",
        )
    }

    @Test
    fun `moving another standalone handler into a shared subscription the baseline has should be breaking`() {
        val sharedABC = sharedAB.copyWith(
            source = sharedAB.source.copyWith(events = listOf("CartClosed", "ItemAdded", "ItemRemoved")),
            derives = listOf("shop.cart.Archive", "shop.cart.Checkout", "shop.cart.Clear"),
            handlers = sharedAB.handlers + SubscriptionHandlerManifest(
                name = "OrderSaga.onC",
                events = listOf("CartClosed"),
                derives = listOf("shop.cart.Archive"),
            ),
        )
        val report = ManifestCompatibility.compare(manifestWith(sharedAB, onC), manifestWith(sharedABC))
        // OrderSaga.stock has read on from its own checkpoint: what OrderSaga.onC had not read is not handled by it.
        report.breaking.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].subscriptions[OrderSaga.onC]: handler moved into shared subscription " +
                "OrderSaga.stock, which the baseline already has: OrderSaga.stock reads on from its own checkpoint, " +
                "so the commits between OrderSaga.onC's checkpoint and OrderSaga.stock's in each partition are not " +
                "handled by OrderSaga.onC, and a node of the release before that runs OrderSaga.stock retries and " +
                "resolves its parked aggregates without OrderSaga.onC. Deploy the move with every node of the " +
                "release before stopped, once OrderSaga.onC stands at or past OrderSaga.stock in every partition " +
                "(GET /wow/ops/subscriptions shows both), or keep it a subscription of its own; while commands are " +
                "written this cannot be known at the instant of the deploy, so record the move with a new major " +
                "version or -Pwow.manifest.allowBreaking once that loss is accepted",
        )
        report.additive.map { it.toString() }.assert().contains(
            "ADDITIVE contexts[shop].subscriptions[OrderSaga.stock].handlers.OrderSaga.onC: member handler OrderSaga.onC added to shared subscription OrderSaga.stock",
        )
        report.additive.map { it.toString() }.assert().noneMatch { it.contains("handler moved into shared") }
    }

    @Test
    fun `moving a member from one shared subscription into another the baseline has should stay breaking`() {
        val sharedCB = SubscriptionManifest(
            name = "OrderSaga.close",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource("shop", listOf("cart"), listOf("CartClosed", "ItemRemoved")),
            function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "close"),
            derives = listOf("shop.cart.Archive", "shop.cart.Clear"),
            start = SubscriptionStart.END,
            handlers = listOf(
                SubscriptionHandlerManifest(
                    name = "OrderSaga.onC",
                    events = listOf("CartClosed"),
                    derives = listOf("shop.cart.Archive"),
                ),
                SubscriptionHandlerManifest(
                    name = "OrderSaga.onB",
                    events = listOf("ItemRemoved"),
                    derives = listOf("shop.cart.Clear"),
                ),
            ),
        )
        val sharedC = sharedCB.copyWith(
            source = sharedCB.source.copyWith(events = listOf("CartClosed")),
            derives = listOf("shop.cart.Archive"),
            handlers = sharedCB.handlers.take(1),
        )
        val sharedA = sharedAB.copyWith(
            source = sharedAB.source.copyWith(events = listOf("ItemAdded")),
            derives = listOf("shop.cart.Checkout"),
            handlers = sharedAB.handlers.take(1),
        )
        val report = ManifestCompatibility.compare(manifestWith(sharedAB, sharedC), manifestWith(sharedA, sharedCB))
        report.breaking.map { it.toString() }.assert().contains(
            "BREAKING contexts[shop].subscriptions[OrderSaga.stock].handlers.OrderSaga.onB: member handler " +
                "OrderSaga.onB left shared subscription OrderSaga.stock: in a rolling upgrade, a node of the release " +
                "before adopts entries parked under OrderSaga.onB (its failures and rejection receipts) into " +
                "OrderSaga.stock, and a node of this release retries and resolves them under OrderSaga.stock without " +
                "OrderSaga.onB, so a standalone OrderSaga.onB never sees them. Deploy with every node of the release " +
                "before stopped, or keep OrderSaga.onB in OrderSaga.stock; record the break with a new major version " +
                "or -Pwow.manifest.allowBreaking once that stop is planned",
        )
    }

    @Test
    fun `member leaving a shared subscription should be breaking`() {
        val sharedWithoutB = sharedAB.copyWith(
            source = sharedAB.source.copyWith(events = listOf("ItemAdded")),
            derives = listOf("shop.cart.Checkout"),
            handlers = listOf(sharedAB.handlers.first()),
        )
        val report = ManifestCompatibility.compare(manifestWith(sharedAB), manifestWith(sharedWithoutB, onB))
        report.breaking.map { it.toString() }.assert().contains(
            "BREAKING contexts[shop].subscriptions[OrderSaga.stock].handlers.OrderSaga.onB: member handler " +
                "OrderSaga.onB left shared subscription OrderSaga.stock: in a rolling upgrade, a node of the release " +
                "before adopts entries parked under OrderSaga.onB (its failures and rejection receipts) into " +
                "OrderSaga.stock, and a node of this release retries and resolves them under OrderSaga.stock without " +
                "OrderSaga.onB, so a standalone OrderSaga.onB never sees them. Deploy with every node of the release " +
                "before stopped, or keep OrderSaga.onB in OrderSaga.stock; record the break with a new major version " +
                "or -Pwow.manifest.allowBreaking once that stop is planned",
        )

        // Dissolving the entire shared subscription back into standalone handlers is also breaking.
        val dissolved = ManifestCompatibility.compare(manifestWith(sharedAB), manifestWith(onA, onB))
        dissolved.breaking.any {
            it.toString().startsWith("BREAKING contexts[shop].subscriptions[OrderSaga.stock]: subscription removed")
        }.assert().isTrue()
    }

    @Test
    fun `incompatible move into shared subscription or member command removal should be breaking`() {
        val wrongSource = sharedAB.copyWith(
            source = SubscriptionSource("billing", listOf("invoice"), listOf("ItemAdded"))
        )
        val wrongProcessor = sharedAB.copyWith(
            function = sharedAB.function.copyWith(processor = "OtherSaga"),
        )
        val wrongKind = sharedAB.copyWith(kind = SubscriptionKind.REACTOR)
        ManifestCompatibility.compare(manifestWith(onA), manifestWith(wrongSource)).breaking
            .any { it.toString().contains("source stream changed") }.assert().isTrue()
        ManifestCompatibility.compare(manifestWith(onA), manifestWith(wrongProcessor)).breaking
            .any { it.toString().contains("moved from processor") }.assert().isTrue()
        ManifestCompatibility.compare(manifestWith(onA), manifestWith(wrongKind)).breaking
            .any { it.toString().contains("kind changed") }.assert().isTrue()

        val droppedDeriveOnMove = sharedAB.copyWith(
            handlers = listOf(
                sharedAB.handlers[0].copyWith(derives = emptyList(), events = listOf("ItemAdded", "Extra")),
                sharedAB.handlers[1],
            ),
        )
        val moveReport = ManifestCompatibility.compare(manifestWith(onA, onB), manifestWith(droppedDeriveOnMove))
        moveReport.breaking.map { it.toString() }.assert().contains(
            "BREAKING contexts[shop].subscriptions[OrderSaga.onA].derives: derived command shop.cart.Checkout removed",
        )
        moveReport.additive.any { it.toString().contains("events changed") }.assert().isTrue()

        val memberChanged = sharedAB.copyWith(
            handlers = listOf(
                sharedAB.handlers[0].copyWith(
                    events = listOf("ItemAdded", "Other"),
                    derives = emptyList(),
                    calls = emptyList(),
                ),
                sharedAB.handlers[1],
            ),
        )
        val memberReport = ManifestCompatibility.compare(manifestWith(sharedAB), manifestWith(memberChanged))
        memberReport.breaking.map { it.toString() }.assert().contains(
            "BREAKING contexts[shop].subscriptions[OrderSaga.stock].handlers.OrderSaga.onA.derives: derived command shop.cart.Checkout removed",
            "BREAKING contexts[shop].subscriptions[OrderSaga.stock].handlers.OrderSaga.onA.calls: called command risk.check.Verify removed",
        )
        memberReport.additive.any { it.toString().contains("handlers.OrderSaga.onA.events") }.assert().isTrue()
    }

    @Test
    fun `ContractSources should emit Wait hop constants for both shared subscription and its member names`() {
        val manifest = manifestWith(sharedAB)
        val generated = ContractSources.of(
            manifest.contexts.single(),
            manifest.defs,
            mapOf("shop" to "sample.shop"),
            queryFields = false,
        ).text
        generated.assert()
            .contains(
                "public val ORDER_SAGA__STOCK: me.ahoo.wow.api.result.Hop = me.ahoo.wow.api.result.Hop.handled(\"OrderSaga.stock\"",
            )
            .contains(
                "public val ORDER_SAGA__ON_A: me.ahoo.wow.api.result.Hop = me.ahoo.wow.api.result.Hop.handled(\"OrderSaga.onA\"",
            )
            .contains(
                "public val ORDER_SAGA__ON_B: me.ahoo.wow.api.result.Hop = me.ahoo.wow.api.result.Hop.handled(\"OrderSaga.onB\"",
            )
    }
}
