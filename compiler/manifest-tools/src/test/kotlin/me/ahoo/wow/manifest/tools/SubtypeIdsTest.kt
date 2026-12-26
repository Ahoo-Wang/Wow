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
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.compat.SubtypeIds
import org.junit.jupiter.api.Test

/** Unit tests for [SubtypeIds] type-id extraction, pairing, cycle handling, and stored-field collection (#10491). */
class SubtypeIdsTest {
    private val bank = mapOf(
        "allOf" to listOf(
            mapOf("type" to "object", "properties" to mapOf("iban" to STRING)),
            mapOf(
                "type" to "object",
                "properties" to mapOf("kind" to mapOf("const" to "bank")),
                "required" to listOf("kind"),
            ),
        ),
    )

    @Test
    fun `a property that refers to itself through allOf ends the search for a type id and enters nothing`() {
        val loop = mapOf("\$ref" to "#/\$defs/shop.Loop")
        val union = mapOf("anyOf" to listOf(mapOf("type" to "object", "properties" to mapOf("kind" to loop)), bank))
        SubtypeIds.of(union, mapOf("shop.Loop" to mapOf("allOf" to listOf(loop)))).map { it.id }
            .assert().containsExactly("bank")
    }

    @Test
    fun `generator type-id allOf part handles defaultImpl without required, cyclic refs, and ignores non-discriminator parts (#8981)`() {
        listOf<(String) -> Map<String, Any?>>(
            { mapOf("type" to "string", "const" to it) },
            { mapOf("allOf" to listOf(mapOf("const" to it), STRING)) },
        ).forEach(::onlyKindNamesASubtype)
    }

    private fun onlyKindNamesASubtype(scheme: (String) -> Map<String, Any?>) {
        val defaultCard = mapOf(
            "allOf" to listOf(
                mapOf("type" to "object", "properties" to mapOf("scheme" to scheme("VISA"))),
                // defaultImpl discriminator has no `required`
                mapOf("type" to "object", "properties" to mapOf("kind" to mapOf("const" to "card"))),
                // non-discriminator parts that must be ignored
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("extra" to mapOf("const" to "x")),
                    "required" to listOf("other"),
                ),
                mapOf("type" to "object", "properties" to mapOf("tag" to mapOf("type" to "string"))),
                true,
            ),
        )
        val cyclicBank = mapOf("\$ref" to "#/\$defs/shop.CyclicBank")
        val defs = mapOf(
            "shop.CyclicBank" to mapOf(
                "allOf" to listOf(
                    cyclicBank,
                    mapOf("type" to "object", "properties" to mapOf("scheme" to scheme("SWIFT"))),
                    mapOf(
                        "type" to "object",
                        "properties" to mapOf("kind" to mapOf("const" to "bank")),
                        "required" to listOf("kind"),
                    ),
                ),
            ),
        )
        SubtypeIds.of(mapOf("anyOf" to listOf(defaultCard, cyclicBank)), defs).map { it.id }
            .assert().containsExactly("card", "bank")
    }

    @Test
    fun `isTypeId distinguishes const-only discriminator parts from one-value enums`() {
        SubtypeIds.isTypeId(mapOf("const" to "card")).assert().isTrue()
        SubtypeIds.isTypeId(mapOf("allOf" to listOf(mapOf("const" to "card"), STRING))).assert().isTrue()
        SubtypeIds.isTypeId(mapOf("type" to "string", "const" to "VISA")).assert().isFalse()
        SubtypeIds.isTypeId(STRING).assert().isFalse()
    }

    @Test
    fun `matchingSubtype picks the sole matching subtype when plain class holds required const or defaultImpl`() {
        val card = mapOf(
            "allOf" to listOf(
                mapOf("type" to "object", "properties" to mapOf("holder" to STRING)),
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("kind" to mapOf("const" to "card")),
                    "required" to listOf("kind"),
                ),
            ),
        )
        val union = SubtypeIds.of(mapOf("anyOf" to listOf(card, bank)), emptyMap())
        val plainWithRequired = mapOf(
            "type" to "object",
            "properties" to mapOf("kind" to mapOf("type" to "string", "const" to "card")),
            "required" to listOf("kind"),
        )
        SubtypeIds.matchingSubtype(plainWithRequired, emptyMap(), union, emptyMap())?.id.assert().isEqualTo("card")
        val plainUnknown = mapOf(
            "type" to "object",
            "properties" to mapOf("kind" to mapOf("type" to "string", "const" to "other")),
            "required" to listOf("kind"),
        )
        SubtypeIds.matchingSubtype(plainUnknown, emptyMap(), union, emptyMap()).assert().isNull()
    }
}
