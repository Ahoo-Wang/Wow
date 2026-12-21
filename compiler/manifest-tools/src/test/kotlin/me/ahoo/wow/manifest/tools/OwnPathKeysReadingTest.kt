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
import me.ahoo.wow.manifest.tools.compat.EventTombstones
import me.ahoo.wow.manifest.tools.compat.OwnPathKeys
import org.junit.jupiter.api.Test

/**
 * [OwnPathKeys] on schemas written as the generator writes a `@JsonTypeInfo` type (#8980): where the baseline tells no
 * alternative of the union a key's values are read as, the key is read as it is.
 */
class OwnPathKeysReadingTest {
    /** A subtype: its [properties], and its type id [id] at [at], which it requires. */
    private fun subtype(id: String, vararg properties: Pair<String, Any?>, at: String = KIND): Map<String, Any?> =
        mapOf(
            ALL_OF to listOf(
                mapOf(TYPE to OBJECT, PROPERTIES to properties.toMap()),
                mapOf(
                    TYPE to OBJECT,
                    PROPERTIES to mapOf(at to mapOf(CONST to id)),
                    REQUIRED to listOf(at),
                ),
            ),
        )

    private fun body(payment: Any?): Map<String, Any?> =
        mapOf(TYPE to OBJECT, PROPERTIES to mapOf("payment" to payment))

    private fun one(subtype: Map<String, Any?>): Map<String, Any?> = mapOf(ALL_OF to listOf(subtype))

    private fun union(vararg subtypes: Map<String, Any?>): Map<String, Any?> = mapOf(ANY_OF to subtypes.toList())

    private fun read(fields: Map<String, Any?>, old: Any?, new: Any?): Map<String, String> {
        val defs = mapOf("Old" to old, "New" to new)
        return OwnPathKeys.read(fields, emptyMap(), "#/\$defs/Old", defs, "#/\$defs/New", defs)
    }

    private val number = mapOf(NUMBER to STRING)
    private val grown = body(union(subtype("bank", "iban" to STRING), subtype("card", "holder" to STRING)))

    @Test
    fun `a key the one subtype kept is read as its`() {
        read(number, body(one(subtype("card", "holder" to STRING))), grown)
            .assert().isEqualTo(mapOf(NUMBER to CARD_NUMBER))
    }

    @Test
    fun `a one subtype whose type id is not at the union's place tells none`() {
        read(number, body(one(subtype("card", "holder" to STRING, at = "type"))), grown).assert().isEmpty()
    }

    @Test
    fun `a one subtype the union no longer has tells none`() {
        val visa = body(union(subtype("bank", "iban" to STRING), subtype("visa", "holder" to STRING)))
        read(number, body(one(subtype("card", "holder" to STRING))), visa).assert().isEmpty()
    }

    @Test
    fun `a class whose property at the type id's place holds no subtype's type id tells none`() {
        val integer = body(mapOf(TYPE to OBJECT, PROPERTIES to mapOf(KIND to mapOf(TYPE to "integer"))))
        read(number, integer, grown).assert().isEmpty()
        val visa = body(mapOf(TYPE to OBJECT, PROPERTIES to mapOf(KIND to mapOf(CONST to "visa"))))
        read(number, visa, grown).assert().isEmpty()
    }

    @Test
    fun `a wrapper array's value at the body's root is read at its position`() {
        val wrapper = { id: String ->
            mapOf(TYPE to "array", PREFIX_ITEMS to listOf(mapOf(CONST to id), mapOf(TYPE to OBJECT)))
        }
        val fields = mapOf("[1].number" to STRING, "anyOf[[0]=\"bank\"][1].iban" to STRING)
        read(fields, one(wrapper("card")), union(wrapper("bank"), wrapper("card")))
            .assert().isEqualTo(mapOf("[1].number" to "anyOf[[0]=\"card\"][1].number"))
    }

    @Test
    fun `a wrapper array's kept type id below the root is read at its position`() {
        val wrapper = { id: String ->
            mapOf(TYPE to "array", PREFIX_ITEMS to listOf(mapOf(CONST to id), mapOf(TYPE to OBJECT)))
        }
        val grownArray = body(union(wrapper("bank"), wrapper("card")))
        val fields = mapOf("payment[0]" to mapOf(CONST to "card"), "payment[1].number" to STRING)
        read(fields, grownArray, grownArray).assert().isEqualTo(
            mapOf(
                "payment[0]" to "payment.anyOf[[0]=\"card\"][0]",
                "payment[1].number" to "payment.anyOf[[0]=\"card\"][1].number",
            ),
        )
    }

    @Test
    fun `a key moved onto one the baseline keeps already stays where it is`() {
        val old = body(one(subtype("card", "holder" to STRING)))
        val defs = mapOf("Old" to old, "New" to grown)
        val prior = mapOf(NUMBER to STRING, CARD_NUMBER to mapOf(TYPE to "integer"))
        val (fields, _) = EventTombstones.nextRemoved("#/\$defs/Old", "#/\$defs/New", defs, defs, prior, emptyMap())
        fields.assert().isEqualTo(prior)
    }

    companion object {
        private const val ALL_OF = "allOf"
        private const val ANY_OF = "anyOf"
        private const val TYPE = "type"
        private const val OBJECT = "object"
        private const val PROPERTIES = "properties"
        private const val REQUIRED = "required"
        private const val CONST = "const"
        private const val PREFIX_ITEMS = "prefixItems"
        private const val KIND = "kind"
        private const val NUMBER = "payment.number"
        private const val CARD_NUMBER = "payment.anyOf[kind=\"card\"].number"
        private val STRING = mapOf(TYPE to "string")
    }
}
