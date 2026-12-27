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
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import org.junit.jupiter.api.Test

/**
 * A `@Sensitive` value and a write-only property of a subtype, in an event a stream publishes, are at the place of the
 * subtype's type id: whatever its class is called, and wherever a generator revision writes it (#10484). What an older
 * node masks or removes is told by the value's type id and property, so none of these is a value it does not know of.
 */
class SubtypePlacesCompatibilityTest {
    private val nullType = mapOf("type" to "null")

    private fun ref(key: String) = mapOf("\$ref" to Manifest.schemaRef(key))

    /** The object of a card, with a property to mask and one no read gives, and [more]. */
    private fun card(vararg more: Pair<String, Any?>) =
        schema("number" to SENSITIVE, "pin" to HIDDEN, *more, required = listOf("number", "pin"))

    private val cash = schema("amount" to STRING, required = listOf("amount"))

    /** The subtype [id] of [type] as revision 2 wrote it: [own] and the part of its type id. */
    private fun apart(type: String, id: String, own: Map<String, Any?>) = mapOf(
        "allOf" to listOf(
            own + (CLASS_KEYWORD to type),
            schema("kind" to mapOf("const" to id), required = listOf("kind")),
        ),
        CLASS_KEYWORD to type,
    )

    /** The subtype [id] of [type] as revision 3 writes it: [own] with the type id among its properties. */
    private fun flat(type: String, id: String, own: Map<String, Any?>): Map<String, Any?> = own + mapOf(
        "properties" to own["properties"] as Map<*, *> + ("kind" to mapOf("const" to id)),
        "required" to own["required"] as List<*> + "kind",
        CLASS_KEYWORD to type,
    )

    private fun union(vararg alternatives: Any?, typeId: Map<String, String> = mapOf("property" to "kind")) =
        mapOf("anyOf" to alternatives.toList(), SchemaDialect.TYPE_ID to typeId, CLASS_KEYWORD to "shop.Pay")

    /** The service whose event holds [payment], with the definitions it refers to. */
    private fun paid(payment: Any?, vararg defs: Pair<String, Map<String, Any?>>): Manifest = defs.fold(
        BASELINE.def(
            "shop.ItemAdded",
            schema("payment" to payment, required = listOf("payment")) + (CLASS_KEYWORD to "shop.ItemAdded"),
        ),
    ) { manifest, (key, definition) -> manifest.def(key, definition) }

    private fun assertUnchanged(before: Manifest, after: Manifest, case: String) {
        val report = ManifestCompatibility.compare(before, after)
        report.failed.assert().describedAs("$case: ${report.render()}").isFalse()
    }

    private val defs = arrayOf(
        "shop.Pay" to union(ref("shop.Pay.Card"), ref("shop.Pay.Cash")),
        "shop.Pay.Card" to flat("shop.Pay\$Card", "card", card()),
        "shop.Pay.Cash" to flat("shop.Pay\$Cash", "cash", cash),
    )

    @Test
    fun `subtypes written in place, then as definitions, hold what they held`() {
        val inPlace = mapOf(
            "anyOf" to listOf(apart("shop.Pay\$Card", "card", card()), apart("shop.Pay\$Cash", "cash", cash)),
            CLASS_KEYWORD to "shop.Pay",
        )
        assertUnchanged(paid(inPlace), paid(ref("shop.Pay"), *defs), "in place")
        // The order of the subtypes, by which an alternative in place was named, tells nothing of them.
        val reordered = inPlace + ("anyOf" to (inPlace["anyOf"] as List<*>).reversed())
        assertUnchanged(paid(reordered), paid(ref("shop.Pay"), *defs), "in place, in another order")
        assertUnchanged(
            paid(mapOf("anyOf" to listOf(nullType) + inPlace["anyOf"] as List<*>)),
            paid(mapOf("anyOf" to listOf(nullType, ref("shop.Pay"))), *defs),
            "nullable",
        )
    }

