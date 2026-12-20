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
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import org.junit.jupiter.api.Test

/**
 * Discriminated `oneOf` exclusivity across `allOf` members and `$ref`s (#7935): an alternative's required properties,
 * discriminator `const`/`enum` values, and effective JSON types are read across every resolved `allOf` member.
 */
class DiscriminatedOneOfCompatibilityTest {
    private val kind = { value: String -> mapOf("const" to value) }

    private val card = mapOf(
        "type" to "object",
        "properties" to mapOf("kind" to kind("card"), "number" to STRING),
        "required" to listOf("kind"),
    )
    private val bank = mapOf(
        "type" to "object",
        "properties" to mapOf("kind" to kind("bank"), "iban" to STRING),
        "required" to listOf("kind"),
    )
    private val walletByAllOf = mapOf(
        "allOf" to listOf(
            mapOf("type" to "object", "properties" to mapOf("walletId" to STRING)),
            mapOf(
                "type" to "object",
                "properties" to mapOf("kind" to kind("wallet")),
                "required" to listOf("kind"),
            ),
        ),
    )

    private fun command(schema: Map<String, Any?>, extraDefs: Map<String, Any?> = emptyMap()): Manifest =
        BASELINE.def("shop.AddItem", schema).let { it.copyWith(defs = it.defs + extraDefs) }

    private fun oneOf(vararg alternatives: Any?) = mapOf("oneOf" to listOf(*alternatives))

    private fun changes(baseline: Manifest, current: Manifest): List<String> =
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

    @Test
    fun `a discriminated alternative added at the top level stays additive`() {
        val baseline = command(oneOf(card, bank))
        val wallet = mapOf(
            "type" to "object",
            "properties" to mapOf("kind" to kind("wallet"), "walletId" to STRING),
            "required" to listOf("kind"),
        )
        changes(baseline, command(oneOf(card, bank, wallet))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[2]: alternative added",
        )
    }

    @Test
    fun `a discriminated alternative added through an allOf member stays additive`() {
        val baseline = command(oneOf(card, bank))
        changes(baseline, command(oneOf(card, bank, walletByAllOf))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[2]: alternative added",
        )
    }

