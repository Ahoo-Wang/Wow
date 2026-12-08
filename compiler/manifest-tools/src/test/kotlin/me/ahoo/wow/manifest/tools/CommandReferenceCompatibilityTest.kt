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
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.COMMITTED
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CONTEXT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.subscription
import org.junit.jupiter.api.Test

/**
 * The commands a subscription refers to (`derives`, `calls`, `rejected`, `committed`) are compared by their names
 * on the wire, not by their classes: a class moved under the same name is no change, a name changed is.
 */
class CommandReferenceCompatibilityTest {
    private val projector = "$CONTEXT.subscriptions[CartProjector.onItemAdded]"
    private val saga = "$CONTEXT.subscriptions[CheckoutSaga.onCommitted]"
    private val peerHint = " (no contract of its context is on the class path: if that context renamed it keeping " +
        "this name as an alias, it is the same command, and its api module on the class path says so)"
    private val classHint = " (the recorded Manifest refers to it by its class: if a name added is that command, " +
        "record the baseline anew)"

    private fun Manifest.referring(change: (SubscriptionManifest) -> SubscriptionManifest): Manifest =
        context { it.copyWith(subscriptions = it.subscriptions + COMMITTED) }.subscription(change)

    private fun Manifest.deriving(vararg references: String) =
        subscription { it.copyWith(derives = references.toList()) }

    private fun changes(baseline: Manifest, current: Manifest) =
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

    private fun ref(type: String) = Manifest.schemaRef(type)

    @Test
    fun `a command's class moved under the same name should be no change`() {
        // Each side names the command through its own Manifest: the class is the baseline's or the build's.
        @Suppress("UNCHECKED_CAST")
        val recorded = BASELINE.addItem { it.copyWith(schema = ref("old.AddItem")) }
            .def(
                "old.AddItem",
                (BASELINE.defs.getValue("shop.AddItem") as Map<String, Any?>) + (CLASS_KEYWORD to "old.AddItem")
            )
            .deriving(ref("old.AddItem"))
        changes(recorded, BASELINE.deriving(ref("shop.AddItem"))).assert().isEmpty()
        // By its class on one side and by its name on the other.
        changes(BASELINE.deriving(ref("shop.AddItem")), BASELINE.deriving("shop.cart.AddItem")).assert().isEmpty()
        changes(BASELINE.deriving("shop.cart.AddItem"), BASELINE.deriving(ref("shop.AddItem"))).assert().isEmpty()
        // A system command by its class, as a Manifest recorded it once, and by its system name.
        val (name, type) = Lifecycle.COMMANDS.entries.first()
        val withSysDef = BASELINE.def(type.name, mapOf("type" to "object", CLASS_KEYWORD to type.name))
        changes(withSysDef.deriving(ref(type.name)), BASELINE.deriving(name)).assert().isEmpty()
    }

    @Test
    fun `a name changed on the wire should break, whatever the class`() {
        changes(
            BASELINE.deriving("inventory.stock.ReserveStock"),
            BASELINE.deriving("inventory.stock.Reserve"),
        ).assert().containsExactly(
            "BREAKING $projector.derives: derived command inventory.stock.ReserveStock removed$peerHint",
            "ADDITIVE $projector.derives: derived command inventory.stock.Reserve added",
        )
        // Nothing added: it is no rename.
        changes(BASELINE.deriving("inventory.stock.ReserveStock"), BASELINE.deriving()).assert()
            .containsExactly("BREAKING $projector.derives: derived command inventory.stock.ReserveStock removed")
        // A command of the service's own context renamed without an alias: the Manifest says it is no rename.
        changes(
            BASELINE.deriving("shop.cart.AddItem"),
            BASELINE.addItem { it.copyWith(name = "PutItem") }.deriving("shop.cart.PutItem"),
        ).filter { ".derives" in it }.assert().containsExactly(
            "BREAKING $projector.derives: derived command shop.cart.AddItem removed",
            "ADDITIVE $projector.derives: derived command shop.cart.PutItem added",
        )
    }

    @Test
    fun `a system command removed beside a name added should get no contract hint, belonging to no context`() {
        val (former, _) = Lifecycle.COMMANDS.entries.first()
        val (latter, _) = Lifecycle.COMMANDS.entries.last()
        changes(BASELINE.deriving(former), BASELINE.deriving(latter)).assert().containsExactly(
            "BREAKING $projector.derives: derived command $former removed",
            "ADDITIVE $projector.derives: derived command $latter added",
        )
    }

    @Test
    fun `a reference neither side can name should be compared as written`() {
        changes(BASELINE.deriving(ref("a.Shared")), BASELINE.deriving(ref("a.Shared"))).assert().isEmpty()
        changes(BASELINE.deriving(ref("a.Shared")), BASELINE.deriving(ref("b.Shared"))).assert().containsExactly(
            "BREAKING $projector.derives: derived command ${ref("a.Shared")} removed$classHint",
            "ADDITIVE $projector.derives: derived command ${ref("b.Shared")} added",
        )
    }

