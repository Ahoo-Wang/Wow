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

import me.ahoo.wow.manifest.tools.model.WrittenHierarchies
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import java.lang.reflect.Array as JvmArray
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Verifies that every class or readable property declared in `wow { schemaOverrides }` and reached in a readable
 * position of a state, event, or command actually round-trips through Wow's JSON (#10389): writes a sample instance
 * and reads it back with the matching mapper (`StateJson.mapper` for states/events, `CommandBodyJson` + `WowJson.mapper`
 * for commands). Refuses when writing or reading back fails; tells [warn] once per class when no instance can be
 * constructed.
 */
internal object DeclaredTypeProbe {
    private const val MAX_SAMPLE_DEPTH = 4

    private data class Target(
        val instanceType: JavaType,
        val wireType: JavaType,
        val command: Boolean,
    )

    private class UnionBox<T>(val value: T)

    fun requireRoundTrips(
        statesAndEvents: Collection<Class<*>>,
        commands: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
        warn: (String) -> Unit,
    ) {
        if (declared.isEmpty()) return
        val targets = LinkedHashMap<Target, MutableSet<String>>()
        statesAndEvents.distinct().forEach { root ->
            val model = models.of(root, StateJson.mapper, StateJson.mapper)
            Collector(model, command = false, declared, targets).walk(model.root, root.name, readable = true)
        }
        commands.distinct().forEach { root ->
            val model = models.of(root, StateJson.mapper, WowJson.mapper)
            Collector(model, command = true, declared, targets).walk(model.root, root.name, readable = true)
        }
        val problems = mutableListOf<String>()
        val warned = HashSet<String>()
        for ((target, paths) in targets) {
            val instance = sampleInstance(target.instanceType)
            if (instance == null) {
                if (warned.add(target.instanceType.rawClass.name)) {
                    warn(warning(target.instanceType, UnprobedClasses.unbuiltReason(target.instanceType)))
                }
                continue
            }
            probe(target, instance)?.let { reason ->
                problems += "${paths.joinToString(", ")} (${target.instanceType.rawClass.name}): $reason"
            }
        }
        check(problems.isEmpty()) { problem(problems) }
    }

    /**
     * Constructs a well-typed sample instance of [type] without substituting untyped strings for unbuildable element
     * types (so deep recursive collections fall back to empty containers rather than failing serialization with
     * `ClassCastException`).
     */
    @Suppress("ReturnCount")
    private fun sampleInstance(type: JavaType, depth: Int = 0): Any? {
        if (depth > MAX_SAMPLE_DEPTH) return null
        val raw = type.rawClass
        sampleLeaf(raw)?.let { return it }
        return sampleContainerOrReference(type, raw, depth)
            ?: if (raw.isInterface || Modifier.isAbstract(raw.modifiers)) {
                sampleSubtype(raw, depth)
            } else {
                sampleObject(type, raw, depth)
            }
    }

    private fun sampleLeaf(raw: Class<*>): Any? {
        if (raw.isEnum) return raw.enumConstants?.firstOrNull()
        return attempt { raw.kotlin.objectInstance } ?: ProbeScalars.distinct(raw, null)
    }

    private fun sampleContainerOrReference(type: JavaType, raw: Class<*>, depth: Int): Any? = when {
        raw == Optional::class.java -> Optional.ofNullable(type.referencedType?.let { sampleInstance(it, depth + 1) })
        raw == AtomicReference::class.java ->
            AtomicReference(type.referencedType?.let { sampleInstance(it, depth + 1) })
        raw.isArray -> sampleArray(type, depth)
        Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java -> sampleCollection(type, depth)
        Map::class.java.isAssignableFrom(raw) -> sampleMap(type, depth)
        else -> null
    }

