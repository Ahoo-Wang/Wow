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

package me.ahoo.wow.migrate

import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.NumericNode
import tools.jackson.databind.node.ObjectNode

/**
 * A field whose value differs between a 9.x snapshot and the V10 state rebuilt from the imported log: [path] names it
 * (`items[0].price`; a metadata field is `$deleted`, `$ownerId` or `$spaceId`), and [nineX] and [v10] are
 * its two values, null where that side lacks the field (a JSON `null` where it holds an array element that is null).
 */
internal data class FieldDifference(val path: String, val nineX: JsonNode?, val v10: JsonNode?) {
    /** The class of the difference: its path with the array indexes left out (`items[].price`), for the summary. */
    val kind: String get() = path.replace(INDEX, "[]")

    fun render(): String = "$path: 9.x ${nineX?.let(::text) ?: "(none)"}, V10 ${v10?.let(::text) ?: "(none)"}"

    private fun text(node: JsonNode): String = WowJson.mapper.writeValueAsString(node)

    private companion object {
        val INDEX = Regex("\\[\\d+]")
    }
}

/**
 * The normalised comparison of two JSON states (step 4 and §6):
 *
 * - objects compare field by field, in any order, and a `null` field is the same as a missing one;
 * - numbers compare by value: the 9.x `25.00` (a `Decimal128`) is the V10 `25.0`, and `2` is `2.0`;
 * - arrays compare element by element, in order: an element only one side has is a difference of its own, a `null`
 *   one too (an array element is never missing, so `[1, null]` is not `[1]`);
 * - anything else compares by equality, so the string `"1"` is not the number `1`.
 *
 * Before comparing, [StateMapping.fields] renames the 9.x state's top-level fields and [StateMapping.ignore] removes
 * the listed fields from both states. Two 9.x fields that become one V10 field (a rename onto a field the 9.x state
 * also holds) are a difference of that field, its 9.x side an object of both by their 9.x names: neither is compared
 * as if the other were not there.
 */
internal object StateDiff {
    /** The differences of the 9.x state [nineX] read through [mapping] from the V10 state [v10]; empty when equal. */
    fun diff(nineX: JsonNode, v10: JsonNode, mapping: StateMapping = StateMapping()): List<FieldDifference> {
        val merged = mutableMapOf<String, JsonNode>()
        val left = renamed(nineX.deepCopy(), mapping.fields, merged)
        val right = v10.deepCopy()
        mapping.ignore.forEach { path ->
            val names = path.split('.')
            remove(left, names)
            remove(right, names)
            if (names.size == 1) {
                merged.remove(names[0])
            }
        }
        return buildList {
            merged.toSortedMap().forEach { (name, sources) ->
                add(FieldDifference(name, sources, (right as? ObjectNode)?.remove(name)?.present()))
            }
            compare("", left, right, this)
        }
    }

    /**
     * [state]'s top-level fields renamed by [fields]. A field two 9.x fields become is left out, and put in [merged]
     * as an object of both by their 9.x names.
     */
    private fun renamed(state: JsonNode, fields: Map<String, String>, merged: MutableMap<String, JsonNode>): JsonNode {
        if (fields.isEmpty() || state !is ObjectNode) {
            return state
        }
        val renamed = WowJson.mapper.createObjectNode()
        state.properties().groupBy { fields[it.key] ?: it.key }.forEach { (to, sources) ->
            val single = sources.singleOrNull()
            if (single != null) {
                renamed.set(to, single.value)
            } else {
                merged[to] = WowJson.mapper.createObjectNode().also { both ->
                    sources.sortedBy { it.key }.forEach { (name, value) -> both.set(name, value) }
                }
            }
        }
        return renamed
    }

    private fun remove(node: JsonNode?, names: List<String>) {
        when (node) {
            is ArrayNode -> node.forEach { remove(it, names) }
            is ObjectNode -> if (names.size == 1) node.remove(names[0]) else remove(node.get(names[0]), names.drop(1))
            else -> Unit
        }
    }

    private fun compare(path: String, left: JsonNode?, right: JsonNode?, into: MutableList<FieldDifference>) {
        val nineX = left.present()
        val v10 = right.present()
        when {
            nineX is ObjectNode && v10 is ObjectNode -> {
                val names = (nineX.properties() + v10.properties()).map { it.key }.toSortedSet()
                for (name in names) {
                    compare(if (path.isEmpty()) name else "$path.$name", nineX.get(name), v10.get(name), into)
                }
            }

            nineX is ArrayNode && v10 is ArrayNode -> {
                for (index in 0 until maxOf(nineX.size(), v10.size())) {
                    val element = "$path[$index]"
                    if (index < nineX.size() && index < v10.size()) {
                        compare(element, nineX.get(index), v10.get(index), into)
                    } else {
                        // An element only one side has, a null one too: the arrays' lengths differ.
                        into += FieldDifference(element, nineX.get(index), v10.get(index))
                    }
                }
            }

            !same(nineX, v10) -> into += FieldDifference(path.ifEmpty { "(state)" }, nineX, v10)
        }
    }

    /** This node, or null for a JSON `null` or a missing node: a `null` field is the same as a missing one. */
    private fun JsonNode?.present(): JsonNode? = this?.takeUnless { it.isNull || it.isMissingNode }

    /**
     * Whether [left] and [right] are the same value: numbers by value, and two non-finite doubles (`NaN` or an
     * infinity, which MongoDB stores and so a 9.x state can hold) as the doubles they are, since they have no decimal
     * value. A non-finite double is never a finite number, even a decimal past a double's range (`1e400`), which
     * would read as an infinity.
     */
    private fun same(left: JsonNode?, right: JsonNode?): Boolean = when {
        left?.isNumber != true || right?.isNumber != true -> left == right
        left.nonFinite() || right.nonFinite() ->
            left.nonFinite() && right.nonFinite() && left.doubleValue().equals(right.doubleValue())

        else -> left.decimalValue().compareTo(right.decimalValue()) == 0
    }

    /** Whether this number is a `NaN` or an infinite double or float ([NumericNode.isNaN]): it has no decimal value. */
    private fun JsonNode.nonFinite(): Boolean = (this as NumericNode).isNaN()
}
