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

import me.ahoo.wow.manifest.ContractShapes.Shape
import tools.jackson.databind.JsonNode

/**
 * The JSON a mapper wrote, held to the [model] of what it writes: each key written is a name the model's object
 * writes, each name it always writes is there, and each value is of its node's kind; [problems] each. The rows of
 * [WrittenModelTest] read what [me.ahoo.wow.spi.json.StateJson] writes of their fixtures with it.
 */
internal class WrittenModelJson(private val model: WrittenModel) {
    val problems = mutableListOf<String>()

    fun check(written: JsonNode, node: WrittenNode = model.root, path: String = "$") {
        if (written.isNull) return
        when (node) {
            is WrittenNode.Bean, is WrittenNode.Object -> checkObject(written, model.objectOf(node)!!, path)
            is WrittenNode.Scalar -> if (!written.isValueNode) problems += "$path: $written, not a scalar"
            is WrittenNode.Enum -> if (node.values.none { it.value == textOf(written) && it.kind == kindOf(written) }) {
                problems += "$path: $written, not one of ${node.values}"
            }
            is WrittenNode.Array -> checkArray(written, node, path)
            is WrittenNode.Map -> checkMap(written, node, path)
            is WrittenNode.Reference -> check(written, node.content, path)
            is WrittenNode.Union -> checkUnion(written, node, path)
            is WrittenNode.Tree, is WrittenNode.Declared -> Unit
            is WrittenNode.Unknown -> problems += "$path: written by ${node.serializer}, unknown: ${node.reason}"
        }
    }

    private fun checkArray(written: JsonNode, node: WrittenNode.Array, path: String) {
        if (!written.isArray) {
            problems += "$path: $written, not an array"
            return
        }
        written.forEachIndexed { index, item -> check(item, node.element, "$path[$index]") }
    }

    private fun checkMap(written: JsonNode, node: WrittenNode.Map, path: String) {
        if (!written.isObject) {
            problems += "$path: $written, not a map"
            return
        }
        val keys = (node.key as? WrittenNode.Enum)?.values?.map { it.value }
        written.properties().forEach { (key, value) ->
            if (keys != null && key !in keys) problems += "$path: the key $key, not one of $keys"
            check(value, node.value, "$path.$key")
        }
    }

    /** What [owner] writes in its own place, as the model places it: every name, its value held to its node. */
    private fun checkObject(written: JsonNode, owner: WrittenNode.Object, path: String) {
        val placed = model.writtenOf(owner)
        val names = placed.filter { it.kind != WrittenNode.Placed.Kind.ANY_GETTER }.map { it.name }
        if (Shape.SHAPE_FORMAT in owner.shapes) {
            if (!written.isArray || written.size() != names.size) problems += "$path: $written, not an array of $names"
            return
        }
        if (!written.isObject) {
            problems += "$path: $written, not an object"
            return
        }
        // An any-getter's entries take any name; an object identity's id is no property's.
        val anyName = placed.any { it.kind == WrittenNode.Placed.Kind.ANY_GETTER } ||
            placed.any { Shape.OBJECT_IDENTITY in it.owner.shapes } || Shape.OBJECT_IDENTITY in owner.shapes
        if (!anyName) {
            (written.propertyNames() - names.toSet()).forEach {
                problems += "$path: the key $it, which the model does not write"
            }
        }
        placed.filter { it.kind == WrittenNode.Placed.Kind.PROPERTY }.forEach { place ->
            val property = checkNotNull(place.property)
            val value = written.get(place.name)
            when {
                value != null -> check(value, property.node, "$path.${place.name}")
                property.suppressed == WrittenNode.Suppressed.NEVER ->
                    problems += "$path: no key ${place.name}, which the model always writes"
            }
        }
    }

    private fun checkUnion(written: JsonNode, union: WrittenNode.Union, path: String) {
        val typeId = union.typeId
        val (name, value) = when (typeId?.inclusion) {
            WrittenNode.TypeIdInclusion.PROPERTY -> written.get(typeId.property)?.asString() to
                written.deepCopy().also { (it as tools.jackson.databind.node.ObjectNode).remove(typeId.property) }
            WrittenNode.TypeIdInclusion.EXISTING_PROPERTY -> written.get(typeId.property)?.asString() to written
            WrittenNode.TypeIdInclusion.WRAPPER_OBJECT ->
                written.propertyNames().singleOrNull() to written.values().singleOrNull()
            WrittenNode.TypeIdInclusion.WRAPPER_ARRAY -> written.get(0)?.asString() to written.get(1)
            else -> null to written
        }
        // A deduced branch has no id, and an external one has it in its owner, beside the value.
        val anyBranch = typeId?.id == WrittenNode.TypeIdKind.DEDUCTION ||
            typeId?.inclusion == WrittenNode.TypeIdInclusion.EXTERNAL_PROPERTY
        val named = union.branches.filter { anyBranch || it.name == null || it.name == name }
        val taken = named.any { branch ->
            WrittenModelJson(model).also { it.check(value ?: written, branch.node, path) }.problems.isEmpty()
        }
        if (!taken) problems += "$path: no branch of ${union.branches.map { it.name }} writes $written"
    }

    private fun textOf(node: JsonNode): String? = when {
        node.isNull -> null
        node.isString -> node.asString()
        else -> node.toString()
    }

    private fun kindOf(node: JsonNode): WrittenNode.JsonKind = when {
        node.isNull -> WrittenNode.JsonKind.NULL
        node.isString -> WrittenNode.JsonKind.STRING
        node.isBoolean -> WrittenNode.JsonKind.BOOLEAN
        node.isIntegralNumber -> WrittenNode.JsonKind.INTEGER
        else -> WrittenNode.JsonKind.NUMBER
    }
}