    private fun sampleArray(type: JavaType, depth: Int): Any? {
        val component = type.rawClass.componentType
        val elem = type.contentType?.let { sampleInstance(it, depth + 1) }
        return if (elem != null) {
            attempt { JvmArray.newInstance(component, 1).also { JvmArray.set(it, 0, elem) } }
        } else {
            attempt { JvmArray.newInstance(component, 0) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun sampleCollection(type: JavaType, depth: Int): Any? {
        val container = emptyContainer(type) as? MutableCollection<Any?> ?: return null
        val elemType = type.contentType ?: type.findTypeParameters(Iterable::class.java).firstOrNull()
        if (elemType != null && !elemType.rawClass.isAssignableFrom(type.rawClass)) {
            sampleInstance(elemType, depth + 1)?.let { elem -> attempt { container.add(elem) } }
        }
        return container
    }

    @Suppress("UNCHECKED_CAST")
    private fun sampleMap(type: JavaType, depth: Int): Any? {
        val container = emptyContainer(type) as? MutableMap<Any?, Any?> ?: return null
        val key = StateSnapshotProbe.mapKeyFor(type.keyType)
        val valType = type.contentType
        if (valType != null && !valType.rawClass.isAssignableFrom(type.rawClass)) {
            sampleInstance(valType, depth + 1)?.let { value -> attempt { container[key] = value } }
        }
        return container
    }

    private fun emptyContainer(type: JavaType): Any? = StateSnapshotProbe.newEmptyContainer(type)
        ?: attempt { type.rawClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance() }

    private fun sampleSubtype(raw: Class<*>, depth: Int): Any? {
        val hierarchies = WrittenHierarchies(
            StateJson.mapper._serializationContext(),
            StateJson.mapper._deserializationContext(),
        )
        return attempt { hierarchies.leavesOf(raw, null) }.orEmpty()
            .firstNotNullOfOrNull { leaf -> sampleInstance(StateJson.mapper.constructType(leaf), depth + 1) }
    }

    private fun sampleObject(type: JavaType, raw: Class<*>, depth: Int): Any? {
        val created = sampleKotlin(type, raw, depth)
            ?: attempt { raw.getDeclaredConstructor().apply { isAccessible = true }.newInstance() }
            ?: (if (raw.isValueClass()) null else attempt { StateJson.mapper.readerFor(type).readValue<Any>("{}") })
            ?: return null
        StateSnapshotProbe.initializeLateinitVars(created, type, depth)
        return created
    }

    private fun sampleKotlin(type: JavaType, raw: Class<*>, depth: Int): Any? {
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val ctor = attempt { raw.kotlin.primaryConstructor } ?: return null
        ctor.isAccessible = true
        val populated = HashMap<KParameter, Any?>()
        val required = HashMap<KParameter, Any?>()
        for (param in ctor.parameters) {
            val resolved = StateSnapshotProbe.resolveKType(param.type, type.bindings)
            val value = resolved?.let { sampleInstance(it, depth + 1) }
            if (param.isOptional) {
                if (value != null) populated[param] = value
                continue
            }
            if (value == null && !param.type.isMarkedNullable) return null
            populated[param] = value
            required[param] = value
        }
        return attempt { ctor.callBy(populated) }
            ?: if (populated.size != required.size) attempt { ctor.callBy(required) } else null
    }

    @Suppress("TooGenericExceptionCaught")
    private fun probe(target: Target, instance: Any): String? {
        val reader = if (target.command) WowJson.mapper else StateJson.mapper
        val boxed = target.wireType != target.instanceType
        val probeType = if (boxed) {
            reader.typeFactory.constructParametricType(UnionBox::class.java, target.wireType)
        } else {
            target.wireType
        }
        val probeValue = if (boxed) UnionBox(instance) else instance
        val json = try {
            if (target.command && !boxed && probeType.bindings.isEmpty) {
                CommandBodyJson.text(probeValue)
            } else {
                reader.writerFor(probeType).writeValueAsString(probeValue)
            }
        } catch (failure: Exception) {
            return "Wow's JSON could not write an instance of it (${UnprobedClasses.summary(failure)})"
        } catch (_: StackOverflowError) {
            reader.clearCaches()
            return "Wow's JSON overflowed the stack while writing an instance of it"
        }
        return try {
            reader.readerFor(probeType).readValue<Any>(json)
            null
        } catch (failure: Exception) {
            "Wow's JSON could not read back what it wrote of it (${UnprobedClasses.summary(failure)})"
        } catch (_: StackOverflowError) {
            reader.clearCaches()
            "Wow's JSON overflowed the stack while reading back what it wrote of it"
        }
    }

    private fun warning(type: JavaType, reason: String): String =
        "The build could not probe declared type ${type.rawClass.name} by a JSON round trip: $reason. " +
            "Verify that Wow's JSON can read back what its serializer writes."

    private fun problem(problems: List<String>): String =
        "Declared types whose JSON Wow's JSON cannot write and read back: ${problems.joinToString("; ")}. " +
            "A declared schema says how a value is written, not that Wow's JSON can read it back: give each " +
            "declared type or property a matching reader (@JsonDeserialize using or converter)."

    private class Collector(
        private val model: WrittenModel,
        private val command: Boolean,
        private val declared: Set<String>,
        private val targets: MutableMap<Target, MutableSet<String>>,
    ) {
        private val seenObjects = IdentityHashMap<Node.Object, MutableSet<Boolean>>()
        private val wrapped = EnteredValues()

        @Suppress("LongParameterList")
        fun walk(
            node: Node,
            path: String,
            readable: Boolean,
            property: Node.Property? = null,
            unionType: JavaType? = null,
            enclosingOwner: JavaType? = null,
            propertyTypedOwner: JavaType? = null,
        ) {
            recordIfDeclared(node.type, path, readable, unionType, propertyTypedOwner)
            when (node) {
                is Node.Bean -> walkObject(model.objectOf(node), path, readable, unionType, propertyTypedOwner)
                is Node.Object -> walkObject(node, path, readable, unionType, propertyTypedOwner)
                is Node.Array -> walk(node.element, "$path[]", readable, property, enclosingOwner = enclosingOwner)
                is Node.Map -> walk(node.value, "$path{}", readable, property, enclosingOwner = enclosingOwner)
                is Node.Reference -> walk(node.content, path, readable, property, enclosingOwner = enclosingOwner)
                is Node.Union -> walkUnion(node, path, readable, property, enclosingOwner)
                is Node.Declared -> walkDeclared(
                    node,
                    path,
                    readable,
                    property,
                    unionType,
                    enclosingOwner,
                    propertyTypedOwner,
                )
                is Node.Unknown, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun walkUnion(
            node: Node.Union,
            path: String,
            readable: Boolean,
            property: Node.Property?,
            enclosingOwner: JavaType?,
        ) {
            val hasClassTypeId = node.typeId != null &&
                attempt { StateJson.mapper._serializationContext().findTypeSerializer(node.type) } != null
            val branchWire = node.type.takeIf { hasClassTypeId }
            val branchOwner = enclosingOwner.takeIf { node.typeId != null && !hasClassTypeId }
            node.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val branchPath = if (leaf == node.type.rawClass || node.readAs) path else "$path<${leaf.simpleName}>"
                walk(
                    branch.node,
                    branchPath,
                    readable,
                    property,
                    unionType = branchWire,
                    enclosingOwner = enclosingOwner,
                    propertyTypedOwner = branchOwner,
                )
            }
        }

        private fun walkObject(
            owner: Node.Object,
            path: String,
            readable: Boolean,
            unionType: JavaType?,
            propertyTypedOwner: JavaType?,
        ) {
            if (!seenObjects.getOrPut(owner) { HashSet() }.add(readable)) return
            recordIfDeclared(owner.type, path, readable, unionType, propertyTypedOwner)
            if (owner.readerKind != Node.ReaderKind.PROPERTIES) return
            owner.properties.forEach { property -> walkProperty(owner, property, path, readable) }
        }

        private fun recordIfDeclared(
            type: JavaType,
            path: String,
            readable: Boolean,
            unionType: JavaType?,
            propertyTypedOwner: JavaType?,
        ) {
            if (!readable || type.rawClass.name !in declared) return
            if (propertyTypedOwner != null) {
                record(propertyTypedOwner, propertyTypedOwner, path)
            } else {
                record(type, unionType ?: type, path)
            }
        }

        private fun walkProperty(owner: Node.Object, property: Node.Property, path: String, readable: Boolean) {
            val childPath = "$path.${property.name}"
            val propReadable = readable && property.read != null
            if (propReadable && isPropertyTarget(property)) {
                record(owner.type, owner.type, childPath)
            }
            walk(
                property.node,
                childPath,
                propReadable && !property.readWhole,
                property,
                enclosingOwner = owner.type,
            )
        }

        private fun isPropertyTarget(property: Node.Property): Boolean {
            val propKey = property.declaring?.let { "${it.name}#${property.internalName}" }
            if (propKey != null && propKey in declared) return true
            return property.readWhole && property.node.type.rawClass.name in declared
        }

        @Suppress("LongParameterList")
        private fun walkDeclared(
            node: Node.Declared,
            path: String,
            readable: Boolean,
            property: Node.Property?,
            unionType: JavaType?,
            enclosingOwner: JavaType?,
            propertyTypedOwner: JavaType?,
        ) {
            if (!wrapped.enter(node, readable)) return
            if (node.held == null && !WrappedValues.isReadBack(node, property)) return
            WrappedValues.writtenIn(model, node)?.let { inner ->
                val innerUnion = unionType?.takeIf { it.rawClass.isAssignableFrom(inner.type.rawClass) }
                walk(
                    inner,
                    path,
                    readable,
                    null,
                    unionType = innerUnion,
                    enclosingOwner = enclosingOwner,
                    propertyTypedOwner = propertyTypedOwner.takeIf { node.held != null },
                )
            }
        }

        private fun record(instanceType: JavaType, wireType: JavaType, path: String) {
            targets.getOrPut(Target(instanceType, wireType, command)) { LinkedHashSet() } += path
        }
    }
}
