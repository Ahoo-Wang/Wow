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
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Walks a [WrittenModel] to collect every class and readable property declared in `wow { schemaOverrides }` (including
 * declared classes held inside a container or reference read by `contentUsing` / `contentConverter`) for
 * [DeclaredTypeProbe] (#10389).
 */
internal class DeclaredTypeCollector(
    private val model: WrittenModel,
    private val command: Boolean,
    private val declared: Set<String>,
    private val targets: MutableMap<Target, MutableSet<String>>,
) {
    sealed interface Target {
        val command: Boolean

        data class Type(
            val instanceType: JavaType,
            val wireType: JavaType,
            override val command: Boolean,
            val checkMembers: Boolean,
        ) : Target

        data class Property(
            val ownerType: JavaType,
            val wireName: String,
            val internalName: String,
            val propType: JavaType,
            val propMember: AnnotatedMember?,
            val extraSubTypes: List<Class<*>>,
            override val command: Boolean,
        ) : Target

        data class AnyEntry(
            val ownerType: JavaType,
            val entryType: JavaType,
            override val command: Boolean,
        ) : Target
    }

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
        if (node is Node.Union) {
            walkUnion(node, path, readable, property, enclosingOwner)
            return
        }
        val checkMembers = shouldCheckMembers(node)
        recordIfDeclared(node.type, path, readable, property, unionType, propertyTypedOwner, checkMembers)
        when (node) {
            is Node.Bean -> walkObject(
                model.objectOf(node),
                path,
                readable,
                property,
                unionType,
                propertyTypedOwner,
            )
            is Node.Object -> walkObject(node, path, readable, property, unionType, propertyTypedOwner)
            is Node.Array -> walk(node.element, "$path[]", readable, property, enclosingOwner = enclosingOwner)
            is Node.Map -> walk(node.value, "$path{}", readable, property, enclosingOwner = enclosingOwner)
            is Node.Reference -> walk(node.content, path, readable, property, enclosingOwner = enclosingOwner)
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

    private fun shouldCheckMembers(node: Node): Boolean = when (node) {
        is Node.Declared -> node.by != Node.DeclaredBy.VALUE_CLASS
        is Node.Scalar -> !UnheldStateMembers.isPlatform(node.type.rawClass)
        else -> false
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
        val propTyped = node.typeId != null && !hasClassTypeId
        if (readable && node.type.rawClass.name in declared) {
            val useOwner = (propTyped || node.readType != null) && enclosingOwner != null
            if (useOwner && property != null) {
                recordProperty(enclosingOwner, property, path, extraSubTypes = listOfNotNull(node.readType))
            } else {
                recordType(node.type, node.type, path, checkMembers = false)
            }
        }
        val branchWire = node.type.takeIf { hasClassTypeId }
        val branchOwner = enclosingOwner.takeIf { propTyped }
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

    @Suppress("LongParameterList")
    private fun walkObject(
        owner: Node.Object,
        path: String,
        readable: Boolean,
        property: Node.Property?,
        unionType: JavaType?,
        propertyTypedOwner: JavaType?,
    ) {
        if (!seenObjects.getOrPut(owner) { HashSet() }.add(readable)) return
        recordIfDeclared(owner.type, path, readable, property, unionType, propertyTypedOwner, checkMembers = false)
        if (owner.readerKind != Node.ReaderKind.PROPERTIES) return
        owner.properties.forEach { prop -> walkProperty(owner, prop, path, readable) }
        if (readable) {
            WrappedValues.readBackEntryOf(model, owner)?.let { entry ->
                if (owner.anySetterReadWhole) {
                    if (holdsDeclared(entry)) {
                        recordAnyEntry(owner.type, entry.type, "$path{}")
                    }
                } else {
                    walk(entry, "$path{}", readable = true, property = null, enclosingOwner = owner.type)
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun recordIfDeclared(
        type: JavaType,
        path: String,
        readable: Boolean,
        property: Node.Property?,
        unionType: JavaType?,
        propertyTypedOwner: JavaType?,
        checkMembers: Boolean,
    ) {
        if (!readable || type.rawClass.name !in declared) return
        if (propertyTypedOwner != null && property != null) {
            recordProperty(propertyTypedOwner, property, path, extraSubTypes = listOf(type.rawClass))
        } else if (propertyTypedOwner != null) {
            recordType(propertyTypedOwner, propertyTypedOwner, path, checkMembers = false)
        } else {
            recordType(type, unionType ?: type, path, checkMembers)
        }
    }

    private fun walkProperty(owner: Node.Object, property: Node.Property, path: String, readable: Boolean) {
        val childPath = "$path.${property.name}"
        val propReadable = readable && property.read != null
        if (propReadable && isPropertyTarget(property)) {
            recordProperty(owner.type, property, childPath)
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
        return property.readWhole && holdsDeclared(property.node)
    }

    /** Whether [node] or any container/reference/union content it holds is declared in `schemaOverrides`. */
    private fun holdsDeclared(node: Node, seen: MutableSet<Node> = mutableSetOf()): Boolean {
        if (!seen.add(node)) return false
        if (node.type.rawClass.name in declared) return true
        return when (node) {
            is Node.Array -> holdsDeclared(node.element, seen)
            is Node.Map -> holdsDeclared(node.value, seen)
            is Node.Reference -> holdsDeclared(node.content, seen)
            is Node.Union -> node.branches.any { holdsDeclared(it.node, seen) }
            else -> false
        }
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

    private fun recordType(instanceType: JavaType, wireType: JavaType, path: String, checkMembers: Boolean) {
        val target = Target.Type(instanceType, wireType, command, checkMembers)
        targets.getOrPut(target) { LinkedHashSet() } += path
    }

    private fun recordAnyEntry(ownerType: JavaType, entryType: JavaType, path: String) {
        val target = Target.AnyEntry(ownerType, entryType, command)
        targets.getOrPut(target) { LinkedHashSet() } += path
    }

    private fun recordProperty(
        ownerType: JavaType,
        property: Node.Property,
        path: String,
        extraSubTypes: List<Class<*>> = emptyList(),
    ) {
        val target = Target.Property(
            ownerType = ownerType,
            wireName = property.name,
            internalName = property.internalName,
            propType = property.node.type,
            propMember = property.accessor,
            extraSubTypes = extraSubTypes,
            command = command,
        )
        targets.getOrPut(target) { LinkedHashSet() } += path
    }
}
