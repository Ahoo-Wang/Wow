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

package me.ahoo.wow.manifest.tools.generate

import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType

/**
 * The references (an `Optional`, an `AtomicReference`, an `OptionalInt`) Wow's JSON writes as what they refer to, by
 * Jackson's own answer for each type.
 */
internal object References {
    /** What a stop says to do: X is what the reference refers to. */
    const val REMEDY: String = "declare it as Optional<X> or AtomicReference<X>, or hold X?"

    /** Whether Wow's JSON writes a value of [type] as what it refers to. */
    fun isReference(type: SchemaType): Boolean = javaTypeOf(type).isReferenceType

    /**
     * Whether [type], a class, is a reference that refers to its one type argument (`Optional`, `AtomicReference`, a
     * `Ref<T>` extending `AtomicReference<T>`): asked of Jackson with that argument bound to a type of its own.
     */
    fun refersToArgument(type: Class<*>): Boolean {
        if (type.typeParameters.size != 1) return false
        val java = StateJson.mapper.typeFactory.constructParametricType(type, Argument::class.java)
        return java.isReferenceType && java.referencedType.rawClass == Argument::class.java
    }

    /**
     * What a value of [type] refers to: its one argument, or the scalar a type of none refers to; null for a type that
     * is no reference, or whose referent no schema tells.
     */
    fun referentOf(type: SchemaType): SchemaType? {
        val reference = javaTypeOf(type)
        if (!reference.isReferenceType) return null
        val referenced = reference.referencedType
        val argument = type.arguments.singleOrNull()?.takeIf { javaTypeOf(it) == referenced }
        return when {
            argument != null -> argument.takeUnless { isReference(it.value) }
            type.arguments.isNotEmpty() -> null
            else -> referenced.rawClass.takeIf { it.isPrimitive || it in WireTypes.SCALARS }?.let(SchemaTypes::of)
        }
    }

    /**
     * What a value declared as [type], held at [where], is described as: null when it is no reference or [declared]
     * gives its class's schema; otherwise its referent, or a stop when no schema describes this reference shape.
     */
    fun referentOf(type: SchemaType, where: String, declared: (Class<*>) -> Boolean): SchemaType? {
        if (declared(type.raw) || !isReference(type)) return null
        return referentOf(type) ?: error(
            "Wow's JSON writes $where, a ${nameOf(type)}, as what it refers to, " +
                "${javaTypeOf(type).referencedType.toCanonical()}, and the build describes a reference only where its " +
                "one type argument is what it refers to, itself no reference, or where it refers to a scalar: $REMEDY",
        )
    }

    /** Stops when [type] is a reference met as a type on its own (not as a property or container element). */
    fun requireNotStandalone(type: SchemaType, declared: (Class<*>) -> Boolean) {
        check(declared(type.raw) || !isReference(type)) {
            "Wow's JSON writes a ${nameOf(type)} as what it refers to, and the build describes a reference only as a " +
                "property or a container's element, not as a type met on its own: $REMEDY"
        }
    }

    /** Stops when a map held at [where] is keyed by a reference ([key]). */
    fun requireNoReferenceKey(key: SchemaType, where: String) {
        val value = key.value
        check(!isReference(value)) {
            "Wow's JSON writes the keys of $where, a map keyed by a ${nameOf(value)}, as what it refers to, and " +
                "the build describes no reference as a map's key: key the map by what it refers to."
        }
    }

    /** Whether the values of [type] hold a reference, through their containers. */
    fun isAmongValues(type: SchemaType): Boolean = firstAmongValues(type) != null

    /** The first reference among [type] and its containers' elements (or map keys/values); null when there is none. */
    fun firstAmongValues(type: SchemaType): SchemaType? {
        var current = type.value
        val seen = HashSet<SchemaType>()
        while (seen.add(current)) {
            if (isReference(current)) return current
            if (current.isMap) {
                val key = SchemaTypes.argumentFor(current, Map::class.java, 0).value
                if (isReference(key)) return key
            }
            val contained = when {
                current.component != null -> current.component
                current.isMap -> SchemaTypes.argumentFor(current, Map::class.java, 1)
                current.isCollection -> SchemaTypes.argumentFor(current, Collection::class.java, 0)
                isIterated(current.raw) -> current.arguments.singleOrNull()
                else -> null
            } ?: return null
            current = contained.value
        }
        return null
    }

    /** The stop message when a reference [type] is annotated with `@JsonUnwrapped` at [where]. */
    fun unwrappedStopOf(type: SchemaType, where: String): String {
        val referent = referentOf(type)?.let(::nameOf) ?: javaTypeOf(type).referencedType.toCanonical()
        return "Wow's JSON unwraps $where, a ${nameOf(type)}, as the properties of what it refers to, and the build " +
            "describes a reference only as a property or a container's element, not unwrapped: hold $referent, " +
            "never null, instead, or hold the value as a property of its own (no @JsonUnwrapped)."
    }

    /** [type] as an author writes it: its class, and its type arguments, each so. */
    fun nameOf(type: SchemaType): String = type.raw.name +
        type.arguments.takeIf { it.isNotEmpty() }?.joinToString(", ", "<", ">") { nameOf(it.value) }.orEmpty()

    /**
     * Whether a value declared as [type] itself, not as a class that implements it, is written as its elements: an
     * `Iterable` or a `Sequence`.
     */
    fun isIterated(type: Class<*>): Boolean = type == Iterable::class.java || type == Sequence::class.java

    private fun javaTypeOf(type: SchemaType): JavaType {
        val factory = StateJson.mapper.typeFactory
        return when {
            type.component != null -> factory.constructArrayType(javaTypeOf(type.component))
            type.arguments.isEmpty() -> factory.constructType(type.raw)
            else -> factory.constructParametricType(type.raw, *type.arguments.map(::javaTypeOf).toTypedArray())
        }
    }

    /** A type of its own, bound to a reference's type parameter to see whether Jackson takes it as the referent. */
    private class Argument
}