    @Test
    fun `a command of the service renamed with an alias should stay the command each list names`() {
        val recorded = BASELINE.referring {
            if (it.name == COMMITTED.name) {
                it.copyWith(committed = listOf("shop.cart.AddItem"), rejected = listOf("shop.cart.AddItem"))
            } else {
                it.copyWith(derives = listOf("shop.cart.AddItem"), calls = listOf("shop.cart.AddItem"))
            }
        }
        fun renamed(alias: String) = BASELINE.addItem {
            it.copyWith(name = "PutItem", aliases = listOf(alias))
        }.referring {
            if (it.name == COMMITTED.name) {
                it.copyWith(committed = listOf("shop.cart.PutItem"), rejected = listOf("shop.cart.PutItem"))
            } else {
                it.copyWith(derives = listOf("shop.cart.PutItem"), calls = listOf("shop.cart.PutItem"))
            }
        }
        // The rename is the command's change; no list of a subscription changes.
        listOf("AddItem", "shop.cart.AddItem").forEach { alias ->
            changes(recorded, renamed(alias)).filterNot { it.startsWith("ADDITIVE $CART.commands") }.assert().isEmpty()
        }
        // A name a command still has is that command, whatever another lists as its alias: by name first.
        val both = BASELINE.cart {
            it.copyWith(commands = it.commands + ADD_ITEM.copyWith(name = "PutItem", aliases = listOf("AddItem")))
        }
        changes(BASELINE.deriving("shop.cart.AddItem"), both.deriving("shop.cart.AddItem"))
            .filter { "subscriptions" in it }.assert().isEmpty()
        // An alias of another command keeps nothing.
        changes(recorded, renamed("Put")).filter { "subscriptions" in it }.map { it.substringBefore(" removed") }
            .assert().containsExactlyInAnyOrder(
                "BREAKING $projector.derives: derived command shop.cart.AddItem",
                "ADDITIVE $projector.derives: derived command shop.cart.PutItem added",
                "BREAKING $projector.calls: called command shop.cart.AddItem",
                "ADDITIVE $projector.calls: called command shop.cart.PutItem added",
                "BREAKING $saga.rejected: command with handled rejections shop.cart.AddItem",
                "ADDITIVE $saga.rejected: command with handled rejections shop.cart.PutItem added",
                "BREAKING $saga.committed: command with handled commits shop.cart.AddItem",
                "ADDITIVE $saga.committed: command with handled commits shop.cart.PutItem added",
            )
    }

    /** The contract of a peer `inventory` whose `stock` decides [name], of the class `inventory.api.Reserve`. */
    private fun inventory(name: String, vararg aliases: String) = Manifest(
        contexts = listOf(
            ContextManifest(
                "inventory",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(ref("inventory.stock")),
                        commands = listOf(
                            CommandManifest(name, aliases = aliases.toList(), schema = ref("inventory.stock.$name")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "inventory.stock" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.StockState"),
            "inventory.stock.$name" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.Reserve"),
        ),
    )

    private fun changes(baseline: Manifest, current: Manifest, vararg peers: Manifest) =
        ManifestCompatibility.compare(baseline, current, peers.toList()).changes.map { it.toString() }

    @Test
    fun `a peer's command renamed with an alias should stay the command, read from its contract on the class path`() {
        val recorded = BASELINE.deriving("inventory.stock.ReserveStock")
        val built = BASELINE.deriving("inventory.stock.Reserve")
        listOf("ReserveStock", "inventory.stock.ReserveStock").forEach { alias ->
            changes(recorded, built, inventory("Reserve", alias)).assert().isEmpty()
        }
        // The contract is there and keeps no such alias: the command is gone, and no rename is guessed.
        changes(recorded, built, inventory("Reserve")).assert().containsExactly(
            "BREAKING $projector.derives: derived command inventory.stock.ReserveStock removed",
            "ADDITIVE $projector.derives: derived command inventory.stock.Reserve added",
        )
        // No contract of that context on the class path: the gate cannot tell, and says so.
        changes(recorded, built).assert().containsExactly(
            "BREAKING $projector.derives: derived command inventory.stock.ReserveStock removed$peerHint",
            "ADDITIVE $projector.derives: derived command inventory.stock.Reserve added",
        )
    }

    @Test
    fun `a recorded class reference should be compared under the name the contracts on the class path give it`() {
        // A baseline recorded before the Manifest named the command: the class, where the build writes the name.
        val recorded = BASELINE.def(
            "inventory.api.Reserve",
            mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.Reserve")
        )
            .deriving(ref("inventory.api.Reserve"))
        val built = BASELINE.deriving("inventory.stock.Reserve")
        changes(recorded, built, inventory("Reserve")).assert().isEmpty()
        // The contract names the class otherwise than the build refers to: one removed, one added.
        changes(recorded, BASELINE.deriving("inventory.stock.Release"), inventory("Reserve")).assert().containsExactly(
            "BREAKING $projector.derives: derived command inventory.stock.Reserve removed",
            "ADDITIVE $projector.derives: derived command inventory.stock.Release added",
        )
        changes(recorded, built).assert().containsExactly(
            "BREAKING $projector.derives: derived command ${ref("inventory.api.Reserve")} removed$classHint",
            "ADDITIVE $projector.derives: derived command inventory.stock.Reserve added",
        )
    }

    @Test
    fun `each side's own Manifest should name a class before a contract on the class path does`() {
        // The service's own contract is on its class path too, and names the class as the build does now: PutItem,
        // which keeps no alias. The baseline's class is the baseline's AddItem, a command that is gone.
        val recorded = BASELINE.deriving(ref("shop.AddItem"))
        val built = BASELINE.addItem { it.copyWith(name = "PutItem") }.deriving("shop.cart.PutItem")
        changes(recorded, built, built).filter { "subscriptions" in it }.assert().containsExactly(
            "BREAKING $projector.derives: derived command shop.cart.AddItem removed",
            "ADDITIVE $projector.derives: derived command shop.cart.PutItem added",
        )
    }
}
