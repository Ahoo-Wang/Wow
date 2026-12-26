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
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenNode
import tools.jackson.databind.JsonNode

/**
 * The JSON a mapper wrote, held to the [model] of what it writes: each key written is a name the model's object
 * writes, each name it always writes is there (an external type id beside each value written), no value is written
 * that the property's inclusion leaves out (a null, an empty text, array or map), and each value is of its node's kind;
 * [problems] each. The rows of [WrittenModelTest] read what [me.ahoo.wow.spi.json.StateJson] writes of their fixtures
 * with it.
 *
 * What it cannot hold, said here: a scalar's JSON kind (the model names the serializer, and a number under
 * `@JsonFormat(shape = STRING)` is written as text by a scalar serializer as well); a tree (any JSON is one); a value
 * written by a member or a serializer of its own ([WrittenNode.Declared]), whose shape the model does not describe;
 * whether an appended attribute is written (only when the call sets it, by `@JsonAppend`'s default inclusion); a
 * null under `NON_DEFAULT` on a class, which is written when the class's default instance holds a value there; a
 * null a value writes that is not null itself (a reference, empty under `NON_NULL` or holding a value that writes
 * null under any inclusion; a tree's `NullNode`; an enumeration's constant or a `@JsonValue` whose value is null),
 * which it does not hold as left out; and the JSON of a value of another class where a union's one branch is the class
 * an abstract type is read as ([WrittenNode.Union.readAs]): the writer writes each value as its own class, which the
 * model does not name.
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
        checkNames(written, owner, placed, names, path)
        placed.filter { it.kind == WrittenNode.Placed.Kind.PROPERTY }
            .forEach { checkProperty(written.get(it.name), checkNotNull(it.property), it.name, path) }
        // An external type id is written beside each value written.
        placed.filter { it.kind == WrittenNode.Placed.Kind.TYPE_ID }.forEach { place ->
            val value = placed.first { it.kind == WrittenNode.Placed.Kind.PROPERTY && it.property === place.property }
                .let { written.get(it.name) }
            if (value != null && !value.isNull && written.get(place.name) == null) {
                problems += "$path: no type id ${place.name} beside its value"
            }
        }
    }

    /** Each key [written] holds is a name the model writes: any, beside an any-getter or an object identity. */
    private fun checkNames(
        written: JsonNode,
        owner: WrittenNode.Object,
        placed: List<WrittenNode.Placed>,
        names: List<String>,
        path: String,
    ) {
        // An any-getter's entries take any name; an object identity's id is no property's.
        val anyName = placed.any { it.kind == WrittenNode.Placed.Kind.ANY_GETTER } ||
            placed.any { Shape.OBJECT_IDENTITY in it.owner.shapes } || Shape.OBJECT_IDENTITY in owner.shapes
        if (!anyName) {
            (written.propertyNames() - names.toSet()).forEach {
                problems += "$path: the key $it, which the model does not write"
            }
        }
    }

    /** A property's [value] under [name] in its owner at [path]: there unless left out, none its inclusion leaves out. */
    private fun checkProperty(value: JsonNode?, property: WrittenNode.Property, name: String, path: String) {
        val at = "$path.$name"
        when {
            value == null -> if (property.suppressed == WrittenNode.Suppressed.NEVER) {
                problems += "$path: no key $name, which the model always writes"
            }
            value.isNull && leavesOutNull(property) ->
                problems += "$at: null, which its inclusion ${property.suppressed} leaves out"
            property.suppressed == WrittenNode.Suppressed.EMPTY && isEmpty(value, property.node) ->
                problems += "$at: $value, which its inclusion EMPTY leaves out"
            else -> check(value, property.node, at)
        }
    }

    /**
     * Whether [property]'s inclusion leaves out each null written under it: Jackson leaves out a null itself only, so
     * not where the value is not null but writes one (a reference, empty or holding a value that writes null; a tree's
     * `NullNode`; an enumeration's constant or a `@JsonValue` whose value is null).
     */
    private fun leavesOutNull(property: WrittenNode.Property): Boolean = when (property.node) {
        is WrittenNode.Enum, is WrittenNode.Declared, is WrittenNode.Reference, is WrittenNode.Tree -> false
        else -> property.suppressed in NULL_LEFT_OUT
    }

    /** A value its serializer calls empty: an empty text of a scalar, an empty array, an empty map (not a bean). */
    private fun isEmpty(value: JsonNode, node: WrittenNode): Boolean = when (node) {
        is WrittenNode.Scalar -> value.isString && value.asString().isEmpty()
        is WrittenNode.Array, is WrittenNode.Map -> value.isContainer && value.isEmpty
        else -> false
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

    private companion object {
        /** The inclusions that always leave a null out. */
        val NULL_LEFT_OUT = setOf(
            WrittenNode.Suppressed.NULL,
            WrittenNode.Suppressed.ABSENT,
            WrittenNode.Suppressed.EMPTY,
        )
    }
}
