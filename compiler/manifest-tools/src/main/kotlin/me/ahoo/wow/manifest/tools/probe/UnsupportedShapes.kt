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

import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.wow.manifest.tools.model.JacksonReads
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.membersOf
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import java.util.Collections
import java.util.IdentityHashMap
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's refusal of the shapes a state, an event or a command may not hold, at any depth: a member flattened into
 * its owner, an object open to names its class does not declare, and a reference wrapper. Each has a plain equivalent
 * that every reader of what is stored agrees on, which the refusal names.
 *
 * A service route's payload may hold them: it is never stored. So the refusal is a fragment's, asked where a build
 * completes one ([me.ahoo.wow.manifest.tools.ManifestTools.completeFragment]), and the introspector goes on describing
 * each shape, for the routes.
 *
 * A schema declared (`wow { schemaOverrides }`) of a class, or of a property by `Class#property`, excuses what stands
 * there, as it does any other shape ([WrittenModelRefusals]). A flattened member is its owner's shape, so only the
 * owner's schema excuses it: one of the member, or of the member's class, says nothing of the names it writes there.
 */
internal object UnsupportedShapes {
    /** A refused shape: [what] a place of it is, and the [remedy] that says what to write instead. */
    private enum class Group(val what: String, val remedy: String) {
        FLATTENED(
            "a member flattened into its owner by @JsonUnwrapped",
            "Hold a flattened member as a nested object (take @JsonUnwrapped off), or write its fields out in the " +
                "class that holds it.",
        ),
        OPEN_OBJECT(
            "an object open to names its class does not declare, by @JsonAnyGetter, @JsonAnySetter or @JsonAppend",
            "Hold the entries of an open object in a Map property of their own.",
        ),
        REFERENCE(
            "a reference wrapper",
            "Hold what a reference wrapper refers to as a nullable value (T?).",
        ),
    }

    private class Found(val group: Group, val place: String) {
        override fun toString(): String = "$place is ${group.what}"
    }

    private val OPTIONAL_NUMBERS: Set<Class<*>> =
        setOf(OptionalInt::class.java, OptionalLong::class.java, OptionalDouble::class.java)

    /** Fails on each such shape of [statesAndEvents] and of [commands], but where [declared] holds its schema. */
    fun refuse(
        statesAndEvents: Collection<Class<*>>,
        commands: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
    ) {
        val stored = statesAndEvents.distinct().map { it to (false to models.of(it, StateJson.mapper, StateJson.mapper)) }
        val sent = commands.distinct().map { it to (true to models.of(it, StateJson.mapper, WowJson.mapper)) }
        val found = (stored + sent).flatMap { (root, pair) ->
            Walk(pair.second, declared, models, pair.first).also { it.walk(root.name) }.found
        }.distinctBy { it.toString() }
        check(found.isEmpty()) { problem(found) }
    }

    private fun problem(found: List<Found>): String =
        "States, events and commands hold shapes Wow does not support there: ${found.joinToString("; ")}. " +
            found.map { it.group }.distinct().sorted().joinToString(" ") { it.remedy } +
            " That moves the value in the JSON: an event already stored then needs a new @Revision with an @Upgrade, " +
            "a state a rebuild of its snapshots. A service route's own request or response may hold these shapes. To " +
            "keep one, declare the schema of the class that holds it in wow { schemaOverrides.put(\"<class>\", " +
            "\"<JSON Schema>\") }."

