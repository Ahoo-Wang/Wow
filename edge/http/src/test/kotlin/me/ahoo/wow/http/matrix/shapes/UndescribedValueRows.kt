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
import me.ahoo.wow.manifest.Manifest

/** A state of Kotlin properties named in Chinese, which no query path takes: a tag, and a name. */
@Suppress("ConstructorParameterNaming") // The names are the row: a property no query path takes.
data class CnState(val note: String, val 名牌: CnTag, val 名字: String)

data class CnTag(val a: String)

/** A state whose ratio Wow's JSON writes as the string `"NaN"` when it is no number. */
data class RatioState(val note: String, val ratio: Double)

/**
 * The rows of a value Wow's JSON writes otherwise than its schema describes (#7827): each shape of #7819, of #7831's
 * review and of #7833, its schema the one the generator gave before those fixes (written by hand where the generator
 * now stops), its state and event body as Wow's JSON writes them. A read answers no sensitive or write-only value of
 * it, and neither does a published record (nor the state view cache's entry, which takes the published stream's state
 * mask: `StateViewMasksTest`), whether the value stands at a name the schema does not declare or is of another JSON
 * kind than the schema admits.
 */
object UndescribedValueRows {
    private const val NUMBER = "conf-number"
    private const val CVV = "conf-cvv"
    private const val SECRET = "conf-secret"

    private val string = mapOf("type" to "string")
    private val secret = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
    private val writeOnly = mapOf("type" to "string", "writeOnly" to true)

    private fun classOf(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "x-wow-class" to "shape.$name", "properties" to mapOf(*properties))

    private fun ref(key: String) = mapOf("\$ref" to Manifest.schemaRef(key))

    /**
     * A row [key] whose state and event both hold [properties] beside the plain `note`, described by [defs] beside
     * them, and stored as [stored] (the JSON members after the note) holding the raw values [leaves]: every read and
     * the published stream answer each leaf [leaf].
     */
    private fun row(
        key: String,
        properties: Map<String, Any?>,
        defs: Map<String, Any?>,
        stored: String,
        leaves: Map<String, String>,
        leaf: Leaf = Leaf.ABSENT,
    ): ShapeCase {
        val payload = classOf("Payload", *(mapOf("note" to string) + properties).toList().toTypedArray())
        val text = """{"note":"${Shapes.PLAIN}",$stored}"""
        val written = Stored(state = text, event = text, leaves = leaves)
        return ShapeCase(
            key,
            declaration = null,
            fragment = fragmentOf(
                "shape.State",
                "shape.Event",
                defs + mapOf("shape.State" to payload, "shape.Event" to payload)
            ),
            stored = written,
            expected = mapOf(ShapeColumn.BUILD to Accepted, ShapeColumn.START to Accepted) + reads(written, leaf),
        )
    }

    /**
     * #7819: `cards: List<Holder>` of `value class Holder(val card: Card)`, `Card(@Sensitive number, write-only cvv)`,
     * and a map of them. The schema describes a holder as an object of `card`; Wow's JSON writes the card's own
     * properties in its place, an older snapshot the write-only one too.
     */
    val VALUE_CLASS_OVER_A_CLASS = row(
        "undescribed-value-class-over-a-class",
        mapOf(
            "cards" to mapOf("type" to "array", "items" to ref("shape.Holder")),
            "byKey" to mapOf("type" to "object", "additionalProperties" to ref("shape.Holder")),
        ),
        mapOf(
            "shape.Holder" to classOf("Holder", "card" to ref("shape.Card")),
            "shape.Card" to classOf("Card", "number" to secret, "cvv" to writeOnly),
        ),
        """"cards":[{"number":"$NUMBER","cvv":"$CVV"}],"byKey":{"k":{"number":"$NUMBER-2"}}""",
        mapOf("/cards/0/number" to NUMBER, "/cards/0/cvv" to CVV, "/byKey/k/number" to "$NUMBER-2"),
    )

    /** #7827: a `@JsonValue` member that returns a class, described as a class of no property. */
    val JSON_VALUE_RETURNING_A_CLASS = row(
        "undescribed-json-value-returning-a-class",
        mapOf("code" to mapOf("type" to "object", "x-wow-class" to "shape.Code")),
        emptyMap(),
        """"code":{"secret":"$SECRET"}""",
        mapOf("/code/secret" to SECRET),
    )

