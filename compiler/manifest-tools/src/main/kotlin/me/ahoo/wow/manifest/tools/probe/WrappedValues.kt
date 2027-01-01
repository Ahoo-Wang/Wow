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

import com.fasterxml.jackson.annotation.JsonCreator
import me.ahoo.wow.manifest.tools.model.ValueClassJson
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.TreeNode
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.util.Converter
import java.lang.reflect.Executable
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * What Wow's JSON writes in the place of a value that is written by another ([Node.Declared], #11158, #10531): what a
 * value class holds, what a `@JsonValue` member gives, what a converter gives. A check of what is written and read back
 * goes on to it as to a value held directly, where the value's reader reads it by its own class ([isReadBack]).
 *
 * A value that a serializer of its own writes is written as nothing the model knows, so nothing is gone on to.
 */
internal object WrappedValues {
    /**
     * How deep the type arguments of a value gone on to may nest. A type of an any-getter's values may grow at each
     * level (`Map<String, Bag<List<T>>>` in `Bag<T>`), which nothing before these checks refuses, and a walk of it would
     * never end.
     */
    private const val DEEPEST = 12

    /** What [node] is written as where it stands, by the property that holds it where that has a say. */
    fun insideOf(model: WrittenModel, node: Node.Declared): Node? =
        if (node.ref != null) model.heldAt(node) else node.written?.let { entryOf(model, it) }

    /**
     * What [node] is written as, one wrapper after another: a value class in a value class is met as one, so that a
     * schema declared of either is seen to be.
     */
    fun writtenIn(model: WrittenModel, node: Node.Declared): Node? =
        node.written?.let { entryOf(model, it) } ?: insideOf(model, node)

    /** The node of [value], a value of an any-getter among them; null where its type grows without end. */
    fun entryOf(model: WrittenModel, value: Node.Later): Node? =
        if (isTooDeep(value.type)) null else model.laterAt(value)

    /** Whether the type arguments of [type] nest deeper than a walk goes on into: those of a type that grows do. */
    fun isTooDeep(type: JavaType): Boolean = depthOf(type) > DEEPEST

    /**
     * The `@JsonAnyGetter` entry value of [owner] that Jackson's own `@JsonAnySetter` reads back as that type: null
     * when [owner] has no any-getter, is read by a custom deserializer, has no any-setter (unless [owner] is
     * [Node.ReaderKind.UNREADABLE], where Jackson failed to build a deserializer—such as for an unreadable map key
     * inside the entry—so the entry is still inspected to report the underlying cause), or has an any-setter whose
     * value type does not match the written entry type (such as `JsonNode`, where the owner parses entries itself).
     */
    fun readBackEntryOf(model: WrittenModel, owner: Node.Object): Node? {
        if (owner.readerKind == Node.ReaderKind.CUSTOM) return null
        if (owner.anySetter == null && owner.readerKind != Node.ReaderKind.UNREADABLE) return null
        val written = owner.anyGetterValue ?: return null
        val read = owner.anySetterValue
        if (read != null && !isSame(read.type, written.type)) return null
        return entryOf(model, written)
    }

    /**
     * Refusal message when [node] (a `@JsonValue` or value-class wrapper with no custom property deserializer) writes
     * a JSON object (a bean or map) while Jackson's deserializer cannot read a JSON object back (#10531); null
     * otherwise.
     */
    fun mismatchedCreatorMessage(
        model: WrittenModel,
        node: Node.Declared,
        property: Node.Property?,
        path: String,
    ): String? {
        if (node.canReadObject || property?.readWhole == true) return null
        val inside = insideOf(model, node) ?: return null
        if (inside !is Node.Bean && inside !is Node.Object && inside !is Node.Map) return null
        return "$path (${node.type.rawClass.name}): written as a JSON object (${inside.type.rawClass.name}), " +
            "which its creator cannot read back"
    }

