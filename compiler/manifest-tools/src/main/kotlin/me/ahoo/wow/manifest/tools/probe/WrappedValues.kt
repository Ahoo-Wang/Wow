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
import me.ahoo.wow.manifest.tools.model.WireScalars
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.spi.json.StateJson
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
        if (depthOf(value.type) > DEEPEST) null else model.laterAt(value)

    /**
     * The `@JsonAnyGetter` entry value of [owner] that Jackson's own `@JsonAnySetter` reads back as that type: null
     * when [owner] has no any-getter, is read by a custom deserializer, has no any-setter, or has an any-setter whose
     * value type does not match the written entry type (such as `JsonNode`, where the owner parses entries itself).
     */
    fun readBackEntryOf(model: WrittenModel, owner: Node.Object): Node? {
        if (owner.readerKind == Node.ReaderKind.CUSTOM) return null
        if (owner.anySetter == null && owner.readerKind != Node.ReaderKind.UNREADABLE) return null
        val written = owner.anyGetterValue ?: return null
        val read = owner.anySetterValue
        if (read != null && !isSame(read.type.rawClass, written.type.rawClass)) return null
        return entryOf(model, written)
    }

    /**
     * Refusal message when [node] (a `@JsonValue` or value-class wrapper with no custom deserializer/converter) writes
     * a JSON object while every candidate creator takes a scalar, so Jackson always fails to read it back (#10531);
     * null otherwise.
     */
    fun mismatchedCreatorMessage(
        model: WrittenModel,
        node: Node.Declared,
        property: Node.Property?,
        path: String,
    ): String? {
        if (property?.readWhole == true || node.by == Node.DeclaredBy.OWN) return null
        if (node.by == Node.DeclaredBy.CONVERTER && node.held == null) return null
        val wrapper = wrapperOf(node)
        if (ValueClassJson.isReader(readerOf(wrapper))) return null
        val inside = insideOf(model, node) ?: return null
        if (inside !is Node.Bean && inside !is Node.Object) return null
        val creators = candidateCreatorsOf(wrapper)
        if (creators.isEmpty() || !creators.all(::takesScalar)) return null
        return "$path (${wrapper.name}): written as a JSON object (${inside.type.rawClass.name}), " +
            "which its creator cannot read back"
    }

    private fun candidateCreatorsOf(wrapper: Class<*>): List<Executable> {
        val marked = markedOf(wrapper)
        if (marked.isNotEmpty()) return marked
        if (wrapper.isValueClass() || wrapper.isEnum || Modifier.isAbstract(wrapper.modifiers)) return emptyList()
        return wrapper.declaredConstructors.filter { !it.isSynthetic && it.parameterCount == 1 }
    }

    private fun takesScalar(creator: Executable): Boolean = creator.parameterCount == 1 &&
        modeOf(creator) != JsonCreator.Mode.PROPERTIES &&
        unboxed(creator.parameterTypes.single()) in WireScalars.SCALARS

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
        val written = writtenClassOf(node) ?: return property?.readWhole != true
        if (property != null && property.readWhole) {
            return generateSequence(property.convertedFrom) { it.contentType ?: it.referencedType }
                .any { isSame(it.rawClass, written) }
        }
        val wrapper = wrapperOf(node)
        if (ValueClassJson.isReader(readerOf(wrapper))) {
            return convertedFrom(node)?.let { isSame(it.rawClass, written) } == true
        }
        return when (node.by) {
            // Read as the class it is of, unless a creator of that takes what the converter gives.
            Node.DeclaredBy.CONVERTER -> if (node.held != null) {
                isMadeOf(wrapper, written)
            } else {
                isSame(node.type.rawClass, written) || markedOf(wrapper).any { takes(it, written) }
            }
            else -> isMadeOf(wrapper, written)
        }
    }

    /** The type that the converter the class of [node] names reads the value from; null for a class that names none. */
    fun convertedFrom(node: Node.Declared): JavaType? {
        val reader = readerOf(wrapperOf(node))?.takeIf { it.using == ValueDeserializer.None::class } ?: return null
        if (reader.converter == Converter.None::class) return null
        return attempt {
            StateJson.mapper.typeFactory.constructType(reader.converter.java)
                .findTypeParameters(Converter::class.java).firstOrNull()
        }
    }

    /** The class [node] is written as; null for a value class that a function of its own writes. */
    private fun writtenClassOf(node: Node.Declared): Class<*>? = when {
        node.ref != null -> node.held?.rawClass
        node.by == Node.DeclaredBy.CONVERTER && node.held != null -> null
        else -> node.written?.type?.rawClass
    }

    /** The class that says how [node] is written and read: of a value class the JVM holds unboxed, that one. */
    private fun wrapperOf(node: Node.Declared): Class<*> {
        val unboxed = node.by == Node.DeclaredBy.CONVERTER && node.held != null
        return node.written?.type?.rawClass?.takeIf { unboxed } ?: node.type.rawClass
    }

    private fun readerOf(wrapper: Class<*>): JsonDeserialize? = generateSequence(wrapper) { it.superclass }
        .firstNotNullOfOrNull { it.getAnnotation(JsonDeserialize::class.java) }

    /**
     * Whether [wrapper] is made of what it is [written] as: by one of the creators it marks, or, with none, by a
     * constructor of one value, as Jackson finds them. A value class with none marked is, and one the build cannot ask,
     * an abstract type or an enumeration, is taken to be.
     */
    private fun isMadeOf(wrapper: Class<*>, written: Class<*>): Boolean {
        val marked = markedOf(wrapper)
        return when {
            marked.isNotEmpty() -> marked.any { takes(it, written) }
            wrapper.isValueClass() || wrapper.isEnum || Modifier.isAbstract(wrapper.modifiers) -> true
            else -> wrapper.declaredConstructors.any { !it.isSynthetic && takes(it, written) }
        }
    }

    private fun markedOf(wrapper: Class<*>): List<Executable> {
        val creators = wrapper.declaredConstructors.asList<Executable>() +
            wrapper.declaredMethods.filter { Modifier.isStatic(it.modifiers) }
        return creators.filter { modeOf(it).let { mode -> mode != null && mode != JsonCreator.Mode.DISABLED } }
    }

    private fun modeOf(creator: Executable): JsonCreator.Mode? = creator.getAnnotation(JsonCreator::class.java)?.mode

    /** Whether [creator] takes one value alone, read as [written] is. */
    private fun takes(creator: Executable, written: Class<*>): Boolean = creator.parameterCount == 1 &&
        modeOf(creator) != JsonCreator.Mode.PROPERTIES && isSame(creator.parameterTypes.single(), written)

    /** Whether a value [read] as one class may be the one [written], a value class taken as what it holds. */
    private fun isSame(read: Class<*>, written: Class<*>): Boolean {
        val one = unboxed(read)
        val other = unboxed(written)
        return one.isAssignableFrom(other) || other.isAssignableFrom(one) || isMany(one) && isMany(other)
    }

    /** Whether [type] is written as an array: one of them reads what another writes. */
    private fun isMany(type: Class<*>): Boolean = type.isArray || Iterable::class.java.isAssignableFrom(type)

    private tailrec fun unboxed(type: Class<*>): Class<*> {
        val held = if (type.isValueClass()) {
            type.declaredFields.firstOrNull { !Modifier.isStatic(it.modifiers) }?.type
        } else {
            null
        }
        return if (held == null) type else unboxed(held)
    }
}

/**
 * The wrapped values a walk has gone on into, by identity, each once for each [enter]ed way: the model holds one node of
 * each, so a value that holds itself (`value class Tree(val all: List<Tree>)`) ends the walk where it is met again.
 */
internal class EnteredValues {
    private val entered = IdentityHashMap<Node.Declared, MutableSet<Boolean>>()

    fun enter(node: Node.Declared, way: Boolean = true): Boolean = entered.getOrPut(node) { HashSet() }.add(way)
}