    /** #7833: a value held as an interface, holding a class of more properties than the interface's. */
    val INTERFACE_HOLDING_A_WIDER_CLASS = row(
        "undescribed-interface-holding-a-wider-class",
        mapOf("card" to classOf("Cardish", "holder" to string)),
        emptyMap(),
        """"card":{"holder":"h","number":"$NUMBER"}""",
        mapOf("/card/number" to NUMBER),
    )

    /** #7833: a `@Sensitive` value class behind an interface, written as its string where the interface's object is. */
    val SENSITIVE_VALUE_CLASS_BEHIND_AN_INTERFACE = row(
        "undescribed-sensitive-value-class-behind-an-interface",
        mapOf("code" to mapOf("type" to "object", "x-wow-class" to "shape.Code")),
        emptyMap(),
        """"code":"$SECRET"""",
        mapOf("/code" to SECRET),
    )

    /** #7831's review: a value class with a `@JsonValue` function, described as its underlying string. */
    val VALUE_CLASS_WITH_A_JSON_VALUE_FUNCTION = row(
        "undescribed-value-class-with-a-json-value-function",
        mapOf("token" to string),
        emptyMap(),
        """"token":{"secret":"$SECRET"}""",
        mapOf("/token/secret" to SECRET),
    )

    /** #7831's review: an enumeration whose `@JsonValue` returns a class, described as its constants' strings. */
    val ENUMERATION_JSON_VALUE_RETURNING_A_CLASS = row(
        "undescribed-enumeration-json-value-returning-a-class",
        mapOf("grade" to mapOf("type" to "string", "enum" to listOf("GOLD", "SILVER"))),
        emptyMap(),
        """"grade":{"secret":"$SECRET"}""",
        mapOf("/grade/secret" to SECRET),
    )

    /**
     * #7827: a property retyped across a rollout, a newer node's state read and published by an older node: a string
     * the older one describes is an object holding a sensitive value, an object it describes is a sensitive string.
     */
    val RETYPED_ACROSS_A_ROLLOUT = row(
        "undescribed-retyped-across-a-rollout",
        mapOf("contact" to string, "address" to classOf("Address", "city" to string)),
        emptyMap(),
        """"contact":{"phone":"$SECRET"},"address":"$SECRET-2"""",
        mapOf("/contact/phone" to SECRET, "/address" to "$SECRET-2"),
    )

    /**
     * Properties whose names no query path takes, as the generator describes a Kotlin class of them: what is below
     * each is walked by its schema all the same, a name the tag does not declare and a value of another kind left out.
     */
    val UNDER_A_NAME_NO_QUERY_PATH_TAKES: ShapeCase = run {
        val text = """{"note":"${Shapes.PLAIN}","名牌":{"a":"x","extra":"$SECRET"},"名字":{"secret":"$SECRET-2"}}"""
        val stored = Stored(
            state = text,
            event = text,
            leaves = mapOf("/名牌/extra" to SECRET, "/名字/secret" to "$SECRET-2")
        )
        ShapeCase(
            "undescribed-under-a-name-no-query-path-takes",
            declaration = Declaration(CnState::class.java, CnState::class.java),
            fragment = null,
            stored = stored,
            expected = mapOf(ShapeColumn.BUILD to Accepted, ShapeColumn.START to Accepted) + reads(stored, Leaf.ABSENT),
        )
    }

    /** A `Double` that is no number, which Wow's JSON writes as `"NaN"` under the generator's `{type: number}`: kept. */
    val NOT_A_NUMBER: ShapeCase = run {
        val text = """{"note":"${Shapes.PLAIN}","ratio":"NaN"}"""
        val stored = Stored(state = text, event = text, leaves = mapOf("/ratio" to "NaN"))
        ShapeCase(
            "described-not-a-number",
            declaration = Declaration(RatioState::class.java, RatioState::class.java),
            fragment = null,
            stored = stored,
            expected = mapOf(ShapeColumn.BUILD to Accepted, ShapeColumn.START to Accepted) + reads(stored, Leaf.RAW),
        )
    }

    val ALL: List<ShapeCase> = listOf(
        UNDER_A_NAME_NO_QUERY_PATH_TAKES,
        NOT_A_NUMBER,
        VALUE_CLASS_OVER_A_CLASS,
        JSON_VALUE_RETURNING_A_CLASS,
        INTERFACE_HOLDING_A_WIDER_CLASS,
        SENSITIVE_VALUE_CLASS_BEHIND_AN_INTERFACE,
        VALUE_CLASS_WITH_A_JSON_VALUE_FUNCTION,
        ENUMERATION_JSON_VALUE_RETURNING_A_CLASS,
        RETYPED_ACROSS_A_ROLLOUT,
    )
}
