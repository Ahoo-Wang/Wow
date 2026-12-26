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
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import org.junit.jupiter.api.Test

/**
 * A `@Sensitive` value newly held by an event a stream publishes, at an unchanged revision, breaks the stream's
 * promise during a rolling upgrade (#7298): a node of the older code publishes the newer event with the value raw.
 * Each way the value can appear is held: a property marked, one in an added object, under an array or a map, in an
 * added alternative or `allOf` member, and through a definition that gained it, each event that shares it named.
 */
class PublishedSensitiveCompatibilityTest {
    private val itemAdded = "$CART.events[ItemAdded].schema"

    /** The breaking changes of a `@Sensitive` value added, as the check prints them, of [baseline] to [current]. */
    private fun sensitive(current: Manifest, baseline: Manifest = BASELINE): List<String> =
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }
            .filter { it.startsWith("BREAKING") && "a @Sensitive value added" in it }
            .map { it.substringBefore(": ") }

    /** The baseline with `shop.ItemAdded` holding [properties] beside its `productId`. */
    private fun itemAddedWith(vararg properties: Pair<String, Any?>): Manifest =
        BASELINE.def("shop.ItemAdded", schema("productId" to STRING, *properties, required = listOf("productId")))

    @Test
    fun `a marked property added is a sensitive value, named with the event, its path, the topic and the way out`() {
        val changes = ManifestCompatibility.compare(BASELINE, itemAddedWith("card" to SENSITIVE)).changes
            .map { it.toString() }
        changes.assert().contains(
            "BREAKING $itemAdded.card: a @Sensitive value added to the event ItemAdded (card) at revision 1, which " +
                "the published stream wow.shop.cart.state carries: during a rolling upgrade a node of the older code " +
                "publishes this event with the value raw, as it does not know to mask it. Raise the event's " +
                "@Revision, with its @Upgrade from revision 1: an older node does not publish an event of a revision " +
                "it does not know",
        )
    }

    @Test
    fun `a sensitive value in an added object is one, though the object is not marked`() {
        sensitive(itemAddedWith("payment" to schema("card" to SENSITIVE, "method" to STRING))).assert()
            .containsExactly("BREAKING $itemAdded.payment.card")
    }

    @Test
    fun `a sensitive value under an array's items is one`() {
        val lines = mapOf("type" to "array", "items" to schema("sku" to STRING, "card" to SENSITIVE))
        sensitive(itemAddedWith("lines" to lines)).assert().containsExactly("BREAKING $itemAdded.lines[].card")
    }

    @Test
    fun `a sensitive value at a tuple's position is one, as a WRAPPER_ARRAY subtype is written`() {
        // `[type id, value]`, whose schema is `prefixItems` (#7529): the walk the masks take, which this gate missed.
        val shape = mapOf("type" to "array", "prefixItems" to listOf(STRING, schema("code" to SENSITIVE)))
        sensitive(itemAddedWith("shape" to shape)).assert().containsExactly("BREAKING $itemAdded.shape[1].code")
    }

    @Test
    fun `a sensitive value below a key no walk reads is one, its place marked so that no property name spells it`() {
        // #7691: a property's name is a query path segment, which takes no `<`, so a key's place cannot be a property's.
        val card = schema("number" to SENSITIVE)
        mapOf(
            "patternProperties" to mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to card)),
            "x-vendor-cards" to mapOf("type" to "object", "x-vendor-cards" to card),
            "allOf" to mapOf("allOf" to card),
            "items" to mapOf("type" to "array", "items" to listOf(card)),
        ).forEach { (key, cards) ->
            sensitive(itemAddedWith("cards" to cards)).assert().describedAs(key)
                .containsExactly("BREAKING $itemAdded.cards<$key>")
        }
        // A property of that name is another place.
        val named = schema("patternProperties" to schema("number" to SENSITIVE))
        sensitive(itemAddedWith("cards" to named)).assert()
            .containsExactly("BREAKING $itemAdded.cards.patternProperties.number")
    }

    @Test
    fun `a property named as a value-holding keyword, or a keyword of a kind no type names, is below a key`() {
        val named = mapOf("type" to "object", "if" to schema("default" to SENSITIVE))
        sensitive(itemAddedWith("cards" to named)).assert().containsExactly("BREAKING $itemAdded.cards<if>")
        val typed = mapOf("type" to "array", "items" to STRING, "properties" to mapOf("number" to SENSITIVE))
        sensitive(itemAddedWith("cards" to typed)).assert().contains("BREAKING $itemAdded.cards<properties>")
    }

    @Test
    fun `a sensitive value the baseline holds below a key no walk reads is compared by its place too`() {
        val below = mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to schema("number" to SENSITIVE)))
        val baseline = itemAddedWith("cards" to below)
        // Held there still, or gone: no value an older node does not know of.
        sensitive(baseline, baseline).assert().isEmpty()
        sensitive(itemAddedWith("cards" to STRING), baseline).assert().isEmpty()
        // Moved where a walk reads it: a place the baseline does not hold, which a node of a build that let the
        // baseline pass, before #7691, answers and publishes raw.
        sensitive(itemAddedWith("cards" to schema("number" to SENSITIVE)), baseline).assert()
            .containsExactly("BREAKING $itemAdded.cards.number")
    }

    @Test
    fun `a sensitive value of a map's values is one`() {
        val meta = mapOf("type" to "object", "additionalProperties" to SENSITIVE)
        sensitive(itemAddedWith("meta" to meta)).assert().containsExactly("BREAKING $itemAdded.meta{}")
    }

    @Test
    fun `a sensitive value in an added alternative of a polymorphic type is one, named by its definition`() {
        val cash = schema("amount" to STRING)
        val card = schema("amount" to STRING, "number" to SENSITIVE)
        val baseline = itemAddedWith("payment" to mapOf("oneOf" to listOf(ref("shop.Cash"))))
            .def("shop.Cash", cash)
        val current = itemAddedWith("payment" to mapOf("oneOf" to listOf(ref("shop.Cash"), ref("shop.Card"))))
            .def("shop.Cash", cash).def("shop.Card", card)
        sensitive(current, baseline).assert().containsExactly("BREAKING $itemAdded.payment.oneOf[shop.Card].number")
        // anyOf, as a sealed type may be written, likewise, and an alternative written in place by its position.
        val anyOf = itemAddedWith("payment" to mapOf("anyOf" to listOf(ref("shop.Cash"), ref("shop.Card"))))
            .def("shop.Cash", cash).def("shop.Card", card)
        val anyOfBaseline = itemAddedWith("payment" to mapOf("anyOf" to listOf(ref("shop.Cash"), ref("shop.Cash"))))
            .def("shop.Cash", cash)
        sensitive(anyOf, anyOfBaseline).assert()
            .containsExactly("BREAKING $itemAdded.payment.anyOf[shop.Card].number")
        val inPlace = itemAddedWith("payment" to mapOf("oneOf" to listOf(ref("shop.Cash"), card)))
            .def("shop.Cash", cash)
        sensitive(inPlace, baseline).assert().containsExactly("BREAKING $itemAdded.payment.oneOf[1].number")
        // An anyOf of one alternative is still an alternative, a hand-written schema's.
        val single = itemAddedWith("payment" to mapOf("anyOf" to listOf(ref("shop.Card")))).def("shop.Card", card)
        sensitive(single).assert().containsExactly("BREAKING $itemAdded.payment.anyOf[shop.Card].number")
        // A nullable value is its value, including an annotated or list-typed null alternative.
        val nullable = itemAddedWith("payment" to mapOf("anyOf" to listOf(mapOf("type" to "null"), ref("shop.Card"))))
            .def("shop.Card", card)
        sensitive(nullable).assert().containsExactly("BREAKING $itemAdded.payment.number")
        val annotatedNull = itemAddedWith(
            "payment" to mapOf(
                "anyOf" to listOf(mapOf("type" to "null", "description" to "absent"), ref("shop.Card")),
            ),
        ).def("shop.Card", card)
        sensitive(annotatedNull).assert().containsExactly("BREAKING $itemAdded.payment.number")
    }

    @Test
    fun `a sensitive value of an added allOf member is one, in place`() {
        val current = BASELINE.def(
            "shop.ItemAdded",
            mapOf("allOf" to listOf(schema("productId" to STRING), schema("card" to SENSITIVE))),
        )
        sensitive(current).assert().containsExactly("BREAKING $itemAdded.card")
    }

    @Test
    fun `a definition that gains a sensitive value names it in each event that refers to it`() {
        val paid = EventManifest(name = "Paid", schema = Manifest.schemaRef("shop.Paid"))
        fun shared(customer: Map<String, Any?>) = itemAddedWith("customer" to ref("shop.Customer"))
            .cart { it.copyWith(events = it.events + paid) }
            .def("shop.Paid", schema("customer" to ref("shop.Customer")))
            .def("shop.Customer", customer)
        sensitive(shared(schema("name" to STRING, "phone" to SENSITIVE)), shared(schema("name" to STRING)))
            .assert().containsExactlyInAnyOrder(
                "BREAKING $itemAdded.customer.phone",
                "BREAKING $CART.events[Paid].schema.customer.phone",
            )
        // A recursive definition ends.
        val node = schema("next" to ref("shop.Node"), "secret" to SENSITIVE)
        sensitive(itemAddedWith("node" to ref("shop.Node")).def("shop.Node", node)).assert()
            .containsExactly("BREAKING $itemAdded.node.secret")
    }

    @Test
    fun `an event whose whole body is marked is one sensitive value, the body`() {
        val keywords = SENSITIVE.filterKeys { it.startsWith("x-wow-") }
        val marked = BASELINE.def("shop.ItemAdded", schema("productId" to STRING) + keywords)
        val changes = ManifestCompatibility.compare(BASELINE, marked).changes.map { it.toString() }
            .filter { "a @Sensitive value added" in it }
        changes.assert().hasSize(1)
        changes.single().assert()
            .startsWith("BREAKING $itemAdded: a @Sensitive value added to the event ItemAdded (its body)")
    }

    @Test
    fun `a raised revision, an unpublished aggregate and an unchanged value break nothing of it`() {
        val marked = itemAddedWith("card" to SENSITIVE)
        sensitive(marked.itemAdded { it.copyWith(revision = 2) }).assert().isEmpty()
        val unpublished = BASELINE.context { it.copyWith(published = emptyList()) }
        sensitive(marked.context { it.copyWith(published = emptyList()) }, unpublished).assert().isEmpty()
        sensitive(marked, marked).assert().isEmpty()
    }

    @Test
    fun `a stream the baseline published counts, as its older nodes are the baseline's code`() {
        val current = itemAddedWith("card" to SENSITIVE).context { it.copyWith(published = emptyList()) }
        sensitive(current).assert().containsExactly("BREAKING $itemAdded.card")
    }

    private companion object {
        val SENSITIVE = mapOf(
            "type" to "string",
            "x-wow-sensitive" to mapOf("level" to "confidential"),
            "x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 0),
        )

        fun ref(key: String) = mapOf("\$ref" to Manifest.schemaRef(key))
    }
}
