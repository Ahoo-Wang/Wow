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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Accepted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused

/** A sensitive value type, written as its string. */
@JvmInline
@Sensitive(SensitivityLevel.CONFIDENTIAL)
value class AIban(val value: String)

/** A state whose any-getter's map holds a sensitive value type: its entries are written beside `note`. */
class AIbanState(val note: String) {
    @get:JsonAnyGetter
    val extras: Map<String, AIban> = emptyMap()
}

/** An event whose any-getter's map holds a sensitive value type. */
class AIbanNoted(val note: String) {
    @get:JsonAnyGetter
    val extras: Map<String, AIban> = emptyMap()
}

/**
 * The rows of an any-getter whose map holds a sensitive value (#7771): Wow's JSON writes the entries beside the class's
 * properties, under keys the schema does not declare, which a read takes as values of unknown kind and leaves as
 * stored. The build refuses such a class, naming its any-getter and the sensitive type. A fragment the build did not
 * write may still describe the class as open (`additionalProperties: true`), with nothing of its entries: the node's
 * start and the reader accept it, and every read answers the entries as stored, as that schema describes them.
 */
object AnyGetterRows {
    private const val IBAN = "DE-RAW-1"

    private val stored = Stored(
        state = """{"note":"${Shapes.PLAIN}","card":"$IBAN"}""",
        event = """{"note":"${Shapes.PLAIN}","card":"$IBAN"}""",
        leaves = mapOf("/card" to IBAN),
    )

    /** The open schema the build wrote of [AIbanState] and [AIbanNoted] before #7771: a note, and any other value. */
    private val open = mapOf(
        "type" to "object",
        "properties" to mapOf("note" to mapOf("type" to "string")),
        "additionalProperties" to true,
    )

    /**
     * A1: a state and an event whose any-getter's map holds a `@Sensitive` value class. The build refuses the classes;
     * the node holds a hand-written fragment of the same shape, open, which it starts on and reads the entries raw by.
     */
    val SENSITIVE_VALUES = ShapeCase(
        "any-getter-sensitive-values",
        declaration = Declaration(AIbanState::class.java, AIbanNoted::class.java),
        fragment = fragmentOf(
            AIbanState::class.java.name,
            AIbanNoted::class.java.name,
            mapOf(AIbanState::class.java.name to open, AIbanNoted::class.java.name to open),
        ),
        stored = stored,
        expected = mapOf(
            ShapeColumn.BUILD to Refused(ShapePhrases.ANY_GETTER_VALUES),
            ShapeColumn.START to Accepted,
        ) + reads(stored, Leaf.RAW),
    )

    val ALL: List<ShapeCase> = listOf(SENSITIVE_VALUES)
}