    /**
     * Walks what a value of a [model]'s root holds, each object once, with the path it stands at: a bean's properties,
     * those only read among them, a container's elements and values, what a reference refers to, a union's branches, and
     * what is written in the place of a value class, a `@JsonValue` class or a converted value ([WrappedValues]).
     */
    private class Walk(
        private val model: WrittenModel,
        private val declared: Set<String>,
        private val models: WrittenModels,
        private val command: Boolean,
        private val seenTypes: MutableSet<JavaType> = HashSet(),
    ) {
        val found = mutableListOf<Found>()
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val wrapped = EnteredValues()

        /** Walks the root, naming it [path]. */
        fun walk(path: String) = walkNode(model.root, path)

        private fun walkNode(node: Node, path: String) {
            if (isExcused(node)) return
            recordReference(node, path)
            when (node) {
                is Node.Bean -> walkObject(model.objectOf(node), path)
                is Node.Object -> walkObject(node, path)
                is Node.Array -> walkNode(node.element, "$path[]")
                is Node.Map -> walkNode(node.value, "$path{}")
                is Node.Reference -> walkNode(node.content, path)
                is Node.Union -> node.branches.forEach { walkNode(it.node, branchPathOf(node, it, path)) }
                is Node.Declared -> walkWrapped(node, path)
                is Node.Unknown, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun recordReference(node: Node, path: String) {
            // By the type it has, whoever writes it: a serializer of its own makes of it no value of another shape.
            if (node.type.isReferenceType || node.type.rawClass in OPTIONAL_NUMBERS) {
                found += Found(Group.REFERENCE, "$path (${node.type.rawClass.name})")
            }
        }

        private fun walkWrapped(node: Node.Declared, path: String) {
            if (wrapped.enter(node)) {
                WrappedValues.writtenIn(model, node)?.let { walkNode(it, path) }
            }
        }

        private fun walkObject(owner: Node.Object, path: String) {
            if (!seenObjects.add(owner)) return
            if (owner.open != null || owner.anySetter != null) {
                found += Found(Group.OPEN_OBJECT, "$path (${owner.type.rawClass.name})")
            }
            owner.properties.forEach { property ->
                val at = "$path.${property.name}"
                // Its owner's shape, so asked before any schema of the member: one declared of that excuses nothing here.
                if (isFlattened(property)) {
                    val holder = property.declaring ?: owner.type.rawClass
                    found += Found(Group.FLATTENED, "$at (${holder.name}#${property.internalName})")
                }
                if (overrideKeyOf(property) !in declared) {
                    walkNode(property.node, at)
                    opaqueWriteOnlyTypeOf(property)?.let { walkExtraType(it, at) }
                }
            }
            if (command && !owner.readsProperties) walkUnmodelledCommand(owner, path)
        }

        private fun opaqueWriteOnlyTypeOf(property: Node.Property): JavaType? {
            if (!command || property.written) return null
            val node = property.node as? Node.Declared ?: return null
            return if (node.ref == null && node.written == null) node.type else null
        }

        private fun walkUnmodelledCommand(owner: Node.Object, path: String) {
            val modelled = owner.properties.mapTo(HashSet()) { it.name }
            val described = attempt {
                JacksonReads.reading(WowJson.mapper, owner.type).findProperties() +
                    JacksonReads.writing(WowJson.mapper, owner.type).findProperties()
            }.orEmpty()
            described.filter { it.name !in modelled }.forEach { def ->
                val at = "$path.${def.name}"
                if (membersOf(def).any { it.getAnnotation(JsonUnwrapped::class.java)?.enabled == true }) {
                    found += Found(Group.FLATTENED, "$at (${owner.type.rawClass.name}#${def.internalName})")
                }
                if ("${owner.type.rawClass.name}#${def.internalName}" !in declared) {
                    def.primaryType?.let { walkExtraType(it, at) }
                }
            }
        }

        private fun walkExtraType(type: JavaType, path: String) {
            if (!seenTypes.add(type)) return
            val nested = models.of(type, StateJson.mapper, WowJson.mapper)
            found += Walk(nested, declared, models, command = true, seenTypes).also { it.walk(path) }.found
        }

        private fun branchPathOf(union: Node.Union, branch: Node.Branch, path: String): String {
            val leaf = branch.node.type.rawClass
            return if (leaf == union.type.rawClass || union.readAs) path else "$path<${leaf.simpleName}>"
        }

        /** Whether a schema is declared of [node]'s class, or of what it is written as, or [node] is a sequence. */
        private fun isExcused(node: Node): Boolean = node.type.rawClass.name in declared ||
            node is Node.Declared && (WrappedValues.isDeclared(model, node, declared) || isSequence(node))

        /** Whether the writer or the reader unwraps [property], or a member of it asks for that and neither does. */
        private fun isFlattened(property: Node.Property): Boolean = property.unwrapped != null ||
            property.members.any { it.getAnnotation(JsonUnwrapped::class.java)?.enabled == true }

        /** Kotlin's `Sequence`, which Jackson writes through a converter, as [WrittenModelRefusals] leaves it accepted. */
        private fun isSequence(node: Node.Declared): Boolean = node.by == Node.DeclaredBy.CONVERTER &&
            Sequence::class.java.isAssignableFrom(node.type.rawClass)
    }
}
