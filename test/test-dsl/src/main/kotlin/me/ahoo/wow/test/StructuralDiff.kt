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

package me.ahoo.wow.test

import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.CommandTexts
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode

/**
 * The differences between an expected and an actual value, field by field: each a line naming its
 * path, `items[1].price: expected 10, was 12`, read from the values' JSON trees as Wow writes them ([of]), or, for
 * commands, as their target reads them ([ofCommands]). A value of another class is a difference of its own, since two
 * classes may share a JSON shape; maps, and collections, of other classes are compared by their entries.
 */
internal object StructuralDiff {
    /** As Wow's JSON writes a value (a state, an event), compared and shown. */
    private val VALUES = Differ(::wowTree)

    /**
     * As a command's target reads it ([CommandBodyJson]): a write-only value counts and is not shown, since a message
     * of Wow's writes a value with Wow's JSON, which leaves it out; a computed value, which no body a node writes
     * carries, does not count.
     */
    private val COMMANDS = Differ { value -> value?.let(CommandBodyJson::tree) ?: wowTree(null) }

    /**
     * The difference lines between [expected] and [actual], each path under [path]; empty when they are the same.
     */
    fun of(expected: Any?, actual: Any?, path: String = ""): List<String> = VALUES.of(expected, actual, path)

    /** The difference lines between the commands [expected] and [actual], as their target reads them ([COMMANDS]). */
    fun ofCommands(expected: Any?, actual: Any?, path: String = ""): List<String> = COMMANDS.of(expected, actual, path)

    /** The difference of [expected] and [actual] as a message body, one difference per line. */
    fun describe(expected: Any?, actual: Any?): String = lines(of(expected, actual))

    /** [differences] as a message body, one per line. */
    fun lines(differences: List<String>): String = differences.joinToString(separator = "\n", prefix = "\n") { "  $it" }

    private fun wowTree(value: Any?): JsonNode = WowJson.mapper.valueToTree(value)

    /** The differences of values compared as [compared] writes them and shown as Wow's JSON writes them. */
    private class Differ(private val compared: (Any?) -> JsonNode) {
        fun of(expected: Any?, actual: Any?, path: String): List<String> =
            buildList { compare(path, expected, actual, this) }

        private fun compare(path: String, expected: Any?, actual: Any?, into: MutableList<String>) {
            when {
                expected is List<*> && actual is List<*> -> compareLists(path, expected, actual, into)
                expected != null && actual != null && expected.javaClass != actual.javaClass && !sameKind(expected, actual) ->
                    into += "${label(path)}: expected a ${expected.javaClass.simpleName}, was a ${actual.javaClass.simpleName}"
                else -> compareTrees(
                    path,
                    Sides(compared(expected), compared(actual)),
                    Sides(wowTree(expected), wowTree(actual)),
                    into,
                )
            }
        }

        private fun compareLists(path: String, expected: List<*>, actual: List<*>, into: MutableList<String>) {
            if (expected.size != actual.size) {
                into += "${label(path)}: expected ${expected.size} items, was ${actual.size}"
            }
            expected.indices.intersect(actual.indices).forEach { compare("$path[$it]", expected[it], actual[it], into) }
            actual.indices.drop(expected.size).forEach { into += "$path[$it]: unexpected ${text(actual[it])}" }
            expected.indices.drop(actual.size).forEach { into += "$path[$it]: missing ${text(expected[it])}" }
        }

        /** Compares the [compared] trees, naming a difference by the [shown] ones, where it is written at all. */
        private fun compareTrees(path: String, compared: Sides, shown: Sides, into: MutableList<String>) {
            val (expected, actual) = compared
            when {
                expected.isObject && actual.isObject -> {
                    val names = (expected.propertyNames() + actual.propertyNames()).distinct()
                    names.forEach { name ->
                        val at = if (path.isEmpty()) name else "$path.$name"
                        compareTrees(at, compared.path(name), shown.path(name), into)
                    }
                }
                expected.isArray && actual.isArray -> {
                    if (expected.size() != actual.size()) {
                        into += "${label(path)}: expected ${expected.size()} items, was ${actual.size()}"
                    }
                    (0 until minOf(expected.size(), actual.size())).forEach {
                        compareTrees("$path[$it]", compared.path(it), shown.path(it), into)
                    }
                }
                expected == actual -> Unit
                shown.expected.isMissingNode && shown.actual.isMissingNode ->
                    into += "${label(path)}: a write-only value differs, not shown"
                // Shown as Wow's JSON writes them, a write-only value left out.
                else -> into += "${label(path)}: expected ${shown.expected.render()}, was ${shown.actual.render()}"
            }
        }
    }

    /** An expected and an actual tree at one path. */
    private data class Sides(val expected: JsonNode, val actual: JsonNode) {
        fun path(name: String): Sides = Sides(expected.path(name), actual.path(name))

        fun path(index: Int): Sides = Sides(expected.path(index), actual.path(index))
    }

    /** Whether [expected] and [actual] are both maps, or both collections, whatever their classes: a value's shape. */
    private fun sameKind(expected: Any, actual: Any): Boolean =
        expected is Map<*, *> && actual is Map<*, *> || expected is Collection<*> && actual is Collection<*>

    /**
     * [value] as a failing check names a command, an event or a schedule it lists, as every text of Wow shows a body
     * ([CommandTexts.describe]): its class's simple name and its JSON as Wow writes it, so a write-only value, which a
     * client sends and no read answers, is left out (never its `toString`, which a data class writes whole). A value
     * Wow's JSON cannot write is named by its class's full name.
     */
    fun text(value: Any?): String = value?.let { CommandTexts.describe(it) } ?: "null"

    /**
     * [value] as Wow's JSON writes it, as a failing check names a value that is not a message (a decision's result).
     * A value Wow's JSON cannot write (a cycle, a getter that throws) is named by why, so the message still says what
     * failed.
     */
    fun json(value: Any?): String = runCatching { wowTree(value).render() }.getOrElse { failure ->
        "(not writable as Wow's JSON: ${failure.javaClass.simpleName})"
    }

    /** [values] as [text] names each, in brackets. */
    fun texts(values: List<*>): String = values.joinToString(prefix = "[", postfix = "]") { text(it) }

    private fun JsonNode.render(): String = if (isMissingNode) "nothing" else toString()

    private fun label(path: String): String = path.ifEmpty { "the value" }
}
