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
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import org.junit.jupiter.api.Test

/**
 * The compatibility check reads a write-only mark (#7711): a property marked `writeOnly` is never answered nor
 * published, so the mark added to what readers read is a property removed for them, and the mark removed is one
 * added; a command's body, which a client sends, does not change. An event of a published stream whose property's
 * mark is removed at an unchanged revision breaks: an older node, whose schema still marks it, removes it from the
 * newer nodes' events it publishes, for good; a raised revision is the way out.
 */
class WriteOnlyCompatibilityTest {
    private val readable = schema("pin" to STRING)
    private val written = schema("pin" to STRING + ("writeOnly" to true))

    private fun changes(old: Map<String, Any?>, new: Map<String, Any?>, direction: SchemaDirection) =
        SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction).map { it.toString() }

    @Test
    fun `the mark added breaks what readers read, and changes nothing a client sends or a record reads back`() {
        changes(readable, written, SchemaDirection.OUTPUT).assert()
            .containsExactly("BREAKING s.pin: field made write-only: its readers no longer get it")
        changes(readable, written, SchemaDirection.INPUT).assert().isEmpty()
        changes(readable, written, SchemaDirection.STORED).assert().isEmpty()
    }

    @Test
    fun `the mark removed adds a field for readers, and changes nothing a client sends or a record reads back`() {
        changes(written, readable, SchemaDirection.OUTPUT).assert()
            .containsExactly("ADDITIVE s.pin: field no longer write-only: its readers get it")
        changes(written, readable, SchemaDirection.INPUT).assert().isEmpty()
        changes(written, readable, SchemaDirection.STORED).assert().isEmpty()
        // Kept, either way: no change.
        changes(written, written, SchemaDirection.OUTPUT).assert().isEmpty()
        changes(readable, readable, SchemaDirection.OUTPUT).assert().isEmpty()
    }

    @Test
    fun `the mark removed from a published event's property at an unchanged revision breaks, and a raised one does not`() {
        val hidden = STRING + ("writeOnly" to true)
        val baseline = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, "pin" to hidden))
        val current = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, "pin" to STRING))
        val itemAdded = "$CART.events[ItemAdded].schema.pin"
        fun writeOnlyBreaks(current: Manifest) =
            ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }
                .filter { it.startsWith("BREAKING") && "write-only mark removed" in it }
        writeOnlyBreaks(current).assert().containsExactly(
            "BREAKING $itemAdded: a write-only mark removed from the event ItemAdded (pin) at revision 1, which the " +
                "published stream wow.shop.cart.state carries: during a rolling upgrade a node of the older code " +
                "removes the property from this event as it publishes it, for good. Raise the event's @Revision, with " +
                "its @Upgrade from revision 1: an older node does not publish an event of a revision it does not know",
        )
        writeOnlyBreaks(current.itemAdded { it.copyWith(revision = 2) }).assert().isEmpty()
        // The mark kept, or the property removed, takes nothing from the stream's subscribers.
        writeOnlyBreaks(baseline).assert().isEmpty()
        writeOnlyBreaks(BASELINE.def("shop.ItemAdded", schema("productId" to STRING))).assert().isEmpty()
    }

    @Test
    fun `a state's or an event's mark removed is recorded for its readers, and one added breaks them`() {
        val hidden = STRING + ("writeOnly" to true)
        val items = "items" to mapOf("type" to "array", "items" to STRING)
        fun shop(pin: Map<String, Any?>) = BASELINE
            .def("shop.CartState", schema(items, "pin" to pin))
            .def("shop.ItemAdded", schema("productId" to STRING, "pin" to pin))
        fun changes(baseline: Manifest, current: Manifest) =
            ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }
        changes(shop(hidden), shop(STRING)).assert().contains(
            "ADDITIVE $CART.state.pin: field no longer write-only: its readers get it",
            "ADDITIVE $CART.events[ItemAdded].schema.pin: field no longer write-only: its readers get it",
        )
        // A baseline from before the generator wrote the mark reads the same: reported, and recorded again once.
        changes(shop(STRING), shop(hidden)).assert().anyMatch {
            it.startsWith("BREAKING $CART.state.pin: field made write-only")
        }
    }

    @Test
    fun `below a property write-only on both sides its readers compare nothing, and a stored record still does`() {
        fun hidden(type: String) = mapOf(
            "type" to "object",
            "writeOnly" to true,
            "properties" to mapOf("a" to mapOf("type" to type)),
        )
        val old = schema("pin" to hidden("string"))
        val new = schema("pin" to hidden("integer"))
        changes(old, new, SchemaDirection.OUTPUT).assert().isEmpty()
        changes(old, new, SchemaDirection.STORED).assert().isNotEmpty()
    }

    @Test
    fun `a mark reached through a reference or a part is the property's`() {
        val ref = schema("pin" to mapOf("\$ref" to "#/\$defs/secret"))
        val part = schema("pin" to mapOf("allOf" to listOf(STRING, mapOf("writeOnly" to true))))
        fun changes(old: Map<String, Any?>, new: Map<String, Any?>, secret: Map<String, Any?>) =
            SchemaCompatibility(mapOf("t" to old, "secret" to STRING), mapOf("t" to new, "secret" to secret))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT).map { it.toString() }
        changes(ref, ref, STRING + ("writeOnly" to true)).assert()
            .containsExactly("BREAKING s.pin: field made write-only: its readers no longer get it")
        changes(readable, part, STRING).assert()
            .contains("BREAKING s.pin: field made write-only: its readers no longer get it")
        // And removed from what the baseline's reference marked.
        fun removed(old: Map<String, Any?>) =
            SchemaCompatibility(mapOf("t" to old, "secret" to STRING + ("writeOnly" to true)), mapOf("t" to readable))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT).map { it.toString() }
        removed(ref).assert().contains("ADDITIVE s.pin: field no longer write-only: its readers get it")
    }

    @Test
    fun `a write-only property added to a published event at an unchanged revision breaks, as the mark added does`() {
        val hidden = STRING + ("writeOnly" to true)
        val baseline = BASELINE.def("shop.ItemAdded", schema("productId" to STRING))
        val current = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, "pin" to hidden))
        fun published(current: Manifest) = ManifestCompatibility.compare(baseline, current).changes
            .map { it.toString() }.filter { "write-only" in it }
        published(current).assert().containsExactly(
            "BREAKING $CART.events[ItemAdded].schema.pin: a write-only property added to the event ItemAdded (pin) " +
                "at revision 1, which the published stream wow.shop.cart.state carries: during a rolling upgrade a " +
                "node of the older code publishes it as the newer nodes' events hold it. Raise the event's " +
                "@Revision, with its @Upgrade from revision 1: an older node does not publish an event of a " +
                "revision it does not know",
        )
        published(current.itemAdded { it.copyWith(revision = 2) }).assert().isEmpty()
    }

    @Test
    fun `a command's property made write-only is no reader's break, a schedule's command leaving it out as a read does`() {
        val hidden = STRING + ("writeOnly" to true)
        val baseline = BASELINE.def("shop.AddItem", schema("productId" to STRING, "pin" to STRING))
        val current = BASELINE.def("shop.AddItem", schema("productId" to STRING, "pin" to hidden))
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }.assert().isEmpty()
    }

    @Test
    fun `a published event's existing property made write-only through another allOf member breaks`() {
        val baseline = BASELINE.def("shop.ItemAdded", schema("productId" to STRING, "pin" to STRING))
        val marked = mapOf(
            "allOf" to listOf(
                schema("productId" to STRING, "pin" to STRING),
                mapOf("properties" to mapOf("pin" to mapOf("writeOnly" to true))),
            ),
        )
        val current = BASELINE.def("shop.ItemAdded", marked)
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }.assert().anyMatch {
            it.startsWith("BREAKING $CART.events[ItemAdded].schema.pin: a write-only mark added")
        }
    }
}
