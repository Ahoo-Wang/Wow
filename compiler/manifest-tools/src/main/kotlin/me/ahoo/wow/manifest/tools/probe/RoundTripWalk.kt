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
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.json.JsonMapper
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
internal class RoundTripWalk(
    private val checkWriteRoundTrip: Boolean = true,
    private val reader: JsonMapper = StateJson.mapper,
    private val warn: (String) -> Unit = {},
) {
    val found = mutableListOf<String>()
    private val seenObjects = IdentityHashMap<Node.Object, MutableSet<Boolean>>()
    private val checkedObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
    private val wrapped = EnteredValues()

    fun walk(model: WrittenModel, path: String) =
        walkNode(model, model.root, path, checkMapKeys = true, readBack = true, probeJsonKeys = true, property = null)

    @Suppress("LongParameterList")
    private fun walkNode(
        model: WrittenModel,
        node: Node,
        path: String,
        checkMapKeys: Boolean,
        readBack: Boolean,
        probeJsonKeys: Boolean,
        property: Node.Property?,
    ) {
        when (node) {
            is Node.Bean ->
                walkObject(model, model.objectOf(node), path, readBack && readsTarget(property, node.type.rawClass))
            is Node.Object ->
                walkObject(model, node, path, readBack && readsTarget(property, node.type.rawClass))
            is Node.Array -> walkNode(model, node.element, "$path[]", checkMapKeys, readBack, probeJsonKeys, property)
            is Node.Map -> walkMap(model, node, path, checkMapKeys, readBack, probeJsonKeys, property)
            is Node.Reference -> walkNode(model, node.content, path, checkMapKeys, readBack, probeJsonKeys, property)
            is Node.Union -> walkUnion(model, node, path, checkMapKeys, readBack, probeJsonKeys, property)
            is Node.Declared -> walkWrapped(model, node, path, checkMapKeys, readBack, probeJsonKeys, property)
            is Node.Unknown, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
        }
    }

    @Suppress("LongParameterList")
    private fun walkUnion(
        model: WrittenModel,
        node: Node.Union,
        path: String,
        checkMapKeys: Boolean,
        readBack: Boolean,
        probeJsonKeys: Boolean,
        property: Node.Property?,
    ) {
        val compared = checkWriteRoundTrip && readBack && !node.customReader &&
            readsTarget(property, node.type.rawClass) && node.typeId?.id in DUPLICATE_TYPE_ID_KINDS
        if (compared) {
            node.branches.filter { !it.ownReader }.forEach { branch ->
                val written = branch.node.type.rawClass
                val other = branch.readAs?.takeIf { it != written } ?: return@forEach
                found += "$path (${node.type.rawClass.name}): subtypes ${written.name}, ${other.name} share type " +
                    "id '${branch.name}'; give each subtype a name of its own"
            }
        }
        node.branches.forEach { branch ->
            val leaf = branch.node.type.rawClass
            val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
            walkNode(model, branch.node, branchPath, checkMapKeys, readBack, probeJsonKeys, property)
        }
    }

    /** Whether [property]'s reader reads [target] itself (no converter, or a converter whose input carries [target]). */
    private fun readsTarget(property: Node.Property?, target: Class<*>): Boolean {
        val from = property?.convertedFrom ?: return true
        return generateSequence(from) { it.contentType ?: it.referencedType }.any {
            it.rawClass != Any::class.java &&
                (it.rawClass.isAssignableFrom(target) || target.isAssignableFrom(it.rawClass))
        }
    }

    @Suppress("LongParameterList")
    private fun walkMap(
        model: WrittenModel,
        node: Node.Map,
        path: String,
        checkMapKeys: Boolean,
        readBack: Boolean,
        probeJsonKeys: Boolean,
        property: Node.Property?,
    ) {
        val readableProperty = property == null || property.read != null
        if (checkMapKeys && !node.readableKey) {
            found += "$path{key} (${node.key.type.rawClass.name}): map key has no KeyDeserializer " +
                "and cannot be read back"
        } else if (probeJsonKeys && readableProperty) {
            JsonKeyProbe.mismatch(node, property, reader, path, warn)?.let(found::add)
        }
        walkNode(model, node.key, "$path{key}", checkMapKeys, readBack, probeJsonKeys, property)
        walkNode(model, node.value, "$path{}", checkMapKeys, readBack, probeJsonKeys, property)
    }

    @Suppress("LongParameterList")
    private fun walkWrapped(
        model: WrittenModel,
        node: Node.Declared,
        path: String,
        checkMapKeys: Boolean,
        readBack: Boolean,
        probeJsonKeys: Boolean,
        property: Node.Property?,
    ) {
        val state = (if (checkMapKeys) 1 else 0) or (if (readBack) 2 else 0) or (if (probeJsonKeys) 4 else 0)
        if (!wrapped.enter(node, state)) return
        if (!WrappedValues.isReadBack(node, property)) {
            if (checkWriteRoundTrip && readBack) {
                WrappedValues.mismatchedCreatorMessage(model, node, property, path)?.let(found::add)
            }
            return
        }
        WrappedValues.insideOf(model, node)?.let {
            walkNode(model, it, path, checkMapKeys, readBack, probeJsonKeys, null)
        }
    }

    private fun walkObject(model: WrittenModel, owner: Node.Object, path: String, readBack: Boolean) {
        val ownerReadBack = readBack && owner.readerKind != Node.ReaderKind.CUSTOM
        if (!seenObjects.getOrPut(owner) { HashSet() }.add(ownerReadBack)) return
        val firstVisit = checkedObjects.add(owner)
        val raw = owner.type.rawClass
        val unwalked = WrittenShapes.UNWALKED_PACKAGES.any { raw.name.startsWith(it) }
        if (firstVisit && checkWriteRoundTrip && !unwalked) {
            checkRoundTrip(owner, raw, path)
        }
        val checkKeys = firstVisit && owner.readerKind != Node.ReaderKind.CUSTOM
        for (property in owner.properties) {
            val propReadBack = isPropertyReadBack(ownerReadBack, property)
            val propProbeKeys = ownerReadBack && property.read != null
            walkNode(model, property.node, "$path.${property.name}", checkKeys, propReadBack, propProbeKeys, property)
        }
        WrappedValues.readBackEntryOf(model, owner)?.let {
            walkNode(model, it, "$path{}", checkKeys, ownerReadBack, ownerReadBack, null)
        }
    }

    private fun isPropertyReadBack(ownerReadBack: Boolean, property: Node.Property): Boolean =
        ownerReadBack && property.read != null &&
            (!property.readWhole || property.convertedFrom != null || property.readByTypeId)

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

    private companion object {
        val DUPLICATE_TYPE_ID_KINDS: Set<Node.TypeIdKind> = setOf(
            Node.TypeIdKind.NAME,
            Node.TypeIdKind.SIMPLE_NAME,
        )
    }
}