    private fun depthOf(type: JavaType): Int {
        val parts = (0 until type.containedTypeCount()).map(type::containedType) + listOfNotNull(type.contentType)
        return 1 + (parts.distinct().maxOfOrNull(::depthOf) ?: 0)
    }

    /** Whether [declared] has a schema of the class [node] is of: of the value itself, or of what it is written as. */
    fun isDeclared(model: WrittenModel, node: Node.Declared, declared: Set<String>): Boolean =
        model.isDeclared(node, declared) || node.written?.type?.rawClass?.name in declared

    /**
     * Whether the reader of [node] reads what is written in its place by that one's own class, as it reads a bean held
     * directly; [property] is the one that holds the value, null for none that has a say. Not where a deserializer of
     * the property's or of the class's own reads it whole, and not where the class is made of another value than it is
     * written as (`@JsonValue val view: View` beside a creator that takes a text, or its own properties): what is written
     * is then never read as itself, and its own marks say nothing of what is lost.
     */
    fun isReadBack(node: Node.Declared, property: Node.Property?): Boolean {
        // A property of a value class that a function of it writes: the class itself, met next, says how it is read.
        val written = writtenTypeOf(node) ?: return property?.readWhole != true
        if (property != null && property.readWhole) {
            return generateSequence(property.convertedFrom) { it.contentType ?: it.referencedType }
                .any { isSame(it, written) }
        }
        val wrapperType = wrapperTypeOf(node)
        val wrapper = wrapperType.rawClass
        if (ValueClassJson.isReader(readerOf(wrapper))) {
            return convertedFrom(node)?.let { isSame(it, written) } == true
        }
        return when (node.by) {
            // Read as the class it is of, unless a creator of that takes what the converter gives.
            Node.DeclaredBy.CONVERTER -> if (node.held != null) {
                isMadeOf(wrapperType, written)
            } else {
                isSame(node.type, written) || markedOf(wrapper).any { takes(it, wrapperType, written) }
            }
            else -> isMadeOf(wrapperType, written)
        }
    }

    /** The type that the converter the class of [node] names reads the value from; null for a class that names none. */
    fun convertedFrom(node: Node.Declared): JavaType? {
        val reader = readerOf(wrapperTypeOf(node).rawClass)?.takeIf { it.using == ValueDeserializer.None::class }
            ?: return null
        if (reader.converter == Converter.None::class) return null
        return attempt {
            StateJson.mapper.typeFactory.constructType(reader.converter.java)
                .findTypeParameters(Converter::class.java).firstOrNull()
        }
    }

    /** The type [node] is written as; null for a value class that a function of its own writes. */
    private fun writtenTypeOf(node: Node.Declared): JavaType? = when {
        node.ref != null -> node.held
        node.by == Node.DeclaredBy.CONVERTER && node.held != null -> null
        else -> node.written?.type
    }

    /** The type that says how [node] is written and read: of a value class the JVM holds unboxed, that one. */
    private fun wrapperTypeOf(node: Node.Declared): JavaType {
        val unboxed = node.by == Node.DeclaredBy.CONVERTER && node.held != null
        return node.written?.type?.takeIf { unboxed } ?: node.type
    }

    private fun readerOf(wrapper: Class<*>): JsonDeserialize? = generateSequence(wrapper) { it.superclass }
        .firstNotNullOfOrNull { it.getAnnotation(JsonDeserialize::class.java) }

    /**
     * Whether [wrapperType] is made of what it is [written] as: by one of the creators it marks, or, with none, by a
     * constructor of one value, as Jackson finds them. A value class with none marked is, and one the build cannot ask,
     * an abstract type or an enumeration, is taken to be.
     */
    private fun isMadeOf(wrapperType: JavaType, written: JavaType): Boolean {
        val wrapper = wrapperType.rawClass
        val marked = markedOf(wrapper)
        return when {
            marked.isNotEmpty() -> marked.any { takes(it, wrapperType, written) }
            wrapper.isValueClass() || wrapper.isEnum || Modifier.isAbstract(wrapper.modifiers) -> true
            else -> wrapper.declaredConstructors.any { !it.isSynthetic && takes(it, wrapperType, written) }
        }
    }

