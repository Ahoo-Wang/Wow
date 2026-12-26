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

package me.ahoo.wow.http.matrix.corpus

import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * Who may read a marked value: the [property] that holds one in every fixture, its name when `@JsonNaming` writes it in
 * snake case ([snakeCase]) and when `@JsonProperty` renames it ([renamed]), and the [letter] its values end in.
 */
internal enum class Protection(
    val property: String,
    val snakeCase: String,
    val renamed: String,
    val letter: Char,
) {
    /** `@Sensitive(DISPLAY)`: a caller that may see it, and no other. */
    DISPLAY("displayValue", "display_value", "renamedDisplay", 'D'),

    /** `@Sensitive(CONFIDENTIAL)`: no caller. */
    CONFIDENTIAL("confidentialValue", "confidential_value", "renamedConfidential", 'C'),

    /** `@JsonProperty(access = WRITE_ONLY)`: no caller, and no JSON Wow writes but a command's own body. */
    WRITE_ONLY("hiddenValue", "hidden_value", "renamedHidden", 'W'),
}

/**
 * A marked property of a case's fixture, named [wireName] in JSON: its [protection], the values the full instance gives
 * it ([sentinels]), and whether it only stands beside the marked property the case is about ([companion]): a plain
 * `@Sensitive` string of a write-only case.
 */
internal class Leaf(
    val protection: Protection,
    val wireName: String,
    val companion: Boolean,
    val sentinels: List<String>,
    val defaultSentinel: String? = null,
) {
    val name: String get() = protection.property

    /** The sentinels held by a full or [sparse] instance of this leaf's case. */
    fun sentinels(sparse: Boolean): List<String> = if (sparse) listOfNotNull(defaultSentinel) else sentinels

    override fun toString(): String = name
}

/** The marked properties of [case]'s fixture. */
internal fun leavesOf(case: CorpusCase): List<Leaf> {
    val protections = listOfNotNull(
        Protection.DISPLAY.takeIf { case.level != Level.CONFIDENTIAL },
        Protection.CONFIDENTIAL.takeIf { case.level != Level.DISPLAY },
        Protection.WRITE_ONLY.takeIf { case.kind == Kind.WRITE_ONLY },
    )
    var value = 0
    return protections.mapIndexed { index, protection ->
        val companion = case.kind == Kind.WRITE_ONLY && protection != Protection.WRITE_ONLY
        val count = case.parts * if (companion) 1 else case.elements
        Leaf(
            protection = protection,
            wireName = when {
                case.rename == Rename.JSON_NAMING -> protection.snakeCase
                case.rename == Rename.JSON_PROPERTY && !companion -> protection.renamed
                else -> protection.property
            },
            companion = companion,
            sentinels = List(count) { Sentinels.of(case.number, value++, protection) },
            defaultSentinel = if (case.omission == Omission.DEFAULTED) {
                Sentinels.defaultOf(case.number, index, protection)
            } else {
                null
            },
        )
    }
}

/**
 * The marked values: each of one length and its own, so none is within another, and of capitals and digits, so none is
 * within a name or a mask. The last letter but one says whose value a leak is ([Protection.letter]).
 */
private object Sentinels {
    private const val RADIX = 36
    private const val DIGITS = 6
    private const val PER_CASE = 1000
    private const val DEFAULT_OFFSET = 500

    fun of(case: Int, value: Int, protection: Protection): String {
        val number = (case * PER_CASE + value).toString(RADIX).uppercase().padStart(DIGITS, '0')
        return "Q$number${protection.letter}Q"
    }

    fun defaultOf(case: Int, index: Int, protection: Protection): String =
        of(case, DEFAULT_OFFSET + index, protection)
}

/** The JSON of the instances of the fixtures, written by hand: what Wow's JSON is to write of each, name by name. */
internal object CorpusJson {
    /** The value of the root's `note`, which every read keeps. */
    const val NOTE = "a plain note"

    /** The value of the root's `decoy`, a string nothing marks: where the falsification moves the marks to. */
    const val DECOY = "a plain decoy"

    /** The type id of the subtype that holds the marked properties. */
    const val HELD_ID = "held"

    /** The full instance of [case], every marked property holding its sentinels, or the [sparse] one without them. */
    fun of(case: CorpusCase, sparse: Boolean): ObjectNode {
        val leaves = if (sparse) emptyList() else leavesOf(case)
        val root = node().put("note", NOTE).put("decoy", DECOY)
        when (case.nesting) {
            Nesting.ROOT -> root.fill(case, leaves, 0)
            Nesting.UNWRAPPED -> root.tag(0).fill(case, leaves, 0)
            Nesting.OBJECT -> root.set("part", partOf(case, leaves, 0))
            Nesting.LIST -> root.putArray("parts").let { parts ->
                repeat(case.parts) { parts.add(partOf(case, leaves, it)) }
            }
            Nesting.MAP -> root.putObject("parts").let { parts ->
                repeat(case.parts) { parts.set(keyOf(it), partOf(case, leaves, it)) }
            }
        }
        return root
    }

    /** The part numbered [index], with its type id where the payload holds it as an interface's subtype. */
    private fun partOf(case: CorpusCase, leaves: List<Leaf>, index: Int): JsonNode {
        val part = node()
        if (case.poly == Poly.PROPERTY) part.put("kind", HELD_ID)
        part.tag(index).fill(case, leaves, index)
        return if (case.poly == Poly.WRAPPER_OBJECT) node().apply { set(HELD_ID, part) } else part
    }

    private fun ObjectNode.tag(index: Int): ObjectNode = put("tag", "a plain tag $index")

    /** Sets the marked properties of the part numbered [index]. */
    private fun ObjectNode.fill(case: CorpusCase, leaves: List<Leaf>, index: Int) = leaves.forEach { leaf ->
        val held = leaf.sentinels.size / case.parts
        val values = leaf.sentinels.drop(index * held).take(held)
        when (if (leaf.companion) Container.SCALAR else case.container) {
            Container.SCALAR -> put(leaf.wireName, values.single())
            Container.LIST -> putArray(leaf.wireName).let { array -> values.forEach { array.add(it) } }
            Container.MAP -> putObject(leaf.wireName).let { map ->
                values.forEachIndexed { key, value -> map.put(keyOf(key), value) }
            }
        }
    }

    private fun keyOf(index: Int): String = "k$index"

    private fun node(): ObjectNode = WowJson.mapper.createObjectNode()
}
