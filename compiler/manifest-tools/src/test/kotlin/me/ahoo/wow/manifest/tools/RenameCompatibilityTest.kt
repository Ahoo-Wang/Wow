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
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import org.junit.jupiter.api.Test

/**
 * A command or an event renamed with its former name kept as an alias (`@Alias`, #7521). The alias keeps the
 * service's own log readable; an event's readers outside the service read it by its name, and the published stream
 * and the events query carry the new one, so the rename of an event they read breaks. A command's sender on the
 * earlier contract sends the former name, which the service reads as the command, so its rename keeps the contract
 * but for its routes, which follow the name.
 */
class RenameCompatibilityTest {
    private fun changes(baseline: Manifest, current: Manifest) =
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

    private fun Manifest.renamed(alias: String = "ItemAdded") =
        itemAdded { it.copyWith(name = "ItemPut", aliases = listOf(alias)) }

    private fun Manifest.withEventsQuery() = cart {
        it.copyWith(
            queries = it.queries +
                QueryManifest(QueryRoutes.EVENTS, listOf(RouteManifest("POST", "/shop/cart/events/query")))
        )
    }

    private fun Manifest.unpublished() = context { it.copyWith(published = emptyList()) }

    private val alias = "event renamed to ItemPut, which keeps ItemAdded as an alias: the alias keeps the " +
        "service's own log readable, not its readers'."
    private val stream = " The published stream carries it under the new name, which a subscriber on the earlier " +
        "contract does not know: it stops receiving the event."
    private val query = " The events query answers it, its history included, under the new name, which a client on " +
        "the earlier contract does not know."
    private val trace = " The state trace answers each event committed from now on under the new name, which a " +
        "client on the earlier contract does not know."
    private val remedy = " Each consumer takes the new contract first; to rename the class alone, keep the event's " +
        "name with @Name(\"ItemAdded\")"

    @Test
    fun `an event of a published aggregate renamed with an alias should break, saying why and what to do`() {
        // By its simple name or its full one, as AliasCheck and the kernel take it (#6843).
        listOf("ItemAdded", "shop.cart.ItemAdded").forEach { former ->
            changes(BASELINE, BASELINE.renamed(former)).assert().containsExactly(
                "BREAKING $CART.events[ItemAdded]: $alias$stream$trace$remedy",
                "ADDITIVE $CART.events[ItemPut].aliases: alias $former added",
            )
        }
        // A stream the baseline published counts as much as one the current Manifest does: its subscribers are there.
        changes(BASELINE, BASELINE.unpublished().renamed()).filter { it.contains("events[ItemAdded]") }
            .assert().containsExactly("BREAKING $CART.events[ItemAdded]: $alias$stream$trace$remedy")
    }

    @Test
    fun `an event that only the events query reads renamed with an alias should break too`() {
        // Every aggregate lists the events query, which answers each event under its current name.
        val baseline = BASELINE.unpublished().withEventsQuery()
        changes(baseline, baseline.renamed()).assert().containsExactly(
            "BREAKING $CART.events[ItemAdded]: $alias$query$trace$remedy",
            "ADDITIVE $CART.events[ItemPut].aliases: alias ItemAdded added",
        )
        val both = BASELINE.withEventsQuery()
        changes(both, both.renamed()).first().assert().isEqualTo(
            "BREAKING $CART.events[ItemAdded]: $alias$stream$query$trace$remedy",
        )
    }

    @Test
    fun `an event only the state trace reads renamed with an alias should break too`() {
        // No events query and no published stream: the state trace answers each commit's events by their names.
        val unread = BASELINE.unpublished()
        changes(unread, unread.renamed()).assert().containsExactly(
            "BREAKING $CART.events[ItemAdded]: $alias$trace$remedy",
            "ADDITIVE $CART.events[ItemPut].aliases: alias ItemAdded added",
        )
    }

    @Test
    fun `a command renamed with an alias should stay additive, its routes reported as they follow the name`() {
        // A sender on the earlier contract sends AddItem, which the service reads as PutItem, and its receipt names
        // AddItem as sent; a client of its route posts to one the command no longer has.
        val renamed = BASELINE.addItem {
            it.copyWith(
                name = "PutItem",
                aliases = listOf("AddItem"),
                routes = listOf(RouteManifest("POST", "/shop/cart/{id}/put-item")),
            )
        }
        changes(BASELINE, renamed).assert().containsExactlyInAnyOrder(
            "ADDITIVE $CART.commands[AddItem]: command renamed to PutItem, which keeps AddItem as an alias",
            "ADDITIVE $CART.commands[PutItem].aliases: alias AddItem added",
            "BREAKING $CART.commands[PutItem].routes: route POST /shop/cart/{id}/add-item removed",
            "ADDITIVE $CART.commands[PutItem].routes: route POST /shop/cart/{id}/put-item added",
        )
    }
}
