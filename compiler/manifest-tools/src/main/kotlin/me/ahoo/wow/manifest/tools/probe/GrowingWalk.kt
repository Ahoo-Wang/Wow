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

import me.ahoo.wow.manifest.tools.model.GrowingTypes
import me.ahoo.wow.manifest.tools.model.ValueClassTypes
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Finds where what Wow's JSON writes of a type holds one whose type arguments grow at each level ([GrowingTypes]), at
 * any depth and through what a value class holds ([Node.Declared.held]) and what a `@JsonValue` member gives. Whatever
 * schema is declared does not end the walk: a check that follows the types themselves does not end at one either
 * (#11049).
 */
internal class GrowingWalk(private val models: WrittenModels) {
    /** Each place of a growing type, with the type. */
    val found = LinkedHashSet<String>()

    private val types = ValueClassTypes(StateJson.mapper.typeFactory)
    private val walkedTypes = HashSet<JavaType>()
    private val walkedObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())

    /** Walks [type], held at [path]. */
    fun walk(type: JavaType, path: String) {
        if (!walkedTypes.add(type)) return
        val model = models.of(type, StateJson.mapper, StateJson.mapper)
        walk(model, model.root, path)
    }

    private fun walk(model: WrittenModel, node: Node, path: String) {
        when (node) {
            is Node.Bean -> walkObject(model, model.objectOf(node), path)
            is Node.Object -> walkObject(model, node, path)
            is Node.Array -> walk(model, node.element, "$path[]")
            is Node.Map -> walk(model, node.value, "$path{}")
            is Node.Reference -> walk(model, node.content, path)
            is Node.Union -> node.branches.forEach { walk(model, it.node, path) }
            is Node.Declared -> (node.held ?: types.memberOf(node.type))?.let { walk(it, path) }
            is Node.Unknown -> walkUnknown(node, path)
            is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
        }
    }

    /** The Kotlin module's serializer of a value class's `@JsonValue` function is one that no row classes. */
    private fun walkUnknown(node: Node.Unknown, path: String) {
        if (node.isGrowing) {
            found += "$path, a ${node.type.toCanonical()}"
        } else {
            types.memberOf(node.type)?.let { walk(it, path) }
        }
    }

    private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
        if (!walkedObjects.add(owner)) return
        owner.properties.filter { it.written }.forEach { walk(model, it.node, "$path.${it.name}") }
    }
}