    private fun markedOf(wrapper: Class<*>): List<Executable> {
        val creators = wrapper.declaredConstructors.asList<Executable>() +
            wrapper.declaredMethods.filter { Modifier.isStatic(it.modifiers) }
        return creators.filter { modeOf(it).let { mode -> mode != null && mode != JsonCreator.Mode.DISABLED } }
    }

    private fun modeOf(creator: Executable): JsonCreator.Mode? = creator.getAnnotation(JsonCreator::class.java)?.mode

    /** Whether [creator] of [wrapperType] takes one value alone, read as [written] is. */
    private fun takes(creator: Executable, wrapperType: JavaType, written: JavaType): Boolean {
        if (creator.parameterCount != 1 || modeOf(creator) == JsonCreator.Mode.PROPERTIES) return false
        val paramType = attempt {
            StateJson.mapper.typeFactory.resolveMemberType(creator.genericParameterTypes.single(), wrapperType.bindings)
        } ?: StateJson.mapper.constructType(creator.parameterTypes.single())
        return isSame(paramType, written)
    }

    /** Whether a value [read] as one type may be the one [written], a value class taken as what it holds. */
    private fun isSame(
        read: JavaType,
        written: JavaType,
        seen: MutableSet<Pair<JavaType, JavaType>> = HashSet(),
        depth: Int = 0,
    ): Boolean {
        val one = unboxed(read)
        val other = unboxed(written)
        if (depth > DEEPEST || !seen.add(one to other)) return true
        val oneRaw = one.rawClass
        val otherRaw = other.rawClass
        if (TreeNode::class.java.isAssignableFrom(oneRaw) != TreeNode::class.java.isAssignableFrom(otherRaw)) {
            return false
        }
        if (isMany(oneRaw) && isMany(otherRaw)) {
            val oneContent = one.contentType
            val otherContent = other.contentType
            return oneContent == null || otherContent == null || isSame(oneContent, otherContent, seen, depth + 1)
        }
        if (one.isMapLikeType && other.isMapLikeType) {
            val oneContent = one.contentType
            val otherContent = other.contentType
            return oneContent == null || otherContent == null || isSame(oneContent, otherContent, seen, depth + 1)
        }
        return oneRaw.isAssignableFrom(otherRaw) || otherRaw.isAssignableFrom(oneRaw)
    }

    /** Whether [type] is written as an array: one of them reads what another writes (not a Jackson tree node). */
    private fun isMany(type: Class<*>): Boolean = !TreeNode::class.java.isAssignableFrom(type) &&
        (type.isArray || Iterable::class.java.isAssignableFrom(type))

    private tailrec fun unboxed(type: JavaType): JavaType {
        val raw = type.rawClass
        val held = if (raw.isValueClass()) {
            raw.declaredFields.firstOrNull { !Modifier.isStatic(it.modifiers) }?.let { field ->
                attempt { StateJson.mapper.typeFactory.resolveMemberType(field.genericType, type.bindings) }
            }
        } else {
            null
        }
        return if (held == null) type else unboxed(held)
    }
}

/**
 * The wrapped values a walk has gone on into, by identity, each once for each [enter]ed state: the model holds one node
 * of each, so a value that holds itself (`value class Tree(val all: List<Tree>)`) ends the walk where it is met again.
 */
internal class EnteredValues {
    private val entered = IdentityHashMap<Node.Declared, MutableSet<Int>>()

    fun enter(node: Node.Declared, way: Boolean = true): Boolean = enter(node, if (way) 1 else 0)

    fun enter(node: Node.Declared, state: Int): Boolean = entered.getOrPut(node) { HashSet() }.add(state)
}
