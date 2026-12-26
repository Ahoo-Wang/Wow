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
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Walks what Wow's JSON writes of a model, to find a shape it does not read back ([WrittenModelRefusals], round-trip
 * mismatches 1 to 4): directly held, written in the place of a value class, a `@JsonValue` class or a converted value
 * that is read by its own class ([WrappedValues]), or as an any-getter's entry (#10531, #11158). Without
 * [checkWriteRoundTrip], only the map keys nothing reads, as a service route's request asks (#9321).
 */
internal class RoundTripWalk(private val checkWriteRoundTrip: Boolean = true) {
    val found = mutableListOf<String>()
    private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
    private val wrapped = EnteredValues()

    fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path, checkMapKeys = true, null)

    private fun walkNode(
        model: WrittenModel,
        node: Node,
        path: String,
        checkMapKeys: Boolean,
        property: Node.Property?,
    ) {
        when (node) {
            is Node.Bean -> walkObject(model, model.objectOf(node), path)
            is Node.Object -> walkObject(model, node, path)
            is Node.Array -> walkNode(model, node.element, "$path[]", checkMapKeys, property)
            is Node.Map -> walkMap(model, node, path, checkMapKeys, property)
            is Node.Reference -> walkNode(model, node.content, path, checkMapKeys, property)
            is Node.Union -> node.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                walkNode(model, branch.node, branchPath, checkMapKeys, property)
            }
            is Node.Declared -> walkWrapped(model, node, path, checkMapKeys, property)
            is Node.Unknown, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
        }
    }

    private fun walkMap(
        model: WrittenModel,
        node: Node.Map,
        path: String,
        checkMapKeys: Boolean,
        property: Node.Property?,
    ) {
        if (checkMapKeys && !node.readableKey) {
            found += "$path{key} (${node.key.type.rawClass.name}): map key has no KeyDeserializer " +
                "and cannot be read back"
        }
        walkNode(model, node.key, "$path{key}", checkMapKeys, property)
        walkNode(model, node.value, "$path{}", checkMapKeys, property)
    }

    private fun walkWrapped(
        model: WrittenModel,
        node: Node.Declared,
        path: String,
        checkMapKeys: Boolean,
        property: Node.Property?,
    ) {
        if (!wrapped.enter(node, checkMapKeys)) return
        if (!WrappedValues.isReadBack(node, property)) {
            if (checkWriteRoundTrip) {
                WrappedValues.mismatchedCreatorMessage(model, node, property, path)?.let(found::add)
            }
            return
        }
        WrappedValues.insideOf(model, node)?.let { walkNode(model, it, path, checkMapKeys, null) }
    }

    private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
        if (!seenObjects.add(owner)) return
        val raw = owner.type.rawClass
        val unwalked = WrittenShapes.UNWALKED_PACKAGES.any { raw.name.startsWith(it) }
        if (checkWriteRoundTrip && !unwalked) {
            checkRoundTrip(owner, raw, path)
        }
        val checkKeys = owner.readerKind != Node.ReaderKind.CUSTOM
        for (property in owner.properties) {
            walkNode(model, property.node, "$path.${property.name}", checkKeys, property)
        }
        WrappedValues.readBackEntryOf(model, owner)?.let { walkNode(model, it, "$path{}", checkKeys, null) }
    }

    private fun checkRoundTrip(owner: Node.Object, raw: Class<*>, path: String) {
        if (raw.isEnum) {
            found += "$path (${raw.name}): enum written as JSON object (@JsonFormat(shape = OBJECT)) cannot be read back"
            return
        }
        if (owner.readerKind == Node.ReaderKind.DELEGATING && raw.isInner) {
            found += "$path (${raw.name}): is an inner class, which Jackson builds only inside an instance of " +
                "${raw.enclosingClass.name} it is reading, and which the Manifest's checks do not take"
        } else if (owner.readerKind == Node.ReaderKind.DELEGATING) {
            found += "$path (${raw.name}): written as a JSON object but read by a " +
                "delegating or scalar creator that cannot read an object back"
        }
        if (owner.open?.anyGetter != null && owner.anySetter == null && owner.readerKind != Node.ReaderKind.CUSTOM) {
            found += "$path (${raw.name}): declares @JsonAnyGetter without @JsonAnySetter, so flattened entries " +
                "cannot be read back"
        }
    }

    /** Whether this is an inner class: a Kotlin `inner class`, a Java nested class that is not `static`. */
    private val Class<*>.isInner: Boolean get() = isMemberClass && !Modifier.isStatic(modifiers)
}