    @Test
    fun `a type of one subtype holds what it held, as an allOf and as an anyOf of it`() {
        val before = mapOf(
            "allOf" to listOf(apart("shop.Pay\$Card", "card", card())),
            CLASS_KEYWORD to "shop.Pay",
        )
        val now = arrayOf(
            "shop.Pay" to union(ref("shop.Pay.Card")),
            "shop.Pay.Card" to flat("shop.Pay\$Card", "card", card()),
        )
        assertUnchanged(paid(before), paid(ref("shop.Pay"), *now), "one subtype")
        assertUnchanged(
            paid(mapOf("anyOf" to listOf(nullType, before))),
            paid(mapOf("anyOf" to listOf(nullType, ref("shop.Pay"))), *now),
            "one subtype, nullable",
        )
    }

    @Test
    fun `adding a second subtype does not report the first subtype's sensitive or write-only fields as newly added`() {
        val one = arrayOf(
            "shop.Pay" to union(ref("shop.Pay.Card")),
            "shop.Pay.Card" to flat("shop.Pay\$Card", "card", card()),
        )
        val changes = ManifestCompatibility.compare(paid(ref("shop.Pay"), *one), paid(ref("shop.Pay"), *defs))
            .changes.map { it.toString() }
        changes.assert().noneMatch { it.contains("@Sensitive") || it.contains("write-only") }
    }

    @Test
    fun `a wrapped subtype holds what it held, in place and as a definition`() {
        fun wrapped(type: String, id: String, own: Map<String, Any?>) =
            schema(id to own + (CLASS_KEYWORD to type), required = listOf(id)) + (CLASS_KEYWORD to type)
        val card = wrapped("shop.Pay\$Card", "card", card())
        val cash = wrapped("shop.Pay\$Cash", "cash", cash)
        assertUnchanged(
            paid(mapOf("anyOf" to listOf(card, cash), CLASS_KEYWORD to "shop.Pay")),
            paid(
                ref("shop.Pay"),
                "shop.Pay" to union(ref("shop.Pay.Card"), ref("shop.Pay.Cash"), typeId = mapOf("wrapper" to "object")),
                "shop.Pay.Card" to card,
                "shop.Pay.Cash" to cash,
            ),
            "wrapped",
        )
    }

    @Test
    fun `a subtype whose class is renamed under its type id holds what it held`() {
        val renamed = arrayOf(
            "shop.Pay" to union(ref("shop.Pay.CreditCard"), ref("shop.Pay.Cash")),
            "shop.Pay.CreditCard" to flat("shop.Pay\$CreditCard", "card", card()),
            "shop.Pay.Cash" to flat("shop.Pay\$Cash", "cash", cash),
        )
        assertUnchanged(paid(ref("shop.Pay"), *defs), paid(ref("shop.Pay"), *renamed), "renamed")
    }

    @Test
    fun `a value a subtype gains is named by its type id, and so is a mark it loses`() {
        fun changes(card: Map<String, Any?>) = ManifestCompatibility.compare(
            paid(ref("shop.Pay"), *defs),
            paid(ref("shop.Pay"), *defs, "shop.Pay.Card" to flat("shop.Pay\$Card", "card", card)),
        ).changes.map { it.toString().substringBefore(" the event") }
        changes(card("holder" to SENSITIVE, "code" to HIDDEN)).assert().contains(
            "BREAKING $PAYMENT.anyOf[card].holder: a @Sensitive value added to",
            "BREAKING $PAYMENT.anyOf[card].code: a write-only property added to",
        )
        changes(card("pin" to STRING)).assert()
            .contains("BREAKING $PAYMENT.anyOf[card].pin: a write-only mark removed from")
    }

    private companion object {
        const val PAYMENT = "$CART.events[ItemAdded].schema.payment"

        val HIDDEN = STRING + ("writeOnly" to true)

        val SENSITIVE = mapOf(
            "type" to "string",
            "x-wow-sensitive" to mapOf("level" to "confidential"),
            "x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 0),
        )
    }
}
