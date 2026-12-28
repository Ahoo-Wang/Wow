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
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.json.JsonMapper
import java.util.Collections
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Refuses non-value-class polymorphic subtypes whose `@JsonValue` member returns another polymorphic type, a nullable
 * type, a reference type (`Optional` / `AtomicReference`), or an enum with a null constant (#11159).
 *
 * When Jackson serializes a polymorphic subtype via `JsonValueSerializer`, it reroutes the enclosing type id onto the
 * returned value: an inner polymorphic type loses its own type id on serialization, and a `null` or empty reference
 * writes bare `null` with no enclosing type id at all, failing read/replay regardless of any `schemaOverrides`.
 */
internal object PolymorphicJsonValues {
    fun refuse(
        storedAndResponses: Collection<Class<*>>,
        sent: Collection<Class<*>>,
        models: WrittenModels,
    ) {
        val found = buildList {
            storedAndResponses.distinct().forEach { root ->
                addAll(problemsOf(root, StateJson.mapper, models))
            }
            sent.distinct().forEach { root ->
                addAll(problemsOf(root, WowJson.mapper, models))
            }
        }.distinct()
        check(found.isEmpty()) { problem(found) }
    }

    private fun problemsOf(root: Class<*>, reader: JsonMapper, models: WrittenModels): List<String> =
        Walk().also { it.walk(models.of(root, StateJson.mapper, reader), root.name) }.found

    private fun problem(problems: List<String>): String =
        "Polymorphic subtypes whose @JsonValue member collides with a type id or may write bare null: " +
            "${problems.joinToString("; ")}. Wrap the value as a named property on the subtype instead of using " +
            "@JsonValue, or make the @JsonValue return type non-nullable and non-polymorphic; no schema override " +
            "lets it through."

    private class Walk {
        val found = mutableListOf<String>()
        private val seenObjects = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val wrapped = EnteredValues()

        fun walk(model: WrittenModel, path: String) = walkNode(model, model.root, path)

        private fun walkNode(model: WrittenModel, node: Node, path: String) {
            model.objectOf(node)?.let { return walkObject(model, it, path) }
            when (node) {
                is Node.Array -> walkNode(model, node.element, "$path[]")
                is Node.Map -> walkNode(model, node.value, "$path{}")
                is Node.Reference -> walkNode(model, node.content, path)
                is Node.Union -> walkUnion(model, node, path)
                is Node.Declared -> walkDeclared(model, node, path)
                is Node.Bean, is Node.Object, is Node.Unknown, is Node.Scalar, is Node.Enum, is Node.Tree -> Unit
            }
        }

        private fun walkObject(model: WrittenModel, owner: Node.Object, path: String) {
            if (!seenObjects.add(owner)) return
            for (property in owner.properties) {
                walkNode(model, property.node, "$path.${property.name}")
            }
            owner.anyGetterValue?.let { WrappedValues.entryOf(model, it) }?.let { entry ->
                walkNode(model, entry, "$path{}")
            }
            owner.anySetterValue?.let { WrappedValues.entryOf(model, it) }?.let { entry ->
                walkNode(model, entry, "$path{}")
            }
        }

        private fun walkDeclared(model: WrittenModel, node: Node.Declared, path: String) {
            if (!wrapped.enter(node)) return
            WrappedValues.writtenIn(model, node)?.let { walkNode(model, it, path) }
        }

        private fun walkUnion(model: WrittenModel, union: Node.Union, path: String) {
            val hasTypeId = union.typeId != null && union.typeId.id != Node.TypeIdKind.NONE
            union.branches.forEach { branch ->
                val leaf = branch.node.type.rawClass
                val branchPath = if (leaf == union.type.rawClass || union.readAs) path else "$path<${leaf.simpleName}>"
                if (hasTypeId) {
                    val seen = Collections.newSetFromMap(IdentityHashMap<Node, Boolean>())
                    checkBranch(model, union, branch.node, branchPath, seen)
                }
                walkNode(model, branch.node, branchPath)
            }
        }

        private fun checkBranch(
            model: WrittenModel,
            union: Node.Union,
            branch: Node,
            path: String,
            seen: MutableSet<Node>,
        ) {
            when {
                branch is Node.Declared && branch.by == Node.DeclaredBy.JSON_VALUE ->
                    checkJsonValueChain(model, union, branch, path, seen)
                branch is Node.Enum && branch.values.any { it.kind == Node.JsonKind.NULL } ->
                    found += "$path (${branch.type.rawClass.name}): @JsonValue enum writes null, beside which " +
                        "the type id of ${union.type.rawClass.name} cannot stand"
            }
        }

        @Suppress("ReturnCount")
        private fun checkJsonValueChain(
            model: WrittenModel,
            union: Node.Union,
            start: Node.Declared,
            path: String,
            seen: MutableSet<Node>,
        ) {
            var current = start
            val subtypeName = start.type.rawClass.name
            val unionName = union.type.rawClass.name
            while (seen.add(current)) {
                if (current.writtenMayBeNull) {
                    found += "$path ($subtypeName): @JsonValue member of ${current.type.rawClass.name} may return " +
                        "null, which Jackson writes as bare null without the type id of $unionName"
                    return
                }
                val inner = current.written?.let { WrappedValues.entryOf(model, it) } ?: return
                if (inner is Node.Union && (inner.typeId == null || inner.typeId.id == Node.TypeIdKind.NONE)) {
                    if (seen.add(inner)) {
                        inner.branches.forEach { branch -> checkBranch(model, union, branch.node, path, seen) }
                    }
                    return
                }
                val problem = innerProblem(inner, subtypeName, current.type.rawClass.name, unionName, path)
                if (problem != null) {
                    found += problem
                    return
                }
                if (inner is Node.Declared && inner.by == Node.DeclaredBy.JSON_VALUE) {
                    current = inner
                } else {
                    return
                }
            }
        }

        private fun innerProblem(
            inner: Node,
            subtypeName: String,
            ownerName: String,
            unionName: String,
            path: String,
        ): String? = when (inner) {
            is Node.Union ->
                "$path ($subtypeName): @JsonValue member of $ownerName returns polymorphic type " +
                    "${inner.type.rawClass.name}, whose type id collides with $unionName and is dropped on serialization"
            is Node.Reference ->
                "$path ($subtypeName): @JsonValue member of $ownerName returns reference type " +
                    "${inner.type.rawClass.name}, which writes bare null when empty without the type id of $unionName"
            is Node.Enum -> if (inner.values.any { it.kind == Node.JsonKind.NULL }) {
                "$path ($subtypeName): @JsonValue member of $ownerName returns enum ${inner.type.rawClass.name} " +
                    "with a null constant, which writes bare null without the type id of $unionName"
            } else {
                null
            }
            else -> null
        }
    }
}
