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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.ChangeKind.ADDITIVE
import me.ahoo.wow.manifest.tools.ChangeKind.BREAKING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CONTEXT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.DELETE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.TRANSFER_SPACE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.published
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.subscription
import org.junit.jupiter.api.Test

/** The cases of [ManifestCompatibility] beside its table: changes from another baseline, the gate and the report. */
class ManifestCompatibilityCasesTest {
    @Test
    fun `a stream that stops revealing its DISPLAY values should break its consumers, one that starts should not`() {
        fun changes(baseline: Manifest, current: Manifest) =
            ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

        changes(BASELINE, BASELINE.published { it.copyWith(revealsDisplay = true) })
            .assert().containsExactly(
                "ADDITIVE $CONTEXT.published[cart].revealsDisplay: the DISPLAY values are now published raw"
            )
        changes(BASELINE.published { it.copyWith(revealsDisplay = true) }, BASELINE)
            .assert().containsExactly(
                "BREAKING $CONTEXT.published[cart].revealsDisplay: the DISPLAY values are now published masked"
            )
    }

    @Test
    fun `the reverse changes should be classified too`() {
        fun changes(baseline: Manifest, current: Manifest) =
            ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

        val declaring = BASELINE.addItem { it.copyWith(occurredAtProperty = "placedAt") }
        changes(declaring, BASELINE).assert().containsExactly(
            "BREAKING $CART.commands[AddItem].occurredAtProperty: the command no longer declares when it occurred: an " +
                "importer's times are ignored",
        )
        changes(declaring, BASELINE.addItem { it.copyWith(occurredAtProperty = "at") }).assert().containsExactly(
            "BREAKING $CART.commands[AddItem].occurredAtProperty: the command declares when it occurred by at, not " +
                "placedAt",
        )

        changes(BASELINE.cart { it.copyWith(retired = listOf("ItemRemoved")) }, BASELINE)
            .assert().containsExactly(
                "UNREADABLE $CART.retired: retired event ItemRemoved no longer retired: the records stored under it no " +
                    "longer load, or load as the event that now takes the name. Keep it in @AggregateRoot(retiredEvents)",
            )
        val retiring = BASELINE.itemAdded { it.copyWith(aliases = listOf("ItemPut")) }
        changes(retiring, BASELINE.cart { it.copyWith(events = emptyList(), retired = listOf("ItemAdded")) })
            .assert().containsExactlyInAnyOrder(
                "UNREADABLE $CART.events[ItemAdded]: event retired without its former names ItemPut: their records " +
                    "no longer load. List them in @AggregateRoot(retiredEvents) too",
                "ADDITIVE $CART.retired: retired event ItemAdded added",
            )
        changes(retiring, BASELINE.cart { it.copyWith(events = emptyList(), retired = listOf("ItemAdded", "ItemPut")) })
            .assert().containsExactlyInAnyOrder(
                "ADDITIVE $CART.events[ItemAdded]: event retired",
                "ADDITIVE $CART.retired: retired event ItemAdded added",
                "ADDITIVE $CART.retired: retired event ItemPut added",
            )

        val aliased = BASELINE.addItem { it.copyWith(aliases = listOf("Put")) }
        changes(aliased, BASELINE).assert().containsExactly(
            "BREAKING $CART.commands[AddItem].aliases: alias Put removed",
            "BREAKING $CART.commands[AddItem].aliases: derived request name changed from shop.cart.Put to " +
                "shop.cart.AddItem: redelivered commits and retried service routes derive new request ids for this " +
                "command and may commit it twice. Keep \"Put\" first in @Alias",
        )
        changes(BASELINE.cart { it.copyWith(snapshot = SnapshotManifest(false)) }, BASELINE)
            .assert().containsExactly("ADDITIVE $CART.snapshot: snapshots enabled")
        changes(BASELINE.addItem { it.copyWith(internal = true) }, BASELINE).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].internal: the command was made public: the public port serves its routes",
        )
        // A command internal on both sides keeps its contract.
        val internal = BASELINE.addItem { it.copyWith(internal = true) }
        changes(internal, internal).assert().isEmpty()
        changes(BASELINE.addItem { it.copyWith(produces = null) }, BASELINE)
            .assert().containsExactly("ADDITIVE $CART.commands[AddItem].produces: produced events declared")
        changes(BASELINE.subscription { it.copyWith(derives = null) }, BASELINE)
            .assert().containsExactly(
                "ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemAdded].derives: derived commands declared"
            )
        changes(BASELINE.published { it.copyWith(includeState = false) }, BASELINE)
            .assert().containsExactly("ADDITIVE $CONTEXT.published[cart].includeState: the state is now included")
        changes(BASELINE.context { it.copyWith(subscriptions = emptyList()) }, BASELINE)
            .assert().containsExactly("ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemAdded]: subscription added")
        changes(BASELINE.copyWith(service = null), BASELINE).assert().isEmpty()
        val revised = BASELINE.cart { it.copyWith(snapshot = SnapshotManifest(stateRevision = 2)) }
        changes(revised, BASELINE.def("shop.CartState", schema())).assert().containsExactlyInAnyOrder(
            "BREAKING $CART.snapshot.stateRevision: state revision lowered from 2 to 1",
            "BREAKING $CART.state.items: field removed",
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `descriptions added to the Manifest should be no change`() {
        val current = BASELINE.addItem { it.copyWith(description = "Adds an item.") }
            .itemAdded { it.copyWith(description = "An item was added.") }
            .def(
                "shop.AddItem",
                BASELINE.defs.getValue("shop.AddItem") as Map<String, Any?> + ("description" to "Adds.")
            )
            .def(DELETE, BASELINE.defs.getValue(DELETE) as Map<String, Any?> + ("description" to "Marks it deleted."))
        ManifestCompatibility.compare(BASELINE, current).changes.assert().isEmpty()
    }

    @Test
    fun `a breaking change should fail the gate, whatever the version`() {
        val broken = BASELINE.cart { it.copyWith(commands = it.commands - ADD_ITEM) }
        ManifestCompatibility.compare(BASELINE, broken).failed.assert().isTrue()
        // A new major version breaks on purpose by recording a new baseline, never by its number.
        ManifestCompatibility.compare(BASELINE, broken.copyWith(service = ServiceInfo("shop-service", "11.0.0")))
            .failed.assert().isTrue()
        ManifestCompatibility.compare(BASELINE, BASELINE).failed.assert().isFalse()
    }

    @Test
    fun `the report should list the breaking changes first`() {
        val current = BASELINE.cart {
            it.copyWith(commands = it.domainCommands + SystemCommands.lifecycle("shop", "cart", TRANSFER_SPACE))
        }
        ManifestCompatibility.compare(BASELINE, current).render().assert().isEqualTo(
            "Manifest against its baseline: 0 unreadable, 1 breaking, 1 additive\n" +
                "BREAKING $CART.commands[$DELETE]: command removed\n" +
                "ADDITIVE $CART.commands[$TRANSFER_SPACE]: command added\n",
        )
    }

    @Test
    fun `a change should name its kind`() {
        ManifestChange(ADDITIVE, "p", "d").toString().assert().isEqualTo("ADDITIVE p: d")
        ManifestChange(BREAKING, "p", "d").kind.assert().isEqualTo(BREAKING)
    }

    @Test
    fun `an alias rewritten between its simple and its full name should be no change`() {
        // AliasCheck and the kernel take shop.cart.Put as Put: neither side's name is removed (#6843).
        fun changes(baseline: Manifest, current: Manifest) =
            ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }
        val simple = BASELINE.addItem { it.copyWith(aliases = listOf("Put")) }
        val full = BASELINE.addItem { it.copyWith(aliases = listOf("shop.cart.Put")) }
        changes(simple, full).assert().isEmpty()
        changes(full, simple).assert().isEmpty()
        changes(
            BASELINE.itemAdded { it.copyWith(aliases = listOf("ItemPut")) },
            BASELINE.itemAdded { it.copyWith(aliases = listOf("shop.cart.ItemPut")) },
        ).assert().isEmpty()
        // Another name is still another alias.
        changes(simple, BASELINE.addItem { it.copyWith(aliases = listOf("shop.cart.Place")) }).assert().containsExactly(
            "BREAKING $CART.commands[AddItem].aliases: alias Put removed",
            "ADDITIVE $CART.commands[AddItem].aliases: alias shop.cart.Place added",
            "BREAKING $CART.commands[AddItem].aliases: derived request name changed from shop.cart.Put to " +
                "shop.cart.Place: redelivered commits and retried service routes derive new request ids for this " +
                "command and may commit it twice. Keep \"Put\" first in @Alias",
        )
    }

    @Test
    fun `a command whose aggregate id moves to another field or leaves the body should break`() {
        // A sender's body names the aggregate by the old field, which the command no longer reads (#6842).
        val named = BASELINE.addItem { it.copyWith(idProperty = "cartId") }
        ManifestCompatibility.compare(named, BASELINE.addItem { it.copyWith(idProperty = "ownerCartId") }).changes
            .map { it.toString() }.assert().containsExactly(
                "BREAKING $CART.commands[AddItem].idProperty: the body names the command's aggregate by ownerCartId, " +
                    "not cartId",
            )
        ManifestCompatibility.compare(named, BASELINE).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING $CART.commands[AddItem].idProperty: the body no longer names the command's aggregate, by cartId",
        )
    }
}
