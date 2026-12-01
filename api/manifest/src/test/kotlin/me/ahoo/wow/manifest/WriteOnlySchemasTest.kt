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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * Where a write-only property sits and whether a node can remove it by its name ([WriteOnlySchemas], #7711): the
 * shapes refused, the gate's places and the writer's removal, at any depth and through references.
 */
class WriteOnlySchemasTest {
    private val pin = mapOf("type" to "string", "writeOnly" to true)
    private val string = mapOf("type" to "string")

    private fun obj(vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "properties" to mapOf(*properties))

    private fun ref(key: String) = Manifest.refSchema(key)

    @Test
    fun `a shape where the removal is decided has no problem, at any depth`() {
        val defs = mapOf(
            "a.Card" to obj("cvv" to pin, "last4" to string),
            "a.Wallet" to obj(
                "pin" to pin,
                "card" to ref("a.Card"),
                "cards" to mapOf("type" to "array", "items" to ref("a.Card")),
                "byKey" to mapOf("type" to "object", "additionalProperties" to ref("a.Card")),
                "tuple" to mapOf("type" to "array", "prefixItems" to listOf(string, ref("a.Card"))),
                "either" to mapOf("anyOf" to listOf(mapOf("type" to "null"), ref("a.Card"))),
                "agreed" to mapOf("oneOf" to listOf(obj("code" to pin, "a" to string), obj("code" to pin))),
            ),
            "a.Node" to obj("name" to string, "next" to ref("a.Node")),
        )
        WriteOnlySchemas.problems(ref("a.Wallet"), defs).assert().isEmpty()
        // A recursive type that holds none is no problem.
        WriteOnlySchemas.problems(ref("a.Node"), defs).assert().isEmpty()
    }

    @Test
    fun `each undecided shape is named by its place, below a root, with the way out`() {
        val written = obj("code" to pin)
        val readable = obj("code" to string)
        val defs = mapOf(
            "a.Readable" to readable,
            "a.Loop" to obj("secret" to pin, "children" to mapOf("type" to "array", "items" to ref("a.Loop"))),
        )
        fun problems(schema: Map<String, Any?>) =
            WriteOnlySchemas.problems(obj("value" to schema), defs, "state").single()
        problems(mapOf("oneOf" to listOf(written, readable))).assert()
            .startsWith("state.value: its alternatives or parts disagree on whether code is write-only")
            .endsWith("mark it write-only in each, or in none")
        problems(mapOf("allOf" to listOf(written, readable))).assert().contains("state.value", "disagree", "code")
        problems(ref("a.Readable") + ("properties" to mapOf("code" to pin))).assert().contains("disagree", "code")
        problems(written + ("additionalProperties" to true)).assert()
            .startsWith("state.value: the write-only code is in an object that holds other names")
        problems(mapOf("anyOf" to listOf(written, emptyMap<String, Any?>()))).assert().contains("holds other names")
        problems(mapOf("anyOf" to listOf(written, mapOf("type" to "object")))).assert().contains("holds other names")
        problems(ref("a.Loop")).assert()
            .isEqualTo(
                "state.value.children[]: the recursive type a.Loop holds the write-only secret, which no node " +
                    "removes below the recursion; keep it out of the recursive type, or hold the tree flat",
            )
        // At the root, by its name.
        WriteOnlySchemas.problems(written + ("additionalProperties" to true), defs).single().assert()
            .startsWith("the root:")
        // Below a write-only property nothing is asked: its value is never given.
        val hidden = pin + mapOf("type" to "object", "additionalProperties" to true)
        WriteOnlySchemas.problems(obj("hidden" to hidden), defs).assert().isEmpty()
    }

    @Test
    fun `the gate's places are every property's path, with whether it is write-only`() {
        val defs = mapOf("a.Card" to obj("cvv" to pin, "last4" to string))
        val schema = obj(
            "pin" to pin,
            "card" to ref("a.Card"),
            "cards" to mapOf("type" to "array", "items" to ref("a.Card")),
            "byKey" to mapOf("type" to "object", "additionalProperties" to ref("a.Card")),
        )
        WriteOnlySchemas.places(schema, defs).assert().isEqualTo(
            mapOf(
                "pin" to true,
                "card" to false,
                "card.cvv" to true,
                "card.last4" to false,
                "cards" to false,
                "cards[].cvv" to true,
                "cards[].last4" to false,
                "byKey" to false,
                "byKey{}.cvv" to true,
                "byKey{}.last4" to false,
            ),
        )
    }

    @Test
    fun `the writer's removal names each object's write-only properties, and none where there is none`() {
        val defs = mapOf("a.Card" to obj("cvv" to pin, "last4" to string), "a.Plain" to obj("a" to string))
        val removal = WriteOnlySchemas.removal(
            obj(
                "pin" to pin,
                "card" to ref("a.Card"),
                "cards" to mapOf("type" to "array", "prefixItems" to listOf(ref("a.Card"), ref("a.Plain"))),
                "byKey" to mapOf("type" to "object", "additionalProperties" to ref("a.Card")),
                "plain" to ref("a.Plain"),
                "agreed" to mapOf("oneOf" to listOf(obj("code" to pin, "x" to ref("a.Card")), obj("x" to ref("a.Card")))),
            ),
            defs,
        )
        val card = WriteOnlySchemas.Removal(setOf("cvv"), emptyMap(), null, null)
        removal.assert().isEqualTo(
            WriteOnlySchemas.Removal(
                names = setOf("pin"),
                properties = mapOf(
                    "card" to card,
                    "cards" to WriteOnlySchemas.Removal(emptySet(), emptyMap(), card, null),
                    "byKey" to WriteOnlySchemas.Removal(emptySet(), emptyMap(), null, card),
                    "agreed" to WriteOnlySchemas.Removal(setOf("code"), mapOf("x" to card), null, null),
                ),
                items = null,
                values = null,
            ),
        )
        WriteOnlySchemas.removal(ref("a.Plain"), defs).assert().isNull()
    }

    @Test
    fun `an alternative of a type list that names an object is open, and one of no object type is not`() {
        val written = obj("code" to pin)
        fun problems(alternative: Map<String, Any?>) =
            WriteOnlySchemas.problems(mapOf("anyOf" to listOf(written, alternative)), emptyMap())
        problems(mapOf("type" to listOf("object", "null"))).single().assert().contains("holds other names")
        problems(mapOf("type" to listOf("string", "null"))).assert().isEmpty()
        problems(mapOf("type" to 7)).assert().isEmpty()
        problems(mapOf("enum" to listOf("a"))).assert().isEmpty()
    }

    @Test
    fun `a recursive type's write-only property is found below a list and a reference, and none where it holds none`() {
        val defs = mapOf(
            "a.Inner" to obj("secret" to pin),
            "a.Loop" to obj(
                "next" to ref("a.Loop"),
                "parts" to mapOf("allOf" to listOf(obj("hidden" to pin))),
            ),
            "a.Chain" to obj("next" to ref("a.Chain"), "inner" to ref("a.Inner")),
            "a.Plain" to obj("next" to ref("a.Plain"), "list" to mapOf("allOf" to listOf(obj("a" to string)))),
        )
        WriteOnlySchemas.problems(ref("a.Loop"), defs).single().assert().contains("a.Loop holds the write-only hidden")
        WriteOnlySchemas.problems(ref("a.Chain"), defs).single().assert()
            .contains("a.Chain holds the write-only secret")
        WriteOnlySchemas.problems(ref("a.Plain"), defs).assert().isEmpty()
    }

    @Test
    fun `places and removals merge what parts say of one name, and a root of items or values alone`() {
        val defs = mapOf("a.Card" to obj("cvv" to pin))
        WriteOnlySchemas.places(mapOf("allOf" to listOf(obj("code" to string), obj("code" to pin))), defs).assert()
            .isEqualTo(mapOf("code" to true))
        val card = WriteOnlySchemas.Removal(setOf("cvv"), emptyMap(), null, null)
        WriteOnlySchemas.removal(mapOf("type" to "array", "items" to ref("a.Card")), defs).assert()
            .isEqualTo(WriteOnlySchemas.Removal(emptySet(), emptyMap(), card, null))
        WriteOnlySchemas.removal(mapOf("type" to "object", "additionalProperties" to ref("a.Card")), defs).assert()
            .isEqualTo(WriteOnlySchemas.Removal(emptySet(), emptyMap(), null, card))
        val nested = obj("x" to obj("y" to ref("a.Card")))
        WriteOnlySchemas.removal(mapOf("oneOf" to listOf(nested, nested)), defs).assert().isEqualTo(
            WriteOnlySchemas.Removal(
                emptySet(),
                mapOf("x" to WriteOnlySchemas.Removal(emptySet(), mapOf("y" to card), null, null)),
                null,
                null,
            ),
        )
    }
}
