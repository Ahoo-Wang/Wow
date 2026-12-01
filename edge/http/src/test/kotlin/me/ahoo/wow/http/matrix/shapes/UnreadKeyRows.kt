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

package me.ahoo.wow.http.matrix.shapes

import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Accepted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.NotStarted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused
import me.ahoo.wow.spi.json.WowJson

/** A wallet whose cards' schema the module declares (`schemaOverrides`), in which it may use any key. */
data class DeclaredWallet(val note: String, val cards: Map<String, String>)

/**
 * The rows of a `@Sensitive` value a declared schema holds where no walk reads, or behind a reference no walk follows
 * (#7691, #7696): the build refuses each, naming the payload, the path and the key; a fragment it did not write that
 * holds one is refused by the start, by the one predicate of the build and the reader (#7725). A key that holds values
 * and no schema passes, read as values.
 */
object UnreadKeyRows {
    private const val CARD = "conf-card"
    private val sensitive = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))

    /** The stored wallet: a plain note and one card, `a`, holding the sensitive value. */
    private val stored = Stored(
        state = """{"note":"${Shapes.PLAIN}","cards":{"a":"$CARD"}}""",
        event = """{"note":"${Shapes.PLAIN}","cards":{"a":"$CARD"}}""",
        leaves = mapOf("/cards/a" to CARD),
    )

    /**
     * A row whose wallet's cards are [cards]: the build refuses the declaration saying [says], and a fragment that
     * holds the same schema is refused by the start, so no read is served.
     */
    private fun refused(key: String, cards: Map<String, Any?>, says: String): ShapeCase {
        val schema = mapOf(
            "type" to "object",
            "properties" to mapOf("note" to mapOf("type" to "string"), "cards" to cards),
        )
        val wallet = DeclaredWallet::class.java.name
        return ShapeCase(
            key,
            declaration = Declaration(
                DeclaredWallet::class.java,
                DeclaredWallet::class.java,
                mapOf("$wallet#cards" to json(cards)),
            ),
            fragment = fragmentOf(wallet, wallet, mapOf(wallet to schema)),
            stored = stored,
            expected = mapOf(
                ShapeColumn.BUILD to Refused(says),
                ShapeColumn.START to Refused(ShapePhrases.ANY),
            ) + ShapeColumn.READS.associateWith { NotStarted },
        )
    }

    /** A row whose wallet's cards are [cards], which the build passes: every read gives the card as [leaf]. */
    private fun passed(key: String, cards: Map<String, Any?>, leaf: Leaf): ShapeCase {
        val wallet = DeclaredWallet::class.java.name
        return ShapeCase(
            key,
            declaration = Declaration(
                DeclaredWallet::class.java,
                DeclaredWallet::class.java,
                mapOf("$wallet#cards" to json(cards)),
            ),
            fragment = null,
            stored = stored,
            expected = mapOf(ShapeColumn.BUILD to Accepted, ShapeColumn.START to Accepted) + reads(stored, leaf),
        )
    }

    private fun json(value: Any?): String = WowJson.mapper.writeValueAsString(value)

    /** The control: below a key a walk reads, so every read masks the card. */
    val WALKED_KEY = passed(
        "walked-key",
        mapOf("type" to "object", "additionalProperties" to sensitive),
        Leaf.MASKED,
    )

    /** U7: a key that holds values and no schema, holding what looks like a mark, is read as values: no card is masked. */
    val VALUE_KEY = passed(
        "value-key",
        mapOf(
            "type" to "object",
            "additionalProperties" to mapOf("type" to "string"),
            "examples" to listOf(mapOf("a" to sensitive)),
        ),
        Leaf.RAW,
    )

    /** U1: below a key the specification knows and no walk reads. */
    val KNOWN_KEY = refused(
        "unread-known-key",
        mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to sensitive)),
        ShapePhrases.UNREAD_KEY,
    )

    val ALL: List<ShapeCase> = listOf(WALKED_KEY, KNOWN_KEY, VALUE_KEY)
}
