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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.model.WrittenModel
import tools.jackson.databind.JavaType
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Walks what Jackson's own readers read of a model, to refuse an unwrapped member that may be null, as it is declared or
 * as the place that holds its class binds its type (#10549), and that one of them reads by the properties of its class.
 * What a deserializer of the application's own reads, a class's or a property's, is not entered: it can tell a missing
 * name from a value. A converter cannot, which is given what Jackson has read of the class it converts from: that one
 * is walked ([modelOf]). Nor is what nothing reads back, a computed property's value. A marked member of another kind
 * (a map, a list, a scalar) Jackson writes and reads under its own name, and a null one reads back.
 *
 * What a value class, a `@JsonValue` class or a converted value is written as, and an any-getter's entry, is walked as a
 * value held directly is ([WrappedValues], #10531).
 *
 * Of each object [written] holds, it asks as well whether a marked member is read where it is written ([places]).
 */
internal class UnwrappedWalk(
    written: WrittenModel,
    private val places: UnwrappedPlaces,
    private val modelOf: (JavaType) -> WrittenModel,
) {
    /** The members that may be null, and those written in one place and read in another. */
    val nulls = mutableListOf<String>()
    val apart = mutableListOf<String>()

    private val writtenObjects = ReachedObjects.writtenIn(written)
    private val writtenTypes = writtenObjects.mapTo(HashSet()) { it.type }

    /** Without one, an unwrapped member's names are always written, whatever a converter reads. */
    private val leavesOut = writtenObjects.any { owner -> owner.properties.any { it.unwrapped?.mayHoldNull == true } }
    private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
    private val wrapped = EnteredValues()

    fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path)

    private fun walkNode(model: WrittenModel, node: Node, path: String) {
        when (node) {
            is Node.Array -> walkNode(model, node.element, "$path[]")
            is Node.Map -> walkNode(model, node.value, "$path{}")
            is Node.Reference -> walkNode(model, node.content, path)
            is Node.Union ->
                node.branches.forEach { walkNode(model, it.node, "$path<${it.node.type.rawClass.simpleName}>") }
            is Node.Declared -> if (wrapped.enter(node)) walkWrapped(model, node, path)
            else -> model.objectOf(node)?.let { walkObject(model, it, path) }
        }
    }

    /** What [node] is written as; the class its class's own converter converts from, which that one is given. */
    private fun walkWrapped(model: WrittenModel, node: Node.Declared, path: String) {
        val from = WrappedValues.convertedFrom(node)
        if (from != null) {
            walk(modelOf(from), path)
        } else if (WrappedValues.isReadBack(node, null)) {
            WrappedValues.insideOf(model, node)?.let { walkNode(model, it, path) }
        }
    }

    private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
        if (!seenObjects.add(owner)) return
        val from = owner.convertedFrom
        when {
            from != null -> walk(modelOf(from), path)
            owner.readerKind != Node.ReaderKind.CUSTOM -> {
                // What only a converter reads is written as another class, which is the one to ask.
                if (owner.type in writtenTypes) {
                    val placed = {
                        model.writtenOf(owner).filter { it.through.isNotEmpty() }.mapTo(HashSet()) { it.name }
                    }
                    places.apart(owner.type, placed).mapTo(apart) { (name, where) ->
                        "$path.$name (${owner.type.rawClass.name}#$name): $where"
                    }
                }
                owner.properties.filter { it.read != null }.forEach { walkProperty(model, owner, it, path) }
                owner.anyGetterValue?.let { WrappedValues.entryOf(model, it) }?.let { walkNode(model, it, "$path{}") }
            }
        }
    }

    private fun walkProperty(model: WrittenModel, owner: Node.Object, property: Node.Property, path: String) {
        val converted = property.convertedFrom?.let(modelOf)
        if (property.readWhole && converted == null) return
        val read = converted ?: model
        val node = converted?.root ?: property.node
        // A container is not unwrapped, whatever its elements are converted from.
        val container = property.node is Node.Array || property.node is Node.Map
        val nullableUnwrapped = property.unwrapped?.mayHoldNull == true && !container
        if (leavesOut && nullableUnwrapped && isReadInPlace(read, node)) {
            val declaring = property.declaring ?: owner.type.rawClass
            nulls += "$path.${property.name} (${declaring.name}#${property.internalName})"
        }
        walkNode(read, node, "$path.${property.name}")
    }

    /** Whether Jackson reads an unwrapped value, [node], from its owner's place, by the properties of its class. */
    private fun isReadInPlace(model: WrittenModel, node: Node): Boolean = when (node) {
        // An abstract type its reader reads as a class (`@JsonDeserialize(as = …)`).
        is Node.Union -> node.readType != null
        else -> model.objectOf(node)?.let {
            it.readerKind != Node.ReaderKind.CUSTOM || it.convertedFrom != null
        } == true
    }
}