    @Test
    fun `discriminators split across referenced allOf members or merged with ref siblings stay additive`() {
        val defs = mapOf(
            "shop.PaymentBase" to mapOf(
                "type" to "object",
                "properties" to mapOf("kind" to mapOf("enum" to listOf("card", "bank", "wallet", "cash"))),
                "required" to listOf("kind"),
            ),
        )
        // Required + broad enum live in $ref base; const lives in the second allOf member.
        val walletSplit = mapOf(
            "allOf" to listOf(
                mapOf("\$ref" to Manifest.schemaRef("shop.PaymentBase")),
                mapOf("properties" to mapOf("kind" to kind("wallet"), "walletId" to STRING)),
            ),
        )
        // Sibling `properties.kind` merged with $ref's `properties.kind` into an `allOf` by SchemaShapes.withSiblings.
        val cashSibling = mapOf(
            "\$ref" to Manifest.schemaRef("shop.PaymentBase"),
            "properties" to mapOf("kind" to kind("cash")),
        )
        val baseline = command(oneOf(card, bank), defs)
        changes(baseline, command(oneOf(card, bank, walletSplit, cashSibling), defs)).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[2]: alternative added",
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[3]: alternative added",
        )
    }

    @Test
    fun `an allOf alternative whose discriminator overlaps or is not required is still breaking`() {
        val overlapping = mapOf(
            "allOf" to listOf(
                mapOf("type" to "object", "properties" to mapOf("extra" to STRING)),
                mapOf("properties" to mapOf("kind" to kind("card")), "required" to listOf("kind")),
            ),
        )
        val optionalKind = mapOf(
            "allOf" to listOf(
                mapOf("type" to "object", "properties" to mapOf("kind" to kind("wallet"))),
            ),
        )
        val baseline = command(oneOf(card, bank))
        changes(baseline, command(oneOf(card, bank, overlapping))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[2]: alternative added",
            "BREAKING $CART.commands[AddItem].schema.oneOf[2]: alternative overlaps alternative 0: " +
                "a value both accept is refused",
        )
        changes(baseline, command(oneOf(card, bank, optionalKind))).assert().contains(
            "BREAKING $CART.commands[AddItem].schema.oneOf[2]: alternative overlaps alternative 0: " +
                "a value both accept is refused",
            "BREAKING $CART.commands[AddItem].schema.oneOf[2]: alternative overlaps alternative 1: " +
                "a value both accept is refused",
        )
    }

    @Test
    fun `effective types across allOf intersect number with integer and separate disjoint types`() {
        val intSchema = mapOf("type" to "integer")
        val strSchema = mapOf("type" to "string")
        val allOfString = mapOf("allOf" to listOf(mapOf("type" to "string"), mapOf("minLength" to 1)))
        val numberAndInt = mapOf("allOf" to listOf(mapOf("type" to "number"), mapOf("type" to "integer")))
        val impossible = mapOf("allOf" to listOf(mapOf("type" to "string"), mapOf("type" to "integer")))
        val falseMember = mapOf("allOf" to listOf(mapOf("type" to "integer"), false))

        // Disjoint type in allOf does not overlap integer.
        changes(command(oneOf(intSchema)), command(oneOf(intSchema, allOfString))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[1]: alternative added",
        )
        // Intersecting number with integer yields integer -> still overlaps integer, does not overlap string.
        changes(command(oneOf(intSchema)), command(oneOf(intSchema, numberAndInt))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[1]: alternative added",
            "BREAKING $CART.commands[AddItem].schema.oneOf[1]: alternative overlaps alternative 0: " +
                "a value both accept is refused",
        )
        changes(command(oneOf(strSchema)), command(oneOf(strSchema, numberAndInt))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[1]: alternative added",
        )
        // Unsatisfiable allOf (disjoint types or `false` member) overlaps nothing, even beside an unconstrained schema.
        val unconstrained = emptyMap<String, Any?>()
        changes(command(oneOf(intSchema)), command(oneOf(intSchema, impossible, falseMember))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[1]: alternative added",
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[2]: alternative added",
        )
        changes(command(oneOf(unconstrained)), command(oneOf(unconstrained, falseMember))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[1]: alternative added",
        )
        changes(command(oneOf(falseMember)), command(oneOf(falseMember, unconstrained))).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[1]: alternative added",
        )
    }

    @Test
    fun `output oneOf and recursive allOf refs resolve discriminators without false overlaps or cycles`() {
        // Output direction: dropping an allOf-discriminated alternative must not falsely claim remaining `card` overlaps it.
        val outputChanges = SchemaCompatibility(emptyMap(), emptyMap())
            .compareInline("response", oneOf(card, walletByAllOf), oneOf(card), SchemaDirection.OUTPUT)
            .map { it.toString() }
        outputChanges.assert().containsExactly(
            "ADDITIVE response.oneOf[1]: alternative no longer produced",
        )

        // Recursive $ref inside allOf terminates safely and still reads the discriminator.
        val defs = mapOf(
            "shop.RecursiveWallet" to mapOf(
                "allOf" to listOf(
                    mapOf("\$ref" to Manifest.schemaRef("shop.RecursiveWallet")),
                    mapOf("type" to "object", "properties" to mapOf("kind" to kind("wallet")), "required" to listOf("kind")),
                ),
            ),
        )
        val baseline = command(oneOf(card, bank), defs)
        val current = command(oneOf(card, bank, mapOf("\$ref" to Manifest.schemaRef("shop.RecursiveWallet"))), defs)
        changes(baseline, current).assert().containsExactly(
            "ADDITIVE $CART.commands[AddItem].schema.oneOf[2]: alternative added",
        )
    }
}
