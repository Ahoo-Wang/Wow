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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.WowJson

/** A wallet whose cards' schema the module declares (`schemaOverrides`), in which it may use any key. */
data class DeclaredWallet(val note: String, val cards: Map<String, String>)

/** A wallet whose cards are a class of their own, whose schema the module declares: reached behind a `$ref`. */
data class ReferringWallet(val note: String, val cards: DeclaredCards)

data class DeclaredCards(val a: String)

/**
 * The rows of a `@Sensitive` value a declared schema holds where no walk reads, or behind a reference no walk follows
 * (#7691, #7696): the build refuses each, naming the payload, the path and the key; a fragment it did not write that
 * holds one is refused by the start, which asks the read side's own compile of each own payload (#7725). A key that
 * holds values and no schema passes, read as values.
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
        val wallet = DeclaredWallet::class.java.name
        return refused(
            key,
            Declaration(DeclaredWallet::class.java, DeclaredWallet::class.java, mapOf("$wallet#cards" to json(cards))),
            mapOf(wallet to walletSchema(cards)),
            wallet,
            says,
        )
    }

    /**
     * A row of [declaration], which the build refuses saying [says], and of the fragment holding [defs], its state and
     * event [payload], which the start refuses, so no read is served.
     */
    private fun refused(
        key: String,
        declaration: Declaration,
        defs: Map<String, Any?>,
        payload: String,
        says: String,
    ): ShapeCase = ShapeCase(
        key,
        declaration = declaration,
        fragment = fragmentOf(payload, payload, defs),
        stored = stored,
        expected = mapOf(
            ShapeColumn.BUILD to Refused(says),
            ShapeColumn.START to Refused(says),
        ) + ShapeColumn.READS.associateWith { NotStarted },
    )

    private fun walletSchema(cards: Any?): Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to mapOf("note" to mapOf("type" to "string"), "cards" to cards),
    )

    /**
     * A row whose wallet's cards are [cards], which the build passes: every read gives the card as [leaf]. With
     * [fragment], the node's class path holds a fragment the build did not write, of the same schema.
     */
    private fun passed(key: String, cards: Map<String, Any?>, leaf: Leaf, fragment: Boolean = false): ShapeCase {
        val wallet = DeclaredWallet::class.java.name
        return ShapeCase(
            key,
            declaration = Declaration(
                DeclaredWallet::class.java,
                DeclaredWallet::class.java,
                mapOf("$wallet#cards" to json(cards)),
            ),
            fragment = if (fragment) fragmentOf(wallet, wallet, mapOf(wallet to walletSchema(cards))) else null,
            stored = stored,
            expected = mapOf(ShapeColumn.BUILD to Accepted, ShapeColumn.START to Accepted) + reads(stored, leaf),
        )
    }

    private fun json(value: Any?): String = WowJson.mapper.writeValueAsString(value)

    /** The control: below a key a walk reads, so every read folds the purely confidential map to `{}`. */
    val WALKED_KEY = passed(
        "walked-key",
        mapOf("type" to "object", "additionalProperties" to sensitive),
        Leaf.ABSENT,
    )

    /**
     * The control as a fragment the build did not write: the read side compiles it, so the start passes it and every
     * read folds the purely confidential map to `{}` (#7725, #8800).
     */
    val WALKED_KEY_FRAGMENT = passed(
        "walked-key-fragment",
        mapOf("type" to "object", "additionalProperties" to sensitive),
        Leaf.ABSENT,
        fragment = true,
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

    /** U1: below a key the specification knows and no walk reads (refused by the closed schema dialect, #10490). */
    val KNOWN_KEY = refused(
        "unread-known-key",
        mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to sensitive)),
        ShapePhrases.OUTSIDE_DIALECT,
    )

    /** U2: below a key the specification does not know (refused by the closed schema dialect, #10490). */
    val UNKNOWN_KEY = refused(
        "unread-unknown-key",
        mapOf("type" to "object", "x-vendor-cards" to mapOf("type" to "object", "additionalProperties" to sensitive)),
        ShapePhrases.OUTSIDE_DIALECT,
    )

    /** U3: below a key a walk reads, written in another shape (`allOf` as an object; refused by the closed dialect). */
    val ANOTHER_SHAPE = refused(
        "unread-key-in-another-shape",
        mapOf("allOf" to mapOf("type" to "object", "additionalProperties" to sensitive)),
        ShapePhrases.OUTSIDE_DIALECT,
    )

    /** U4: below a key of the kind the type does not name (an array's `items` on an object). */
    val OTHER_KIND = refused(
        "unread-key-of-another-kind",
        mapOf("type" to "object", "items" to sensitive),
        ShapePhrases.UNREAD_KEY,
    )

    /** U5: behind a reference no walk follows, `$dynamicRef` (refused by the closed schema dialect). */
    val DYNAMIC_REFERENCE = refused(
        "unfollowed-dynamic-reference",
        mapOf("type" to "object", "additionalProperties" to mapOf("\$dynamicRef" to "#")),
        ShapePhrases.OUTSIDE_DIALECT,
    )

    /** U6: behind a `$ref` that is not `#/$defs/<key>` (an anchor; refused by the closed schema dialect). */
    val FOREIGN_REFERENCE = refused(
        "unfollowed-foreign-reference",
        mapOf("type" to "object", "additionalProperties" to mapOf("\$ref" to "#card")),
        ShapePhrases.OUTSIDE_DIALECT,
    )

    /** U1 behind a `$ref`: the wallet's cards a class whose schema the module declares. */
    val BEHIND_REFERENCE: ShapeCase = run {
        val wallet = ReferringWallet::class.java.name
        val cards = DeclaredCards::class.java.name
        val declared = mapOf("type" to "object", "patternProperties" to mapOf("^.+$" to sensitive))
        refused(
            "unread-key-behind-reference",
            Declaration(ReferringWallet::class.java, ReferringWallet::class.java, mapOf(cards to json(declared))),
            mapOf(wallet to walletSchema(mapOf("\$ref" to Manifest.schemaRef(cards))), cards to declared),
            wallet,
            ShapePhrases.OUTSIDE_DIALECT,
        )
    }

    /** The rows of a fragment the start refuses (#7725). */
    val REFUSED: List<ShapeCase> = listOf(
        KNOWN_KEY,
        UNKNOWN_KEY,
        ANOTHER_SHAPE,
        OTHER_KIND,
        DYNAMIC_REFERENCE,
        FOREIGN_REFERENCE,
        BEHIND_REFERENCE,
    )

    val ALL: List<ShapeCase> = listOf(WALKED_KEY, WALKED_KEY_FRAGMENT, VALUE_KEY) + REFUSED
}
